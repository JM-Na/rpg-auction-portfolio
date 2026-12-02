import { expect, test } from '@playwright/test';

const salesApi = /\/me\/auctions(?:\?|$)/;
const salesPath = '/account/auctions';

function sale(auctionId, itemName, phase = 'WAITING') {
  return {
    auctionId,
    itemName,
    phase,
    startingBidGold: 100,
    highestBidGold: phase === 'SOLD' ? 450 : null,
    listedAt: '2026-11-25T00:00:00Z',
    startsAt: '2026-11-25T00:05:00Z',
    endsAt: '2026-11-25T12:05:00Z',
    finalizedAt: phase === 'SOLD' ? '2026-11-25T12:05:01Z' : null,
  };
}

function sendPage(route, items, nextCursor = null, memberId = '10') {
  return route.fulfill({ json: { memberId, items, nextCursor } });
}

function sendSession(route, memberId) {
  return route.fulfill({ json: { headerName: 'X-CSRF-TOKEN', token: 'token', memberId } });
}

test('판매 목록을 열어 단계별 가격을 표시하고, 같은 조건의 다음 페이지와 상세로 이동한다', async ({ page }) => {
  const requests = [];
  const auctionId = '9223372036854775807';
  await page.route('**/auth/csrf', route => sendSession(route, '10'));
  await page.route(url => url.pathname === '/auctions', route => route.fulfill({ json: { items: [], nextCursor: null } }));
  await page.route(salesApi, route => {
    const params = new URL(route.request().url()).searchParams;
    requests.push([...params.entries()]);
    if (params.has('cursor')) return sendPage(route, [sale('6', '두 번째 낙찰품', 'SOLD')]);
    if (params.get('phase') === 'SOLD') return sendPage(route, [sale(auctionId, '낙찰된 검', 'SOLD')], 'opaque+cursor');
    return sendPage(route, [sale('7', '등록한 검'), sale(auctionId, '낙찰된 검', 'SOLD')]);
  });

  await page.goto('/market');
  await page.getByRole('link', { name: '내 판매 경매' }).click();
  await expect(page.getByRole('heading', { name: '내 판매 경매' })).toBeVisible();
  const results = page.getByRole('list', { name: '판매 경매' });
  await expect(results.getByRole('heading')).toHaveText(['등록한 검', '낙찰된 검']);
  await expect(results.getByText('시작가')).toBeVisible();
  await expect(results.getByText('낙찰가')).toBeVisible();
  await expect(results.getByText('450 Gold')).toBeVisible();
  await expect(results.getByText('낙찰 완료')).toBeVisible();

  await page.getByLabel('경매 단계').selectOption('SOLD');
  await page.getByRole('button', { name: '적용' }).click();
  await expect(page).toHaveURL(/\/account\/auctions\?phase=SOLD$/);
  await expect(page.getByRole('navigation', { name: '내 경매 메뉴' }).getByRole('link', { name: '내 판매 경매' }))
    .toHaveAttribute('href', salesPath + '?phase=SOLD');
  await expect(results.getByRole('heading')).toHaveText(['낙찰된 검']);
  await page.getByRole('button', { name: '더 보기' }).click();
  await expect(results.getByRole('heading')).toHaveText(['낙찰된 검', '두 번째 낙찰품']);
  await expect(results.getByRole('link', { name: '낙찰된 검' })).toHaveAttribute('href', '/market/' + auctionId);
  expect(requests).toEqual([[], [['phase', 'SOLD']], [['phase', 'SOLD'], ['cursor', 'opaque+cursor']]]);
});

test('로그인 후 같은 단계의 판매 목록으로 돌아온다', async ({ page }) => {
  let memberId;
  await page.route('**/auth/csrf', route => sendSession(route, memberId));
  await page.route('**/auth/login', async route => {
    memberId = '10';
    await route.fulfill({ status: 200, json: {} });
  });
  await page.route(salesApi, route => sendPage(route, []));
  await page.goto(salesPath + '?phase=CANCELLED');
  await expect(page.getByRole('alert')).toHaveText('판매 경매를 보려면 로그인해 주세요.');
  await page.getByRole('link', { name: '로그인', exact: true }).click();
  await expect(page.getByRole('link', { name: '내 판매 경매로' })).toHaveAttribute('href', salesPath + '?phase=CANCELLED');
  await page.getByLabel('로그인 ID').fill('seller10');
  await page.getByLabel('비밀번호').fill('TestPass!234');
  await page.getByRole('button', { name: '로그인', exact: true }).click();
  await expect(page).toHaveURL(/\/account\/auctions\?phase=CANCELLED$/);
  await expect(page.getByRole('status')).toHaveText('이 단계의 판매 경매가 없습니다.');
  await expect(page.getByRole('link', { name: '전체 판매 경매 보기' })).toHaveAttribute('href', salesPath);
});

test('다음 페이지의 일시 오류에서 목록을 유지하고 잘못된 커서는 첫 페이지부터 조회한다', async ({ page }) => {
  let nextRequests = 0;
  let firstRequests = 0;
  await page.route('**/auth/csrf', route => sendSession(route, '10'));
  await page.route(salesApi, route => {
    const { searchParams } = new URL(route.request().url());
    expect(searchParams.get('phase')).toBe('WAITING');
    if (!searchParams.has('cursor')) {
      firstRequests += 1;
      return sendPage(route, [sale('7', '등록한 검')], 'expired-page');
    }
    expect(searchParams.get('cursor')).toBe('expired-page');
    nextRequests += 1;
    if (nextRequests === 1) return route.fulfill({ status: 503, json: { code: 'AUCTION_LIST_PROCESSING_TIMEOUT' } });
    return route.fulfill({
      status: 400,
      json: { code: 'AUCTION_LIST_INVALID_REQUEST', errors: [{ field: 'cursor', code: 'INVALID_CURSOR' }] },
    });
  });
  await page.goto(salesPath + '?phase=WAITING');
  await page.getByRole('button', { name: '더 보기' }).click();
  await expect(page.getByRole('alert')).toHaveText('다음 판매 경매를 불러오지 못했습니다.');
  await expect(page.getByRole('link', { name: '등록한 검' })).toBeVisible();
  await page.getByRole('button', { name: '다시 시도' }).click();
  await expect(page.getByRole('alert')).toHaveText('이 페이지를 이어 볼 수 없습니다.');
  await page.getByRole('button', { name: '첫 페이지부터 다시 조회' }).click();
  await expect(page.getByRole('button', { name: '더 보기' })).toBeVisible();
  expect(firstRequests).toBe(2);
});

test('조회 도중 계정이 바뀌면 두 계정의 목록을 화면에서 비우고 첫 페이지부터 다시 읽는다', async ({ page }) => {
  let memberId = '10';
  await page.route('**/auth/csrf', route => sendSession(route, memberId));
  await page.route(salesApi, route => {
    if (new URL(route.request().url()).searchParams.has('cursor')) {
      memberId = '11';
      return sendPage(route, [sale('23', '확인되지 않은 검')], null, memberId);
    }
    return memberId === '10' ? sendPage(route, [sale('7', '이전 계정의 검')], 'old-page')
      : sendPage(route, [sale('9', '새 계정의 검')], null, memberId);
  });

  await page.goto(salesPath);
  await expect(page.getByRole('link', { name: '이전 계정의 검' })).toBeVisible();
  await page.getByRole('button', { name: '더 보기' }).click();
  await expect(page.getByRole('alert')).toHaveText('판매 경매를 불러오지 못했습니다.');
  await expect(page.getByRole('list', { name: '판매 경매' })).toHaveCount(0);
  await page.getByRole('button', { name: '다시 시도' }).click();
  await expect(page.getByRole('list', { name: '판매 경매' }).getByRole('heading')).toHaveText(['새 계정의 검']);
});

test('조회 전후 계정이 A여도 중간에 받은 B의 경매와 취소 복구를 표시하지 않는다', async ({ page }) => {
  const sequence = [];
  let firstRead = true;
  await page.addInitScript(() => {
    sessionStorage.setItem('rpg-auction:pending-cancellation:11:23',
      JSON.stringify({ memberId: '11', auctionId: '23', retryAt: 0 }));
  });
  await page.route('**/auth/csrf', route => {
    sequence.push('csrf:10');
    return sendSession(route, '10');
  });
  await page.route(salesApi, route => {
    if (firstRead) {
      firstRead = false;
      sequence.push('sales:11');
      return sendPage(route, [sale('23', 'B의 판매품')], 'b-cursor', '11');
    }
    return sendPage(route, [sale('7', 'A의 판매품')]);
  });

  await page.goto(salesPath);
  await expect(page.getByRole('alert')).toHaveText('판매 경매를 불러오지 못했습니다.');
  expect(sequence).toEqual(['csrf:10', 'sales:11', 'csrf:10']);
  await expect(page.getByRole('link', { name: 'B의 판매품' })).toHaveCount(0);
  await expect(page.getByRole('button', { name: /취소 결과 다시 확인/ })).toHaveCount(0);
  await expect(page.getByRole('button', { name: '더 보기' })).toHaveCount(0);
  await page.getByRole('button', { name: '다시 시도' }).click();
  await expect(page.getByRole('list', { name: '판매 경매' }).getByRole('heading')).toHaveText(['A의 판매품']);
  await expect(page.getByRole('button', { name: /취소 결과 다시 확인/ })).toHaveCount(0);
});

test('더 보기에서 다른 회원의 항목과 커서를 버리고 같은 필터의 첫 페이지부터 다시 읽는다', async ({ page }) => {
  const cursors = [];
  await page.route('**/auth/csrf', route => sendSession(route, '10'));
  await page.route(salesApi, route => {
    const { searchParams } = new URL(route.request().url());
    expect(searchParams.get('phase')).toBe('WAITING');
    const cursor = searchParams.get('cursor');
    cursors.push(cursor);
    if (cursor === 'old-a-cursor') return sendPage(route, [sale('23', 'B의 다음 판매품')], 'b-cursor', '11');
    if (cursor === 'new-a-cursor') return sendPage(route, [sale('6', 'A의 다음 판매품')]);
    expect(cursor).toBeNull();
    return cursors.length === 1 ? sendPage(route, [sale('7', 'A의 이전 목록')], 'old-a-cursor')
      : sendPage(route, [sale('8', 'A의 새 목록')], 'new-a-cursor');
  });

  await page.goto(salesPath + '?phase=WAITING');
  const results = page.getByRole('list', { name: '판매 경매' });
  await expect(results.getByRole('heading')).toHaveText(['A의 이전 목록']);
  await page.getByRole('button', { name: '더 보기' }).click();
  await expect(page.getByRole('alert')).toHaveText('판매 경매를 불러오지 못했습니다.');
  await expect(results).toHaveCount(0);
  await expect(page.getByRole('button', { name: '더 보기' })).toHaveCount(0);

  await page.getByRole('button', { name: '다시 시도' }).click();
  await expect(results.getByRole('heading')).toHaveText(['A의 새 목록']);
  await page.getByRole('button', { name: '더 보기' }).click();
  await expect(results.getByRole('heading')).toHaveText(['A의 새 목록', 'A의 다음 판매품']);
  expect(cursors).toEqual([null, 'old-a-cursor', null, 'new-a-cursor']);
});

test('다음 페이지에서 세션이 만료되면 기존 목록을 비운다', async ({ page }) => {
  await page.route('**/auth/csrf', route => sendSession(route, '10'));
  await page.route(salesApi, route => new URL(route.request().url()).searchParams.has('cursor')
    ? route.fulfill({ status: 401, json: { code: 'AUTH_REQUIRED' } })
    : sendPage(route, [sale('7', '내가 등록한 검')], 'next-page'));
  await page.goto(salesPath + '?phase=WAITING');
  await page.getByRole('button', { name: '더 보기' }).click();
  await expect(page.getByRole('alert')).toHaveText('판매 경매를 보려면 로그인해 주세요.');
  await expect(page.getByRole('list', { name: '판매 경매' })).toHaveCount(0);
  const login = await page.getByRole('link', { name: '로그인', exact: true }).getAttribute('href');
  expect(new URL(login, page.url()).searchParams.get('returnTo')).toBe(salesPath + '?phase=WAITING');
});

test('다른 탭에서 계정을 전환하고 판매 목록 탭으로 돌아오면 새 계정의 첫 페이지를 읽는다', async ({ page, context }) => {
  let memberId = '10';
  await context.route('**/auth/csrf', route => sendSession(route, memberId));
  await context.route('**/auth/logout', async route => {
    memberId = undefined;
    await route.fulfill({ status: 204 });
  });
  await context.route('**/auth/login', async route => {
    memberId = '11';
    await route.fulfill({ status: 200, json: {} });
  });
  await context.route('**/me/wallet', route => memberId === undefined
    ? route.fulfill({ status: 401, json: { code: 'AUTH_REQUIRED' } })
    : route.fulfill({ json: { memberId, availableGold: 500 } }));
  await context.route('**/auctions/7', route => route.fulfill({ json: sale('7', '이전 판매품') }));
  await context.route(salesApi, route => {
    expect(new URL(route.request().url()).searchParams.has('cursor')).toBe(false);
    return sendPage(route, memberId === '10' ? [sale('7', '이전 판매품')] : [sale('9', '새 판매품')], null, memberId);
  });

  await page.goto(salesPath);
  const results = page.getByRole('list', { name: '판매 경매' });
  await expect(results.getByRole('heading')).toHaveText(['이전 판매품']);
  await expect(page.getByRole('button', { name: '더 보기' })).toHaveCount(0);

  const other = await context.newPage();
  await other.goto('/market/7');
  await other.bringToFront();
  await other.getByRole('button', { name: '로그아웃' }).click();
  await expect(page.getByRole('alert')).toHaveText('판매 경매를 보려면 로그인해 주세요.');
  await expect(results).toHaveCount(0);
  await other.getByRole('link', { name: '로그인', exact: true }).click();
  await other.getByLabel('로그인 ID').fill('seller11');
  await other.getByLabel('비밀번호').fill('TestPass!234');
  await other.getByRole('button', { name: '로그인', exact: true }).click();
  await page.bringToFront();

  await expect(results.getByRole('heading')).toHaveText(['새 판매품']);
});

test('탭에 다시 포커스가 와도 서버가 안내한 재시도 시간을 지킨다', async ({ page }) => {
  let requests = 0;
  await page.clock.install();
  await page.route('**/auth/csrf', route => sendSession(route, '10'));
  await page.route(salesApi, route => {
    requests += 1;
    return requests === 1
      ? route.fulfill({ status: 503, headers: { 'Retry-After': '5' }, json: { code: 'AUCTION_LIST_PROCESSING_TIMEOUT' } })
      : sendPage(route, [sale('7', '다시 조회한 검')]);
  });

  await page.goto(salesPath);
  const retry = page.getByRole('button', { name: '다시 시도' });
  await expect(retry).toBeDisabled();
  await page.evaluate(() => window.dispatchEvent(new Event('focus')));
  await page.clock.runFor(1_000);
  await expect(retry).toBeDisabled();
  expect(requests).toBe(1);

  await page.clock.fastForward(5_000);
  await retry.click();
  await expect(page.getByRole('link', { name: '다시 조회한 검' })).toBeVisible();
  expect(requests).toBe(2);
});

const waitingQuery = '?phase=WAITING';
const nextQuery = waitingQuery + '&cursor=old-page';

async function setTabVisible(page, visible) {
  await page.evaluate(visible => {
    Object.defineProperty(document, 'visibilityState', { configurable: true, value: visible ? 'visible' : 'hidden' });
    document.dispatchEvent(new Event('visibilitychange'));
    window.dispatchEvent(new Event(visible ? 'focus' : 'blur'));
  }, visible);
}

async function startSalesRetry(page, { failPostPageSession = false, holdPostPageSession = null } = {}) {
  const clockStart = new Date('2026-12-02T00:01:00Z');
  await page.clock.install({ time: new Date('2026-12-02T00:00:00Z') });
  await page.clock.pauseAt(clockStart);
  await page.addInitScript(retryAt => {
    for (const [memberId, auctionId] of [['10', '7'], ['11', '9']]) {
      sessionStorage.setItem(`rpg-auction:pending-cancellation:${memberId}:${auctionId}`,
        JSON.stringify({ memberId, auctionId, retryAt }));
    }
  }, clockStart.getTime() + 2_000);

  const fixture = { memberId: '10', sessionChecks: [], queries: [], cancelPosts: [], holdRefresh: null, failRefresh: false };
  const postPageSession = holdPostPageSession;
  await page.route('**/auth/csrf', async route => {
    fixture.sessionChecks.push(fixture.memberId);
    if (holdPostPageSession && fixture.queries.at(-1) === nextQuery) {
      const hold = holdPostPageSession;
      holdPostPageSession = null;
      await hold;
    }
    if (failPostPageSession && fixture.queries.at(-1) === nextQuery) {
      failPostPageSession = false;
      return route.fulfill({ status: 503, json: { code: 'AUTH_CSRF_SESSION_CAPACITY' } });
    }
    return sendSession(route, fixture.memberId);
  });
  await page.route(salesApi, async route => {
    const query = new URL(route.request().url()).search;
    fixture.queries.push(query);
    if (fixture.queries.length === 1) return sendPage(route, [sale('7', '이전 판매품')], 'old-page');
    if (query === nextQuery) return route.fulfill({ status: 503, headers: { 'Retry-After': '1' },
      json: { code: 'AUCTION_LIST_PROCESSING_TIMEOUT' } });
    if (fixture.failRefresh) return route.fulfill({ status: 503, headers: { 'Retry-After': '1' },
      json: { code: 'AUCTION_LIST_PROCESSING_TIMEOUT' } });
    const memberId = fixture.memberId;
    if (fixture.holdRefresh) await fixture.holdRefresh;
    const items = memberId === '10' ? [sale('7', '갱신된 판매품')] : [sale('9', '새 회원의 판매품')];
    return sendPage(route, items, 'fresh-page', memberId);
  });
  await page.route(/\/auctions\/\d+\/cancel$/, route => {
    fixture.cancelPosts.push([route.request().method(), new URL(route.request().url()).pathname]);
    return route.fulfill({ json: { auctionId: '7', status: 'CANCELLED', cancelledAt: '2026-12-02T00:01:00Z' } });
  });

  await page.goto(salesPath + waitingQuery);
  await page.getByRole('button', { name: '더 보기' }).click();
  if (postPageSession) await expect.poll(() => fixture.sessionChecks).toHaveLength(4);
  else await expect(page.getByRole('button', { name: '다시 시도' })).toBeDisabled();
  expect(fixture.queries).toEqual([waitingQuery, nextQuery]);
  return fixture;
}

for (const { result, memberId, itemName } of [
  { result: '같은 회원의 첫 페이지를 한 번 읽는다', memberId: '10', itemName: '갱신된 판매품' },
  { result: '만료된 세션에 로그인 안내를 표시한다', memberId: undefined },
  { result: '전환한 계정의 첫 페이지를 한 번 읽는다', memberId: '11', itemName: '새 회원의 판매품' },
]) {
  test(`판매 탭 복귀의 1초 대기 뒤 ${result}`, async ({ page }) => {
    const fixture = await startSalesRetry(page);
    const checksBeforeReturn = fixture.sessionChecks.length;
    const list = page.getByRole('list', { name: '판매 경매' });
    const recovery = page.getByRole('button', { name: /취소 결과 다시 확인/ });
    await expect(list.getByRole('heading')).toHaveText(['이전 판매품']);
    await expect(recovery).toHaveAccessibleName('이전 판매품 취소 결과 다시 확인');
    if (memberId === '10') {
      await recovery.click();
      await expect(page.getByRole('dialog')).toBeVisible();
    }

    const refresh = Promise.withResolvers();
    fixture.holdRefresh = refresh.promise;
    try {
      await setTabVisible(page, false);
      fixture.memberId = memberId;
      await setTabVisible(page, true);
      await expect(list).toHaveCount(0);
      await expect(recovery).toHaveCount(0);
      await expect(page.getByRole('dialog')).toHaveCount(0);
      await expect(page.getByRole('button', { name: /더 보기|다시 시도/ })).toHaveCount(0);
      await expect(page.getByText('판매 경매를 불러오는 중입니다.')).toBeVisible();

      await page.clock.runFor(999);
      expect(fixture.sessionChecks).toHaveLength(checksBeforeReturn);
      expect(fixture.queries).toEqual([waitingQuery, nextQuery]);
      await page.clock.runFor(1);

      if (memberId === undefined) {
        await expect(page.getByRole('alert')).toHaveText('판매 경매를 보려면 로그인해 주세요.');
        const login = await page.getByRole('link', { name: '로그인', exact: true }).getAttribute('href');
        expect(new URL(login, page.url()).searchParams.get('returnTo')).toBe(salesPath + waitingQuery);
        expect(fixture.queries).toEqual([waitingQuery, nextQuery]);
        expect(fixture.sessionChecks.slice(checksBeforeReturn)).toEqual([undefined]);
      } else {
        await expect.poll(() => fixture.queries).toEqual([waitingQuery, nextQuery, waitingQuery]);
        await expect(list).toHaveCount(0);
        await expect(recovery).toHaveCount(0);
        refresh.resolve();
        await expect(list.getByRole('heading')).toHaveText([itemName]);
        await expect(recovery).toHaveAccessibleName(`${itemName} 취소 결과 다시 확인`);
        expect(fixture.sessionChecks.slice(checksBeforeReturn)).toEqual([memberId, memberId]);
        expect(fixture.queries).toEqual([waitingQuery, nextQuery, waitingQuery]);
      }
      expect(fixture.cancelPosts).toEqual([]);

      if (memberId === '10') {
        await recovery.click();
        const confirmation = page.getByRole('dialog').getByRole('button', { name: '다시 확인', exact: true });
        await expect(confirmation).toBeDisabled();
        await page.clock.runFor(1_000);
        await expect(confirmation).toBeEnabled();
        expect(fixture.cancelPosts).toEqual([]);
        await confirmation.click();
        await expect(page.getByText('판매 경매를 취소했습니다.')).toBeVisible();
        expect(fixture.cancelPosts).toEqual([['POST', '/auctions/7/cancel']]);
      }
    } finally {
      refresh.resolve();
    }
  });
}

test('다음 페이지 뒤 세션 확인도 실패하면 해당 페이지의 Retry-After를 지킨다', async ({ page }) => {
  const fixture = await startSalesRetry(page, { failPostPageSession: true });
  const checksBeforeReturn = fixture.sessionChecks.length;
  await expect(page.getByRole('list', { name: '판매 경매' })).toHaveCount(0);
  await setTabVisible(page, false);
  await setTabVisible(page, true);
  await page.clock.runFor(999);
  expect(fixture.sessionChecks).toHaveLength(checksBeforeReturn);
  expect(fixture.queries).toEqual([waitingQuery, nextQuery]);
  await page.clock.runFor(1);
  await expect(page.getByRole('link', { name: '갱신된 판매품' })).toBeVisible();
  expect(fixture.queries).toEqual([waitingQuery, nextQuery, waitingQuery]);
});

test('503 직후 세션 응답을 기다리는 중 복귀해도 원래 대기 시각을 지킨다', async ({ page }) => {
  const postPageSession = Promise.withResolvers();
  try {
    const fixture = await startSalesRetry(page, { holdPostPageSession: postPageSession.promise });
    const checksBeforeReturn = fixture.sessionChecks.length;
    await setTabVisible(page, false);
    await page.clock.runFor(400);
    await setTabVisible(page, true);
    await expect(page.getByRole('list', { name: '판매 경매' })).toHaveCount(0);
    await expect(page.getByRole('button', { name: /취소 결과 다시 확인/ })).toHaveCount(0);
    await page.clock.runFor(599);
    expect(fixture.sessionChecks).toHaveLength(checksBeforeReturn);
    expect(fixture.queries).toEqual([waitingQuery, nextQuery]);

    await page.clock.runFor(1);
    await expect(page.getByRole('link', { name: '갱신된 판매품' })).toBeVisible();
    postPageSession.resolve();
    expect(fixture.sessionChecks.slice(checksBeforeReturn)).toEqual(['10', '10']);
    expect(fixture.queries).toEqual([waitingQuery, nextQuery, waitingQuery]);
  } finally {
    postPageSession.resolve();
  }
});

test('예약 중 다시 숨겨지고 뒤로 가기 캐시에 들어가면 복원 뒤에만 한 번 조회한다', async ({ page }) => {
  const fixture = await startSalesRetry(page);
  const checksBeforeReturn = fixture.sessionChecks.length;
  await setTabVisible(page, false);
  await setTabVisible(page, true);
  await page.clock.runFor(500);
  await setTabVisible(page, false);
  await page.evaluate(() => window.dispatchEvent(new PageTransitionEvent('pagehide', { persisted: true })));
  await page.clock.runFor(500);
  expect(fixture.sessionChecks).toHaveLength(checksBeforeReturn);
  expect(fixture.queries).toEqual([waitingQuery, nextQuery]);
  await setTabVisible(page, true);
  await expect(page.getByText('판매 경매를 불러오는 중입니다.')).toBeVisible();
  expect(fixture.sessionChecks).toHaveLength(checksBeforeReturn);
  await page.evaluate(() => {
    window.dispatchEvent(new PageTransitionEvent('pageshow', { persisted: true }));
    document.dispatchEvent(new Event('visibilitychange'));
    window.dispatchEvent(new Event('focus'));
  });
  await expect(page.getByRole('link', { name: '갱신된 판매품' })).toBeVisible();
  expect(fixture.queries).toEqual([waitingQuery, nextQuery, waitingQuery]);
  expect(fixture.cancelPosts).toEqual([]);
});

test('다른 탭의 로그아웃은 이미 예약한 판매 조회를 해제한다', async ({ page }) => {
  const fixture = await startSalesRetry(page);
  const checksBeforeReturn = fixture.sessionChecks.length;
  await setTabVisible(page, false);
  await setTabVisible(page, true);
  await page.evaluate(() => {
    const channel = new BroadcastChannel('rpg-auction-session');
    channel.postMessage('logout');
    channel.close();
  });
  await expect(page.getByText('판매 경매를 보려면 로그인해 주세요.')).toBeVisible();
  await page.clock.runFor(1_000);
  expect(fixture.sessionChecks).toHaveLength(checksBeforeReturn);
  expect(fixture.queries).toEqual([waitingQuery, nextQuery]);
  expect(fixture.cancelPosts).toEqual([]);
});

test('복귀 첫 페이지가 다시 제한되면 화면을 가린 채 수동 재시도를 기다린다', async ({ page }) => {
  const fixture = await startSalesRetry(page);
  fixture.failRefresh = true;
  await setTabVisible(page, false);
  await setTabVisible(page, true);
  await page.clock.runFor(1_000);
  await expect(page.getByRole('alert')).toHaveText('판매 경매를 불러오지 못했습니다.');
  await expect(page.getByRole('list', { name: '판매 경매' })).toHaveCount(0);
  await expect(page.getByRole('button', { name: /취소 결과 다시 확인/ })).toHaveCount(0);
  const retry = page.getByRole('button', { name: '다시 시도', exact: true });
  await expect(retry).toBeDisabled();
  await page.clock.runFor(1_000);
  await expect(retry).toBeEnabled();
  expect(fixture.queries).toEqual([waitingQuery, nextQuery, waitingQuery]);
  fixture.failRefresh = false;
  await retry.click();
  await expect(page.getByRole('link', { name: '갱신된 판매품' })).toBeVisible();
  expect(fixture.queries).toEqual([waitingQuery, nextQuery, waitingQuery, waitingQuery]);
});
