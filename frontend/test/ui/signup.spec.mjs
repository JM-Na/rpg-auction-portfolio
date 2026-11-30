import { expect, test } from '@playwright/test';

const signupPath = '/signup';
const returnTo = `/market/42?${new URLSearchParams({ q: '검', phase: 'SOLD' })}`;
const password = ' long sample password 😀 ';
const credentials = { loginId: 'Player_01', password, displayName: '가을기사' };
const headerName = 'X-CSRF-TOKEN';

function problem(route, status, code, { headers, errors } = {}) {
  return route.fulfill({ status, headers, json: { code, errors } });
}

async function setup(page) {
  const state = { tokens: 0, posts: [], logins: [], logouts: 0, respond: null, respondToLogin: null, issueToken: null };
  await page.route('**/auth/csrf', route => {
    state.tokens += 1;
    return state.issueToken?.(route) ?? route.fulfill({ json: { headerName, token: `token-${state.tokens}` } });
  });
  await page.route('**/members', async route => {
    if (route.request().method() !== 'POST') return route.continue();
    state.posts.push({ fields: route.request().postDataJSON(), token: await route.request().headerValue(headerName) });
    return state.respond?.(route) ?? route.fulfill({ status: 201, json: {
      memberId: '42', displayName: '가을기사', createdAt: '2026-11-25T05:00:00Z',
    } });
  });
  await page.route('**/auth/login', route => {
    state.logins.push(route.request().postDataJSON());
    return state.respondToLogin?.(route) ?? route.fulfill({ status: 200, json: {} });
  });
  await page.route('**/auth/logout', route => {
    state.logouts += 1;
    return route.fulfill({ status: 204 });
  });
  await page.route('**/auctions/42', route => route.fulfill({ json: {
    auctionId: '42', itemName: '새벽길 연습검', phase: 'SOLD', startingBidGold: 100, highestBidGold: 500,
    listedAt: '2026-11-24T10:00:00Z', startsAt: '2026-11-24T10:05:00Z', endsAt: '2026-11-24T22:05:00Z',
    finalizedAt: '2026-11-24T22:05:01Z',
  } }));
  await page.route('**/me/wallet', route => route.fulfill({ json: { memberId: '42', availableGold: 1000 } }));
  return state;
}

function signupButton(page) {
  return page.getByRole('button', { name: '가입', exact: true });
}

async function fillSignup(page, values = credentials, confirmation = values.password) {
  await page.getByLabel('로그인 ID', { exact: true }).fill(values.loginId);
  await page.getByLabel('비밀번호', { exact: true }).fill(values.password);
  await page.getByLabel('비밀번호 확인', { exact: true }).fill(confirmation);
  await page.getByLabel('표시 이름', { exact: true }).fill(values.displayName);
}

test('모바일에서 가입 조건과 오류를 읽고 키보드로 제출하면 세 필드의 원문만 보낸다', async ({ page }) => {
  await page.setViewportSize({ width: 320, height: 680 });
  const state = await setup(page);
  await page.goto(signupPath);
  await page.reload();
  const loginId = page.getByLabel('로그인 ID', { exact: true });
  await expect(loginId).toHaveAccessibleDescription('영문·숫자·밑줄 4~32자');
  await fillSignup(page, { loginId: 'A!', password: '😀'.repeat(14), displayName: '\u3000' }, 'different');
  await page.getByLabel('비밀번호 확인', { exact: true }).press('Enter');
  await expect(loginId).toBeFocused();
  await expect(loginId).toHaveAccessibleDescription('영문·숫자·밑줄만 입력할 수 있습니다.');
  await expect(loginId).toHaveAttribute('aria-invalid', 'true');
  await expect(page.getByLabel('비밀번호', { exact: true })).toHaveAttribute('aria-invalid', 'true');
  await expect(page.getByLabel('비밀번호 확인')).toHaveAttribute('aria-invalid', 'true');
  await expect(page.getByLabel('표시 이름')).toHaveAttribute('aria-invalid', 'true');
  expect(state.tokens).toBe(0);
  expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBe(320);

  const valid = { loginId: ' A_12 ', password: ' ' + '😀'.repeat(14), displayName: '\u00a0' };
  await fillSignup(page, valid);
  await signupButton(page).click();
  await expect(page).toHaveURL('/login?signup=complete');
  expect(state.posts).toEqual([{ fields: valid, token: 'token-1' }]);
});

test('필드 오류 사유와 중복 ID를 해당 입력 옆에 표시한다', async ({ page }) => {
  const state = await setup(page);
  state.respond = route => state.posts.length === 1
    ? problem(route, 400, 'MEMBER_INVALID_REQUEST', { errors: [{ field: 'displayName', code: 'OUT_OF_RANGE' }] })
    : problem(route, 409, 'MEMBER_LOGIN_ID_TAKEN');
  await page.goto(signupPath);
  await fillSignup(page);
  await signupButton(page).click();
  await expect(page.getByLabel('표시 이름')).toHaveAccessibleDescription('1~40자로 입력해 주세요.');
  await signupButton(page).click();
  await expect(page.getByLabel('로그인 ID')).toHaveAccessibleDescription('이미 사용 중인 로그인 ID입니다.');
  await expect(page.getByLabel('표시 이름')).toHaveAttribute('aria-invalid', 'false');
  expect(state.posts).toHaveLength(2);
});

test('403 뒤 새 토큰을 받고 사용자가 다시 눌러야 요청한다', async ({ page }) => {
  const state = await setup(page);
  state.respond = route => state.posts.length === 1 ? problem(route, 403, 'AUTH_CSRF_INVALID')
    : route.fulfill({ status: 201, json: {} });
  await page.goto(signupPath);
  await fillSignup(page);
  await signupButton(page).click();
  await expect(page.getByRole('alert')).toContainText('보안 토큰을 갱신했습니다.');
  expect(state.tokens).toBe(2);
  expect(state.posts).toHaveLength(1);
  await expect(page.getByLabel('비밀번호', { exact: true })).toHaveValue(password);
  await signupButton(page).click();
  await expect(page).toHaveURL('/login?signup=complete');
  expect(state.posts).toEqual([
    { fields: credentials, token: 'token-1' }, { fields: credentials, token: 'token-2' },
  ]);
});

test('다른 계정에 로그인된 세션에서는 로그아웃한 뒤 새 가입을 제출한다', async ({ page }) => {
  const state = await setup(page);
  state.issueToken = route => state.logouts === 0
    ? route.fulfill({ json: { headerName, token: 'current-session-token', memberId: '42' } }) : undefined;
  await page.goto(signupPath);
  await fillSignup(page);
  await signupButton(page).click();
  await expect(page.getByRole('alert')).toContainText('로그아웃한 뒤 가입해 주세요.');
  expect(state.posts).toHaveLength(0);
  await page.getByRole('button', { name: '로그아웃', exact: true }).click();
  await expect(page.getByRole('alert')).toContainText('로그아웃했습니다.');
  expect(state.logouts).toBe(1);
  expect(state.posts).toHaveLength(0);
  await fillSignup(page);
  await signupButton(page).click();
  await expect(page).toHaveURL('/login?signup=complete');
  expect(state.posts).toHaveLength(1);
});

test('필드 없는 400과 본문·서버 오류를 가입 폼에 안내한다', async ({ page }) => {
  const state = await setup(page);
  const failures = [
    [400, 'MEMBER_INVALID_REQUEST', '가입 입력을 확인해 주세요.'],
    [413, 'MEMBER_REQUEST_TOO_LARGE', '가입 요청이 너무 큽니다. 입력을 확인해 주세요.'],
    [415, 'MEMBER_UNSUPPORTED_MEDIA_TYPE', '가입 요청 형식을 확인하지 못했습니다.'],
    [500, 'MEMBER_SIGNUP_FAILED', '회원가입을 완료하지 못했습니다.'],
  ];
  state.respond = route => {
    const [status, code] = failures[state.posts.length - 1];
    return problem(route, status, code, status === 400 ? { errors: [{ code: 'MALFORMED_JSON' }] } : undefined);
  };
  await page.goto(signupPath);
  await fillSignup(page);
  for (const [, , message] of failures) {
    await signupButton(page).click();
    await expect(page.getByRole('alert')).toHaveText(message);
  }
  expect(state.posts).toHaveLength(failures.length);
});

test('토큰 발급 부족과 가입 일시 실패의 Retry-After를 지킨다', async ({ page }) => {
  const state = await setup(page);
  state.issueToken = route => state.tokens === 1 ? problem(route, 503, 'AUTH_CSRF_SESSION_CAPACITY',
    { headers: { 'Retry-After': '5' } }) : undefined;
  state.respond = route => state.posts.length === 1 ? problem(route, 503, 'MEMBER_SIGNUP_TEMPORARILY_UNAVAILABLE',
    { headers: { 'Retry-After': '1' } }) : route.fulfill({ status: 201, json: {} });
  await page.clock.install({ time: new Date('2026-11-25T05:00:00Z') });
  await page.clock.pauseAt(new Date('2026-11-25T05:01:00Z'));
  await page.goto(signupPath);
  await fillSignup(page);
  const button = signupButton(page);
  await button.click();
  await expect(page.getByRole('alert')).toContainText('보안 토큰을 발급받지 못했습니다');
  await page.clock.runFor(4_999);
  await expect(button).toBeDisabled();
  expect(state.tokens).toBe(1);
  expect(state.posts).toHaveLength(0);
  await page.clock.runFor(1);
  await button.click();
  await expect(page.getByRole('alert')).toHaveText('회원가입을 완료하지 못했습니다.');
  await page.clock.runFor(999);
  await expect(button).toBeDisabled();
  expect(state.posts).toHaveLength(1);
  await page.clock.runFor(1);
  await button.click();
  await expect(page).toHaveURL('/login?signup=complete');
  expect(state.posts).toHaveLength(2);
});

for (const [label, respond] of [
  ['결과 불명', route => problem(route, 503, 'MEMBER_SIGNUP_OUTCOME_UNKNOWN')],
  ['응답 유실', route => route.abort('failed')],
  ['프록시 502', route => route.fulfill({ status: 502, contentType: 'text/html', body: 'Bad Gateway' })],
  ['프록시 504', route => route.fulfill({ status: 504, contentType: 'text/html', body: 'Gateway Timeout' })],
]) {
  test(`${label} 때 가입 폼을 닫고 같은 복귀 경로의 로그인부터 안내한다`, async ({ page }) => {
    const state = await setup(page);
    state.respond = respond;
    const search = new URLSearchParams({ returnTo });
    await page.goto(`${signupPath}?${search}`);
    await fillSignup(page);
    await signupButton(page).click();
    await expect(page.getByRole('alert')).toContainText('먼저 로그인해 주세요.');
    await expect(signupButton(page)).toHaveCount(0);
    await page.getByRole('link', { name: '로그인으로' }).click();
    expect(new URL(page.url()).searchParams.get('returnTo')).toBe(returnTo);
    expect(new URL(page.url()).searchParams.get('signup')).toBe('check');
    await expect(page.getByLabel('비밀번호', { exact: true })).toHaveValue('');
    expect(state.posts).toHaveLength(1);
    expect(state.logins).toHaveLength(0);
  });
}

test('가입 완료와 결과 확인에서 기존 세션의 409로 복귀하지 않는다', async ({ page }) => {
  const state = await setup(page);
  state.respondToLogin = route => problem(route, 409, 'AUTH_ALREADY_AUTHENTICATED');
  for (const signup of ['complete', 'check']) {
    const url = `/login?${new URLSearchParams({ signup, returnTo })}`;
    await page.goto(url);
    await page.getByLabel('로그인 ID').fill(credentials.loginId);
    await page.getByLabel('비밀번호').fill(password);
    await page.getByRole('button', { name: '로그인', exact: true }).click();
    await expect(page.getByRole('alert')).toContainText('로그아웃한 뒤 가입한 계정으로 로그인해 주세요.');
    await expect(page).toHaveURL(url);
  }
  expect(state.logins).toHaveLength(2);
});

test('가입 후 로그인에서 명시적으로 로그아웃하고 빈 경매 목록으로 복귀한다', async ({ page }) => {
  const state = await setup(page);
  state.respondToLogin = route => state.logouts === 0 ? problem(route, 409, 'AUTH_ALREADY_AUTHENTICATED') : undefined;
  await page.route(/\/auctions\?/, route => route.fulfill({ json: { items: [], nextCursor: null } }));
  await page.goto('/login?signup=check');
  await page.evaluate(() => {
    sessionStorage.setItem('rpg-auction:pending-bid:1:2', 'test record');
    sessionStorage.setItem('unrelated', 'kept');
  });
  await page.getByLabel('로그인 ID').fill(credentials.loginId);
  await page.getByLabel('비밀번호').fill(password);
  const login = page.getByRole('button', { name: '로그인', exact: true });
  await login.click();
  await expect(page.getByRole('alert')).toContainText('로그아웃한 뒤');
  await expect(login).toHaveCount(0);
  await page.getByRole('button', { name: '로그아웃', exact: true }).click();
  await expect(page.getByRole('alert')).toContainText('로그아웃했습니다.');
  expect(await page.evaluate(() => [sessionStorage.getItem('rpg-auction:pending-bid:1:2'),
    sessionStorage.getItem('unrelated')])).toEqual([null, 'kept']);
  expect(state.logouts).toBe(1);
  expect(state.logins).toHaveLength(1);
  await page.getByLabel('로그인 ID').fill(credentials.loginId);
  await page.getByLabel('비밀번호').fill(password);
  await login.click();
  await expect(page).toHaveURL('/market');
  await expect(page.getByRole('status')).toContainText('현재 입찰할 수 있는 경매가 없습니다.');
});

test('중복 가입 제출을 막고 직접 로그인하면 경매 상세와 검색 조건으로 복귀한다', async ({ page }) => {
  const state = await setup(page);
  const gate = Promise.withResolvers();
  state.respond = async route => {
    await gate.promise;
    return route.fulfill({ status: 201, json: {} });
  };
  await page.goto(`/login?${new URLSearchParams({ returnTo })}`);
  await page.getByRole('link', { name: '회원가입' }).click();
  expect(new URL(page.url()).searchParams.get('returnTo')).toBe(returnTo);
  await fillSignup(page);
  try {
    await signupButton(page).evaluate(button => { button.click(); button.click(); });
    await expect(signupButton(page)).toBeDisabled();
    await expect.poll(() => state.posts.length).toBe(1);
  } finally {
    gate.resolve();
  }
  await expect(page.getByRole('status')).toHaveText('회원가입이 완료되었습니다. 로그인해 주세요.');
  await expect(page.getByLabel('로그인 ID')).toHaveValue('');
  await expect(page.getByLabel('비밀번호')).toHaveValue('');
  expect(state.logins).toHaveLength(0);
  expect(await page.evaluate(() => [localStorage.length, sessionStorage.length])).toEqual([0, 0]);
  await page.getByLabel('로그인 ID').fill(credentials.loginId);
  await page.getByLabel('비밀번호').fill(password);
  await page.getByRole('button', { name: '로그인', exact: true }).click();
  await expect(page).toHaveURL(url => url.pathname === '/market/42' && url.searchParams.get('q') === '검'
    && url.searchParams.get('phase') === 'SOLD');
  expect(state.logins).toEqual([{ loginId: credentials.loginId, password }]);
});

test('가입의 외부 returnTo는 로그인 이후 경매 목록으로 떨어진다', async ({ page }) => {
  await setup(page);
  await page.route(/\/auctions\?/, route => route.fulfill({ json: { items: [], nextCursor: null } }));
  await page.goto(`${signupPath}?${new URLSearchParams({ returnTo: 'https://example.invalid/market/42' })}`);
  await fillSignup(page);
  await signupButton(page).click();
  await expect(page).toHaveURL('/login?signup=complete');
  await page.getByLabel('로그인 ID').fill(credentials.loginId);
  await page.getByLabel('비밀번호').fill(password);
  await page.getByRole('button', { name: '로그인', exact: true }).click();
  await expect(page).toHaveURL('/market');
});
