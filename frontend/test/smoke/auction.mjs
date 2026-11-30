import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { expect } from '@playwright/test';

export const timeout = 8_000;
export const initialGold = 1_000;
export const firstBidGold = 500;
export const durationHours = 12;
export const inventoryPath = '/account/inventory';

export async function readJson(response, status, operation) {
  assert.equal(response.status(), status, operation);
  try {
    return await response.json();
  } catch (error) {
    throw new Error(operation + '의 JSON 응답을 읽지 못했습니다.', { cause: error });
  }
}

export async function requestJson(request, method, path, status, options = {}) {
  let response;
  try {
    response = await request.fetch(path, { method, timeout, ...options });
  } catch (error) {
    // Playwright HTTP 오류의 원본 메시지에는 쿠키와 요청 헤더가 포함될 수 있다.
    throw new Error(method + ' ' + path + ' 요청을 완료하지 못했습니다.', { cause: error });
  }
  return readJson(response, status, method + ' ' + path);
}

export async function signUp(page, loginId, displayName) {
  const credentials = { loginId, password: 'Aa1!' + randomUUID() };
  const csrf = await requestJson(page.request, 'GET', '/auth/csrf', 200);
  const { memberId } = await requestJson(page.request, 'POST', '/members', 201, {
    data: { ...credentials, displayName }, headers: { [csrf.headerName]: csrf.token },
  });
  return { ...credentials, memberId };
}

export function matchesResponse(response, method, path) {
  return response.request().method() === method && new URL(response.url()).pathname === path;
}

export async function loginFrom(page, account, returnTo) {
  const baseURL = new URL(page.url()).origin;
  await page.getByRole('link', { name: '로그인', exact: true }).click();
  await expect(page).toHaveURL(baseURL + '/login?returnTo=' + encodeURIComponent(returnTo));
  await completeLogin(page, account, returnTo);
}

async function completeLogin(page, account, returnTo) {
  try {
    await page.getByLabel('로그인 ID').fill(account.loginId);
    await page.getByLabel('비밀번호').fill(account.password);
  } catch (error) {
    throw new Error('브라우저에서 로그인 입력란을 채우지 못했습니다.', { cause: error });
  }

  let loginCompleted = false;
  const [login, freshCsrf] = await Promise.all([
    page.waitForResponse(response => {
      if (!matchesResponse(response, 'POST', '/auth/login')) return false;
      loginCompleted = true;
      return true;
    }),
    page.waitForResponse(response => loginCompleted && matchesResponse(response, 'GET', '/auth/csrf')
      && new URL(page.url()).pathname === '/login'),
    page.getByRole('button', { name: '로그인', exact: true }).click(),
  ]);
  assert.equal(login.status(), 200, '브라우저 로그인');
  assert.equal(freshCsrf.status(), 200, '화면 복귀 전 새 CSRF 요청');
  await expect(page).toHaveURL(new URL(returnTo, page.url()).href);
}

export async function signupFromAuction(page, { auctionId, itemName }, loginId, displayName) {
  const password = 'Aa1!' + randomUUID();
  const marketFilters = new URLSearchParams({ phase: 'BIDDING', q: itemName });
  const returnFilters = new URLSearchParams({ q: itemName, phase: 'BIDDING' });
  const detailPath = `/market/${auctionId}`;
  const returnTo = `${detailPath}?${returnFilters}`;
  await page.goto(`/market?${marketFilters}`);
  await page.getByRole('link', { name: itemName, exact: true }).click();
  await expect(page).toHaveURL(`${detailPath}?${marketFilters}`);
  await page.getByRole('link', { name: '로그인', exact: true }).click();
  await page.getByRole('link', { name: '회원가입', exact: true }).click();
  await expect(page).toHaveURL(`/signup?${new URLSearchParams({ returnTo })}`);

  await page.getByLabel('로그인 ID', { exact: true }).fill(loginId);
  await page.getByLabel('표시 이름', { exact: true }).fill(displayName);
  await page.getByLabel('비밀번호', { exact: true }).fill(password);
  await page.getByLabel('비밀번호 확인', { exact: true }).fill(password);
  const [response] = await Promise.all([
    page.waitForResponse(response => matchesResponse(response, 'POST', '/members')),
    page.getByRole('button', { name: '가입', exact: true }).click(),
  ]);

  assert.equal(response.status(), 201, '브라우저 회원가입');
  await expect(page.getByRole('status')).toHaveText('회원가입이 완료되었습니다. 로그인해 주세요.');
  await expect(page.getByLabel('로그인 ID', { exact: true })).toHaveValue('');
  await expect(page.getByLabel('비밀번호', { exact: true })).toHaveValue('');
  const anonymous = await requestJson(page.request, 'GET', '/me/wallet', 401);
  assert.equal(anonymous.code, 'AUTH_REQUIRED', '가입은 로그인 세션을 발급하지 않는다');

  await completeLogin(page, { loginId, password }, returnTo);
  await expect(page.getByRole('link', { name: '목록으로', exact: true })).toHaveAttribute('href', `/market?${marketFilters}`);
  await expect(page.getByText('로그인 상태', { exact: true })).toBeVisible();
  const { memberId } = await requestJson(page.request, 'GET', '/me/wallet', 200);
  return { memberId };
}

export async function assertWallet(page, memberId, availableGold, reservedGold, { allowAdditionalFields = false } = {}) {
  const wallet = await requestJson(page.request, 'GET', '/me/wallet', 200);
  const expected = { memberId, availableGold, reservedGold, totalGold: availableGold + reservedGold };
  const assertBalance = allowAdditionalFields ? assert.partialDeepStrictEqual : assert.deepEqual;
  assertBalance(wallet, expected);
  return wallet;
}

export function ownedItems(inventory, memberId) {
  assert.equal(inventory.memberId, memberId, '인벤토리를 조회한 세션 회원');
  return inventory.items;
}

export async function readInventory(page, memberId) {
  return ownedItems(await requestJson(page.request, 'GET', '/me/items', 200), memberId);
}

export async function loginSeller(page, seller) {
  await page.goto(inventoryPath);
  await loginFrom(page, seller, inventoryPath);
  await assertWallet(page, seller.memberId, initialGold, 0);
}

export async function prepareRegistration(page, sellerId, startingBidGold) {
  const items = await readInventory(page, sellerId);
  assert.equal(items.length, 1, '판매자의 가입 지급 아이템 수');
  const [item] = items;
  assert.equal(item.itemCode, 'STARTER_DAWNPATH_SWORD');
  assert.equal(item.status, 'AVAILABLE');

  const row = page.getByRole('list', { name: '보유 아이템' }).getByRole('listitem');
  await expect(row.getByRole('heading', { name: item.itemName, exact: true })).toBeVisible();
  await row.getByRole('button', { name: '판매 등록' }).click();
  const dialog = page.getByRole('dialog', { name: '판매 등록' });
  await dialog.getByLabel('시작가 (Gold)').fill(String(startingBidGold));
  await dialog.getByLabel('경매 기간').selectOption(String(durationHours));
  return { item, row, dialog };
}

export async function registerAuction(page, sellerId, startingBidGold = firstBidGold) {
  const { item, row, dialog } = await prepareRegistration(page, sellerId, startingBidGold);
  const [registration] = await Promise.all([
    page.waitForResponse(response => matchesResponse(response, 'POST', '/auctions')),
    dialog.getByRole('button', { name: '경매 등록' }).click(),
  ]);

  const receipt = await readJson(registration, 201, '브라우저 판매 등록');
  const { auctionId } = receipt;
  assert.equal(receipt.itemId, item.itemId, '등록한 아이템 ID');
  assert.equal(receipt.startingBidGold, startingBidGold);
  assert.equal(Date.parse(receipt.endsAt) - Date.parse(receipt.startsAt), durationHours * 60 * 60 * 1_000, '등록 기간');
  await expect(dialog.getByRole('status')).toHaveText('경매 등록 완료');
  await dialog.getByRole('button', { name: '닫기' }).click();
  await expect(row.getByText('경매 보관 중', { exact: true })).toBeVisible();
  await expect(row.getByRole('link', { name: '경매 상세' })).toHaveAttribute('href', '/market/' + auctionId);

  const held = (await readInventory(page, sellerId)).find(entry => entry.itemId === item.itemId);
  assert.ok(held, '등록 직후 판매자가 같은 아이템을 소유해야 합니다.');
  assert.equal(held.status, 'AUCTION_HELD');
  assert.equal(held.holdingAuctionId, auctionId);
  return { auctionId, sellerId, itemId: item.itemId, itemName: item.itemName };
}

export async function openAuctionForSmoke(browser, environment, loginId, displayName, startingBidGold) {
  const context = await browser.newContext({ baseURL: environment.baseURL });
  try {
    const page = await context.newPage();
    page.setDefaultTimeout(timeout);
    const seller = await signUp(page, loginId, displayName);
    await loginSeller(page, seller);
    const auction = await registerAuction(page, seller.memberId, startingBidGold);
    await environment.openAuction(auction);
    return auction;
  } finally {
    await context.close();
  }
}

export async function verifyBidHistory(page, { auctionId, amount, acceptedAt }) {
  await page.getByRole('link', { name: '내 입찰 내역' }).click();
  const history = page.getByRole('list', { name: '입찰 기록' });
  await expect(history.getByRole('listitem')).toHaveCount(1);
  await expect(history.getByRole('heading', { name: '경매 #' + auctionId })).toBeVisible();
  await expect(history.getByText(`${amount} Gold`, { exact: true })).toBeVisible();
  await expect(history.locator('time')).toHaveAttribute('datetime', acceptedAt);
  return history.getByRole('link', { name: `경매 ${auctionId} 상세` });
}

export async function submitBidFromDialog(page, auctionId, dialog, amount) {
  await dialog.getByLabel('입찰 금액').fill(String(amount));
  const [response] = await Promise.all([
    page.waitForResponse(response => matchesResponse(response, 'POST', '/auctions/' + auctionId + '/bids')),
    dialog.getByRole('button', { name: '입찰 제출' }).click(),
  ]);
  return response;
}

export async function verifyBid(bidder, { auctionId, itemName }, amount, beforeBid) {
  const { page } = bidder;
  const detailPath = '/market/' + auctionId + '?phase=BIDDING';
  await page.goto('/market?phase=BIDDING');
  await page.getByRole('link', { name: itemName, exact: true }).click();
  await expect(page).toHaveURL(detailPath);
  await expect(page.getByText('입찰 진행 중', { exact: true })).toBeVisible();
  await loginFrom(page, bidder, detailPath);
  return verifyBidFromDetail(bidder, { auctionId }, amount, beforeBid);
}

export async function verifyBidFromDetail({ page, memberId }, { auctionId }, amount, beforeBid) {
  await assertWallet(page, memberId, initialGold, 0);
  await beforeBid?.();

  await page.getByRole('button', { name: '입찰하기' }).click();
  const dialog = page.getByRole('dialog', { name: '입찰하기' });
  await expect(dialog.getByText('가용 Gold 1,000 Gold')).toBeVisible();
  const bid = await submitBidFromDialog(page, auctionId, dialog, amount);
  const receipt = await readJson(bid, 201, '브라우저 입찰');
  assert.equal(receipt.auctionId, auctionId);
  assert.equal(receipt.amount, amount);
  await expect(page.getByText(`입찰 접수 완료 · ${amount} Gold`)).toBeVisible();
  const detail = await requestJson(page.request, 'GET', '/auctions/' + auctionId, 200);
  assert.equal(detail.highestBidGold, amount, '공개 경매 상세의 최고가');
  const highestBid = page.locator('dl > div').filter({ has: page.getByText('최고가', { exact: true }) });
  await expect(highestBid.getByText(`${amount} Gold`, { exact: true })).toBeVisible();
  await assertWallet(page, memberId, initialGold - amount, amount);
  return receipt;
}

export async function waitForSettlement(page, auctionId, phase) {
  let detail;
  await expect.poll(async () => {
    detail = await requestJson(page.request, 'GET', '/auctions/' + auctionId, 200);
    return detail.phase;
  }, { timeout: 30_000, message: `경매 #${auctionId} 자동 정산 (${phase})` }).toBe(phase);
  assert.equal(detail.status, 'CLOSED');
  assert.ok(Number.isFinite(Date.parse(detail.finalizedAt)), '공개 경매 상세의 정산 확정 시각');
  return detail;
}
