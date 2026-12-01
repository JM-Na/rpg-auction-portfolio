import { expect, test } from '@playwright/test';

test.beforeEach(async ({ page }) => {
  await page.route('**/me/wallet', route => route.fulfill({ status: 401, json: { code: 'AUTH_REQUIRED' } }));
});

const id = '9223372036854775807';
const detailPath = `/market/${id}`;
const apiPath = `/auctions/${id}`;
const clockStart = new Date('2026-11-24T10:00:00Z');
const startsAt = '2026-11-24T10:05:00Z';
const endsAt = '2026-11-24T22:05:00Z';
const finalizedAt = '2026-11-24T22:05:02Z';

function auction(overrides = {}) {
  return {
    auctionId: id, itemId: '2', itemName: '새벽길 연습검', phase: 'WAITING',
    startingBidGold: 300, highestBidGold: null,
    listedAt: '2026-11-24T10:00:00Z', startsAt, endsAt, finalizedAt: null,
    itemSpec: { enhancementLevel: 0, optionCount: 0, options: [] }, ...overrides,
  };
}

function fact(page, name) {
  return page.locator('dt').getByText(name, { exact: true }).locator('..').locator('dd');
}

async function openAt(page, path = detailPath) {
  // 페이지 로딩 시간과 무관하게 브라우저 시간을 정해진 시각에 멈춘다.
  await page.clock.install({ time: new Date(clockStart.getTime() - 60_000) });
  await page.clock.pauseAt(clockStart);
  await page.goto(path);
}

test('목록 두 번째 페이지의 상세로 이동하고 같은 조건의 첫 페이지로 돌아온다', async ({ page }) => {
  const applied = new URLSearchParams({ phase: 'WAITING', q: '연습검', minEnhancement: '4', maxEnhancement: '8' });
  applied.append('option', 'ATTACK_POWER:10');
  applied.append('option', 'CRITICAL_RATE:250');
  const matching = auction({ itemSpec: { enhancementLevel: 4, optionCount: 2, options: [
    { code: 'ATTACK_POWER', name: '공격력', unit: 'POINTS', value: 10 },
    { code: 'CRITICAL_RATE', name: '치명타 확률', unit: 'BASIS_POINTS', value: 251 },
  ] } });
  const listRequests = [];
  await page.route(/\/auctions\?/, route => {
    const query = new URL(route.request().url()).searchParams;
    listRequests.push(query);
    const item = query.has('cursor') ? matching : { ...matching, auctionId: '1', itemName: '첫 페이지 연습검' };
    return route.fulfill({ json: { items: [item], nextCursor: query.has('cursor') ? null : 'page-2' } });
  });
  const detailRequests = [];
  await page.route('**/auctions/*', route => {
    const url = new URL(route.request().url());
    detailRequests.push(url.pathname + url.search);
    return route.fulfill({ json: matching });
  });

  await openAt(page, `/market?${applied}`);
  await page.getByRole('button', { name: '더 보기' }).click();
  expect(listRequests.at(-1).toString()).toBe(applied.toString() + '&cursor=page-2');
  await page.getByRole('searchbox').fill('아직 제출하지 않은 검색어');
  await page.getByLabel('최소 강화').fill('8');
  await page.getByRole('link', { name: '새벽길 연습검' }).click();
  await expect(page.getByRole('heading', { name: '새벽길 연습검' })).toBeVisible();
  expect(new URL(page.url()).pathname).toBe(detailPath);
  expect(new URL(page.url()).searchParams.toString()).toBe(applied.toString());
  await expect(fact(page, '강화 단계')).toHaveText('+4');
  await expect(fact(page, '공격력')).toHaveText('10점');
  await expect(fact(page, '치명타 확률')).toHaveText('2.51%');

  await page.reload();
  await expect(page.getByRole('heading', { name: '새벽길 연습검' })).toBeVisible();
  expect(detailRequests.length).toBeGreaterThanOrEqual(2);
  expect(new Set(detailRequests)).toEqual(new Set([apiPath]));

  await page.getByRole('link', { name: '목록으로' }).click();
  await expect(page.getByRole('heading', { name: '첫 페이지 연습검' })).toBeVisible();
  await expect(page.getByRole('link', { name: '새벽길 연습검' })).toHaveCount(0);
  await expect(page.getByRole('combobox', { name: '경매 단계' })).toHaveValue('WAITING');
  await expect(page.getByRole('searchbox')).toHaveValue('연습검');
  await expect(page.getByLabel('최소 강화')).toHaveValue('4');
  await expect(page.getByLabel('치명타 확률 최소값 (bp)')).toHaveValue('250');
  expect(listRequests.at(-1).toString()).toBe(applied.toString());

  await page.getByRole('button', { name: '더 보기' }).click();
  await page.getByRole('link', { name: '새벽길 연습검' }).click();
  await expect(page.getByRole('heading', { name: '새벽길 연습검' })).toBeVisible();
  await page.goBack();
  await expect(page.getByRole('link', { name: '새벽길 연습검' })).toHaveCount(0);
  await expect(page.getByRole('heading', { name: '첫 페이지 연습검' })).toBeVisible();
  expect(listRequests.at(-1).toString()).toBe(applied.toString());
});

const phaseCases = [
  { phase: 'WAITING', label: '입찰 시작 전' },
  { phase: 'BIDDING', label: '입찰 진행 중', highestBidGold: 1500 },
  { phase: 'PENDING_SETTLEMENT', label: '정산 중', highestBidGold: 1500 },
  { phase: 'SOLD', label: '낙찰 완료', highestBidGold: 1500, finalizedAt },
  { phase: 'UNSOLD', label: '유찰', finalizedAt },
  { phase: 'CANCELLED', label: '취소', finalizedAt: '2026-11-24T10:02:00Z' },
];

for (const { label, ...fields } of phaseCases) {
  test(`상세에서 ${fields.phase}에 맞는 가격과 시각을 표시한다`, async ({ page }) => {
    const item = auction(fields);
    await page.route(`**${apiPath}`, route => route.fulfill({ json: item }));
    await openAt(page);

    await expect(page.getByRole('heading', { name: item.itemName })).toBeVisible();
    await expect(page.getByRole('link', { name: '목록으로' })).toHaveAttribute('href', '/market');
    await expect(fact(page, '경매 단계')).toHaveText(label);
    await expect(fact(page, '시작가')).toHaveText('300 Gold');
    await expect(fact(page, '강화 단계')).toHaveText('+0');
    await expect(fact(page, '옵션')).toHaveText('옵션 없음');
    await expect(fact(page, fields.phase === 'SOLD' ? '낙찰가' : '최고가'))
      .toHaveText(item.highestBidGold === null ? '아직 입찰 없음' : '1,500 Gold');
    await expect(fact(page, '등록 시각').locator('time')).toHaveAttribute('datetime', item.listedAt);
    await expect(fact(page, '입찰 시작 시각').locator('time')).toHaveAttribute('datetime', item.startsAt);
    await expect(fact(page, '마감 시각').locator('time')).toHaveAttribute('datetime', item.endsAt);
    const settlement = fact(page, '정산 확정 시각').locator('time');
    const cancellation = fact(page, '취소 확정 시각').locator('time');
    if (fields.phase === 'CANCELLED') await expect(cancellation).toHaveAttribute('datetime', item.finalizedAt);
    else await expect(cancellation).toHaveCount(0);
    if (fields.phase === 'SOLD' || fields.phase === 'UNSOLD') {
      await expect(settlement).toHaveAttribute('datetime', item.finalizedAt);
    } else {
      await expect(settlement).toHaveCount(0);
    }
    if (fields.phase === 'BIDDING') await expect(fact(page, '마감까지 남은 시간')).toHaveText(/남음$/);
    else await expect(fact(page, '마감까지 남은 시간')).toHaveCount(0);
    await expect(page.getByRole('button', { name: '상태 새로고침' }))
      .toHaveCount(fields.phase === 'PENDING_SETTLEMENT' ? 1 : 0);
  });
}

test('시작·마감 시각에 재조회하고 정산 중에는 직접 갱신한다', async ({ page }) => {
  const shortStart = '2026-11-24T10:00:05Z';
  const shortEnd = '2026-11-24T10:00:10Z';
  let phase = 'WAITING';
  let requests = 0;
  await page.route(`**${apiPath}`, route => {
    requests += 1;
    return route.fulfill({ json: auction({ phase, startsAt: shortStart, endsAt: shortEnd,
      highestBidGold: phase === 'SOLD' ? 1500 : null, finalizedAt: phase === 'SOLD' ? finalizedAt : null }) });
  });
  await openAt(page);
  await expect(fact(page, '경매 단계')).toHaveText('입찰 시작 전');
  const initialRequests = requests;
  await page.clock.runFor(4_999);
  expect(requests).toBe(initialRequests);

  phase = 'BIDDING';
  await page.clock.runFor(1);
  await expect(fact(page, '경매 단계')).toHaveText('입찰 진행 중');
  await expect(fact(page, '마감까지 남은 시간')).toHaveText('1분 남음');
  expect(requests).toBe(initialRequests + 1);
  await page.clock.runFor(4_999);
  expect(requests).toBe(initialRequests + 1);

  phase = 'PENDING_SETTLEMENT';
  await page.clock.runFor(1);
  await expect(fact(page, '경매 단계')).toHaveText('정산 중');
  expect(requests).toBe(initialRequests + 2);

  phase = 'SOLD';
  await page.getByRole('button', { name: '상태 새로고침' }).click();
  await expect(fact(page, '경매 단계')).toHaveText('낙찰 완료');
  await expect(fact(page, '낙찰가')).toHaveText('1,500 Gold');
  expect(requests).toBe(initialRequests + 3);
});

test('시작 시각 재조회에서 같은 단계가 오면 해당 단계와 수동 갱신을 유지한다', async ({ page }) => {
  let requests = 0;
  const shortStart = '2026-11-24T10:00:05Z';
  await page.route(`**${apiPath}`, route => {
    requests += 1;
    return route.fulfill({ json: auction({ startsAt: shortStart }) });
  });
  await openAt(page);
  await expect(fact(page, '경매 단계')).toHaveText('입찰 시작 전');
  const requestsBeforeStart = requests;
  await page.clock.runFor(5_000);
  await expect.poll(() => requests).toBe(requestsBeforeStart + 1);
  await expect(page.getByRole('button', { name: '상태 새로고침' })).toBeEnabled();
  await page.clock.runFor(20_000);
  expect(requests).toBe(requestsBeforeStart + 1);
  await expect(fact(page, '경매 단계')).toHaveText('입찰 시작 전');
});

test('잘못된 경매 번호에는 API를 호출하지 않고 없는 경매에서는 목록으로 돌아간다', async ({ page }) => {
  const requests = [];
  await page.route('**/auctions/*', route => {
    requests.push(new URL(route.request().url()).pathname);
    return route.fulfill({ status: 404, json: { code: 'AUCTION_NOT_FOUND', retryable: false } });
  });
  for (const invalidId of ['oops', '0', '9223372036854775808', '1%2F2']) {
    await page.goto(`/market/${invalidId}`);
    await expect(page.getByRole('alert')).toHaveText('잘못된 경매 번호입니다.');
  }
  expect(requests).toEqual([]);

  const list = page.waitForRequest(request => new URL(request.url()).pathname === '/auctions');
  await page.route(/\/auctions\?/, route => route.fulfill({ json: { items: [], nextCursor: null } }));
  await page.goto(detailPath);
  await expect(page.getByRole('alert')).toHaveText('해당 경매를 찾을 수 없습니다.');
  await expect(page.getByRole('button', { name: '다시 시도' })).toHaveCount(0);
  await page.getByRole('link', { name: '목록으로' }).click();
  expect(new URL((await list).url()).search).toBe('?phase=BIDDING');
  await expect(page.getByRole('heading', { name: '경매 목록' })).toBeVisible();
});

test('첫 조회 로딩을 표시하고 503 이후 같은 상세를 다시 요청한다', async ({ page }) => {
  let unavailable = true;
  const firstResponse = Promise.withResolvers();
  await page.route(`**${apiPath}`, async route => {
    if (!unavailable) return route.fulfill({ json: auction({ phase: 'UNSOLD', finalizedAt }) });
    await firstResponse.promise;
    return route.fulfill({ status: 503,
      headers: { 'Retry-After': '1', 'Content-Type': 'application/problem+json' },
      json: { code: 'AUCTION_QUERY_PROCESSING_TIMEOUT', retryable: true } });
  });

  try {
    await page.goto(detailPath);
    await expect(page.getByRole('status')).toHaveText('경매 상세를 불러오는 중입니다.');
  } finally {
    firstResponse.resolve();
  }
  await expect(page.getByRole('alert')).toHaveText('경매 상세를 불러오지 못했습니다.');
  unavailable = false;
  await page.getByRole('button', { name: '다시 시도' }).click();
  await expect(fact(page, '경매 단계')).toHaveText('유찰');
  await expect(page.getByRole('alert')).toHaveCount(0);
});

test('경계에서 재조회가 실패하면 마지막 서버 단계와 재시도를 표시한다', async ({ page }) => {
  const shortEnd = '2026-11-24T10:00:05Z';
  let nextResponse = 'BIDDING';
  await page.route(`**${apiPath}`, route => {
    if (nextResponse === 'failure') return route.abort('failed');
    return route.fulfill({ json: auction({ phase: nextResponse, endsAt: shortEnd }) });
  });

  await openAt(page);
  await expect(fact(page, '경매 단계')).toHaveText('입찰 진행 중');
  nextResponse = 'failure';
  await page.clock.runFor(5_000);
  await expect(page.getByRole('alert')).toHaveText('경매 상태를 갱신하지 못했습니다.');
  await expect(fact(page, '경매 단계')).toHaveText('입찰 진행 중');
  await expect(fact(page, '마감까지 남은 시간')).toHaveText('마감 시각 경과');

  nextResponse = 'PENDING_SETTLEMENT';
  await page.getByRole('button', { name: '다시 시도' }).click();
  await expect(fact(page, '경매 단계')).toHaveText('정산 중');
  await expect(page.getByRole('alert')).toHaveCount(0);
});
