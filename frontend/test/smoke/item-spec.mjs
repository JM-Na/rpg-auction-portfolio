import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { expect } from '@playwright/test';
import {
  durationHours, firstBidGold, loginFrom, loginSeller, matchesResponse, readInventory, readJson,
  requestJson, signUp, timeout,
} from './auction.mjs';

export async function verifyItemSpecSearch(browser, environment) {
  await using resources = new globalThis.AsyncDisposableStack();
  const sellerContext = await browser.newContext({ baseURL: environment.baseURL });
  resources.defer(() => sellerContext.close());
  const buyerContext = await browser.newContext({ baseURL: environment.baseURL });
  resources.defer(() => buyerContext.close());
  const sellerPage = await sellerContext.newPage();
  const page = await buyerContext.newPage();
  sellerPage.setDefaultTimeout(timeout);
  page.setDefaultTimeout(timeout);
  const seller = await signUp(sellerPage, 'smoke_spec_seller', '스모크 사양 판매자');
  const buyer = await signUp(page, 'smoke_spec_buyer', '스모크 사양 구매자');
  await loginSeller(sellerPage, seller);
  const [starter] = await readInventory(sellerPage, seller.memberId);
  const items = await environment.prepareItemSpecSearch({ sellerId: seller.memberId, itemId: starter.itemId });
  assert.equal(items.length, 23, '두 조건에 일치하는 21개와 일부만 일치하거나 옵션 없는 2개');
  assert.equal(items[0], starter.itemId, '최소 조건과 정확히 일치하는 가입 아이템');

  const csrf = await requestJson(sellerPage.request, 'GET', '/auth/csrf', 200);
  const auctionIds = [];
  for (const itemId of items) {
    const registration = await requestJson(sellerPage.request, 'POST', '/auctions', 201, {
      headers: { [csrf.headerName]: csrf.token },
      data: { itemId, startingBidGold: firstBidGold, durationHours, requestId: randomUUID() },
    });
    auctionIds.push(registration.auctionId);
  }

  const options = ['ATTACK_POWER:10', 'CRITICAL_RATE:250'];
  const specParams = new URLSearchParams({ minEnhancement: '4', maxEnhancement: '5', hasOptions: 'true' });
  for (const option of options) specParams.append('option', option);
  const filters = new URLSearchParams({ phase: 'WAITING', q: '연습검' });
  const loginFilters = new URLSearchParams({ q: '연습검', phase: 'WAITING' });
  specParams.forEach((value, key) => {
    filters.append(key, value);
    loginFilters.append(key, value);
  });

  await page.goto('/market');
  await page.getByRole('combobox', { name: '경매 단계' }).selectOption('WAITING');
  await page.getByRole('searchbox', { name: '아이템 이름' }).fill('연습검');
  await page.getByRole('button', { name: '검색', exact: true }).click();
  await page.getByText('강화·옵션 필터', { exact: true }).click();
  await page.getByLabel('최소 강화').fill('4');
  await page.getByLabel('최대 강화').fill('5');
  await page.getByLabel('옵션 유무').selectOption('true');
  await page.getByLabel('공격력 최소값 (점)').fill('10');
  await page.getByLabel('치명타 확률 최소값 (bp)').fill('250');
  const [response] = await Promise.all([
    page.waitForResponse(result => matchesResponse(result, 'GET', '/auctions')
      && new URL(result.url()).searchParams.toString() === filters.toString()),
    page.getByRole('button', { name: '필터 적용' }).click(),
  ]);
  const first = await readJson(response, 200, '실제 강화·옵션 첫 페이지');
  assert.deepEqual(first.items.map(item => item.auctionId), auctionIds.slice(0, 20));
  assert.match(Buffer.from(first.nextCursor, 'base64url').toString(), /^3\|/, '실제 v3 커서');
  const results = page.getByRole('list', { name: '경매 결과' });
  const rows = results.getByRole('listitem');
  await expect(rows).toHaveCount(20);
  await expect(rows.first().getByText('강화 +4')).toBeVisible();
  await expect(rows.first().getByText('옵션 2개')).toBeVisible();

  const more = page.getByRole('button', { name: '더 보기' });
  const [next] = await Promise.all([
    page.waitForResponse(result => {
      if (!matchesResponse(result, 'GET', '/auctions')) return false;
      const params = new URL(result.url()).searchParams;
      return params.get('cursor') === first.nextCursor && params.getAll('option').join('|') === options.join('|');
    }),
    more.click(),
  ]);
  const second = await readJson(next, 200, '실제 강화·옵션 후속 페이지');
  assert.deepEqual(second.items.map(item => item.auctionId), auctionIds.slice(20, 21));
  assert.equal(second.nextCursor, null);
  await expect(rows).toHaveCount(21);
  await expect(more).toHaveCount(0);

  const detailPath = `/market/${auctionIds[20]}`;
  await rows.last().getByRole('link', { name: starter.itemName }).click();
  await expect(page).toHaveURL(`${detailPath}?${filters}`);
  const spec = page.getByRole('region', { name: '아이템 강화·옵션' });
  await expect(spec.locator('dd')).toHaveText(['+5', '20점', '3%']);
  await loginFrom(page, buyer, `${detailPath}?${loginFilters}`);
  await expect(spec.locator('dd')).toHaveText(['+5', '20점', '3%']);

  await page.getByRole('link', { name: '목록으로' }).click();
  await expect(page).toHaveURL(`/market?${filters}`);
  await expect(rows).toHaveCount(20);
  await expect(more).toBeVisible();
  await expect(page.getByLabel('최소 강화')).toHaveValue('4');
  await expect(page.getByLabel('공격력 최소값 (점)')).toHaveValue('10');
  await expect(page.getByLabel('치명타 확률 최소값 (bp)')).toHaveValue('250');

  const [reset] = await Promise.all([
    page.waitForResponse(result => matchesResponse(result, 'GET', '/auctions')
      && new URL(result.url()).searchParams.toString() === 'phase=BIDDING'),
    page.getByRole('button', { name: '조건 초기화' }).click(),
  ]);
  assert.equal(reset.status(), 200, '조건 초기화 요청');
  await expect(page).toHaveURL('/market?phase=BIDDING');
  await expect(page.getByRole('searchbox')).toHaveValue('');
  await page.getByText('강화·옵션 필터', { exact: true }).click();
  await expect(page.getByLabel('최소 강화')).toHaveValue('');
  await expect(page.getByLabel('치명타 확률 최소값 (bp)')).toHaveValue('');
}
