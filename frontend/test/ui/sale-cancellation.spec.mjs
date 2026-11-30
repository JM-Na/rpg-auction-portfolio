import { expect, test } from '@playwright/test';

const salesPath = '/account/auctions';
const salesApi = /\/me\/auctions(?:\?|$)/;
const auctionId = '9223372036854775807';
const storageKey = `rpg-auction:pending-cancellation:10:${auctionId}`;
const cancelPath = `**/auctions/${auctionId}/cancel`;
const cancelledAt = '2026-11-25T00:04:00Z';
const waiting = {
  auctionId, itemName: '새벽길 연습검', phase: 'WAITING', startingBidGold: 150, highestBidGold: null,
  listedAt: '2026-11-25T00:00:00Z', startsAt: '2026-11-25T00:05:00Z', endsAt: '2026-11-25T12:05:00Z',
  finalizedAt: null,
};

function sendSales(route, items, memberId = '10') {
  return route.fulfill({ json: { memberId, items, nextCursor: null } });
}

function sendSession(route, memberId = '10') {
  return route.fulfill({ json: { headerName: 'X-CSRF-TOKEN', token: 'seller-token', memberId: memberId ?? undefined } });
}

function storedCancellation(page) {
  return page.evaluate(key => sessionStorage.getItem(key), storageKey);
}

async function openCancellation(page) {
  await page.getByRole('button', { name: '판매 취소' }).click();
  return page.getByRole('dialog', { name: '판매 취소 확인' });
}

function confirm(dialog) {
  return dialog.getByRole('button', { name: '취소 확정' });
}

test('입찰 전 경매를 확인한 뒤 한 번만 취소하고 목록과 인벤토리에서 결과를 확인한다', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 });
  let cancelled = false;
  let calls = 0;
  let finish;
  const responseReady = new Promise(resolve => { finish = resolve; });
  await page.route('**/auth/csrf', route => sendSession(route));
  await page.route(salesApi, route => sendSales(route, [
    cancelled ? { ...waiting, phase: 'CANCELLED', finalizedAt: cancelledAt } : waiting,
    { ...waiting, auctionId: '2', itemName: '진행 중인 지팡이', phase: 'BIDDING' },
  ]));
  await page.route(cancelPath, async route => {
    calls += 1;
    expect(route.request().method()).toBe('POST');
    expect(route.request().headers()['x-csrf-token']).toBe('seller-token');
    expect(route.request().postData()).toBeNull();
    await responseReady;
    cancelled = true;
    await route.fulfill({ json: { auctionId, status: 'CANCELLED', cancelledAt } });
  });
  await page.route('**/me/items', route => route.fulfill({ json: { memberId: '10', nextCursor: null,
    items: [{ itemId: '3', itemName: waiting.itemName, status: 'AVAILABLE', holdingAuctionId: null }] } }));

  await page.goto(salesPath);
  await expect(page.getByText('성채 병기고', { exact: true })).toBeVisible();
  const opener = page.getByRole('button', { name: '판매 취소' });
  await expect(opener).toHaveCount(1);
  await opener.focus();
  await opener.press('Space');
  const dialog = page.getByRole('dialog', { name: '판매 취소 확인' });
  await expect(dialog.getByText(waiting.itemName)).toBeVisible();
  await expect(dialog.getByRole('button', { name: '닫기' })).toBeFocused();
  await page.keyboard.press('Escape');
  await expect(dialog).toHaveCount(0);
  await expect(opener).toBeFocused();
  expect(calls).toBe(0);

  await page.setViewportSize({ width: 320, height: 350 });
  await openCancellation(page);
  await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth)).toBe(320);
  await confirm(dialog).click();
  await expect(dialog.getByRole('button', { name: '취소 중' })).toBeDisabled();
  await expect(dialog.getByRole('button', { name: '닫기' })).toBeDisabled();
  await expect.poll(() => calls).toBe(1);
  expect(JSON.parse(await storedCancellation(page))).toEqual({ memberId: '10', auctionId, retryAt: 0 });
  finish();
  const result = page.getByText('판매 경매를 취소했습니다.');
  await expect(result).toBeFocused();
  await expect(page.getByRole('list', { name: '판매 경매' }).getByText('취소', { exact: true })).toBeVisible();
  await expect(page.getByRole('button', { name: '판매 취소' })).toHaveCount(0);
  expect(await storedCancellation(page)).toBeNull();
  await page.getByRole('link', { name: '반환 아이템 확인' }).click();
  await expect(page.getByRole('button', { name: '판매 등록' })).toBeVisible();
});

test('확인하는 사이 유예 시간이 끝났으면 서버 사유를 표시하고 판매 목록을 갱신한다', async ({ page }) => {
  let expired = false;
  await page.route('**/auth/csrf', route => sendSession(route));
  await page.route(salesApi, route => sendSales(route, [{ ...waiting, phase: expired ? 'BIDDING' : 'WAITING' }]));
  await page.route(cancelPath, route => {
    expired = true;
    return route.fulfill({ status: 409, json: { code: 'AUCTION_CANCEL_WINDOW_EXPIRED' } });
  });
  await page.goto(salesPath);
  const dialog = await openCancellation(page);
  await confirm(dialog).click();
  await expect(dialog).toHaveCount(0);
  await expect(page.getByRole('alert')).toHaveText('취소 유예 시간이 끝났습니다.');
  await expect(page.getByRole('list', { name: '판매 경매' }).getByText('입찰 진행 중')).toBeVisible();
  await expect(page.getByRole('button', { name: '판매 취소' })).toHaveCount(0);
  expect(await storedCancellation(page)).toBeNull();
});

test('확인창을 다시 열거나 새로고침·재로그인한 뒤에도 Retry-After를 지킨다', async ({ page }) => {
  let memberId = '10';
  let calls = 0;
  await page.clock.install();
  await page.route('**/auth/csrf', route => sendSession(route, memberId));
  await page.route('**/auth/login', route => {
    memberId = '10';
    return route.fulfill({ json: { memberId, displayName: '판매자' } });
  });
  await page.route(salesApi, route => sendSales(route, calls > 1
    ? [{ ...waiting, phase: 'CANCELLED', finalizedAt: cancelledAt }] : [waiting]));
  await page.route(cancelPath, route => {
    calls += 1;
    expect(route.request().postData()).toBeNull();
    return calls === 1
      ? route.fulfill({ status: 503, headers: { 'Retry-After': '60' }, json: { code: 'AUCTION_CANCEL_PROCESSING_TIMEOUT' } })
      : route.fulfill({ json: { auctionId, status: 'CANCELLED', cancelledAt } });
  });
  await page.goto(salesPath);
  const dialog = await openCancellation(page);
  await confirm(dialog).click();
  await expect(dialog.getByRole('alert')).toContainText('취소 결과를 확인하지 못했습니다.');
  await expect(confirm(dialog)).toBeDisabled();
  const saved = await storedCancellation(page);
  const { retryAt } = JSON.parse(saved);
  expect(retryAt).toBeGreaterThan(await page.evaluate(() => Date.now()));
  await dialog.getByRole('button', { name: '닫기' }).click();
  const recover = page.getByRole('button', { name: `${waiting.itemName} 취소 결과 다시 확인` });
  await recover.click();
  const recoveryDialog = page.getByRole('dialog', { name: '판매 취소 결과 확인' });
  const retry = recoveryDialog.getByRole('button', { name: '다시 확인' });
  await expect(retry).toBeDisabled();
  await page.reload();
  expect(await storedCancellation(page)).toBe(saved);
  await recover.click();
  await expect(retry).toBeDisabled();

  memberId = null;
  await page.reload();
  await page.getByRole('link', { name: '로그인', exact: true }).click();
  await page.getByLabel('로그인 ID').fill('seller');
  await page.getByLabel('비밀번호').fill('seller-password');
  await page.getByRole('button', { name: '로그인', exact: true }).click();
  await expect(page).toHaveURL(salesPath);
  expect(await storedCancellation(page)).toBe(saved);
  await recover.click();
  await expect(retry).toBeDisabled();
  expect(calls).toBe(1);
  await page.clock.fastForward(60_000);
  await expect(retry).toBeEnabled();
  expect(calls).toBe(1);
  await retry.click();
  await expect(page.getByText('판매 경매를 취소했습니다.')).toBeVisible();
  expect(await storedCancellation(page)).toBeNull();
  expect(calls).toBe(2);
});

test('첫 취소 제출의 CSRF 발급이 지연되면 확인창을 다시 열어도 Retry-After를 지킨다', async ({ page }) => {
  let limitNextCsrf = false;
  let csrfCalls = 0;
  let cancelPosts = 0;
  await page.clock.install();
  await page.route('**/auth/csrf', route => {
    csrfCalls++;
    if (limitNextCsrf) {
      limitNextCsrf = false;
      return route.fulfill({ status: 503, headers: { 'Retry-After': '5' }, json: { code: 'AUTH_CSRF_SESSION_CAPACITY' } });
    }
    return sendSession(route);
  });
  await page.route(salesApi, route => sendSales(route, cancelPosts === 0 ? [waiting]
    : [{ ...waiting, phase: 'CANCELLED', finalizedAt: cancelledAt }]));
  await page.route(cancelPath, route => {
    cancelPosts++;
    return route.fulfill({ json: { auctionId, status: 'CANCELLED', cancelledAt } });
  });

  await page.goto(salesPath);
  const dialog = await openCancellation(page);
  limitNextCsrf = true;
  await confirm(dialog).click();
  await expect(dialog.getByRole('alert')).toHaveText('취소 요청을 준비하지 못했습니다. 다시 시도해 주세요.');
  const callsAfterLimit = csrfCalls;
  expect(await storedCancellation(page)).toBeNull();
  await dialog.getByRole('button', { name: '닫기' }).click();
  await openCancellation(page);
  await expect(confirm(dialog)).toBeDisabled({ timeout: 1_000 });
  expect(csrfCalls).toBe(callsAfterLimit);
  expect(cancelPosts).toBe(0);
  await page.clock.fastForward(5_000);
  await confirm(dialog).click();
  await expect(page.getByText('판매 경매를 취소했습니다.')).toBeVisible();
  expect(cancelPosts).toBe(1);
});

test('취소 응답을 잃고 확인창을 닫아도 대기 목록에서 빠진 경매의 취소 결과를 확인한다', async ({ page }) => {
  let calls = 0;
  let delayReload = false;
  const reloaded = Promise.withResolvers();
  await page.route('**/auth/csrf', route => sendSession(route));
  await page.route(salesApi, async route => {
    if (delayReload) await reloaded.promise;
    await sendSales(route, calls === 0 ? [waiting] : []);
  });
  await page.route(cancelPath, route => {
    calls += 1;
    return calls === 1 ? route.abort('failed') : route.fulfill({ json: { auctionId, status: 'CANCELLED', cancelledAt } });
  });
  await page.goto(salesPath + '?phase=WAITING');
  const dialog = await openCancellation(page);
  await confirm(dialog).click();
  await expect(dialog.getByRole('alert')).toContainText('취소 결과를 확인하지 못했습니다.');
  await dialog.getByRole('button', { name: '닫기' }).click();
  await expect(page.getByText('이 단계의 판매 경매가 없습니다.')).toBeVisible();
  await expect(page.getByRole('button', { name: '판매 취소', exact: true })).toHaveCount(0);

  const recover = page.getByRole('button', { name: `경매 #${auctionId} 취소 결과 다시 확인` });
  await recover.focus();
  await recover.press('Enter');
  const recoveryDialog = page.getByRole('dialog', { name: '판매 취소 결과 확인' });
  await expect(recoveryDialog).toBeVisible();
  try {
    delayReload = true;
    await page.keyboard.press('Escape');
    await expect(recover).toHaveCount(0);
  } finally {
    reloaded.resolve();
  }
  await expect(recover).toBeFocused();
  expect(calls).toBe(1);
  await recover.press('Enter');
  await recoveryDialog.getByRole('button', { name: '다시 확인' }).click();
  await expect(page.getByText('판매 경매를 취소했습니다.')).toBeVisible();
  await expect(recover).toHaveCount(0);
  expect(await storedCancellation(page)).toBeNull();
  expect(calls).toBe(2);
});

test('확인창을 연 뒤 계정이 바뀌면 이전 판매 경매를 취소하지 않는다', async ({ page }) => {
  let memberId = '10';
  let calls = 0;
  await page.route('**/auth/csrf', route => sendSession(route, memberId));
  await page.route(salesApi, route => sendSales(route, memberId === '10' ? [waiting] : [], memberId));
  await page.route(cancelPath, route => {
    calls += 1;
    return route.fulfill({ status: 403 });
  });
  await page.goto(salesPath);
  const dialog = await openCancellation(page);
  memberId = '11';
  await confirm(dialog).click();
  await expect(dialog).toHaveCount(0);
  await expect(page.getByRole('alert')).toContainText('로그인한 계정이 바뀌었습니다.');
  await expect(page.getByText('아직 등록한 경매가 없습니다.')).toBeVisible();
  expect(calls).toBe(0);
  expect(await storedCancellation(page)).toBeNull();
});

test('취소 요청에서 세션이 만료되면 기존 목록을 비우고 같은 필터로 로그인할 수 있다', async ({ page }) => {
  await page.route('**/auth/csrf', route => sendSession(route));
  await page.route(salesApi, route => sendSales(route, [waiting]));
  await page.route(cancelPath, route => route.fulfill({ status: 401, json: { code: 'AUTH_REQUIRED' } }));
  await page.goto(salesPath + '?phase=WAITING');
  await confirm(await openCancellation(page)).click();
  await expect(page.getByRole('dialog')).toHaveCount(0);
  await expect(page.getByRole('list', { name: '판매 경매' })).toHaveCount(0);
  const login = await page.getByRole('link', { name: '로그인', exact: true }).getAttribute('href');
  expect(new URL(login, page.url()).searchParams.get('returnTo')).toBe(salesPath + '?phase=WAITING');
  expect(JSON.parse(await storedCancellation(page))).toEqual({ memberId: '10', auctionId, retryAt: 0 });
});

test('복구 제출 중 CSRF 오류는 기록을 유지하고 확정 거절은 해당 기록만 삭제한다', async ({ page }) => {
  const siblingKey = 'rpg-auction:pending-cancellation:10:2';
  let calls = 0;
  await page.route('**/auth/csrf', route => sendSession(route));
  await page.route(salesApi, route => sendSales(route, [{ ...waiting, phase: 'BIDDING' }]));
  await page.route(cancelPath, route => {
    calls += 1;
    return calls === 1
      ? route.fulfill({ status: 403, json: { code: 'AUTH_CSRF_INVALID' } })
      : route.fulfill({ status: 409, json: { code: 'AUCTION_CANCEL_WINDOW_EXPIRED' } });
  });
  await page.goto(salesPath);
  const saved = JSON.stringify({ memberId: '10', auctionId, retryAt: 0 });
  await page.evaluate(({ key, saved, sibling }) => {
    sessionStorage.setItem(key, saved);
    sessionStorage.setItem(sibling, JSON.stringify({ memberId: '10', auctionId: '2', retryAt: 0 }));
  }, { key: storageKey, saved, sibling: siblingKey });
  await page.reload();
  const recover = page.getByRole('button', { name: `${waiting.itemName} 취소 결과 다시 확인` });
  await recover.click();
  const dialog = page.getByRole('dialog', { name: '판매 취소 결과 확인' });
  const retry = dialog.getByRole('button', { name: '다시 확인' });
  await retry.click();
  await expect(dialog.getByRole('alert')).toContainText('보안 토큰을 확인하지 못했습니다.');
  expect(await storedCancellation(page)).toBe(saved);
  await retry.click();
  await expect(page.getByRole('alert')).toHaveText('취소 유예 시간이 끝났습니다.');
  expect(await storedCancellation(page)).toBeNull();
  expect(await page.evaluate(key => sessionStorage.getItem(key), siblingKey)).not.toBeNull();
});
