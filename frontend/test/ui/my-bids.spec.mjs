import { expect, test } from '@playwright/test';

const path = '/account/bids';
const api = /\/me\/bids(?:\?|$)/;
const cursor = 'MXxtZS1iaWRzfDIwMjYtMTEtMjVUMDM6MDA6MDBafDkx';
const recent = { bidId: '91', auctionId: '9223372036854775807', amount: 1500, acceptedAt: '2026-11-25T03:00:00.123456Z' };
const earlier = { bidId: '89', auctionId: '81', amount: 300, acceptedAt: '2026-11-25T02:00:00Z' };

function sendPage(route, items, nextCursor = null, memberId = '7') {
  return route.fulfill({ json: { memberId, items, nextCursor } });
}

function query(route) {
  return new URL(route.request().url()).search;
}

function session(route, memberId) {
  return route.fulfill({ json: { headerName: 'X-CSRF-TOKEN', token: 'login-csrf', memberId } });
}

test.beforeEach(async ({ page }) => {
  await page.route('**/auth/csrf', route => session(route, '7'));
});

test('문자열 경매 ID와 승인 정보를 표시하고 해당 경매 상세로 이동한다', async ({ page }) => {
  await page.route(api, route => sendPage(route, [recent]));
  await page.route(`**/auctions/${recent.auctionId}`, route => route.fulfill({ json: {
    auctionId: recent.auctionId, itemName: '새벽길 연습검', phase: 'SOLD', startingBidGold: 100,
    highestBidGold: 1500, listedAt: '2026-11-24T10:00:00Z', startsAt: '2026-11-24T10:05:00Z',
    endsAt: '2026-11-24T22:05:00Z', finalizedAt: '2026-11-24T22:05:01Z',
  } }));
  await page.route('**/me/wallet', route => route.fulfill({ status: 401, json: { code: 'AUTH_REQUIRED' } }));
  await page.goto(path);
  const record = page.getByRole('listitem');
  await expect(record.getByRole('heading')).toHaveText(`경매 #${recent.auctionId}`);
  await expect(record).toContainText('1,500 Gold');
  await expect(record.locator('time')).toHaveAttribute('datetime', recent.acceptedAt);
  await expect(record.locator('time')).not.toBeEmpty();
  await expect(record.locator('[data-bid-status]')).toHaveCount(0);
  await record.getByRole('link', { name: `경매 ${recent.auctionId} 상세` }).click();
  await expect(page).toHaveURL(`/market/${recent.auctionId}`);
  await expect(page.getByRole('heading', { name: '새벽길 연습검' })).toBeVisible();
});

test('같은 경매의 승인 행마다 결과를 표시하고 다시 조회하면 배지를 갱신한다', async ({ page }) => {
  const statuses = ['LEADING', 'OUTBID', 'PENDING_SETTLEMENT', 'WON', 'LOST', 'FUTURE_STATUS'];
  const items = statuses.map((bidStatus, index) => ({
    ...recent, auctionId: [recent.auctionId, recent.auctionId, '82', '81', '81', '80'][index],
    bidId: String(91 - index), amount: 1500 - index * 100, bidStatus,
  }));
  await page.route(api, route => sendPage(route, items));
  await page.goto(path);
  const rows = page.getByRole('list', { name: '입찰 기록' }).getByRole('listitem');
  await expect(rows).toHaveCount(6);
  await expect(rows.locator('[data-bid-status]')).toHaveText([
    '입찰 결과 · 최고 입찰 중', '입찰 결과 · 추월', '입찰 결과 · 정산 대기', '입찰 결과 · 낙찰', '입찰 결과 · 미낙찰',
  ]);
  await expect(rows.nth(0)).toContainText('1,500 Gold');
  await expect(rows.nth(1)).toContainText('1,400 Gold');
  await expect(rows.last().locator('[data-bid-status]')).toHaveCount(0);
  await expect(rows.last().getByRole('link', { name: /상세/ })).toBeVisible();

  items[0] = { ...items[0], bidStatus: 'WON' };
  items[1] = { ...items[1], bidStatus: 'LOST' };
  await page.reload();
  await expect(rows.first().locator('[data-bid-status]')).toHaveText('입찰 결과 · 낙찰');
  await expect(rows.nth(1).locator('[data-bid-status]')).toHaveText('입찰 결과 · 미낙찰');
});

test('서버 커서를 그대로 보내고 중복 클릭에는 다음 페이지를 한 번만 추가한다', async ({ page }) => {
  const requests = [];
  const nextPage = Promise.withResolvers();
  await page.route(api, async route => {
    requests.push(query(route));
    if (!query(route)) return sendPage(route, [{ ...recent, bidStatus: 'LEADING' }], cursor);
    await nextPage.promise;
    return sendPage(route, [{ ...earlier, bidStatus: 'OUTBID' }]);
  });
  await page.goto(path);
  const more = page.getByRole('button', { name: '더 보기' });
  await expect(more).toBeEnabled();
  try {
    await more.evaluate(button => { button.click(); button.click(); });
    await expect(page.getByRole('button', { name: '불러오는 중' })).toBeDisabled();
    await expect.poll(() => requests).toEqual(['', `?cursor=${cursor}`]);
  } finally {
    nextPage.resolve();
  }
  await expect(page.getByRole('listitem').getByRole('heading')).toHaveText([
    `경매 #${recent.auctionId}`, `경매 #${earlier.auctionId}`,
  ]);
  await expect(page.getByRole('listitem').locator('[data-bid-status]'))
    .toHaveText(['입찰 결과 · 최고 입찰 중', '입찰 결과 · 추월']);
  await expect(more).toHaveCount(0);
  expect(requests).toEqual(['', `?cursor=${cursor}`]);
  await page.reload();
  await expect(page.getByRole('listitem')).toContainText(`경매 #${recent.auctionId}`);
  await expect(more).toBeEnabled();
  expect(requests).toEqual(['', `?cursor=${cursor}`, '']);
});

test('익명 접근의 첫 조회가 401이면 내역 대신 로그인 링크를 표시한다', async ({ page }) => {
  await page.route(api, route => route.fulfill({ status: 401, json: { code: 'AUTH_REQUIRED' } }));
  await page.goto(path);
  await expect(page.getByRole('alert')).toHaveText('입찰 내역을 보려면 로그인해 주세요.');
  await expect(page.getByRole('listitem')).toHaveCount(0);
  await expect(page.getByRole('link', { name: '로그인', exact: true }))
    .toHaveAttribute('href', `/login?${new URLSearchParams({ returnTo: path })}`);
});

test('첫 조회 오류를 재시도하고 빈 내역과 경매 목록 링크를 표시한다', async ({ page }) => {
  let requests = 0;
  await page.route(api, route => ++requests === 1
    ? route.fulfill({ status: 500, json: { code: 'BID_LIST_FAILED' } }) : sendPage(route, []));
  await page.goto(path);
  await expect(page.getByRole('alert')).toHaveText('입찰 내역을 불러오지 못했습니다.');
  await page.getByRole('button', { name: '다시 시도' }).click();
  await expect(page.getByRole('status')).toHaveText('아직 접수된 입찰이 없습니다.');
  await expect(page.getByRole('link', { name: '경매 목록으로' })).toHaveAttribute('href', '/market');
  expect(requests).toBe(2);
});

test('다음 페이지의 503에서 기존 목록을 유지하고 대기 후 같은 커서로 재시도한다', async ({ page }) => {
  const requests = [];
  await page.clock.install({ time: new Date('2026-11-25T04:00:00Z') });
  await page.clock.pauseAt(new Date('2026-11-25T04:01:00Z'));
  await page.route(api, route => {
    const search = query(route);
    requests.push(search);
    if (!search) return sendPage(route, [recent], cursor);
    if (requests.length === 2) return route.fulfill({ status: 503, headers: { 'Retry-After': '1' },
      json: { code: 'BID_LIST_PROCESSING_TIMEOUT' } });
    return sendPage(route, [earlier]);
  });
  await page.goto(path);
  await page.getByRole('button', { name: '더 보기' }).click();
  await expect(page.getByRole('alert')).toHaveText('다음 입찰 내역을 불러오지 못했습니다.');
  await expect(page.getByRole('listitem')).toContainText(`경매 #${recent.auctionId}`);
  const retry = page.getByRole('button', { name: '다시 시도' });
  await page.clock.runFor(999);
  await expect(retry).toBeDisabled();
  expect(requests).toEqual(['', `?cursor=${cursor}`]);
  await page.clock.runFor(1);
  await retry.click();
  await expect(page.getByRole('listitem')).toHaveCount(2);
  expect(requests).toEqual(['', `?cursor=${cursor}`, `?cursor=${cursor}`]);
});

test('커서가 거절되면 첫 페이지에서 내역을 다시 시작한다', async ({ page }) => {
  const requests = [];
  await page.route(api, route => {
    const search = query(route);
    requests.push(search);
    if (!search) return requests.length === 1 ? sendPage(route, [recent], cursor) : sendPage(route, [earlier]);
    return route.fulfill({ status: 400, json: {
      code: 'BID_LIST_INVALID_REQUEST', errors: [{ field: 'cursor', code: 'INVALID_CURSOR' }],
    } });
  });
  await page.goto(path);
  await page.getByRole('button', { name: '더 보기' }).click();
  await expect(page.getByRole('alert')).toHaveText('이 페이지를 이어 볼 수 없습니다.');
  await expect(page.getByRole('listitem')).toContainText(`경매 #${recent.auctionId}`);
  await page.getByRole('button', { name: '첫 페이지부터 다시 조회' }).click();
  await expect(page.getByRole('listitem')).toContainText(`경매 #${earlier.auctionId}`);
  expect(requests).toEqual(['', `?cursor=${cursor}`, '']);
});

test('더 보기에서 만료된 세션을 비우고 다른 회원으로 로그인하면 첫 페이지를 다시 조회한다', async ({ page }) => {
  const requests = [];
  let account = 'first';
  await page.route(api, route => {
    requests.push([account, query(route)]);
    if (account === 'expired') return route.fulfill({ status: 401, json: { code: 'AUTH_REQUIRED' } });
    return account === 'first' ? sendPage(route, [recent], cursor) : sendPage(route, [earlier], null, '8');
  });
  await page.route('**/auth/csrf', route => session(route, account === 'first' ? '7' : account === 'second' ? '8' : undefined));
  await page.route('**/auth/login', route => {
    account = 'second';
    return route.fulfill({ status: 200, json: {} });
  });

  await page.goto(path);
  await expect(page.getByRole('listitem')).toContainText(`경매 #${recent.auctionId}`);
  account = 'expired';
  await page.getByRole('button', { name: '더 보기' }).click();
  await expect(page.getByRole('listitem')).toHaveCount(0);
  await expect(page.getByRole('button', { name: '더 보기' })).toHaveCount(0);
  await page.getByRole('link', { name: '로그인', exact: true }).click();
  expect(new URL(page.url()).searchParams.get('returnTo')).toBe(path);
  await expect(page.getByRole('link', { name: '내 입찰 내역으로' })).toHaveAttribute('href', path);
  await page.getByLabel('로그인 ID').fill('other-member');
  await page.getByLabel('비밀번호').fill('test-only-password');
  await page.getByRole('button', { name: '로그인', exact: true }).click();
  await expect(page).toHaveURL(path);
  const record = page.getByRole('listitem');
  await expect(record.getByRole('heading')).toHaveText('경매 #81');
  await expect(record.getByText('300 Gold', { exact: true })).toBeVisible();
  expect(requests).toEqual([['first', ''], ['second', '']]);
});

test('뒤로 가기 캐시로 복귀하면 기존 목록과 대기 중이던 응답을 버리고 세션을 다시 확인한다', async ({ page }) => {
  const olderPage = Promise.withResolvers();
  let restored = false;
  await page.route(api, async route => {
    if (query(route)) {
      await olderPage.promise;
      return sendPage(route, [earlier]);
    }
    return restored ? route.fulfill({ status: 401, json: { code: 'AUTH_REQUIRED' } }) : sendPage(route, [recent], cursor);
  });
  await page.goto(path);
  await page.getByRole('button', { name: '더 보기' }).click();
  await expect(page.getByRole('button', { name: '불러오는 중' })).toBeDisabled();
  try {
    await page.evaluate(() => window.dispatchEvent(new PageTransitionEvent('pagehide', { persisted: true })));
    await expect(page.getByRole('listitem')).toHaveCount(0);
    restored = true;
    await page.evaluate(() => window.dispatchEvent(new PageTransitionEvent('pageshow', { persisted: true })));
    await expect(page.getByRole('link', { name: '로그인', exact: true })).toBeVisible();
  } finally {
    olderPage.resolve();
  }
  await expect(page.getByRole('listitem')).toHaveCount(0);
});

test('더 보기 전 회원이 바뀌면 기존 커서를 보내지 않고 새 회원의 첫 페이지를 조회한다', async ({ page }) => {
  const requests = [];
  const newerPage = Promise.withResolvers();
  let changed = false;
  await page.route('**/auth/csrf', route => session(route, changed ? '8' : '7'));
  await page.route(api, async route => {
    const search = query(route);
    requests.push(search);
    if (!changed) return sendPage(route, [recent], cursor);
    if (search) return sendPage(route, [{ ...earlier, auctionId: '80' }], null, '8');
    await newerPage.promise;
    return sendPage(route, [earlier], null, '8');
  });

  await page.goto(path);
  await expect(page.getByRole('listitem')).toContainText(`경매 #${recent.auctionId}`);
  changed = true;
  try {
    await page.getByRole('button', { name: '더 보기' }).click();
    await expect.poll(() => requests).toEqual(['', '']);
    await expect(page.getByRole('status')).toHaveText('입찰 내역을 불러오는 중입니다.');
    await expect(page.getByRole('listitem')).toHaveCount(0);
  } finally {
    newerPage.resolve();
  }
  const record = page.getByRole('listitem');
  await expect(record.getByRole('heading')).toHaveText('경매 #81');
  await expect(record.getByText('300 Gold', { exact: true })).toBeVisible();
  await expect(page.getByRole('button', { name: '더 보기' })).toHaveCount(0);
});
