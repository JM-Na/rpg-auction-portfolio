import { expect, test } from '@playwright/test';

const path = '/account/inventory';
const api = /\/me\/items(?:\?|$)/;
const cursor = 'MXxtZS1pdGVtc3wyMA';
const available = { itemId: '2', itemName: '새벽길 연습검', status: 'AVAILABLE', holdingAuctionId: null };
const held = { itemId: '10', itemName: '참나무 지팡이', status: 'AUCTION_HELD', holdingAuctionId: '9223372036854775807' };
const other = { ...available, itemId: '3', itemName: '다른 회원의 방패' };

function sendPage(route, items, nextCursor = null, memberId = '7') {
  return route.fulfill({ json: { memberId, items, nextCursor } });
}

function query(route) {
  return new URL(route.request().url()).search;
}

function session(route, memberId) {
  return route.fulfill({ json: { headerName: 'X-CSRF-TOKEN', token: 'test-token', memberId } });
}

test.beforeEach(async ({ page }) => {
  await page.route('**/auth/csrf', route => session(route, '7'));
});

test('경매 목록에서 진입해 서버 순서와 보관 상태를 표시하고 실제 ID로 상세 화면을 연다', async ({ page }) => {
  await page.setViewportSize({ width: 1440, height: 900 });
  await page.route('**/auctions?**', route => route.fulfill({ json: { items: [], nextCursor: null } }));
  await page.route(api, route => sendPage(route, [available, held]));
  await page.route('**/auctions/' + held.holdingAuctionId, route => route.fulfill({ json: {
    auctionId: held.holdingAuctionId, itemName: held.itemName, phase: 'SOLD', startingBidGold: 100,
    highestBidGold: 150, listedAt: '2026-11-24T10:00:00Z', startsAt: '2026-11-24T10:05:00Z',
    endsAt: '2026-11-24T22:05:00Z', finalizedAt: '2026-11-24T22:05:01Z',
  } }));
  await page.route('**/me/wallet', route => route.fulfill({ status: 401 }));
  await page.goto('/market');
  await page.getByRole('link', { name: '내 인벤토리' }).click();
  await expect(page).toHaveURL(path);
  await expect(page.getByText('성채 병기고', { exact: true })).toBeVisible();
  const rows = page.getByRole('listitem');
  await expect(rows.getByRole('heading')).toHaveText([available.itemName, held.itemName]);
  await expect(rows.nth(0)).toContainText('판매 가능');
  await expect(rows.nth(0).getByRole('button', { name: '판매 등록' })).toBeVisible();
  await expect(rows.nth(0).getByRole('link')).toHaveCount(0);
  await expect(rows.nth(1)).toContainText('경매 보관 중');
  await expect(rows.nth(1).getByRole('button', { name: '판매 등록' })).toHaveCount(0);
  await rows.nth(1).getByRole('link', { name: '경매 상세' }).click();
  await expect(page).toHaveURL('/market/' + held.holdingAuctionId);
  await expect(page.getByRole('heading', { name: held.itemName })).toBeVisible();
});

test('기본 조회는 쿼리를 생략하고 더 보기 중복 요청을 막으며 새로고침은 첫 페이지에서 시작한다', async ({ page }) => {
  const requests = [];
  const next = Promise.withResolvers();
  await page.route(api, async route => {
    const search = query(route);
    requests.push(search);
    if (!search) return sendPage(route, [available], cursor);
    await next.promise;
    return sendPage(route, [held]);
  });
  await page.goto(path);
  const more = page.getByRole('button', { name: '더 보기' });
  try {
    await more.evaluate(button => { button.click(); button.click(); });
    await expect(page.getByRole('button', { name: '불러오는 중' })).toBeDisabled();
    await expect.poll(() => requests).toEqual(['', '?cursor=' + cursor]);
  } finally {
    next.resolve();
  }
  await expect(page.getByRole('listitem').getByRole('heading')).toHaveText([available.itemName, held.itemName]);
  await expect(more).toHaveCount(0);
  await page.reload();
  await expect(more).toBeEnabled();
  await expect(page.getByRole('listitem').getByRole('heading')).toHaveText([available.itemName]);
  expect(requests).toEqual(['', '?cursor=' + cursor, '']);
});

test('첫 조회 실패 후 재시도하고 빈 목록과 경매 목록 링크를 표시한다', async ({ page }) => {
  let requests = 0;
  await page.route(api, route => ++requests === 1
    ? route.fulfill({ status: 500, json: { code: 'INVENTORY_QUERY_FAILED' } }) : sendPage(route, []));
  await page.goto(path);
  await expect(page.getByRole('alert')).toHaveText('인벤토리를 불러오지 못했습니다.');
  await page.getByRole('button', { name: '다시 시도' }).click();
  await expect(page.getByRole('status')).toHaveText('보유한 아이템이 없습니다.');
  await expect(page.getByRole('link', { name: '경매 목록으로' })).toHaveAttribute('href', '/market');
});

test('다음 페이지 503에서 목록을 유지하고 Retry-After가 지난 뒤 같은 커서로 재시도한다', async ({ page }) => {
  const requests = [];
  await page.clock.install({ time: new Date('2026-11-25T04:00:00Z') });
  await page.clock.pauseAt(new Date('2026-11-25T04:01:00Z'));
  await page.route(api, route => {
    requests.push(query(route));
    if (!query(route)) return sendPage(route, [available], cursor);
    if (requests.length === 2) return route.fulfill({ status: 503, headers: { 'Retry-After': '1' },
      json: { code: 'INVENTORY_QUERY_PROCESSING_TIMEOUT' } });
    return sendPage(route, [held]);
  });
  await page.goto(path);
  await page.getByRole('button', { name: '더 보기' }).click();
  await expect(page.getByRole('alert')).toHaveText('다음 아이템을 불러오지 못했습니다.');
  await expect(page.getByRole('listitem')).toContainText(available.itemName);
  const retry = page.getByRole('button', { name: '다시 시도' });
  await page.clock.runFor(999);
  await expect(retry).toBeDisabled();
  await page.clock.runFor(1);
  await retry.click();
  await expect(page.getByRole('listitem')).toHaveCount(2);
  expect(requests).toEqual(['', '?cursor=' + cursor, '?cursor=' + cursor]);
});

test('커서가 거절되면 기존 목록을 유지하고 첫 페이지로 다시 시작할 수 있다', async ({ page }) => {
  const requests = [];
  await page.route(api, route => {
    requests.push(query(route));
    if (!query(route)) return requests.length === 1 ? sendPage(route, [available], cursor) : sendPage(route, [held]);
    return route.fulfill({ status: 400, json: {
      code: 'INVENTORY_QUERY_INVALID_REQUEST', errors: [{ field: 'cursor', code: 'INVALID_CURSOR' }],
    } });
  });
  await page.goto(path);
  await page.getByRole('button', { name: '더 보기' }).click();
  await expect(page.getByRole('listitem')).toContainText(available.itemName);
  await page.getByRole('button', { name: '첫 페이지부터 다시 조회' }).click();
  await expect(page.getByRole('listitem')).toContainText(held.itemName);
  expect(requests).toEqual(['', '?cursor=' + cursor, '']);
});

test('다른 회원의 다음 페이지가 오면 이전 회원 목록과 커서를 버리고 첫 페이지를 다시 요청한다', async ({ page }) => {
  const requests = [];
  const firstPageForOther = Promise.withResolvers();
  let memberId = '7';
  await page.route('**/auth/csrf', route => session(route, memberId));
  await page.route(api, async route => {
    const search = query(route);
    requests.push(search);
    if (requests.length === 1) return sendPage(route, [available], cursor);
    if (search) {
      memberId = '8';
      return sendPage(route, [{ ...other, itemName: '표시하면 안 되는 중간 페이지' }], null, '8');
    }
    await firstPageForOther.promise;
    return sendPage(route, [other], null, '8');
  });
  await page.goto(path);
  await expect(page.getByRole('listitem')).toContainText(available.itemName);
  try {
    await page.getByRole('button', { name: '더 보기' }).click();
    await expect.poll(() => requests).toEqual(['', '?cursor=' + cursor, '']);
    await expect(page.getByRole('status')).toHaveText('인벤토리를 불러오는 중입니다.');
    await expect(page.getByRole('listitem')).toHaveCount(0);
    await expect(page.getByRole('button', { name: '더 보기' })).toHaveCount(0);
  } finally {
    firstPageForOther.resolve();
  }
  await expect(page.getByRole('listitem')).toContainText(other.itemName);
});

test('익명 첫 조회는 로그인과 같은 인벤토리 복귀 링크를 제공한다', async ({ page }) => {
  await page.route(api, route => route.fulfill({ status: 401, json: { code: 'AUTH_REQUIRED' } }));
  await page.goto(path);
  await expect(page.getByRole('alert')).toHaveText('인벤토리를 보려면 로그인해 주세요.');
  await expect(page.getByRole('link', { name: '로그인', exact: true }))
    .toHaveAttribute('href', '/login?' + new URLSearchParams({ returnTo: path }));
});

test('더 보기 중 세션이 만료되면 목록을 비우고 로그인 후 인벤토리 첫 페이지로 복귀한다', async ({ page }) => {
  const requests = [];
  let account = 'first';
  await page.route(api, route => {
    requests.push([account, query(route)]);
    if (account === 'expired') return route.fulfill({ status: 401, json: { code: 'AUTH_REQUIRED' } });
    return account === 'first' ? sendPage(route, [available], cursor) : sendPage(route, [other], null, '8');
  });
  await page.route('**/auth/csrf', route => session(route, account === 'first' ? '7' : account === 'second' ? '8' : undefined));
  await page.route('**/auth/login', route => {
    account = 'second';
    return route.fulfill({ json: { memberId: '8' } });
  });
  await page.goto(path);
  await expect(page.getByRole('listitem')).toContainText(available.itemName);
  account = 'expired';
  await page.getByRole('button', { name: '더 보기' }).click();
  await expect(page.getByRole('listitem')).toHaveCount(0);
  await expect(page.getByRole('button', { name: '더 보기' })).toHaveCount(0);
  await page.getByRole('link', { name: '로그인', exact: true }).click();
  await expect(page.getByRole('link', { name: '내 인벤토리로' })).toHaveAttribute('href', path);
  await page.getByLabel('로그인 ID').fill('other-member');
  await page.getByLabel('비밀번호').fill('test-only-password');
  await page.getByRole('button', { name: '로그인', exact: true }).click();
  await expect(page).toHaveURL(path);
  await expect(page.getByRole('listitem')).toContainText(other.itemName);
  expect(requests).toEqual([['first', ''], ['second', '']]);
});
