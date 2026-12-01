import { expect, test } from '@playwright/test';

const item = {
  auctionId: '9223372036854775807', itemName: '새벽길 연습검', phase: 'SOLD',
  startingBidGold: 300, highestBidGold: 400,
  listedAt: '2026-11-24T10:00:00Z', startsAt: '2026-11-24T10:05:00Z',
  endsAt: '2026-11-24T22:05:00Z', finalizedAt: '2026-11-24T22:05:02Z',
};
const detailPath = `/market/${item.auctionId}`;
const testCredentials = { loginId: 'test_player', password: ' test player password ' };
const csrfHeader = 'X-Playwright-Csrf';
const wallet = { memberId: '7', availableGold: 0, reservedGold: 0, totalGold: 0 };

function loginPath(returnTo) {
  return `/login?${new URLSearchParams({ returnTo })}`;
}

function problem(route, status, code, headers = {}, fields = []) {
  return route.fulfill({ status, headers: { 'Content-Type': 'application/problem+json', ...headers },
    json: { code, errors: fields.map(field => ({ field })) } });
}

async function fillCredentials(page) {
  await page.getByLabel('로그인 ID').fill(testCredentials.loginId);
  await page.getByLabel('비밀번호').fill(testCredentials.password);
}

function loginButton(page) {
  return page.getByRole('button', { name: '로그인', exact: true });
}

async function mockReadApi(page) {
  await page.route(`**/auctions/${item.auctionId}`, route => route.fulfill({ json: item }));
  await page.route(/\/auctions\?/, route => route.fulfill({ json: { items: [], nextCursor: null } }));
}

async function mockLogin(page, acceptLogin) {
  const requests = [];
  let token = 0;
  await page.route('**/auth/csrf', async route => {
    const cookie = await route.request().headerValue('cookie');
    requests.push({ call: 'csrf', cookie });
    await route.fulfill({ json: { headerName: csrfHeader, token: `token-${++token}` },
      headers: cookie ? {} : { 'Set-Cookie': 'SESSION=anonymous; Path=/; HttpOnly' } });
  });
  await page.route('**/auth/login', async route => {
    const req = route.request();
    requests.push({ call: 'login', cookie: await req.headerValue('cookie'), csrf: await req.headerValue(csrfHeader),
      data: req.postDataJSON() });
    if (acceptLogin) return acceptLogin(route, requests);
    return route.fulfill({ status: 200, headers: { 'Set-Cookie': 'SESSION=member; Path=/; HttpOnly' },
      json: { memberId: '7', displayName: '연습 기사' } });
  });
  return requests;
}

test('검색 조건이 있는 상세로 복귀하고 새 세션의 토큰과 로그인 상태를 확인한다', async ({ page }) => {
  await mockReadApi(page);
  const requests = await mockLogin(page);
  const walletCookies = [];
  await page.route('**/me/wallet', async route => {
    const cookie = await route.request().headerValue('cookie');
    expect(await route.request().headerValue(csrfHeader)).toBeNull();
    walletCookies.push(cookie);
    return cookie === 'SESSION=member' ? route.fulfill({ json: wallet }) : problem(route, 401, 'AUTH_REQUIRED');
  });
  const criteria = new URLSearchParams({ q: '연습검', phase: 'SOLD', minEnhancement: '0', maxEnhancement: '15',
    hasOptions: 'true' });
  criteria.append('option', 'ATTACK_POWER:10');
  criteria.append('option', 'CRITICAL_RATE:250');
  const target = `${detailPath}?${criteria}`;
  await page.goto(target + '&cursor=old-page&unexpected=ignored');
  await page.getByRole('link', { name: '로그인', exact: true }).click();
  const returnTo = new URL(new URL(page.url()).searchParams.get('returnTo'), page.url());
  expect(returnTo.pathname).toBe(detailPath);
  expect([...returnTo.searchParams]).toEqual([...criteria]);

  await fillCredentials(page);
  await loginButton(page).click();
  await expect(page).toHaveURL(target);
  await expect(page.getByRole('heading', { name: item.itemName })).toBeVisible();
  await expect(page.getByText('로그인 상태', { exact: true })).toBeVisible();
  expect(requests).toEqual([
    { call: 'csrf', cookie: null },
    { call: 'login', cookie: 'SESSION=anonymous', csrf: 'token-1', data: testCredentials },
    { call: 'csrf', cookie: 'SESSION=member' },
  ]);
  expect(walletCookies).toEqual([null, 'SESSION=member']);
  expect(await page.evaluate(() => [localStorage.length, sessionStorage.length, document.cookie])).toEqual([0, 0, '']);
  await page.getByRole('link', { name: '목록으로' }).click();
  await expect(page.getByRole('searchbox')).toHaveValue('연습검');
  await expect(page.getByRole('combobox', { name: '경매 단계' })).toHaveValue('SOLD');
  await expect(page.getByLabel('최소 강화')).toHaveValue('0');
  await expect(page.getByLabel('최대 강화')).toHaveValue('15');
  await expect(page.getByLabel('옵션 유무')).toHaveValue('true');
  await expect(page.getByLabel('공격력 최소값 (점)')).toHaveValue('10');
  await expect(page.getByLabel('치명타 확률 최소값 (bp)')).toHaveValue('250');
  expect(new URL(page.url()).searchParams.getAll('option')).toEqual(criteria.getAll('option'));
  expect(new URL(page.url()).searchParams.has('cursor')).toBe(false);
});

test('누락되거나 허용하지 않는 복귀 주소에서 로그인하면 기본 목록으로 간다', async ({ page, context }) => {
  await mockReadApi(page);
  await mockLogin(page);
  for (const url of ['/login', ...[
    '//example.invalid/market/1', 'https://example.invalid/market/1', '/market/../login',
    '/market/0', '/market/9223372036854775808', '/market/1%2F2', '/account',
    'https://example.invalid/account/bids', '/account/bids?cursor=private', '/account/bids#history',
  ].map(loginPath)]) {
    await context.clearCookies();
    await page.goto(url);
    await expect(page.getByRole('link', { name: '경매 목록으로' })).toHaveAttribute('href', '/market');
    await fillCredentials(page);
    await loginButton(page).click();
    await expect(page).toHaveURL('/market');
  }
});

test('새로고침 시 만료된 세션의 로그인 링크와 공개 상세를 표시한다', async ({ page }) => {
  await mockReadApi(page);
  let expired = false;
  let calls = 0;
  await page.route('**/me/wallet', route => {
    calls += 1;
    return expired ? problem(route, 401, 'AUTH_REQUIRED') : route.fulfill({ json: wallet });
  });
  await page.goto(detailPath);
  await expect(page.getByText('로그인 상태', { exact: true })).toBeVisible();
  expired = true;
  await page.reload();
  await expect(page.getByRole('link', { name: '로그인', exact: true })).toHaveAttribute('href', loginPath(detailPath));
  await expect(page.getByRole('heading', { name: item.itemName })).toBeVisible();
  expect(calls).toBe(2);
});

test('만료된 상세를 반복 확인해도 재로그인 이유와 복귀 조건을 유지한다', async ({ page }) => {
  await mockReadApi(page);
  await mockLogin(page);
  let expired = false;
  let recheck;
  await page.route('**/me/wallet', async route => {
    if (expired && await route.request().headerValue('cookie') !== 'SESSION=member') {
      await recheck.promise;
      return problem(route, 401, 'AUTH_REQUIRED');
    }
    return route.fulfill({ json: wallet });
  });
  await page.route('**/auth/logout', route => route.fulfill({ status: 204 }));

  const filters = new URLSearchParams({ q: '연습검', phase: 'SOLD' });
  const target = `${detailPath}?${filters}`;
  await page.goto(target);
  await expect(page.getByText('로그인 상태', { exact: true })).toBeVisible();
  expired = true;
  for (let visit = 0; visit < 2; visit++) {
    recheck = Promise.withResolvers();
    await page.evaluate(() => {
      window.dispatchEvent(new Event('blur'));
      window.dispatchEvent(new Event('focus'));
    });
    try {
      await expect(page.getByText('로그인 상태를 확인하는 중입니다.')).toBeVisible();
    } finally {
      recheck.resolve();
    }
    await expect(page.getByRole('alert')).toHaveText('세션이 만료됐습니다. 로그인해 주세요.');
  }
  const login = page.getByRole('link', { name: '로그인', exact: true });
  await login.click();
  await expect(page.getByText('세션이 만료됐습니다. 다시 로그인해 주세요.')).toBeVisible();
  await expect(page.getByText('로그인하면 경매 상세로 돌아갑니다.')).toBeVisible();
  await expect(page.getByRole('link', { name: '경매 상세로' })).toHaveAttribute('href', target);
  await fillCredentials(page);
  await page.getByLabel('비밀번호').press('Enter');
  await expect(page).toHaveURL(target);
  await expect(page.getByText('로그인 상태', { exact: true })).toBeVisible();

  await page.getByRole('button', { name: '로그아웃', exact: true }).click();
  await expect(login).toHaveAttribute('href', loginPath(target));
  await login.click();
  await expect(page.getByText('세션이 만료됐습니다. 다시 로그인해 주세요.')).toHaveCount(0);
});

test('지갑 조회 장애에서도 공개 상세를 유지하고 세션 확인을 다시 할 수 있다', async ({ page }) => {
  await mockReadApi(page);
  let failing = true;
  await page.route('**/me/wallet', route => failing
    ? problem(route, 503, 'WALLET_QUERY_PROCESSING_TIMEOUT') : route.fulfill({ json: wallet }));
  await page.goto(detailPath);
  await expect(page.getByText('로그인 상태를 확인하지 못했습니다.')).toBeVisible();
  await expect(page.getByRole('heading', { name: item.itemName })).toBeVisible();
  await expect(page.getByRole('link', { name: '로그인', exact: true })).toHaveCount(0);
  failing = false;
  await page.getByRole('button', { name: '다시 확인' }).click();
  await expect(page.getByText('로그인 상태', { exact: true })).toBeVisible();
});

test('로그인 403에서 토큰을 갱신한 뒤 사용자가 제출할 때만 재시도한다', async ({ page }) => {
  await mockReadApi(page);
  let reject = true;
  const requests = await mockLogin(page, route => reject ? problem(route, 403, 'AUTH_CSRF_INVALID')
    : route.fulfill({ status: 200, json: { memberId: '7' } }));
  await page.goto('/login');
  await fillCredentials(page);
  await loginButton(page).click();
  await expect(page.getByRole('alert')).toHaveText('보안 토큰을 갱신했습니다. 로그인을 다시 눌러 주세요.');
  await expect(loginButton(page)).toBeEnabled();
  expect(requests.map(r => r.call)).toEqual(['csrf', 'login', 'csrf']);
  await expect(page.getByLabel('비밀번호')).toHaveValue(testCredentials.password);
  reject = false;
  await loginButton(page).click();
  await expect(page).toHaveURL('/market');
  expect(requests.map(r => r.call)).toEqual(['csrf', 'login', 'csrf', 'login', 'csrf']);
  expect(requests.filter(r => r.call === 'login').map(r => r.csrf)).toEqual(['token-1', 'token-2']);
});

test('이미 인증된 세션의 409에서도 같은 상세로 돌아간다', async ({ page }) => {
  await mockReadApi(page);
  await page.route('**/me/wallet', route => route.fulfill({ json: wallet }));
  await mockLogin(page, route => problem(route, 409, 'AUTH_ALREADY_AUTHENTICATED'));
  await page.goto(loginPath(detailPath));
  await fillCredentials(page);
  await loginButton(page).click();
  await expect(page).toHaveURL(detailPath);
  await expect(page.getByText('로그인 상태', { exact: true })).toBeVisible();
});

test('모바일 로그인에서 키보드 제출 후 입력 오류와 자격 증명 오류의 초점을 구분한다', async ({ page }) => {
  await page.setViewportSize({ width: 320, height: 680 });
  let invalidRequest = true;
  await mockLogin(page, route => invalidRequest ? problem(route, 400, 'AUTH_INVALID_REQUEST', {}, ['loginId'])
    : problem(route, 401, 'AUTH_INVALID_CREDENTIALS'));
  await page.goto('/login');
  await fillCredentials(page);
  await page.getByLabel('비밀번호').press('Enter');
  const id = page.getByLabel('로그인 ID');
  await expect(id).toHaveAttribute('aria-invalid', 'true');
  await expect(id).toHaveAccessibleDescription('로그인 입력을 확인해 주세요.');
  await expect(id).toBeFocused();
  invalidRequest = false;
  await id.press('Enter');
  const alert = page.getByRole('alert');
  await expect(alert).toHaveText('로그인 ID 또는 비밀번호를 확인해 주세요.');
  await expect(alert).toBeFocused();
  expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBe(320);
});

test('로그인 요청 중 중복 제출을 막고 Retry-After 동안 대기한다', async ({ page }) => {
  const response = Promise.withResolvers();
  let limited = true;
  const requests = await mockLogin(page, async route => {
    await response.promise;
    return limited ? problem(route, 429, 'AUTH_RATE_LIMITED', { 'Retry-After': '60' })
      : problem(route, 503, 'AUTH_TEMPORARILY_UNAVAILABLE', { 'Retry-After': '1' });
  });
  await page.clock.install();
  await page.goto('/login');
  await fillCredentials(page);
  try {
    await loginButton(page).click();
    await expect(page.getByRole('status')).toHaveText('로그인하는 중입니다.');
    await expect(loginButton(page)).toBeDisabled();
    await page.locator('form').dispatchEvent('submit');
  } finally {
    response.resolve();
  }
  await expect(page.getByRole('alert')).toHaveText('로그인 시도가 너무 많습니다.');
  await expect(page.getByText('60초 후 다시 시도할 수 있습니다.')).toBeVisible();
  expect(requests.filter(r => r.call === 'login')).toHaveLength(1);
  await page.clock.fastForward(60_001);
  await expect(loginButton(page)).toBeEnabled();
  limited = false;
  await loginButton(page).click();
  await expect(page.getByRole('alert')).toHaveText('로그인을 완료하지 못했습니다.');
  await expect(page.getByText('1초 후 다시 시도할 수 있습니다.')).toBeVisible();
});

test('인증 후 토큰 발급 실패에는 로그인 POST 없이 토큰만 다시 요청한다', async ({ page }) => {
  await mockReadApi(page);
  const requests = await mockLogin(page);
  let tokenFailure = true;
  await page.route('**/auth/csrf', async route => {
    if (!tokenFailure || await route.request().headerValue('cookie') !== 'SESSION=member') return route.fallback();
    tokenFailure = false;
    return problem(route, 503, 'AUTH_TEMPORARILY_UNAVAILABLE');
  });
  await page.goto('/login');
  await fillCredentials(page);
  await loginButton(page).click();
  await expect(page.getByRole('alert')).toHaveText('로그인했습니다. 보안 토큰을 발급받지 못했습니다.');
  await expect(page.getByLabel('비밀번호')).toHaveCount(0);
  await page.getByRole('button', { name: '보안 토큰 다시 받기' }).click();
  await expect(page).toHaveURL('/market');
  expect(requests.filter(r => r.call === 'login')).toHaveLength(1);
});
