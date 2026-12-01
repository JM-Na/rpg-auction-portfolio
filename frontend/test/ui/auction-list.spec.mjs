import { expect, test } from '@playwright/test';

const auctionPath = /\/auctions\?/;
const start = new Date(Date.now() + 3_600_000).toISOString();
const end = new Date(Date.now() + 7_200_000).toISOString();

function auction(auctionId, itemName, fields = {}) {
  return {
    auctionId, itemName, phase: 'BIDDING', startingBidGold: 300, highestBidGold: null,
    startsAt: start, endsAt: end, ...fields,
  };
}

function reply(route, items, nextCursor = null) {
  return route.fulfill({ json: { items, nextCursor } });
}

function listNames(page) {
  return page.getByRole('list', { name: '경매 결과' }).getByRole('heading', { level: 2 });
}

function filters(url) {
  return Object.fromEntries(new URL(url).searchParams);
}

async function pauseClock(page) {
  const now = Date.now();
  await page.clock.install({ time: new Date(now - 60_000) });
  await page.clock.pauseAt(new Date(now));
}

test('기본 목록은 BIDDING을 조회하고 표시 순서와 가격을 유지한다', async ({ page }) => {
  const firstPage = Promise.withResolvers();
  await page.route(auctionPath, async route => {
    expect(filters(route.request().url())).toEqual({ phase: 'BIDDING' });
    await firstPage.promise;
    await reply(route, [auction('10', '은빛 장검'), auction('2', '전투 방패', { highestBidGold: 1500 })]);
  });

  try {
    await page.goto('/market');
    await expect(page.getByRole('status')).toHaveText('경매 목록을 불러오는 중입니다.');
  } finally {
    firstPage.resolve();
  }
  const phasePicker = page.getByRole('combobox', { name: '경매 단계' });
  await expect(phasePicker).toHaveValue('BIDDING');
  expect(await phasePicker.locator('option').evaluateAll(options => options.map(option => option.value)))
    .toEqual(['WAITING', 'BIDDING', 'PENDING_SETTLEMENT', 'SOLD', 'UNSOLD', 'CANCELLED']);
  await expect(listNames(page)).toHaveText(['은빛 장검', '전투 방패']);
  await expect(page.getByRole('listitem').first().getByText('시작가', { exact: true })).toBeVisible();
  await expect(page.getByRole('listitem').first().getByText('300 Gold', { exact: true })).toBeVisible();
  await expect(page.getByRole('listitem').last().getByText('최고가', { exact: true })).toBeVisible();
  await expect(page.getByRole('listitem').last().getByText('1,500 Gold', { exact: true })).toBeVisible();
  await expect(page.locator('time').first()).toHaveAttribute('datetime', end);
  await expect(page.getByRole('button', { name: '더 보기' })).toHaveCount(0);
  const search = page.getByRole('button', { name: '검색' });
  await expect(search).toHaveCSS('background-color', 'rgb(98, 53, 39)');
  await expect(search).toHaveCSS('color', 'rgb(255, 240, 216)');

  await page.setViewportSize({ width: 375, height: 800 });
  expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(375);
});

test('검색 제출 전에는 조건을 유지하고 버튼 및 Enter 제출에서 커서를 초기화한다', async ({ page }) => {
  const requests = [];
  await page.route(auctionPath, async route => {
    const query = filters(route.request().url());
    requests.push(query);
    await reply(route, [auction('1', query.q || '기본 결과', { phase: query.phase })], 'next-page');
  });

  await page.goto('/market');
  await expect(listNames(page)).toHaveText(['기본 결과']);
  const search = page.getByRole('searchbox', { name: '아이템 이름' });
  await search.fill('  Sword  of Dawn  ');
  await expect(listNames(page)).toHaveText(['기본 결과']);
  expect(requests.every(query => query.q === undefined)).toBe(true);
  expect(filters(page.url())).toEqual({});

  await page.getByRole('button', { name: '검색', exact: true }).click();
  await expect(listNames(page)).toHaveText(['Sword  of Dawn']);
  expect(filters(page.url())).toEqual({ phase: 'BIDDING', q: 'Sword  of Dawn' });
  expect(requests.at(-1)).toEqual({ phase: 'BIDDING', q: 'Sword  of Dawn' });

  await page.getByRole('combobox').selectOption('WAITING');
  await expect(page.locator('time')).toHaveAttribute('datetime', start);
  expect(requests.at(-1)).toEqual({ phase: 'WAITING', q: 'Sword  of Dawn' });
  expect(filters(page.url())).toEqual({ phase: 'WAITING', q: 'Sword  of Dawn' });

  await search.fill('   ');
  await search.press('Enter');
  await expect(listNames(page)).toHaveText(['기본 결과']);
  expect(filters(page.url())).toEqual({ phase: 'WAITING' });
  expect(requests.at(-1)).toEqual({ phase: 'WAITING' });

  await page.getByRole('button', { name: '조건 초기화' }).press('Enter');
  await expect(page.getByRole('combobox')).toHaveValue('BIDDING');
  await expect(page.locator('time')).toHaveAttribute('datetime', end);
  expect(requests.at(-1)).toEqual({ phase: 'BIDDING' });
});

test('강화·옵션을 적용하고 같은 반복 옵션으로 더 본 뒤 기본 첫 페이지로 초기화한다', async ({ page }) => {
  const requests = [];
  await page.route(auctionPath, route => {
    const query = new URL(route.request().url()).searchParams;
    requests.push(query);
    if (!query.has('option')) return reply(route, [auction('1', '기본 연습검', {
      itemSpec: { enhancementLevel: 0, optionCount: 0 },
    })]);
    return query.has('cursor')
      ? reply(route, [auction('3', '두 번째 장검', { itemSpec: { enhancementLevel: 5, optionCount: 2 } })])
      : reply(route, [auction('2', '첫 번째 장검', { itemSpec: { enhancementLevel: 4, optionCount: 2 } })], 'spec-page');
  });

  await page.goto('/market?q=%EA%B2%80&phase=WAITING');
  await expect(page.getByText('강화 +0', { exact: true })).toBeVisible();
  await expect(page.getByRole('list', { name: '경매 결과' }).getByText('옵션 없음', { exact: true })).toBeVisible();
  await page.getByText('강화·옵션 필터', { exact: true }).click();
  await page.getByLabel('최소 강화').fill('04');
  await page.getByLabel('최대 강화').fill('5');
  await page.getByLabel('옵션 유무').selectOption('true');
  await page.getByLabel('공격력 최소값 (점)').fill('010');
  await page.getByLabel('치명타 확률 최소값 (bp)').fill('250');
  await expect(listNames(page)).toHaveText(['기본 연습검']);
  expect(requests.every(query => !query.has('minEnhancement'))).toBe(true);
  await page.getByRole('button', { name: '필터 적용' }).click();

  const options = ['ATTACK_POWER:10', 'CRITICAL_RATE:250'];
  const applied = new URLSearchParams({ phase: 'WAITING', q: '검', minEnhancement: '4', maxEnhancement: '5',
    hasOptions: 'true' });
  for (const option of options) applied.append('option', option);
  await expect(listNames(page)).toHaveText(['첫 번째 장검']);
  await expect(page.getByText('강화 +4')).toBeVisible();
  await expect(page.getByText('옵션 2개')).toBeVisible();
  expect(requests.at(-1).toString()).toBe(applied.toString());
  expect(new URL(page.url()).searchParams.toString()).toBe(applied.toString());

  // 편집 중인 수치와 무관하게 더 보기는 마지막으로 적용한 조건으로 조회한다.
  await page.getByLabel('최소 강화').fill('11');
  await page.getByRole('button', { name: '더 보기' }).click();
  await expect(listNames(page)).toHaveText(['첫 번째 장검', '두 번째 장검']);
  expect(requests.at(-1).toString()).toBe(applied.toString() + '&cursor=spec-page');
  expect(new URL(page.url()).searchParams.has('cursor')).toBe(false);

  await page.getByRole('button', { name: '조건 초기화' }).click();
  await expect(listNames(page)).toHaveText(['기본 연습검']);
  expect(requests.at(-1).toString()).toBe('phase=BIDDING');
  expect(new URL(page.url()).searchParams.toString()).toBe('phase=BIDDING');
  const advanced = page.locator('details.market-spec-filters');
  await expect(advanced).not.toHaveAttribute('open');
  await advanced.locator('summary').click();
  await expect(page.getByLabel('최소 강화')).toHaveValue('');
  await expect(page.getByLabel('최대 강화')).toHaveValue('');
  await expect(page.getByLabel('옵션 유무')).toHaveValue('');
  await expect(page.getByLabel('공격력 최소값 (점)')).toHaveValue('');
  await expect(page.getByLabel('치명타 확률 최소값 (bp)')).toHaveValue('');

  await page.goBack();
  await expect(listNames(page)).toHaveText(['첫 번째 장검']);
  await expect(page.getByLabel('최소 강화')).toHaveValue('4');
  await expect(page.getByLabel('치명타 확률 최소값 (bp)')).toHaveValue('250');
  expect(requests.at(-1).toString()).toBe(applied.toString());
});

test('범위와 옵션 최소값을 검증하고 옵션 없음으로 바꾸면 개별 옵션을 제외한다', async ({ page }) => {
  await page.setViewportSize({ width: 320, height: 800 });
  const requests = [];
  await page.route(auctionPath, route => {
    requests.push(new URL(route.request().url()).searchParams);
    return reply(route, []);
  });
  await page.goto('/market');
  await expect(page.getByText('현재 입찰할 수 있는 경매가 없습니다.')).toBeVisible();
  await page.getByText('강화·옵션 필터', { exact: true }).click();
  const low = page.getByLabel('최소 강화');
  const high = page.getByLabel('최대 강화');
  const attack = page.getByLabel('공격력 최소값 (점)');
  await low.fill('16');
  const apply = page.getByRole('button', { name: '필터 적용' });
  await apply.click();
  await expect(low).toHaveAttribute('aria-invalid', 'true');
  await expect(page.getByRole('alert')).toHaveText('강화 단계는 0~15 사이의 정수로 입력해 주세요.');
  await low.fill('4');
  await high.fill('3');
  await apply.click();
  await expect(high).toHaveAttribute('aria-invalid', 'true');
  await high.fill('5');
  await attack.fill('1e3');
  await apply.click();
  await expect(attack).toHaveAttribute('aria-invalid', 'true');
  expect(requests.every(query => !query.has('minEnhancement'))).toBe(true);
  expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(320);

  await attack.fill('100');
  await page.getByLabel('치명타 확률 최소값 (bp)').fill('250');
  await page.getByLabel('옵션 유무').selectOption('false');
  await expect(attack).toBeDisabled();
  await expect(attack).toHaveValue('');
  await expect(page.getByLabel('치명타 확률 최소값 (bp)')).toBeDisabled();
  await apply.click();
  await expect(page.getByText('조건에 맞는 경매가 없습니다.')).toBeVisible();
  expect(requests.at(-1).toString()).toBe('phase=BIDDING&minEnhancement=4&maxEnhancement=5&hasOptions=false');
});

test('공유 URL, 새로고침, 뒤로·앞으로 가기에서 첫 페이지를 복원한다', async ({ page }) => {
  const requests = [];
  await page.route(auctionPath, async route => {
    const query = filters(route.request().url());
    requests.push(query);
    const item = auction(query.cursor ? '2' : '1', query.cursor ? '이어지는 결과' : query.phase, { phase: query.phase });
    await reply(route, [item], query.cursor ? null : 'cursor-2');
  });

  await page.goto('/market?q=%EA%B2%80&phase=PENDING_SETTLEMENT');
  await expect(page.getByRole('searchbox')).toHaveValue('검');
  await expect(listNames(page)).toHaveText(['PENDING_SETTLEMENT']);
  await expect(page.locator('time')).toHaveAttribute('datetime', end);
  await page.getByRole('button', { name: '더 보기' }).click();
  await expect(listNames(page)).toHaveText(['PENDING_SETTLEMENT', '이어지는 결과']);
  expect(requests.at(-1)).toEqual({ phase: 'PENDING_SETTLEMENT', q: '검', cursor: 'cursor-2' });
  expect(filters(page.url())).toEqual({ q: '검', phase: 'PENDING_SETTLEMENT' });

  await page.reload();
  await expect(listNames(page)).toHaveText(['PENDING_SETTLEMENT']);
  expect(requests.at(-1)).toEqual({ phase: 'PENDING_SETTLEMENT', q: '검' });
  await page.getByRole('combobox').selectOption('CANCELLED');
  await expect(listNames(page)).toHaveText(['CANCELLED']);
  await page.goBack();
  await expect(listNames(page)).toHaveText(['PENDING_SETTLEMENT']);
  expect(requests.at(-1)).toEqual({ phase: 'PENDING_SETTLEMENT', q: '검' });
  await page.goForward();
  await expect(listNames(page)).toHaveText(['CANCELLED']);
  expect(requests.at(-1)).toEqual({ phase: 'CANCELLED', q: '검' });
});

test('다음 페이지 실패 후 같은 커서로 재시도하고 결과를 한 번만 추가한다', async ({ page }) => {
  await pauseClock(page);
  const nextPage = Promise.withResolvers();
  const nextRequests = [];
  await page.route(auctionPath, async route => {
    const query = filters(route.request().url());
    if (!query.cursor) return reply(route, [auction('1', '첫 번째')], 'page|2');
    nextRequests.push(query);
    if (nextRequests.length === 1) return route.fulfill({ status: 503, headers: { 'Retry-After': '1' } });
    await nextPage.promise;
    return reply(route, [auction('2', '두 번째'), auction('3', '세 번째')]);
  });

  await page.goto('/market?q=검');
  await page.getByRole('button', { name: '더 보기' }).click();
  await expect(page.getByRole('alert')).toHaveText('다음 경매를 불러오지 못했습니다.');
  await expect(listNames(page)).toHaveText(['첫 번째']);
  const retry = page.getByRole('button', { name: '다시 시도', exact: true });
  try {
    await expect(retry).toBeDisabled();
    await page.clock.runFor(999);
    await expect(retry).toBeDisabled();
    await expect(listNames(page)).toHaveText(['첫 번째']);
    expect(nextRequests).toHaveLength(1);

    await page.clock.runFor(1);
    await expect(retry).toBeEnabled();
    expect(nextRequests).toHaveLength(1);
    await retry.click();
    await expect(page.getByRole('button', { name: '불러오는 중' })).toBeDisabled();
    await expect(listNames(page)).toHaveText(['첫 번째']);
  } finally {
    nextPage.resolve();
  }
  await expect(listNames(page)).toHaveText(['첫 번째', '두 번째', '세 번째']);
  await expect(page.getByRole('button', { name: '더 보기' })).toHaveCount(0);
  expect(nextRequests).toEqual([
    { phase: 'BIDDING', q: '검', cursor: 'page|2' },
    { phase: 'BIDDING', q: '검', cursor: 'page|2' },
  ]);
});

test('서버에서 같은 검색은 재시도 대기와 더 보기 커서를 공유한다', async ({ page }) => {
  await pauseClock(page);
  const requests = [];
  let nextAttempts = 0;
  await page.route(auctionPath, route => {
    const query = filters(route.request().url());
    requests.push(query);
    if (!query.cursor) return reply(route, [auction('1', '첫 번째 연습검')], 'spec-cursor');
    if (++nextAttempts === 1) return route.fulfill({ status: 503, headers: { 'Retry-After': '1' } });
    return reply(route, [auction('2', '두 번째 연습검')]);
  });

  await page.goto('/market?q=Iron&option=ATTACK_POWER%3A10');
  await page.getByRole('button', { name: '더 보기' }).click();
  const retry = page.getByRole('button', { name: '다시 시도', exact: true });
  await expect(retry).toBeDisabled();
  const failedRequestCount = requests.length;

  const availability = page.getByLabel('옵션 유무');
  const apply = page.getByRole('button', { name: '필터 적용' });
  for (const choice of ['true', '']) {
    await availability.selectOption(choice);
    await apply.click();
    expect(filters(page.url()).hasOptions).toBe(choice || undefined);
    await expect(listNames(page)).toHaveText(['첫 번째 연습검']);
    await expect(retry).toBeDisabled();
    expect(requests).toHaveLength(failedRequestCount);
  }
  const name = page.getByRole('searchbox', { name: '아이템 이름' });
  await name.fill('iron');
  await name.press('Enter');
  expect(filters(page.url()).q).toBe('iron');
  await page.clock.runFor(999);
  await expect(retry).toBeDisabled();
  expect(requests).toHaveLength(failedRequestCount);

  await page.clock.runFor(1);
  await expect(retry).toBeEnabled();
  await retry.click();
  await expect(listNames(page)).toHaveText(['첫 번째 연습검', '두 번째 연습검']);
  expect(requests.slice(failedRequestCount)).toEqual([
    { phase: 'BIDDING', q: 'iron', option: 'ATTACK_POWER:10', cursor: 'spec-cursor' },
  ]);
});

test('거절된 커서에서 적용된 조건의 첫 페이지로 돌아간다', async ({ page }) => {
  const requests = [];
  let firstPageCount = 0;
  await page.route(auctionPath, async route => {
    const query = filters(route.request().url());
    requests.push(query);
    if (query.cursor) {
      return route.fulfill({ status: 400, json: { errors: [{ field: 'cursor', code: 'INVALID_CURSOR' }] } });
    }
    firstPageCount += 1;
    return reply(route, [auction('1', `조회 ${firstPageCount}`, { phase: query.phase })], 'expired');
  });

  await page.goto('/market?q=검&phase=WAITING');
  await page.getByRole('button', { name: '더 보기' }).click();
  await expect(page.getByRole('alert')).toHaveText('이 페이지를 이어 볼 수 없습니다.');
  const oldResults = await listNames(page).allTextContents();
  const expectedFirstPage = firstPageCount + 1;
  await page.getByRole('button', { name: '첫 페이지부터 다시 조회' }).click();
  await expect(listNames(page)).toHaveText([`조회 ${expectedFirstPage}`]);
  expect(await listNames(page).allTextContents()).not.toEqual(oldResults);
  expect(requests.at(-1)).toEqual({ phase: 'WAITING', q: '검' });
});

test('조건 변경 이후 늦게 도착한 이전 페이지를 반영하지 않는다', async ({ page }) => {
  const nextPage = Promise.withResolvers();
  await page.addInitScript(() => {
    const originalFetch = window.fetch;
    // 전송이 이미 진행되어 취소 신호와 무관하게 응답이 도착하는 경우를 재현한다.
    window.fetch = (resource, options) => originalFetch(resource, { ...options, signal: undefined });
  });
  await page.route(auctionPath, async route => {
    const query = filters(route.request().url());
    if (query.cursor) {
      await nextPage.promise;
      return reply(route, [auction('2', '지난 페이지')]);
    }
    return query.minEnhancement === undefined
      ? reply(route, [auction('1', '이전 조건')], 'old-cursor')
      : reply(route, [auction('3', '현재 조건')]);
  });

  await page.goto('/market');
  const request = page.waitForRequest(req => filters(req.url()).cursor === 'old-cursor');
  const response = page.waitForResponse(res => filters(res.url()).cursor === 'old-cursor');
  try {
    await page.getByRole('button', { name: '더 보기' }).click();
    await request;
    await page.getByText('강화·옵션 필터', { exact: true }).click();
    await page.getByLabel('최소 강화').fill('4');
    await page.getByRole('button', { name: '필터 적용' }).click();
    await expect(listNames(page)).toHaveText(['현재 조건']);
  } finally {
    nextPage.resolve();
  }
  await (await response).finished();
  await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
  await expect(listNames(page)).toHaveText(['현재 조건']);
});

test('필터 변경 뒤 도착한 이전 503은 새 목록의 오류나 대기 상태로 반영하지 않는다', async ({ page }) => {
  const oldPage = Promise.withResolvers();
  await page.addInitScript(() => {
    const originalFetch = window.fetch;
    window.fetch = (resource, options) => originalFetch(resource, { ...options, signal: undefined });
  });
  await page.route(auctionPath, async route => {
    const query = filters(route.request().url());
    if (query.cursor === 'old-cursor') {
      await oldPage.promise;
      return route.fulfill({ status: 503, headers: { 'Retry-After': '1' } });
    }
    if (query.phase === 'BIDDING') return reply(route, [auction('1', '이전 조건')], 'old-cursor');
    if (query.cursor === 'new-cursor') return reply(route, [auction('3', '현재 조건의 다음 경매', { phase: 'WAITING' })]);
    return reply(route, [auction('2', '현재 조건', { phase: 'WAITING' })], 'new-cursor');
  });

  await page.goto('/market?q=검');
  const request = page.waitForRequest(req => filters(req.url()).cursor === 'old-cursor');
  const response = page.waitForResponse(res => filters(res.url()).cursor === 'old-cursor');
  const more = page.getByRole('button', { name: '더 보기', exact: true });
  try {
    await more.click();
    await request;
    await page.getByRole('combobox').selectOption('WAITING');
    await expect(listNames(page)).toHaveText(['현재 조건']);
  } finally {
    oldPage.resolve();
  }
  await (await response).finished();
  await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
  await expect(listNames(page)).toHaveText(['현재 조건']);
  await expect(page.getByRole('alert')).toHaveCount(0);
  await expect(more).toBeEnabled();
  await more.click();
  await expect(listNames(page)).toHaveText(['현재 조건', '현재 조건의 다음 경매']);
});

test('첫 조회의 503 Retry-After 동안 같은 필터 요청을 막고 사용자가 재시도할 수 있게 한다', async ({ page }) => {
  await pauseClock(page);
  const requests = [];
  let unavailable = true;
  await page.route(auctionPath, route => {
    requests.push(filters(route.request().url()));
    return unavailable
      ? route.fulfill({ status: 503, headers: { 'Retry-After': '1' } })
      : reply(route, [auction('1', '복구된 경매', { phase: 'WAITING' })]);
  });

  await page.goto('/market?q=검&phase=WAITING');
  await expect(page.getByRole('alert')).toHaveText('경매 목록을 불러오지 못했습니다.');
  const initialRequests = requests.length;
  expect(requests).toEqual(Array.from({ length: initialRequests }, () => ({ phase: 'WAITING', q: '검' })));
  const retry = page.getByRole('button', { name: '다시 시도', exact: true });
  await expect(retry).toBeDisabled();
  await page.evaluate(() => window.dispatchEvent(new PageTransitionEvent('pageshow', { persisted: true })));
  await page.clock.runFor(999);
  await expect(retry).toBeDisabled();
  expect(requests).toHaveLength(initialRequests);

  await page.clock.runFor(1);
  await expect(retry).toBeEnabled();
  expect(requests).toHaveLength(initialRequests);
  unavailable = false;
  await retry.click();
  await expect(listNames(page)).toHaveText(['복구된 경매']);
  expect(requests.slice(initialRequests)).toEqual([{ phase: 'WAITING', q: '검' }]);
});

test('재시도 대기 중 필터를 바꾸면 새 조건의 첫 페이지를 조회한다', async ({ page }) => {
  await pauseClock(page);
  const requests = [];
  await page.route(auctionPath, route => {
    const query = filters(route.request().url());
    requests.push(query);
    if (query.cursor === 'old-cursor') return route.fulfill({ status: 503, headers: { 'Retry-After': '1' } });
    return query.phase === 'BIDDING'
      ? reply(route, [auction('1', '이전 조건')], 'old-cursor')
      : reply(route, [auction('2', '새 필터 결과', { phase: 'SOLD' })]);
  });

  await page.goto('/market?q=검');
  await expect(listNames(page)).toHaveText(['이전 조건']);
  const firstPageRequests = requests.length;
  await page.getByRole('button', { name: '더 보기' }).click();
  await expect(page.getByRole('button', { name: '다시 시도' })).toBeDisabled();
  await expect(listNames(page)).toHaveText(['이전 조건']);

  await page.getByRole('combobox').selectOption('SOLD');
  await expect(listNames(page)).toHaveText(['새 필터 결과']);
  await page.clock.runFor(1_000);
  await expect(page.getByRole('alert')).toHaveCount(0);
  expect(requests.slice(firstPageRequests)).toEqual([
    { phase: 'BIDDING', q: '검', cursor: 'old-cursor' },
    { phase: 'SOLD', q: '검' },
  ]);
});

test('다른 필터를 거쳐 돌아와도 원래 조건의 Retry-After를 지킨다', async ({ page }) => {
  await pauseClock(page);
  const biddingRequests = [];
  let unavailable = true;
  await page.route(auctionPath, route => {
    const query = filters(route.request().url());
    if (query.phase === 'WAITING') {
      return reply(route, [auction('1', '새 필터 결과', { phase: 'WAITING' })]);
    }
    biddingRequests.push(query);
    return unavailable
      ? route.fulfill({ status: 503, headers: { 'Retry-After': '1' } })
      : reply(route, [auction('2', '복구된 경매')]);
  });

  await page.goto('/market?q=iron');
  const retry = page.getByRole('button', { name: '다시 시도', exact: true });
  const phase = page.getByRole('combobox', { name: '경매 단계' });
  await expect(retry).toBeDisabled();
  const initialRequests = biddingRequests.length;

  await page.clock.runFor(300);
  await phase.selectOption('WAITING');
  await expect(listNames(page)).toHaveText(['새 필터 결과']);

  await page.clock.runFor(300);
  const waitingNotice = page.getByText('잠시 후 다시 시도할 수 있습니다.', { exact: true });
  await phase.selectOption('BIDDING');
  await expect(waitingNotice).toBeVisible();
  await expect(retry).toBeDisabled();
  expect(biddingRequests).toHaveLength(initialRequests);
  await page.clock.runFor(399);
  await expect(retry).toBeDisabled();
  expect(biddingRequests).toHaveLength(initialRequests);

  await page.clock.runFor(1);
  await expect(retry).toBeEnabled();
  expect(biddingRequests).toHaveLength(initialRequests);
  unavailable = false;
  await retry.click();
  await expect(listNames(page)).toHaveText(['복구된 경매']);
  expect(biddingRequests.slice(initialRequests)).toEqual([{ phase: 'BIDDING', q: 'iron' }]);
});

test('첫 조회 오류를 재시도하고 기본·필터 빈 목록 안내를 표시한다', async ({ page }) => {
  let unavailable = true;
  await page.route(auctionPath, route => unavailable ? route.fulfill({ status: 503 }) : reply(route, []));

  await page.goto('/market');
  await expect(page.getByRole('alert')).toHaveText('경매 목록을 불러오지 못했습니다.');
  unavailable = false;
  await page.getByRole('button', { name: '다시 시도' }).click();
  await expect(page.getByRole('status')).toHaveText('현재 입찰할 수 있는 경매가 없습니다.');
  await expect(page.getByRole('button', { name: '새로고침' })).toBeVisible();
  await page.getByRole('combobox').selectOption('SOLD');
  await expect(page.getByRole('status')).toHaveText('조건에 맞는 경매가 없습니다.');
  await expect(page.getByRole('button', { name: '조건 초기화' })).toBeVisible();
});
