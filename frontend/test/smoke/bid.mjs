import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { chromium, expect, request } from '@playwright/test';
import { startEnvironment } from './environment.mjs';

const timeout = 8_000;
const initialGold = 1_000;
const firstBidGold = 500;
const winningBidGold = 700;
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

async function loginSeller(page, seller) {
  await page.goto(inventoryPath);
  await loginFrom(page, seller, inventoryPath);
  await assertWallet(page, seller.memberId, initialGold, 0);
}

async function prepareRegistration(page, sellerId, startingBidGold) {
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

async function registerAuction(page, sellerId, startingBidGold = firstBidGold) {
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

async function openAuctionForSmoke(browser, environment, loginId, displayName, startingBidGold) {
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

async function verifyBidHistory(page, { auctionId, amount, acceptedAt }) {
  await page.getByRole('link', { name: '내 입찰 내역' }).click();
  const history = page.getByRole('list', { name: '입찰 기록' });
  await expect(history.getByRole('listitem')).toHaveCount(1);
  await expect(history.getByRole('heading', { name: '경매 #' + auctionId })).toBeVisible();
  await expect(history.getByText(`${amount} Gold`, { exact: true })).toBeVisible();
  await expect(history.locator('time')).toHaveAttribute('datetime', acceptedAt);
}

async function submitBidFromDialog(page, auctionId, dialog, amount) {
  await dialog.getByLabel('입찰 금액').fill(String(amount));
  const [response] = await Promise.all([
    page.waitForResponse(response => matchesResponse(response, 'POST', '/auctions/' + auctionId + '/bids')),
    dialog.getByRole('button', { name: '입찰 제출' }).click(),
  ]);
  return response;
}

async function verifyBid(bidder, { auctionId, itemName }, amount) {
  const { page, memberId } = bidder;
  const detailPath = '/market/' + auctionId + '?phase=BIDDING';
  await page.goto('/market?phase=BIDDING');
  await page.getByRole('link', { name: itemName, exact: true }).click();
  await expect(page).toHaveURL(detailPath);
  await expect(page.getByText('입찰 진행 중', { exact: true })).toBeVisible();
  await loginFrom(page, bidder, detailPath);
  await assertWallet(page, memberId, initialGold, 0);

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

async function waitForSettlement(page, auctionId, phase) {
  let detail;
  await expect.poll(async () => {
    detail = await requestJson(page.request, 'GET', '/auctions/' + auctionId, 200);
    return detail.phase;
  }, { timeout: 30_000, message: `경매 #${auctionId} 자동 정산 (${phase})` }).toBe(phase);
  assert.equal(detail.status, 'CLOSED');
  assert.ok(Number.isFinite(Date.parse(detail.finalizedAt)), '공개 경매 상세의 정산 확정 시각');
  return detail;
}

async function verifyRebidAfterOutbid(browser, environment) {
  const auction = await openAuctionForSmoke(browser, environment, 'smoke_rebid_seller', '스모크 재입찰 판매자', 200);
  const { auctionId } = auction;
  const firstContext = await browser.newContext({ baseURL: environment.baseURL });
  const secondContext = await browser.newContext({ baseURL: environment.baseURL });
  try {
    const page = await firstContext.newPage();
    const secondPage = await secondContext.newPage();
    page.setDefaultTimeout(timeout);
    secondPage.setDefaultTimeout(timeout);
    const first = { page, ...await signUp(page, 'smoke_rebid_first', '스모크 재입찰 첫 입찰자') };
    const second = { page: secondPage, ...await signUp(secondPage, 'smoke_rebid_second', '스모크 재입찰 두 번째 입찰자') };
    const original = await verifyBid(first, auction, 200);
    const open = page.getByRole('button', { name: '입찰하기', exact: true });
    const dialog = page.getByRole('dialog', { name: '입찰하기' });

    await open.click();
    const refused = await submitBidFromDialog(page, auctionId, dialog, 201);
    assert.equal((await readJson(refused, 409, '현재 최고 입찰자의 재입찰 거절')).code, 'BID_ALREADY_HIGHEST');
    await expect(page.getByRole('alert')).toHaveText('이미 최고 입찰자입니다.');
    await open.click();
    await expect(dialog.getByText('최소 입찰가 201 Gold')).toBeVisible();
    await expect(dialog.getByText('가용 Gold 800 Gold')).toBeVisible();
    await expect(dialog.getByRole('button', { name: '입찰 제출' })).toBeDisabled();
    await dialog.getByRole('button', { name: '닫기' }).click();

    await verifyBid(second, auction, 300);
    const highestBid = page.locator('dl > div').filter({ has: page.getByText('최고가', { exact: true }) });
    await expect(highestBid.getByText('200 Gold', { exact: true })).toBeVisible();
    await open.click();
    await expect(dialog.getByText('최소 입찰가 301 Gold')).toBeVisible();
    await expect(dialog.getByText('가용 Gold 1,000 Gold')).toBeVisible();
    const accepted = await submitBidFromDialog(page, auctionId, dialog, 301);
    const rebid = await readJson(accepted, 201, '추월당한 회원의 재입찰 승인');
    assert.equal(rebid.auctionId, auctionId);
    assert.equal(rebid.amount, 301);
    assert.notEqual(rebid.bidId, original.bidId);
    await expect(page.getByText('입찰 접수 완료 · 301 Gold')).toBeVisible();
    await assertWallet(page, first.memberId, 699, 301);
    await assertWallet(secondPage, second.memberId, initialGold, 0);

    await environment.expireAuction({ ...auction, bidId: rebid.bidId, bidderId: first.memberId });
    await waitForSettlement(page, auctionId, 'SOLD');
    await expect(page.locator('[data-phase="BIDDING"]')).toBeVisible();
    await open.click();
    await expect(page.locator('[data-phase="SOLD"]')).toBeVisible();
    await expect(open).toHaveCount(0);
    await expect(dialog).toHaveCount(0);
    const { items } = await requestJson(page.request, 'GET', '/me/bids', 200);
    assert.deepEqual(items.map(({ bidId, amount }) => ({ bidId, amount })), [
      { bidId: rebid.bidId, amount: 301 }, { bidId: original.bidId, amount: 200 },
    ]);
  } finally {
    await Promise.all([firstContext.close(), secondContext.close()]);
  }
}

async function openSettledSale(page, auction, { phase, finalizedAt }) {
  await page.getByRole('link', { name: '내 판매 경매' }).click();
  await page.getByLabel('경매 단계').selectOption(phase);
  await page.getByRole('button', { name: '적용', exact: true }).click();
  await expect(page).toHaveURL('/account/auctions?phase=' + phase);

  const row = page.getByRole('list', { name: '판매 경매' }).getByRole('listitem');
  await expect(row).toHaveCount(1);
  await expect(row.getByRole('link', { name: auction.itemName, exact: true }))
    .toHaveAttribute('href', '/market/' + auction.auctionId);
  await expect(row.locator('time').last()).toHaveAttribute('datetime', finalizedAt);
  return row;
}

async function verifySettlement(sellerPage, auction, firstBidder, winner, environment) {
  const { auctionId, sellerId, itemId } = auction;
  const { page: winnerPage, memberId: winnerId } = winner;
  const detail = await waitForSettlement(sellerPage, auctionId, 'SOLD');
  assert.equal(detail.highestBidGold, winningBidGold, '공개 경매 상세의 낙찰가');
  const sale = await openSettledSale(sellerPage, auction, detail);
  await expect(sale.getByText('낙찰 완료', { exact: true })).toBeVisible();
  await expect(sale.getByText('낙찰가', { exact: true })).toBeVisible();
  await expect(sale.getByText(detail.highestBidGold + ' Gold', { exact: true })).toBeVisible();

  console.log('정산 후 지갑과 아이템 소유권 검증');
  const [sellerWallet, firstBidderWallet, winnerWallet] = await Promise.all([
    assertWallet(sellerPage, sellerId, initialGold + winningBidGold, 0),
    assertWallet(firstBidder.page, firstBidder.memberId, initialGold, 0),
    assertWallet(winnerPage, winnerId, initialGold - winningBidGold, 0),
  ]);
  assert.equal(sellerWallet.totalGold + firstBidderWallet.totalGold + winnerWallet.totalGold,
    initialGold * 3, '세 지갑의 총 Gold');

  await sellerPage.getByRole('link', { name: '내 인벤토리' }).click();
  await expect(sellerPage.getByText('보유한 아이템이 없습니다.', { exact: true })).toBeVisible();
  const [sellerItems, firstBidderItems] = await Promise.all([
    readInventory(sellerPage, sellerId),
    readInventory(firstBidder.page, firstBidder.memberId),
  ]);
  assert.ok(!sellerItems.some(item => item.itemId === itemId), '정산 후 판매자 인벤토리에 판매한 아이템이 없어야 합니다.');
  assert.ok(!firstBidderItems.some(item => item.itemId === itemId), '첫 입찰자 인벤토리에 낙찰 아이템이 없어야 합니다.');

  const [inventoryResponse] = await Promise.all([
    winnerPage.waitForResponse(response => matchesResponse(response, 'GET', '/me/items')
      && !new URL(response.url()).searchParams.has('cursor')),
    winnerPage.goto(inventoryPath),
  ]);
  const winnerItems = ownedItems(await readJson(inventoryResponse, 200, '낙찰자 인벤토리 화면 조회'), winnerId);
  assert.equal(winnerItems.length, 2, '낙찰자의 가입 아이템과 낙찰 아이템');
  const wonIndex = winnerItems.findIndex(item => item.itemId === itemId);
  assert.notEqual(wonIndex, -1, '정산 후 낙찰자 인벤토리에 같은 ID의 아이템이 있어야 합니다.');
  const wonItem = winnerItems[wonIndex];
  assert.equal(wonItem.status, 'AVAILABLE');
  assert.equal(wonItem.holdingAuctionId, null);
  // 두 아이템 이름이 같으므로 화면 조회의 ID와 API 순서로 낙찰 아이템 행을 찾는다.
  const rows = winnerPage.getByRole('list', { name: '보유 아이템' }).getByRole('listitem');
  await expect(rows).toHaveCount(winnerItems.length);
  const wonRow = rows.nth(wonIndex);
  await expect(wonRow.getByRole('heading', { name: wonItem.itemName, exact: true })).toBeVisible();
  await expect(wonRow.getByText('판매 가능', { exact: true })).toBeVisible();
  await expect(wonRow.getByRole('button', { name: '판매 등록', exact: true })).toBeVisible();
  assert.equal(await environment.readItemOwner(itemId), winnerId, 'DB 아이템 소유자');
}

async function openCancellation(page, { auctionId, itemName }) {
  await page.getByRole('link', { name: '내 판매 경매' }).click();
  const row = page.getByRole('list', { name: '판매 경매' }).getByRole('listitem').filter({
    has: page.getByRole('link', { name: itemName, exact: true }).and(page.locator(`a[href="/market/${auctionId}"]`)),
  });
  await expect(row.getByText('입찰 시작 전', { exact: true })).toBeVisible();
  await row.getByRole('button', { name: '판매 취소', exact: true }).click();
  const dialog = page.getByRole('dialog', { name: '판매 취소 확인' });
  await expect(dialog.getByText(itemName, { exact: true })).toBeVisible();
  return { row, dialog };
}

async function confirmCancellation(page, dialog, auctionId) {
  const [response] = await Promise.all([
    page.waitForResponse(response => matchesResponse(response, 'POST', `/auctions/${auctionId}/cancel`)),
    dialog.getByRole('button', { name: '취소 확정', exact: true }).click(),
  ]);
  return response;
}

async function openSingleItemInventory(page, { sellerId, itemId, itemName }) {
  const [response] = await Promise.all([
    page.waitForResponse(response => matchesResponse(response, 'GET', '/me/items')),
    page.getByRole('link', { name: '내 인벤토리' }).click(),
  ]);
  const items = ownedItems(await readJson(response, 200, '판매자 인벤토리 화면 조회'), sellerId);
  assert.equal(items.length, 1, '판매자 인벤토리의 아이템 수');
  const [item] = items;
  assert.equal(item.itemId, itemId, '경매에 등록한 아이템 ID');
  const row = page.getByRole('list', { name: '보유 아이템' }).getByRole('listitem');
  await expect(row).toHaveCount(1);
  await expect(row.getByRole('heading', { name: itemName, exact: true })).toBeVisible();
  return { row, item };
}

async function verifyCancellation(page, sellerId, environment) {
  console.log('유예 중 판매 취소와 같은 아이템 반환 검증');
  const auction = await registerAuction(page, sellerId);
  const { row, dialog } = await openCancellation(page, auction);
  const receipt = await readJson(await confirmCancellation(page, dialog, auction.auctionId), 200, '유예 중 판매 취소');
  assert.equal(receipt.auctionId, auction.auctionId);
  assert.equal(receipt.status, 'CANCELLED');
  assert.ok(Number.isFinite(Date.parse(receipt.cancelledAt)), '취소 확정 시각');
  await expect(dialog).toHaveCount(0);
  await expect(page.getByRole('status').filter({ hasText: '판매 경매를 취소했습니다.' })).toBeVisible();
  await expect(row.getByText('취소', { exact: true })).toBeVisible();
  await expect(row.locator('time').last()).toHaveAttribute('datetime', receipt.cancelledAt);
  await expect(row.getByRole('button', { name: '판매 취소', exact: true })).toHaveCount(0);

  const returned = await openSingleItemInventory(page, auction);
  assert.equal(returned.item.status, 'AVAILABLE');
  assert.equal(returned.item.holdingAuctionId, null);
  await expect(returned.row.getByText('판매 가능', { exact: true })).toBeVisible();

  console.log('판매 취소 확인 중 유예 종료와 아이템 보관 유지 검증');
  // 반환된 같은 아이템을 새 경매에 등록해 유예 종료 후에도 그 경매에 보관되는지 확인한다.
  const nextAuction = await registerAuction(page, sellerId);
  assert.notEqual(nextAuction.auctionId, auction.auctionId);
  assert.equal(nextAuction.itemId, auction.itemId);
  const pending = await openCancellation(page, nextAuction);
  // 확인창이 열린 뒤 이 실행의 임시 DB에서 해당 경매만 입찰 가능하게 전환한다.
  await environment.openAuction(nextAuction);
  const rejection = await readJson(await confirmCancellation(page, pending.dialog, nextAuction.auctionId), 409,
    '판매 취소 확인 중 유예 종료');
  assert.equal(rejection.code, 'AUCTION_CANCEL_WINDOW_EXPIRED');
  await expect(pending.dialog).toHaveCount(0);
  await expect(page.getByRole('alert')).toHaveText('취소 유예 시간이 끝났습니다.');
  const storageKey = `rpg-auction:pending-cancellation:${sellerId}:${nextAuction.auctionId}`;
  assert.equal(await page.evaluate(key => globalThis.sessionStorage.getItem(key), storageKey), null,
    '확정 거절 뒤 삭제된 미확정 취소 키');
  await expect(pending.row.getByText('입찰 진행 중', { exact: true })).toBeVisible();
  await expect(pending.row.getByRole('button', { name: '판매 취소', exact: true })).toHaveCount(0);

  const detail = await requestJson(page.request, 'GET', '/auctions/' + nextAuction.auctionId, 200);
  assert.equal(detail.status, 'OPEN');
  assert.equal(detail.phase, 'BIDDING');
  assert.equal(detail.finalizedAt, null);
  const held = await openSingleItemInventory(page, nextAuction);
  assert.equal(held.item.status, 'AUCTION_HELD');
  assert.equal(held.item.holdingAuctionId, nextAuction.auctionId);
  await expect(held.row.getByText('경매 보관 중', { exact: true })).toBeVisible();
  await expect(held.row.getByRole('link', { name: '경매 상세' }))
    .toHaveAttribute('href', '/market/' + nextAuction.auctionId);
}

async function verifyUnsold(page, sellerId, environment) {
  console.log('유찰 검증용 아이템 판매 등록');
  const auction = await registerAuction(page, sellerId);
  const before = await assertWallet(page, sellerId, initialGold, 0);

  console.log('경매 ' + auction.auctionId + ' 자동 유찰과 판매 목록 검증');
  await environment.expireAuctionWithoutBids(auction);
  const detail = await waitForSettlement(page, auction.auctionId, 'UNSOLD');
  assert.equal(detail.highestBidGold, null, '유찰 경매의 최고 입찰가');
  const sale = await openSettledSale(page, auction, detail);
  await expect(sale.getByText('유찰', { exact: true })).toBeVisible();

  console.log('유찰 후 같은 아이템 반환과 Gold 잔액 유지 검증');
  const { row, item } = await openSingleItemInventory(page, auction);
  assert.equal(item.status, 'AVAILABLE');
  assert.equal(item.holdingAuctionId, null);
  await expect(row.getByText('판매 가능', { exact: true })).toBeVisible();
  await expect(row.getByRole('button', { name: '판매 등록', exact: true })).toBeVisible();
  assert.equal(await environment.readItemOwner(auction.itemId), sellerId, '유찰 아이템의 DB 소유자');

  const after = await requestJson(page.request, 'GET', '/me/wallet', 200);
  assert.deepEqual(after, before, '유찰 전후 같은 판매자의 가용·예약·총 Gold');
}

async function submitConcurrentBids(attempts, memberId, environment) {
  const { promise: gate, resolve: send } = Promise.withResolvers();
  try {
    const queued = attempts.map(() => Promise.withResolvers());
    await Promise.all(attempts.map(({ page, path }, index) => page.route(new URL(path, page.url()).href, async route => {
      queued[index].resolve();
      await gate;
      await route.continue();
    }, { times: 1 })));
    const responses = Promise.all(attempts.map(async ({ page, path, dialog }) => {
      const [response] = await Promise.all([
        page.waitForResponse(response => matchesResponse(response, 'POST', path)),
        dialog.getByRole('button', { name: '입찰 제출' }).click(),
      ]);
      return response;
    }));
    // 브라우저의 준비가 끝난 뒤 락을 확보하고 두 POST를 실제 API로 함께 보낸다.
    await Promise.race([Promise.all(queued.map(({ promise }) => promise)), responses]);
    await environment.withWalletLock(memberId, async observeWaiters => {
      send();
      const pids = await observeWaiters();
      console.log(`PostgreSQL 지갑 락에서 두 입찰 트랜잭션 대기 확인 (${pids.join(', ')})`);
    });
    return await responses;
  } finally {
    send();
  }
}

async function verifyConcurrentBids(browser, environment) {
  const startingGold = 700;
  const amounts = [500, 400];
  const auctions = [];
  for (const [index, amount] of amounts.entries()) {
    const auction = await openAuctionForSmoke(browser, environment,
      `smoke_concurrent_seller_${index}`, `동시 입찰 판매자 ${index + 1}`, amount);
    auctions.push(auction);
  }

  const context = await browser.newContext({ baseURL: environment.baseURL });
  const [firstPage, secondPage] = await Promise.all([context.newPage(), context.newPage()]);
  const bidder = await signUp(firstPage, 'smoke_concurrent_bidder', '동시 입찰 회원');
  await environment.prepareConcurrentBidWallet(bidder.memberId);
  const attempts = [firstPage, secondPage].map((page, index) => {
    page.setDefaultTimeout(timeout);
    const { auctionId } = auctions[index];
    return { page, auctionId, amount: amounts[index], path: `/auctions/${auctionId}/bids`,
      dialog: page.getByRole('dialog', { name: '입찰하기' }) };
  });
  const firstDetail = '/market/' + attempts[0].auctionId;
  await firstPage.goto(firstDetail);
  await loginFrom(firstPage, bidder, firstDetail);
  await secondPage.goto('/market/' + attempts[1].auctionId);
  for (const { page, dialog, amount } of attempts) {
    await assertWallet(page, bidder.memberId, startingGold, 0);
    await expect(page.getByText('입찰 진행 중', { exact: true })).toBeVisible();
    await page.getByRole('button', { name: '입찰하기' }).click();
    await expect(dialog.getByText('가용 Gold 700 Gold', { exact: true })).toBeVisible();
    await dialog.getByLabel('입찰 금액').fill(String(amount));
  }

  const responses = await submitConcurrentBids(attempts, bidder.memberId, environment);
  for (const [index, response] of responses.entries()) {
    assert.equal(response.request().postDataJSON().amount, attempts[index].amount, '동시 입찰 요청 금액');
  }
  const statuses = responses.map(response => response.status());
  assert.deepEqual([...statuses].sort((a, b) => a - b), [201, 409], '동시 입찰의 HTTP 상태');
  const approvedIndex = statuses.indexOf(201);
  const refusedIndex = statuses.indexOf(409);
  const approved = attempts[approvedIndex];
  const refused = attempts[refusedIndex];
  const receipt = await readJson(responses[approvedIndex], 201, '동시 입찰 승인');
  assert.equal(receipt.auctionId, approved.auctionId);
  assert.equal(receipt.amount, approved.amount);
  const rejection = await readJson(responses[refusedIndex], 409, '동시 입찰 거절');
  assert.equal(rejection.code, 'BID_INSUFFICIENT_GOLD');
  await expect(approved.page.getByText(`입찰 접수 완료 · ${approved.amount} Gold`, { exact: true })).toBeVisible();
  await expect(refused.dialog.getByRole('alert')).toHaveText('가용 Gold가 부족합니다.');

  const [approvedDetail, refusedDetail] = await Promise.all([approved, refused].map(({ page, auctionId }) =>
    requestJson(page.request, 'GET', '/auctions/' + auctionId, 200)));
  assert.equal(approvedDetail.highestBidGold, approved.amount, '승인된 경매의 최고가');
  assert.equal(refusedDetail.highestBidGold, null, '거절된 경매의 최고가');
  const wallet = await assertWallet(approved.page, bidder.memberId, startingGold - approved.amount, approved.amount);
  console.log(`동시 입찰 ${approved.amount} Gold 승인, ${refused.amount} Gold 잔액 부족 거절. 가용 ${wallet.availableGold} · 예약 ${wallet.reservedGold} · 총 ${wallet.totalGold} Gold`);
}

async function loseFirstPostResponse(page, path, submit, status) {
  const { promise: sent, resolve, reject } = Promise.withResolvers();
  await page.route(new URL(path, page.url()).href, async route => {
    try {
      const request = route.request().postDataJSON();
      // 실제 서버의 성공 응답을 받은 뒤 브라우저에 전달될 응답만 끊는다.
      const response = await route.fetch({ timeout, maxRedirects: 0, maxRetries: 0 }).catch(error => {
        throw new Error(`응답 유실을 재현할 POST ${path}를 서버에서 확인하지 못했습니다.`, { cause: error });
      });
      const receipt = await readJson(response, status, `유실되기 전 POST ${path}`);
      const location = response.headers().location;
      await route.abort('failed');
      resolve({ request, receipt, location });
    } catch (error) {
      reject(error);
      await route.abort('failed').catch(() => {});
    }
  }, { times: 1 });

  const [original] = await Promise.all([
    sent,
    page.waitForEvent('requestfailed', request => request.method() === 'POST' && new URL(request.url()).pathname === path),
    submit.click(),
  ]);
  return original;
}

async function verifyReplayedCreation(page, path, submit, first) {
  const [retry] = await Promise.all([
    page.waitForResponse(response => matchesResponse(response, 'POST', path)),
    submit.click(),
  ]);
  assert.deepEqual(retry.request().postDataJSON(), first.request, '최초와 동일한 재제출 요청 본문');
  const replayed = await readJson(retry, 201, `재제출 POST ${path}`);
  assert.deepEqual(replayed, first.receipt, '최초와 동일한 201 응답 본문');
  assert.equal(await retry.headerValue('location'), first.location, '최초와 동일한 Location');
  return replayed;
}

async function assertSingleBid(page, memberId, { bidId, auctionId, amount, acceptedAt }) {
  const history = await requestJson(page.request, 'GET', '/me/bids', 200);
  assert.deepEqual(history, { memberId, items: [{ bidId, auctionId, amount, acceptedAt }], nextCursor: null },
    '원래 승인된 입찰 기록 한 건');
  await assertWallet(page, memberId, initialGold - amount, amount);
}

async function readStoredRequest(page, storageKey) {
  return page.evaluate(key => {
    const raw = globalThis.sessionStorage.getItem(key);
    return raw === null ? null : JSON.parse(raw);
  }, storageKey);
}

async function submitBidAndLoseResponse(page, bidder, auctionId) {
  const { memberId } = bidder;
  const detailPath = `/market/${auctionId}`;
  const bidPath = `/auctions/${auctionId}/bids`;
  await page.goto(detailPath);
  await loginFrom(page, bidder, detailPath);
  await assertWallet(page, memberId, initialGold, 0);
  await expect(page.getByText('입찰 진행 중', { exact: true })).toBeVisible();
  await page.getByRole('button', { name: '입찰하기' }).click();
  const dialog = page.getByRole('dialog', { name: '입찰하기' });
  await dialog.getByLabel('입찰 금액').fill(String(firstBidGold));

  const first = await loseFirstPostResponse(page, bidPath, dialog.getByRole('button', { name: '입찰 제출' }), 201);
  assert.equal(first.request.amount, firstBidGold, '첫 입찰의 요청 금액');
  assert.equal(first.receipt.amount, firstBidGold, '첫 입찰의 승인 금액');
  assert.equal(first.receipt.auctionId, auctionId);
  assert.equal(first.receipt.requestId, first.request.requestId);
  assert.equal(first.location, `${bidPath}/${first.receipt.bidId}`, '첫 입찰의 Location');
  const recoveryDialog = page.getByRole('dialog', { name: '미확정 입찰 확인' });
  await expect(recoveryDialog.getByRole('alert')).toContainText('입찰 접수 여부를 확인 중입니다.');
  const storageKey = `rpg-auction:pending-bid:${auctionId}:${memberId}`;
  const pending = { auctionId, memberId, ...first.request };
  assert.deepEqual(await readStoredRequest(page, storageKey), pending, '유실 뒤 보존된 미확정 입찰');
  await assertSingleBid(page, memberId, first.receipt);
  console.log(`응답 유실 전 실제 201 승인 및 재제출 전 입찰 #${first.receipt.bidId}·예약 ${firstBidGold} Gold 확인`);
  return { detailPath, bidPath, first, storageKey, pending };
}

async function verifyRecoveredBid(page, { bidPath, first, storageKey, pending }) {
  const recoveryDialog = page.getByRole('dialog', { name: '미확정 입찰 확인' });
  await expect(recoveryDialog.getByText(`원래 입찰 금액 ${firstBidGold} Gold`, { exact: true })).toBeVisible();
  const replayed = await verifyReplayedCreation(page, bidPath,
    recoveryDialog.getByRole('button', { name: '같은 요청으로 다시 제출' }), first);
  await expect(page.getByText(`입찰 접수 완료 · ${firstBidGold} Gold`, { exact: true })).toBeVisible();
  assert.equal(await page.evaluate(key => globalThis.sessionStorage.getItem(key), storageKey), null,
    '확정 후 삭제된 미확정 입찰 키');
  await assertSingleBid(page, pending.memberId, replayed);
  await verifyBidHistory(page, replayed);
  console.log(`입찰 #${replayed.bidId}의 기존 201·본문·Location 재사용 및 예약 ${firstBidGold} Gold 유지 확인`);
}

async function verifyBidReplay(browser, environment) {
  const { auctionId } = await openAuctionForSmoke(browser, environment, 'smoke_replay_seller', '응답 유실 판매자');
  const context = await browser.newContext({ baseURL: environment.baseURL });
  const page = await context.newPage();
  page.setDefaultTimeout(timeout);
  const bidder = await signUp(page, 'smoke_replay_bidder', '응답 유실 입찰자');
  const lostBid = await submitBidAndLoseResponse(page, bidder, auctionId);
  await verifyRecoveredBid(page, lostBid);
}

async function invalidateSession(page, memberId, protectedPath) {
  // 별도 API 클라이언트에서 서버 세션을 무효화해 원래 탭의 쿠키와 sessionStorage를 건드리지 않는다.
  const session = await request.newContext({
    baseURL: new URL(page.url()).origin,
    storageState: { cookies: await page.context().cookies(page.url()), origins: [] },
    timeout,
  });
  try {
    const csrf = await requestJson(session, 'GET', '/auth/csrf', 200);
    assert.equal(csrf.memberId, memberId, '무효화할 세션의 회원');
    const logout = await session.post('/auth/logout', { headers: { [csrf.headerName]: csrf.token } });
    assert.equal(logout.status(), 204, '서버 세션 무효화');
  } finally {
    await session.dispose();
  }

  // 원래 탭의 쿠키로 401 본문까지 먼저 확인한 뒤, 화면에서도 로그인이 필요한지 확인한다.
  const expired = await requestJson(page.request, 'GET', protectedPath, 401);
  assert.equal(expired.code, 'AUTH_REQUIRED');
  await page.reload();
  await expect(page.getByRole('link', { name: '로그인', exact: true })).toBeVisible();
}

async function verifyBidSessionRecovery(browser, environment) {
  const { auctionId } = await openAuctionForSmoke(browser, environment, 'smoke_session_seller', '세션 복구 판매자');
  const context = await browser.newContext({ baseURL: environment.baseURL });
  try {
    const page = await context.newPage();
    page.setDefaultTimeout(timeout);
    const bidder = await signUp(page, 'smoke_session_bidder', '세션 복구 입찰자');
    const other = await signUp(page, 'smoke_session_other', '다른 회원');
    assert.notEqual(other.memberId, bidder.memberId);
    const lostBid = await submitBidAndLoseResponse(page, bidder, auctionId);
    const { bidPath, detailPath, first, storageKey, pending } = lostBid;

    let bidPosts = 0;
    page.on('request', outgoing => {
      if (outgoing.method() === 'POST' && new URL(outgoing.url()).pathname === bidPath) bidPosts++;
    });
    await invalidateSession(page, bidder.memberId, '/me/wallet');
    assert.deepEqual(await readStoredRequest(page, storageKey), pending, '세션 만료 후 보존된 미확정 입찰');

    await loginFrom(page, other, detailPath);
    await page.getByRole('button', { name: '입찰하기', exact: true }).click();
    const newBid = page.getByRole('dialog', { name: '입찰하기' });
    await expect(newBid.getByLabel('입찰 금액')).toHaveValue('');
    await expect(page.getByRole('button', { name: '미확정 입찰 확인' })).toHaveCount(0);
    await expect(page.getByText(/^원래 입찰 금액/)).toHaveCount(0);
    await expect(page.getByRole('button', { name: '같은 요청으로 다시 제출' })).toHaveCount(0);
    assert.deepEqual(await requestJson(page.request, 'GET', '/me/bids', 200),
      { memberId: other.memberId, items: [], nextCursor: null }, '다른 회원의 빈 입찰 내역');
    await assertWallet(page, other.memberId, initialGold, 0);
    assert.equal(bidPosts, 0, '다른 회원 세션의 입찰 POST');
    assert.deepEqual(await readStoredRequest(page, storageKey), pending, '계정 불일치 후 보존된 미확정 입찰');
    console.log('세션 만료 후 다른 회원에게 원래 입찰이 표시·전송되지 않고 지갑과 입찰 내역이 유지됨을 확인');

    await invalidateSession(page, other.memberId, '/me/wallet');
    await loginFrom(page, bidder, detailPath);
    const csrf = await requestJson(page.request, 'GET', '/auth/csrf', 200);
    assert.equal(csrf.memberId, bidder.memberId, '재로그인 세션의 CSRF 회원');
    await assertSingleBid(page, bidder.memberId, first.receipt);
    await page.getByRole('button', { name: '미확정 입찰 확인' }).click();
    await expect(page.getByRole('button', { name: '같은 요청으로 다시 제출' })).toBeEnabled();
    assert.equal(bidPosts, 0, '재로그인과 모달 열기 후 자동 입찰 POST');
    await verifyRecoveredBid(page, lostBid);
    assert.equal(bidPosts, 1, '사용자 재제출로 전송한 입찰 POST 한 건');
    console.log(`같은 회원 재로그인 후 입찰 #${first.receipt.bidId}의 기존 승인을 복구하고 예약 한 건 유지 확인`);
  } finally {
    await context.close();
  }
}

async function assertSingleHeldAuction(page, sellerId, { auctionId, itemId }) {
  const [sales, inventory] = await Promise.all([
    requestJson(page.request, 'GET', '/me/auctions', 200),
    requestJson(page.request, 'GET', '/me/items', 200),
  ]);
  const items = ownedItems(inventory, sellerId);
  assert.equal(sales.memberId, sellerId, '판매 목록을 조회한 세션 회원');
  assert.deepEqual(sales.items.map(sale => sale.auctionId), [auctionId], '판매자에게 남은 최초 경매 한 건');
  assert.equal(sales.nextCursor, null, '판매 목록의 다음 페이지');
  assert.equal(inventory.nextCursor, null, '판매자 인벤토리의 다음 페이지');
  assert.deepEqual(items.map(({ itemId, status, holdingAuctionId }) => ({ itemId, status, holdingAuctionId })),
    [{ itemId, status: 'AUCTION_HELD', holdingAuctionId: auctionId }], '같은 아이템과 원래 보관 경매');
}

async function submitRegistrationAndLoseResponse(page, seller) {
  const { memberId } = seller;
  await loginSeller(page, seller);
  const { item, dialog } = await prepareRegistration(page, memberId, firstBidGold);
  const path = '/auctions';
  const first = await loseFirstPostResponse(page, path, dialog.getByRole('button', { name: '경매 등록' }), 201);
  const { auctionId } = first.receipt;
  assert.deepEqual(first.request, {
    itemId: item.itemId, startingBidGold: firstBidGold, durationHours, requestId: first.receipt.requestId,
  }, '최초 판매 등록 본문');
  assert.equal(first.receipt.itemId, item.itemId, '최초 등록의 아이템 ID');
  assert.equal(first.receipt.startingBidGold, firstBidGold, '최초 등록의 시작가');
  assert.equal(first.receipt.status, 'OPEN', '최초 등록의 경매 상태');
  assert.equal(first.location, `${path}/${auctionId}`, '최초 판매 등록의 Location');
  await expect(page.getByRole('alert')).toContainText('등록 결과를 확인하지 못했습니다.');
  const recover = page.getByRole('button', { name: '등록 요청 복구', exact: true });
  await expect(recover).toBeVisible();
  const storageKey = `rpg-auction:pending-registration:${memberId}:${item.itemId}`;
  const pending = await readStoredRequest(page, storageKey);
  assert.equal(pending?.memberId, memberId, '유실 뒤 보존된 판매자 ID');
  assert.deepEqual(pending?.request, first.request, '유실 뒤 보존된 판매 등록 본문');
  await assertSingleHeldAuction(page, memberId, first.receipt);
  console.log(`응답 유실 전 실제 201 등록 및 재제출 전 경매 #${auctionId} 한 건과 아이템 보관 확인`);
  return { item, first, storageKey, pending };
}

async function verifyRecoveredRegistration(page, { item, first, storageKey, pending }) {
  const { auctionId } = first.receipt;
  const row = page.getByRole('list', { name: '보유 아이템' }).getByRole('listitem');
  const recover = page.getByRole('button', { name: '등록 요청 복구', exact: true });
  await expect(row.getByText('경매 보관 중', { exact: true })).toBeVisible();
  await recover.click();
  const recoveryDialog = page.getByRole('dialog', { name: '등록 요청 복구' });
  await expect(recoveryDialog.getByText(`아이템 #${item.itemId} · ${firstBidGold} Gold · ${durationHours}시간`,
    { exact: true })).toBeVisible();
  await verifyReplayedCreation(page, '/auctions',
    recoveryDialog.getByRole('button', { name: '같은 요청으로 다시 제출' }), first);
  await expect(recoveryDialog.getByRole('status')).toHaveText('경매 등록 완료');
  await expect(recoveryDialog.getByRole('link', { name: '경매 상세 보기' })).toHaveAttribute('href', `/market/${auctionId}`);
  assert.equal(await page.evaluate(key => globalThis.sessionStorage.getItem(key), storageKey), null,
    '확정 후 삭제된 미확정 등록 요청');
  await recoveryDialog.getByRole('button', { name: '닫기' }).click();
  await expect(recover).toHaveCount(0);
  await expect(row.getByText('경매 보관 중', { exact: true })).toBeVisible();
  await expect(row.getByRole('link', { name: '경매 상세' })).toHaveAttribute('href', `/market/${auctionId}`);
  await assertSingleHeldAuction(page, pending.memberId, first.receipt);
  await page.getByRole('link', { name: '내 판매 경매' }).click();
  const sales = page.getByRole('list', { name: '판매 경매' }).getByRole('listitem');
  await expect(sales).toHaveCount(1);
  await expect(sales.getByRole('link', { name: item.itemName, exact: true })).toHaveAttribute('href', `/market/${auctionId}`);
  console.log(`경매 #${auctionId}의 기존 201·본문·Location 재사용 및 경매 한 건·같은 아이템 보관 확인`);
}

async function verifyRegistrationReplay(browser, environment) {
  const context = await browser.newContext({ baseURL: environment.baseURL });
  try {
    const page = await context.newPage();
    page.setDefaultTimeout(timeout);
    const seller = await signUp(page, 'smoke_registration_replay', '등록 응답 유실 판매자');
    const lostRegistration = await submitRegistrationAndLoseResponse(page, seller);
    // 인벤토리를 다시 읽어 보관 중인 아이템에서도 별도 복구 버튼을 사용할 수 있는지 확인한다.
    await page.reload();
    await verifyRecoveredRegistration(page, lostRegistration);
  } finally {
    await context.close();
  }
}

async function verifyRegistrationSessionRecovery(browser, environment) {
  const context = await browser.newContext({ baseURL: environment.baseURL });
  try {
    const page = await context.newPage();
    page.setDefaultTimeout(timeout);
    const seller = await signUp(page, 'smoke_registration_session', '세션 복구 판매자');
    const other = await signUp(page, 'smoke_registration_other', '다른 회원');
    assert.notEqual(other.memberId, seller.memberId);
    const lostRegistration = await submitRegistrationAndLoseResponse(page, seller);
    const { item, first, storageKey, pending } = lostRegistration;

    let registrationPosts = 0;
    page.on('request', outgoing => {
      if (outgoing.method() === 'POST' && new URL(outgoing.url()).pathname === '/auctions') registrationPosts++;
    });
    await invalidateSession(page, seller.memberId, '/me/items');
    assert.deepEqual(await readStoredRequest(page, storageKey), pending, '세션 만료 후 보존된 등록 요청');
    console.log('판매자 세션 무효화 후 인벤토리 401과 등록 요청 보존 확인');

    await loginFrom(page, other, inventoryPath);
    const otherRow = page.getByRole('list', { name: '보유 아이템' }).getByRole('listitem');
    await expect(otherRow.getByText('판매 가능', { exact: true })).toBeVisible();
    await expect(page.getByRole('region', { name: '미확정 판매 등록' })).toHaveCount(0);
    await expect(page.getByRole('button', { name: '등록 요청 복구', exact: true })).toHaveCount(0);
    await otherRow.getByRole('button', { name: '판매 등록', exact: true }).click();
    const newRegistration = page.getByRole('dialog', { name: '판매 등록' });
    await expect(newRegistration.getByLabel('시작가 (Gold)')).toHaveValue('');
    await expect(newRegistration.getByLabel('경매 기간')).toHaveValue('');
    await expect(page.getByRole('button', { name: '같은 요청으로 다시 제출' })).toHaveCount(0);
    await newRegistration.getByRole('button', { name: '닫기' }).click();
    const [otherSales, otherInventory] = await Promise.all([
      requestJson(page.request, 'GET', '/me/auctions', 200),
      requestJson(page.request, 'GET', '/me/items', 200),
    ]);
    assert.deepEqual(otherSales, { memberId: other.memberId, items: [], nextCursor: null }, '다른 회원의 빈 판매 목록');
    const otherItems = ownedItems(otherInventory, other.memberId);
    assert.equal(otherItems.length, 1, '다른 회원의 가입 지급 아이템 한 건');
    assert.notEqual(otherItems[0].itemId, item.itemId, '서로 다른 회원의 아이템 ID');
    assert.equal(otherItems[0].itemCode, item.itemCode);
    assert.equal(otherItems[0].status, 'AVAILABLE');
    assert.equal(otherItems[0].holdingAuctionId, null);
    assert.equal(otherInventory.nextCursor, null);
    assert.equal(registrationPosts, 0, '다른 회원 세션의 등록 POST');
    assert.deepEqual(await readStoredRequest(page, storageKey), pending, '계정 불일치 후 보존된 등록 요청');
    console.log('다른 회원에게 원래 등록 요청이 표시·전송되지 않고 판매 목록과 인벤토리가 유지됨을 확인');

    await invalidateSession(page, other.memberId, '/me/items');
    await loginFrom(page, seller, inventoryPath);
    const csrf = await requestJson(page.request, 'GET', '/auth/csrf', 200);
    assert.equal(csrf.memberId, pending.memberId, '재로그인 세션의 CSRF 회원');
    await assertSingleHeldAuction(page, seller.memberId, first.receipt);
    await expect(page.getByRole('button', { name: '등록 요청 복구', exact: true })).toBeEnabled();
    assert.equal(registrationPosts, 0, '재로그인 후 자동 등록 POST');
    await verifyRecoveredRegistration(page, lostRegistration);
    assert.equal(registrationPosts, 1, '사용자 재제출로 전송된 등록 POST 한 건');
    console.log(`같은 판매자 재로그인 후 경매 #${first.receipt.auctionId}의 기존 등록 결과와 아이템 보관 확인`);
  } finally {
    await context.close();
  }
}

async function assertCancelledAuction(page, auctionId, cancelledAt) {
  const detail = await requestJson(page.request, 'GET', `/auctions/${auctionId}`, 200);
  assert.equal(detail.auctionId, auctionId);
  assert.equal(detail.status, 'CANCELLED');
  assert.equal(detail.phase, 'CANCELLED');
  assert.equal(detail.finalizedAt, cancelledAt, '서버에 저장된 최초 취소 시각');
}

async function submitCancellationAndLoseResponse(page, seller) {
  await loginSeller(page, seller);
  const auction = await registerAuction(page, seller.memberId);
  const { auctionId, itemId } = auction;
  const { row, dialog } = await openCancellation(page, auction);
  const path = `/auctions/${auctionId}/cancel`;

  const first = await loseFirstPostResponse(page, path, dialog.getByRole('button', { name: '취소 확정' }), 200);
  assert.equal(first.request, null, '최초 판매 취소 요청 본문');
  const { cancelledAt } = first.receipt;
  assert.equal(first.receipt.auctionId, auctionId);
  assert.equal(first.receipt.status, 'CANCELLED');
  assert.ok(Number.isFinite(Date.parse(cancelledAt)), '최초 취소 확정 시각');
  await expect(dialog.getByRole('alert')).toContainText('취소 결과를 확인하지 못했습니다.');
  const storageKey = `rpg-auction:pending-cancellation:${seller.memberId}:${auctionId}`;
  const pending = { memberId: seller.memberId, auctionId, retryAt: 0 };
  assert.deepEqual(await readStoredRequest(page, storageKey), pending, '응답 유실 후 보존된 취소 요청');
  await assertCancelledAuction(page, auctionId, cancelledAt);
  const items = await readInventory(page, seller.memberId);
  assert.deepEqual(items.map(({ itemId, status, holdingAuctionId }) => ({ itemId, status, holdingAuctionId })),
    [{ itemId, status: 'AVAILABLE', holdingAuctionId: null }], '재시도 전 반환된 같은 아이템 한 건');
  console.log(`응답 유실 전 실제 200 취소 및 재시도 전 경매 #${auctionId} 취소·아이템 반환 확인`);
  return { auction, row, dialog, path, first, storageKey, pending };
}

async function verifyRecoveredCancellation(page, { auction, row, path, first, storageKey }) {
  const { auctionId, itemName } = auction;
  const { cancelledAt } = first.receipt;
  const recover = page.getByRole('button', { name: `${itemName} 취소 결과 다시 확인`, exact: true });
  await recover.click();
  const recoveryDialog = page.getByRole('dialog', { name: '판매 취소 결과 확인' });
  await expect(recoveryDialog.getByText(itemName, { exact: true })).toBeVisible();
  const [retry] = await Promise.all([
    page.waitForResponse(response => matchesResponse(response, 'POST', path)),
    recoveryDialog.getByRole('button', { name: '다시 확인', exact: true }).click(),
  ]);
  assert.equal(retry.request().postData(), null, '판매 취소 재시도 요청 본문');
  const replayed = await readJson(retry, 200, '판매 취소 재시도');
  assert.deepEqual(replayed, first.receipt, '최초와 동일한 판매 취소 응답과 cancelledAt');
  await expect(page.getByRole('status').filter({ hasText: '판매 경매를 취소했습니다.' })).toBeVisible();
  await expect(recoveryDialog).toHaveCount(0);
  await expect(row.getByText('취소', { exact: true })).toBeVisible();
  await expect(row.locator('time').last()).toHaveAttribute('datetime', cancelledAt);
  await expect(recover).toHaveCount(0);
  assert.equal(await page.evaluate(key => globalThis.sessionStorage.getItem(key), storageKey), null,
    '취소 결과 확인 뒤 삭제된 미확정 취소 키');
  await assertCancelledAuction(page, auctionId, cancelledAt);

  const returned = await openSingleItemInventory(page, auction);
  assert.equal(returned.item.status, 'AVAILABLE');
  assert.equal(returned.item.holdingAuctionId, null);
  await expect(returned.row.getByText('판매 가능', { exact: true })).toBeVisible();
  console.log(`경매 #${auctionId}의 기존 200·cancelledAt 재사용 및 같은 아이템 한 건 확인`);
}

async function verifyCancellationReplay(browser, environment) {
  const context = await browser.newContext({ baseURL: environment.baseURL });
  try {
    const page = await context.newPage();
    page.setDefaultTimeout(timeout);
    const seller = await signUp(page, 'smoke_cancel_replay_seller', '취소 응답 유실 판매자');
    const lost = await submitCancellationAndLoseResponse(page, seller);
    await lost.dialog.getByRole('button', { name: '닫기', exact: true }).click();
    await verifyRecoveredCancellation(page, lost);
  } finally {
    await context.close();
  }
}

async function verifyCancellationSessionRecovery(browser, environment) {
  const context = await browser.newContext({ baseURL: environment.baseURL });
  try {
    const page = await context.newPage();
    page.setDefaultTimeout(timeout);
    const seller = await signUp(page, 'smoke_cancel_session_seller', '취소 복구 판매자');
    const other = await signUp(page, 'smoke_cancel_session_other', '다른 회원');
    assert.notEqual(other.memberId, seller.memberId);
    const lost = await submitCancellationAndLoseResponse(page, seller);
    const { auction, storageKey, pending } = lost;
    const salesPath = new URL(page.url()).pathname;

    let cancellationPosts = 0;
    page.on('request', outgoing => {
      if (outgoing.method() === 'POST' && /^\/auctions\/[^/]+\/cancel$/.test(new URL(outgoing.url()).pathname)) {
        cancellationPosts++;
      }
    });
    await invalidateSession(page, seller.memberId, '/me/auctions');
    assert.deepEqual(await readStoredRequest(page, storageKey), pending, '세션 만료 후 보존된 취소 요청');
    await loginFrom(page, other, salesPath);
    await expect(page.getByText('아직 등록한 경매가 없습니다.', { exact: true })).toBeVisible();
    await expect(page.getByRole('button', { name: '취소 결과 다시 확인' })).toHaveCount(0);
    await expect(page.getByText('취소 결과를 확인하지 못했습니다.', { exact: false })).toHaveCount(0);
    assert.equal(cancellationPosts, 0, '다른 회원 세션의 취소 POST');
    assert.deepEqual(await readStoredRequest(page, storageKey), pending, '계정 불일치 후 보존된 취소 요청');
    console.log('다른 회원에게 원래 취소 요청이 표시·전송되지 않음을 확인');

    await invalidateSession(page, other.memberId, '/me/auctions');
    await loginFrom(page, seller, salesPath);
    const csrf = await requestJson(page.request, 'GET', '/auth/csrf', 200);
    assert.equal(csrf.memberId, pending.memberId, '재로그인한 판매자의 CSRF 회원');
    await expect(page.getByRole('button', { name: `${auction.itemName} 취소 결과 다시 확인`, exact: true })).toBeVisible();
    assert.equal(cancellationPosts, 0, '재로그인 후 자동 취소 POST');
    await verifyRecoveredCancellation(page, lost);
    assert.equal(cancellationPosts, 1, '사용자 재제출로 전송된 취소 POST 한 건');
    console.log(`같은 판매자 재로그인 후 경매 #${auction.auctionId}의 최초 취소 시각과 같은 아이템 반환 확인`);
  } finally {
    await context.close();
  }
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
const interrupt = () => controller.abort(new Error('거래 스모크 실행을 중단했습니다.'));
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
  const firstBidderContext = await browser.newContext({ baseURL });
  const secondBidderContext = await browser.newContext({ baseURL });
  const sellerPage = await sellerContext.newPage();
  const firstBidderPage = await firstBidderContext.newPage();
  const secondBidderPage = await secondBidderContext.newPage();
  sellerPage.setDefaultTimeout(timeout);
  firstBidderPage.setDefaultTimeout(timeout);
  secondBidderPage.setDefaultTimeout(timeout);

  console.log('별도 브라우저 세션에 판매자·입찰자 두 명 가입');
  const seller = await signUp(sellerPage, 'smoke_seller', '스모크 판매자');
  const firstBidder = { page: firstBidderPage, ...await signUp(firstBidderPage, 'smoke_bidder', '스모크 첫 입찰자') };
  const secondBidder = { page: secondBidderPage, ...await signUp(secondBidderPage, 'smoke_high_bidder', '스모크 두 번째 입찰자') };
  assert.equal(new Set([seller.memberId, firstBidder.memberId, secondBidder.memberId]).size, 3, '세 회원의 ID');

  console.log('판매자 브라우저에서 판매 등록');
  await loginSeller(sellerPage, seller);
  const auction = await registerAuction(sellerPage, seller.memberId);
  await environment.openAuction(auction);

  console.log(`경매 ${auction.auctionId} 첫 입찰 ${firstBidGold} Gold와 예약 검증`);
  const firstBid = await verifyBid(firstBidder, auction, firstBidGold);
  await verifyBidHistory(firstBidderPage, firstBid);
  console.log(`경매 ${auction.auctionId} 최고가 ${winningBidGold} Gold 갱신과 새 예약 검증`);
  const winningBid = await verifyBid(secondBidder, auction, winningBidGold);
  await verifyBidHistory(secondBidderPage, winningBid);
  assert.notEqual(winningBid.bidId, firstBid.bidId, '두 입찰의 ID');
  console.log('최고가 갱신 후 첫 입찰자의 예약 해제 검증');
  await assertWallet(firstBidderPage, firstBidder.memberId, initialGold, 0);

  console.log('경매 ' + auction.auctionId + ' 자동 정산과 판매 목록 검증');
  await environment.expireAuction({ ...auction, bidId: winningBid.bidId, bidderId: secondBidder.memberId });
  await verifySettlement(sellerPage, auction, firstBidder, secondBidder, environment);

  console.log('같은 상세 탭에서 최고 입찰자 제한·추월 후 재입찰·마감 상태 확인');
  await verifyRebidAfterOutbid(browser, environment);

  console.log('판매 취소 검증용 판매자 가입·로그인');
  const cancellationContext = await browser.newContext({ baseURL });
  const cancellationPage = await cancellationContext.newPage();
  cancellationPage.setDefaultTimeout(timeout);
  const cancellationSeller = await signUp(cancellationPage, 'smoke_cancel_seller', '스모크 취소 판매자');
  await loginSeller(cancellationPage, cancellationSeller);
  await verifyCancellation(cancellationPage, cancellationSeller.memberId, environment);

  console.log('유찰 검증용 판매자 가입·로그인');
  const unsoldContext = await browser.newContext({ baseURL });
  const unsoldPage = await unsoldContext.newPage();
  unsoldPage.setDefaultTimeout(timeout);
  const unsoldSeller = await signUp(unsoldPage, 'smoke_unsold_seller', '스모크 유찰 판매자');
  await loginSeller(unsoldPage, unsoldSeller);
  await verifyUnsold(unsoldPage, unsoldSeller.memberId, environment);

  console.log('같은 회원의 두 경매 동시 입찰 검증');
  await verifyConcurrentBids(browser, environment);

  console.log('입찰 승인 응답 유실과 같은 요청 재제출 검증');
  await verifyBidReplay(browser, environment);

  console.log('입찰 응답 유실과 세션 만료 후 같은 회원의 승인 복구 검증');
  await verifyBidSessionRecovery(browser, environment);

  console.log('판매 등록 응답 유실과 같은 요청 재제출 검증');
  await verifyRegistrationReplay(browser, environment);

  console.log('판매 등록 응답 유실과 세션 만료 후 같은 판매자의 결과 복구 검증');
  await verifyRegistrationSessionRecovery(browser, environment);

  console.log('판매 취소 응답 유실과 같은 경매 취소 결과 확인');
  await verifyCancellationReplay(browser, environment);

  console.log('판매 취소 응답 유실과 세션 만료 후 같은 판매자의 결과 복구 검증');
  await verifyCancellationSessionRecovery(browser, environment);
} catch (error) {
  reportFailure(error, controller.signal.reason?.message);
  process.exitCode = 1;
} finally {
  process.removeListener('SIGINT', interrupt);
  process.removeListener('SIGTERM', interrupt);
}
if (!process.exitCode) console.log('판매 등록·최고가 갱신·재입찰·낙찰 정산, 판매 취소·유예 종료 거절, 자동 유찰, 동시 입찰, 응답 유실 후 입찰·등록·취소 재시도와 세션 만료 후 입찰·등록·취소 복구 검증 통과');
