import { expect, test } from '@playwright/test';

const path = '/account/wallet';
const walletApi = '**/me/wallet';
const firstWallet = { memberId: '7', availableGold: 1_234, reservedGold: 56, totalGold: 1_290 };
const secondWallet = { memberId: '8', availableGold: 400, reservedGold: 100, totalGold: 500 };

function supplySession(route, memberId) {
  return route.fulfill({ json: { headerName: 'X-CSRF-TOKEN', token: 'test-csrf', memberId } });
}

function balances(page) {
  return page.getByLabel('Gold 잔액').locator('dd');
}

test('계정 메뉴에서 진입하고 새로고침해도 가용·예약·총 Gold를 표시한다', async ({ page }) => {
  const pending = Promise.withResolvers();
  const release = Promise.withResolvers();
  let reads = 0;
  await page.route('**/auctions?*', route => route.fulfill({ json: { items: [], nextCursor: null } }));
  await page.route('**/auth/csrf', route => supplySession(route, firstWallet.memberId));
  await page.route(walletApi, async route => {
    reads += 1;
    pending.resolve();
    await release.promise;
    return route.fulfill({ json: firstWallet });
  });

  try {
    await page.goto('/market');
    await page.getByRole('navigation', { name: '내 경매 메뉴' }).getByRole('link', { name: '내 Gold 지갑' }).click();
    await expect(page).toHaveURL(path);
    await expect(page.getByRole('heading', { name: '내 Gold 지갑' })).toBeVisible();
    await pending.promise;
    await expect(page.getByRole('status')).toHaveText('Gold 잔액을 불러오는 중입니다.');
    await expect(balances(page)).toHaveCount(0);
  } finally {
    release.resolve();
  }

  await expect(balances(page)).toHaveText(['1,234 Gold', '56 Gold', '1,290 Gold']);
  await page.reload();
  await expect(balances(page)).toHaveText(['1,234 Gold', '56 Gold', '1,290 Gold']);
  expect(reads).toBe(2);
});

test('직접 연 지갑에서 정상적인 0 Gold를 세 항목에 표시한다', async ({ page }) => {
  await page.route('**/auth/csrf', route => supplySession(route, '9007199254740993'));
  await page.route(walletApi, route => route.fulfill({ json: {
    memberId: '9007199254740993', availableGold: 0, reservedGold: 0, totalGold: 0,
  } }));
  await page.goto(path);
  await expect(page.getByLabel('Gold 잔액').locator('dt')).toHaveText(['가용 Gold', '예약 Gold', '총 Gold']);
  await expect(balances(page)).toHaveText(['0 Gold', '0 Gold', '0 Gold']);
});

test('세션 만료를 확인하면 잔액을 비우고 로그인 후 현재 회원의 지갑으로 돌아온다', async ({ page }) => {
  let memberId = firstWallet.memberId;
  let expired = false;
  await page.route('**/auth/csrf', route => supplySession(route, memberId));
  await page.route(walletApi, route => {
    if (expired) {
      memberId = undefined;
      return route.fulfill({ status: 401, json: { code: 'AUTH_REQUIRED' } });
    }
    return route.fulfill({ json: memberId === firstWallet.memberId ? firstWallet : secondWallet });
  });
  await page.route('**/auth/login', route => {
    expired = false;
    memberId = secondWallet.memberId;
    return route.fulfill({ json: {} });
  });

  await page.goto(path);
  await expect(balances(page)).toHaveText(['1,234 Gold', '56 Gold', '1,290 Gold']);
  expired = true;
  await page.evaluate(() => {
    window.dispatchEvent(new Event('blur'));
    window.dispatchEvent(new Event('focus'));
  });
  await expect(page.getByRole('alert')).toHaveText('Gold 잔액을 보려면 로그인해 주세요.');
  await expect(balances(page)).toHaveCount(0);
  await page.getByRole('link', { name: '로그인', exact: true }).click();
  await expect(page).toHaveURL('/login?returnTo=%2Faccount%2Fwallet');
  await expect(page.getByRole('link', { name: '내 Gold 지갑으로' })).toHaveAttribute('href', path);
  await page.getByLabel('로그인 ID').fill('wallet-other');
  await page.getByLabel('비밀번호').fill('WalletPassword!23');
  await page.getByRole('button', { name: '로그인', exact: true }).click();
  await expect(page).toHaveURL(path);
  await expect(balances(page)).toHaveText(['400 Gold', '100 Gold', '500 Gold']);
});

test('다른 탭의 계정 전환을 받으면 이전 회원의 지연 응답을 취소한다', async ({ page, context }) => {
  const other = await context.newPage();
  const started = Promise.withResolvers();
  const finish = Promise.withResolvers();
  let memberId = firstWallet.memberId;
  await page.route('**/auth/csrf', route => supplySession(route, memberId));
  await page.route(walletApi, async route => {
    if (memberId === secondWallet.memberId) return route.fulfill({ json: secondWallet });
    started.resolve();
    await finish.promise;
    return route.fulfill({ json: firstWallet });
  });

  try {
    await other.goto('/login');
    await page.goto(path);
    await started.promise;
    const aborted = page.waitForEvent('requestfailed', request => new URL(request.url()).pathname === '/me/wallet');
    memberId = secondWallet.memberId;
    await other.evaluate(() => {
      const channel = new BroadcastChannel('rpg-auction-session');
      channel.postMessage('login');
      channel.close();
    });
    await aborted;
    await expect(balances(page)).toHaveText(['400 Gold', '100 Gold', '500 Gold']);
  } finally {
    finish.resolve();
  }
  await expect(page.getByText('1,234 Gold', { exact: true })).toHaveCount(0);
});

for (const [name, responseMember, sessionAfter, recovered] of [
  ['A→B→A 중 B가 조회된 경우', secondWallet, firstWallet, firstWallet],
  ['응답 뒤 세션이 바뀐 경우', firstWallet, secondWallet, secondWallet],
]) {
  test(name + ' 다른 회원의 잔액을 표시하지 않는다', async ({ page }) => {
    let memberId = firstWallet.memberId;
    let attempt = 0;
    await page.route('**/auth/csrf', route => supplySession(route, memberId));
    await page.route(walletApi, route => {
      attempt += 1;
      if (attempt === 1) {
        memberId = sessionAfter.memberId;
        return route.fulfill({ json: responseMember });
      }
      return route.fulfill({ json: recovered });
    });

    await page.goto(path);
    await expect(page.getByRole('alert')).toHaveText('Gold 잔액을 불러오지 못했습니다.');
    await expect(balances(page)).toHaveCount(0);
    await page.getByRole('button', { name: '다시 시도' }).click();
    const formatter = new Intl.NumberFormat('ko-KR');
    await expect(balances(page)).toHaveText([recovered.availableGold, recovered.reservedGold, recovered.totalGold]
      .map(value => formatter.format(value) + ' Gold'));
    expect(attempt).toBe(2);
  });
}

test('503 Retry-After가 지나야 같은 지갑 조회를 다시 보낼 수 있다', async ({ page }) => {
  await page.clock.install({ time: new Date('2026-11-27T03:00:00Z') });
  await page.clock.pauseAt(new Date('2026-11-27T03:01:00Z'));
  const requests = [];
  await page.route('**/auth/csrf', route => supplySession(route, firstWallet.memberId));
  await page.route(walletApi, route => {
    requests.push([route.request().method(), new URL(route.request().url()).search]);
    return requests.length === 1 ? route.fulfill({ status: 503, headers: { 'Retry-After': '5' },
      json: { code: 'WALLET_QUERY_PROCESSING_TIMEOUT', retryable: true } }) : route.fulfill({ json: firstWallet });
  });

  await page.goto(path);
  const retry = page.getByRole('button', { name: '다시 시도' });
  await expect(page.getByRole('alert')).toHaveText('Gold 잔액을 불러오지 못했습니다.');
  await expect(page.getByRole('status')).toHaveText('잠시 후 다시 시도할 수 있습니다.');
  await expect(retry).toBeDisabled();
  await expect(balances(page)).toHaveCount(0);
  await page.clock.runFor(4_999);
  await expect(retry).toBeDisabled();
  expect(requests).toEqual([['GET', '']]);
  await page.clock.runFor(1);
  await expect(retry).toBeEnabled();
  expect(requests).toEqual([['GET', '']]);
  await retry.click();
  await expect(balances(page)).toHaveText(['1,234 Gold', '56 Gold', '1,290 Gold']);
  expect(requests).toEqual([['GET', ''], ['GET', '']]);
});

test('조회 실패는 0 Gold로 표시하지 않고 재시도할 수 있다', async ({ page }) => {
  let fail = true;
  await page.route('**/auth/csrf', route => supplySession(route, firstWallet.memberId));
  await page.route(walletApi, route => fail
    ? route.fulfill({ status: 500, json: { code: 'WALLET_QUERY_FAILED' } })
    : route.fulfill({ json: firstWallet }));

  await page.goto(path);
  await expect(page.getByRole('alert')).toHaveText('Gold 잔액을 불러오지 못했습니다.');
  await expect(balances(page)).toHaveCount(0);
  fail = false;
  await page.getByRole('button', { name: '다시 시도' }).click();
  await expect(balances(page)).toHaveText(['1,234 Gold', '56 Gold', '1,290 Gold']);
});

test('뒤로 가기 캐시에서 복원해도 Retry-After가 끝난 뒤 현재 회원을 조회한다', async ({ page }) => {
  await page.clock.install({ time: new Date('2026-11-27T03:00:00Z') });
  await page.clock.pauseAt(new Date('2026-11-27T03:01:00Z'));
  let wallet = firstWallet;
  const members = [];
  await page.route('**/auth/csrf', route => supplySession(route, wallet.memberId));
  await page.route(walletApi, route => {
    members.push(wallet.memberId);
    return members.length === 1 ? route.fulfill({ status: 503, headers: { 'Retry-After': '1' },
      json: { code: 'WALLET_QUERY_PROCESSING_TIMEOUT', retryable: true } }) : route.fulfill({ json: wallet });
  });

  await page.goto(path);
  await expect(page.getByRole('button', { name: '다시 시도' })).toBeDisabled();
  await page.clock.runFor(300);
  await page.evaluate(() => {
    window.dispatchEvent(new PageTransitionEvent('pagehide', { persisted: true }));
    window.dispatchEvent(new PageTransitionEvent('pageshow', { persisted: true }));
  });
  await page.clock.runFor(699);
  expect(members).toEqual([firstWallet.memberId]);
  wallet = secondWallet;
  await page.clock.runFor(1);
  await expect(balances(page)).toHaveText(['400 Gold', '100 Gold', '500 Gold']);
  expect(members).toEqual([firstWallet.memberId, secondWallet.memberId]);
});
