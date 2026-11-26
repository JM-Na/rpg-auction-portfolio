import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { chromium, expect } from '@playwright/test';
import { startEnvironment } from './environment.mjs';

const timeout = 8_000;
const initialGold = 1_000;
const bidGold = 500;
const durationHours = 12;
const inventoryPath = '/account/inventory';

async function readJson(response, status, operation) {
  assert.equal(response.status(), status, operation);
  try {
    return await response.json();
  } catch (error) {
    throw new Error(operation + '의 JSON 응답을 읽지 못했습니다.', { cause: error });
  }
}

async function requestJson(request, method, path, status, options = {}) {
  let response;
  try {
    response = await request.fetch(path, { method, timeout, ...options });
  } catch (error) {
    // Playwright HTTP 오류의 원본 메시지에는 쿠키와 요청 헤더가 포함될 수 있다.
    throw new Error(method + ' ' + path + ' 요청을 완료하지 못했습니다.', { cause: error });
  }
  return readJson(response, status, method + ' ' + path);
}

async function signUp(page, loginId, displayName) {
  const credentials = { loginId, password: 'Aa1!' + randomUUID() };
  const csrf = await requestJson(page.request, 'GET', '/auth/csrf', 200);
  const { memberId } = await requestJson(page.request, 'POST', '/members', 201, {
    data: { ...credentials, displayName }, headers: { [csrf.headerName]: csrf.token },
  });
  return { ...credentials, memberId };
}

function matchesResponse(response, method, path) {
  return response.request().method() === method && new URL(response.url()).pathname === path;
}

async function loginFrom(page, account, returnTo) {
  const baseURL = new URL(page.url()).origin;
  await page.getByRole('link', { name: '로그인', exact: true }).click();
  await expect(page).toHaveURL(baseURL + '/login?returnTo=' + encodeURIComponent(returnTo));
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
  await expect(page).toHaveURL(baseURL + returnTo);
}

async function assertWallet(page, memberId, availableGold, reservedGold) {
  const wallet = await requestJson(page.request, 'GET', '/me/wallet', 200);
  assert.deepEqual(wallet, { memberId, availableGold, reservedGold, totalGold: availableGold + reservedGold });
  return wallet;
}

function ownedItems(inventory, memberId) {
  assert.equal(inventory.memberId, memberId, '인벤토리를 조회한 세션 회원');
  return inventory.items;
}

async function readInventory(page, memberId) {
  return ownedItems(await requestJson(page.request, 'GET', '/me/items', 200), memberId);
}

async function registerAuction(page, seller) {
  await page.goto(inventoryPath);
  await loginFrom(page, seller, inventoryPath);
  await assertWallet(page, seller.memberId, initialGold, 0);
  const items = await readInventory(page, seller.memberId);
  assert.equal(items.length, 1, '판매자의 가입 지급 아이템 수');
  const [item] = items;
  assert.equal(item.itemCode, 'STARTER_DAWNPATH_SWORD');
  assert.equal(item.status, 'AVAILABLE');

  const row = page.getByRole('list', { name: '보유 아이템' }).getByRole('listitem');
  await expect(row.getByRole('heading', { name: item.itemName, exact: true })).toBeVisible();
  await row.getByRole('button', { name: '판매 등록' }).click();
  const dialog = page.getByRole('dialog', { name: '판매 등록' });
  await dialog.getByLabel('시작가 (Gold)').fill(String(bidGold));
  await dialog.getByLabel('경매 기간').selectOption(String(durationHours));
  const [registration] = await Promise.all([
    page.waitForResponse(response => matchesResponse(response, 'POST', '/auctions')),
    dialog.getByRole('button', { name: '경매 등록' }).click(),
  ]);

  const receipt = await readJson(registration, 201, '브라우저 판매 등록');
  const { auctionId } = receipt;
  assert.equal(receipt.itemId, item.itemId, '등록한 아이템 ID');
  assert.equal(receipt.startingBidGold, bidGold);
  assert.equal(Date.parse(receipt.endsAt) - Date.parse(receipt.startsAt), durationHours * 60 * 60 * 1_000, '등록 기간');
  await expect(dialog.getByRole('status')).toHaveText('경매 등록 완료');
  await dialog.getByRole('button', { name: '닫기' }).click();
  await expect(row.getByText('경매 보관 중', { exact: true })).toBeVisible();
  await expect(row.getByRole('link', { name: '경매 상세' })).toHaveAttribute('href', '/market/' + auctionId);

  const held = (await readInventory(page, seller.memberId)).find(entry => entry.itemId === item.itemId);
  assert.ok(held, '등록 직후 판매자가 같은 아이템을 소유해야 합니다.');
  assert.equal(held.status, 'AUCTION_HELD');
  assert.equal(held.holdingAuctionId, auctionId);
  return { auctionId, sellerId: seller.memberId, itemId: item.itemId, itemName: item.itemName };
}

async function verifyBid(page, bidder, { auctionId, itemName }) {
  const detailPath = '/market/' + auctionId + '?phase=BIDDING';
  await page.goto('/market?phase=BIDDING');
  await page.getByRole('link', { name: itemName, exact: true }).click();
  await expect(page).toHaveURL(detailPath);
  await expect(page.getByText('입찰 진행 중', { exact: true })).toBeVisible();
  await loginFrom(page, bidder, detailPath);
  await assertWallet(page, bidder.memberId, initialGold, 0);

  await page.getByRole('button', { name: '입찰하기' }).click();
  const dialog = page.getByRole('dialog', { name: '입찰하기' });
  await expect(dialog.getByText('가용 Gold 1,000 Gold')).toBeVisible();
  await dialog.getByLabel('입찰 금액').fill(String(bidGold));
  const [bid] = await Promise.all([
    page.waitForResponse(response => matchesResponse(response, 'POST', '/auctions/' + auctionId + '/bids')),
    dialog.getByRole('button', { name: '입찰 제출' }).click(),
  ]);
  const receipt = await readJson(bid, 201, '브라우저 입찰');
  assert.equal(receipt.auctionId, auctionId);
  assert.equal(receipt.amount, bidGold);
  await expect(page.getByText('입찰 접수 완료 · 500 Gold')).toBeVisible();
  await assertWallet(page, bidder.memberId, initialGold - bidGold, bidGold);

  await page.getByRole('link', { name: '내 입찰 내역' }).click();
  const history = page.getByRole('list', { name: '입찰 기록' });
  await expect(history.getByRole('listitem')).toHaveCount(1);
  await expect(history.getByRole('heading', { name: '경매 #' + auctionId })).toBeVisible();
  await expect(history.getByText('500 Gold', { exact: true })).toBeVisible();
  await expect(history.locator('time')).toHaveAttribute('datetime', receipt.acceptedAt);
  return receipt;
}

async function waitForSettlement(page, auctionId) {
  let detail;
  await expect.poll(async () => {
    detail = await requestJson(page.request, 'GET', '/auctions/' + auctionId, 200);
    return detail.phase;
  }, { timeout: 30_000, message: '자동 정산된 경매 #' + auctionId }).toBe('SOLD');
  assert.equal(detail.status, 'CLOSED');
  assert.equal(detail.highestBidGold, bidGold, '공개 경매 상세의 낙찰가');
  assert.ok(Number.isFinite(Date.parse(detail.finalizedAt)), '공개 경매 상세의 정산 확정 시각');
  return detail;
}

async function verifySaleResult(page, auction, detail) {
  await page.getByRole('link', { name: '내 판매 경매' }).click();
  await page.getByLabel('경매 단계').selectOption('SOLD');
  await page.getByRole('button', { name: '적용', exact: true }).click();
  await expect(page).toHaveURL('/account/auctions?phase=SOLD');

  const rows = page.getByRole('list', { name: '판매 경매' }).getByRole('listitem');
  await expect(rows).toHaveCount(1);
  await expect(rows.getByRole('link', { name: auction.itemName, exact: true }))
    .toHaveAttribute('href', '/market/' + auction.auctionId);
  await expect(rows.getByText('낙찰 완료', { exact: true })).toBeVisible();
  await expect(rows.getByText('낙찰가', { exact: true })).toBeVisible();
  await expect(rows.getByText(detail.highestBidGold + ' Gold', { exact: true })).toBeVisible();
  await expect(rows.locator('time').last()).toHaveAttribute('datetime', detail.finalizedAt);
}

async function verifySettlement(sellerPage, bidderPage, auction, bidderId, environment) {
  const { auctionId, sellerId, itemId } = auction;
  const detail = await waitForSettlement(sellerPage, auctionId);
  await verifySaleResult(sellerPage, auction, detail);

  console.log('정산 후 지갑과 아이템 소유권 검증');
  const [sellerWallet, bidderWallet] = await Promise.all([
    assertWallet(sellerPage, sellerId, initialGold + bidGold, 0),
    assertWallet(bidderPage, bidderId, initialGold - bidGold, 0),
  ]);
  assert.equal(sellerWallet.totalGold + bidderWallet.totalGold, initialGold * 2, '두 지갑의 총 Gold');

  await sellerPage.getByRole('link', { name: '내 인벤토리' }).click();
  await expect(sellerPage.getByText('보유한 아이템이 없습니다.', { exact: true })).toBeVisible();
  const sellerItems = await readInventory(sellerPage, sellerId);
  assert.ok(!sellerItems.some(item => item.itemId === itemId), '정산 후 판매자 인벤토리에 판매한 아이템이 없어야 합니다.');

  const [inventoryResponse] = await Promise.all([
    bidderPage.waitForResponse(response => matchesResponse(response, 'GET', '/me/items')
      && !new URL(response.url()).searchParams.has('cursor')),
    bidderPage.goto(inventoryPath),
  ]);
  const bidderItems = ownedItems(await readJson(inventoryResponse, 200, '낙찰자 인벤토리 화면 조회'), bidderId);
  assert.equal(bidderItems.length, 2, '낙찰자의 가입 아이템과 낙찰 아이템');
  const wonIndex = bidderItems.findIndex(item => item.itemId === itemId);
  assert.notEqual(wonIndex, -1, '정산 후 낙찰자 인벤토리에 같은 ID의 아이템이 있어야 합니다.');
  const wonItem = bidderItems[wonIndex];
  assert.equal(wonItem.status, 'AVAILABLE');
  assert.equal(wonItem.holdingAuctionId, null);
  // 두 아이템 이름이 같으므로 화면 조회의 ID와 API 순서로 낙찰 아이템 행을 찾는다.
  const rows = bidderPage.getByRole('list', { name: '보유 아이템' }).getByRole('listitem');
  await expect(rows).toHaveCount(bidderItems.length);
  const wonRow = rows.nth(wonIndex);
  await expect(wonRow.getByRole('heading', { name: wonItem.itemName, exact: true })).toBeVisible();
  await expect(wonRow.getByText('판매 가능', { exact: true })).toBeVisible();
  await expect(wonRow.getByRole('button', { name: '판매 등록', exact: true })).toBeVisible();
  assert.equal(await environment.readItemOwner(itemId), bidderId, 'DB 아이템 소유자');
}

function reportFailure(error, interrupted) {
  if (error instanceof globalThis.SuppressedError) {
    reportFailure(error.suppressed, interrupted);
    console.error('정리 실패: ' + error.error.message);
    return;
  }
  console.error(interrupted ?? error.message);
}

const controller = new AbortController();
const interrupt = () => controller.abort(new Error('판매·입찰·정산 스모크 실행을 중단했습니다.'));
process.once('SIGINT', interrupt);
process.once('SIGTERM', interrupt);
try {
  await using resources = new globalThis.AsyncDisposableStack();
  const environment = await startEnvironment(resources, controller.signal);
  const browser = await chromium.launch({ timeout: 15_000 });
  resources.defer(() => browser.close());
  controller.signal.throwIfAborted();
  const closeBrowser = () => { void browser.close().catch(() => {}); };
  controller.signal.addEventListener('abort', closeBrowser, { once: true });
  resources.defer(() => controller.signal.removeEventListener('abort', closeBrowser));

  const { baseURL } = environment;
  const sellerContext = await browser.newContext({ baseURL });
  const bidderContext = await browser.newContext({ baseURL });
  const sellerPage = await sellerContext.newPage();
  const bidderPage = await bidderContext.newPage();
  sellerPage.setDefaultTimeout(timeout);
  bidderPage.setDefaultTimeout(timeout);

  console.log('별도 브라우저 세션에 판매자·입찰자 가입');
  const seller = await signUp(sellerPage, 'smoke_seller', '스모크 판매자');
  const bidder = await signUp(bidderPage, 'smoke_bidder', '스모크 입찰자');
  assert.notEqual(seller.memberId, bidder.memberId);

  console.log('판매자 브라우저에서 판매 등록');
  const auction = await registerAuction(sellerPage, seller);
  await environment.openAuction(auction);

  console.log('경매 ' + auction.auctionId + ' 입찰자 로그인·입찰');
  const { bidId } = await verifyBid(bidderPage, bidder, auction);

  console.log('경매 ' + auction.auctionId + ' 자동 정산과 판매 목록 검증');
  await environment.expireAuction({ ...auction, bidId, bidderId: bidder.memberId });
  await verifySettlement(sellerPage, bidderPage, auction, bidder.memberId, environment);
} catch (error) {
  reportFailure(error, controller.signal.reason?.message);
  process.exitCode = 1;
} finally {
  process.removeListener('SIGINT', interrupt);
  process.removeListener('SIGTERM', interrupt);
}
if (!process.exitCode) console.log('판매 등록·입찰·자동 정산, 낙찰가 500 Gold, 양쪽 잔액과 아이템 소유권 검증 통과');
