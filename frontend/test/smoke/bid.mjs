import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { chromium, expect } from '@playwright/test';
import { startEnvironment } from './environment.mjs';

const timeout = 8_000;

async function readJson(response, status, operation) {
  assert.equal(response.status(), status, operation);
  try {
    return await response.json();
  } catch (error) {
    throw new Error(`${operation}의 JSON 응답을 읽지 못했습니다.`, { cause: error });
  }
}

async function requestJson(request, method, path, status, options = {}) {
  let response;
  try {
    response = await request.fetch(path, { method, timeout, ...options });
  } catch (error) {
    // Playwright HTTP 오류의 원본 메시지에는 쿠키와 요청 헤더가 포함될 수 있다.
    throw new Error(`${method} ${path} 요청을 완료하지 못했습니다.`, { cause: error });
  }
  return readJson(response, status, `${method} ${path}`);
}

async function post(request, path, data, status) {
  const csrf = await requestJson(request, 'GET', '/auth/csrf', 200);
  return requestJson(request, 'POST', path, status, { data, headers: { [csrf.headerName]: csrf.token } });
}

async function prepareAuction(browser, environment) {
  const seller = { loginId: 'smoke_seller', password: `Aa1!${randomUUID()}` };
  const bidder = { loginId: 'smoke_bidder', password: `Aa1!${randomUUID()}` };
  const context = await browser.newContext({ baseURL: environment.baseURL });
  try {
    const { memberId: sellerId } = await post(context.request, '/members', { ...seller, displayName: '스모크 판매자' }, 201);
    const { memberId: bidderId } = await post(context.request, '/members', { ...bidder, displayName: '스모크 입찰자' }, 201);
    await post(context.request, '/auth/login', seller, 200);
    const { items } = await requestJson(context.request, 'GET', '/me/items', 200);
    const item = items.find(item => item.status === 'AVAILABLE');
    assert.ok(item, '가입으로 받은 판매 가능한 아이템이 있어야 합니다.');
    const { auctionId } = await post(context.request, '/auctions', {
      itemId: item.itemId, startingBidGold: 500, durationHours: 12, requestId: randomUUID(),
    }, 201);
    await environment.openAuction({ auctionId, sellerId, itemId: item.itemId });
    return { bidder, bidderId, auctionId, itemName: item.itemName };
  } finally {
    await context.close();
  }
}

async function assertWallet(page, memberId, availableGold, reservedGold) {
  const wallet = await requestJson(page.request, 'GET', '/me/wallet', 200);
  assert.deepEqual(wallet, { memberId, availableGold, reservedGold, totalGold: 1_000 });
}

async function verifyBid(browser, baseURL, { bidder, bidderId, auctionId, itemName }) {
  const page = await browser.newPage({ baseURL });
  page.setDefaultTimeout(timeout);
  const detailPath = `/market/${auctionId}?phase=BIDDING`;
  await page.goto('/market?phase=BIDDING');
  await page.getByRole('link', { name: itemName, exact: true }).click();
  await expect(page).toHaveURL(baseURL + detailPath);
  await expect(page.getByText('입찰 진행 중', { exact: true })).toBeVisible();
  await page.getByRole('link', { name: '로그인', exact: true }).click();
  await expect(page).toHaveURL(`${baseURL}/login?returnTo=${encodeURIComponent(detailPath)}`);
  try {
    await page.getByLabel('로그인 ID').fill(bidder.loginId);
    await page.getByLabel('비밀번호').fill(bidder.password);
  } catch (error) {
    throw new Error('브라우저에서 로그인 입력란을 채우지 못했습니다.', { cause: error });
  }
  let loginCompleted = false;
  const [login, freshCsrf] = await Promise.all([
    page.waitForResponse(response => {
      if (new URL(response.url()).pathname !== '/auth/login' || response.request().method() !== 'POST') return false;
      loginCompleted = true;
      return true;
    }),
    page.waitForResponse(response => loginCompleted && new URL(response.url()).pathname === '/auth/csrf'
      && new URL(page.url()).pathname === '/login'),
    page.getByRole('button', { name: '로그인', exact: true }).click(),
  ]);
  assert.equal(login.status(), 200, '브라우저 로그인');
  assert.equal(freshCsrf.status(), 200, '경매 화면 복귀 전 새 CSRF 요청');
  await expect(page).toHaveURL(baseURL + detailPath);
  await assertWallet(page, bidderId, 1_000, 0);

  await page.getByRole('button', { name: '입찰하기' }).click();
  const dialog = page.getByRole('dialog', { name: '입찰하기' });
  await expect(dialog.getByText('가용 Gold 1,000 Gold')).toBeVisible();
  await dialog.getByLabel('입찰 금액').fill('500');
  const [bid] = await Promise.all([
    page.waitForResponse(response => new URL(response.url()).pathname === `/auctions/${auctionId}/bids`
      && response.request().method() === 'POST'),
    dialog.getByRole('button', { name: '입찰 제출' }).click(),
  ]);
  const receipt = await readJson(bid, 201, '브라우저 입찰');
  assert.equal(receipt.auctionId, auctionId);
  assert.equal(receipt.amount, 500);
  await expect(page.getByText('입찰 접수 완료 · 500 Gold')).toBeVisible();
  await assertWallet(page, bidderId, 500, 500);

  await page.getByRole('link', { name: '내 입찰 내역' }).click();
  const history = page.getByRole('list', { name: '입찰 기록' });
  await expect(history.getByRole('listitem')).toHaveCount(1);
  await expect(history.getByRole('heading', { name: `경매 #${auctionId}` })).toBeVisible();
  await expect(history.getByText('500 Gold', { exact: true })).toBeVisible();
  await expect(history.locator('time')).toHaveAttribute('datetime', receipt.acceptedAt);
}

function reportFailure(error, interrupted) {
  if (error instanceof globalThis.SuppressedError) {
    reportFailure(error.suppressed, interrupted);
    console.error(`정리 실패: ${error.error.message}`);
    return;
  }
  console.error(interrupted ?? error.message);
}

const controller = new AbortController();
const interrupt = () => controller.abort(new Error('입찰 스모크 실행을 중단했습니다.'));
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

  console.log('판매자·입찰자와 경매 준비');
  const auction = await prepareAuction(browser, environment);
  console.log(`경매 ${auction.auctionId} 로그인·입찰 검증`);
  await verifyBid(browser, environment.baseURL, auction);
} catch (error) {
  reportFailure(error, controller.signal.reason?.message);
  process.exitCode = 1;
} finally {
  process.removeListener('SIGINT', interrupt);
  process.removeListener('SIGTERM', interrupt);
}
if (!process.exitCode) console.log('입찰 승인, Gold 예약 500, 내 입찰 내역 검증 통과');
