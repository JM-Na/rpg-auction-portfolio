import { expect, test } from '@playwright/test';

const inventory = '/account/inventory';
const available = { itemId: '9223372036854775807', itemName: '새벽길 연습검', status: 'AVAILABLE', holdingAuctionId: null };
const auctionId = '9223372036854775806';
const held = { ...available, status: 'AUCTION_HELD', holdingAuctionId: auctionId };
const startsAt = '2026-11-27T10:05:00Z';
const endsAt = '2026-11-28T10:05:00Z';
const saleRequests = /\/auctions$/;
const csrfToken = 'test-sale-token';
const prefix = 'rpg-auction:pending-registration:';

function receipt(route) {
  return route.fulfill({ status: 201, headers: { Location: '/auctions/' + auctionId }, json: {
    ...route.request().postDataJSON(), auctionId, status: 'OPEN', listedAt: '2026-11-27T10:00:00Z', startsAt, endsAt,
  } });
}

function list(route, items = [available], memberId = '7') {
  return route.fulfill({ json: { memberId, items, nextCursor: null } });
}

function token(route, memberId = '7', value = csrfToken) {
  return route.fulfill({ json: { headerName: 'X-CSRF-TOKEN', token: value, memberId: memberId ?? undefined } });
}

async function stubInventory(page) {
  await page.route('**/me/items', route => list(route));
  await page.route('**/auth/csrf', route => token(route));
}

async function openForm(page) {
  await page.getByRole('button', { name: '판매 등록', exact: true }).click();
  return page.getByRole('dialog', { name: '판매 등록' });
}

async function fillForm(form, gold = '500', duration = '12') {
  await form.getByLabel('시작가 (Gold)').fill(gold);
  await form.getByLabel('경매 기간').selectOption(duration);
}

async function pending(page) {
  return page.evaluate(start => Object.keys(sessionStorage)
    .filter(key => key.startsWith(start)).map(key => JSON.parse(sessionStorage.getItem(key))), prefix);
}

function register(form) {
  return form.getByRole('button', { name: '경매 등록', exact: true });
}

async function recover(page) {
  await page.getByRole('button', { name: '등록 요청 복구', exact: true }).click();
  const form = page.getByRole('dialog', { name: '등록 요청 복구' });
  await form.getByRole('button', { name: '같은 요청으로 다시 제출' }).click();
}

async function login(page, user) {
  await page.getByRole('link', { name: '로그인', exact: true }).click();
  await page.getByLabel('로그인 ID').fill(user);
  await page.getByLabel('비밀번호').fill('test-only-registration');
  await page.getByRole('button', { name: '로그인', exact: true }).click();
  await expect(page).toHaveURL(inventory);
}

test('모바일 키보드 영역에 등록 폼이 들어오고 Escape로 원래 아이템 버튼에 돌아간다', async ({ page }) => {
  await page.setViewportSize({ width: 320, height: 640 });
  await stubInventory(page);
  await page.goto(inventory);

  const opener = page.getByRole('button', { name: '판매 등록', exact: true });
  await opener.focus();
  await opener.press('Enter');
  const form = page.getByRole('dialog', { name: '판매 등록' });
  await expect(form.getByLabel('시작가 (Gold)')).toBeFocused();
  await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth)).toBe(320);

  // 레이아웃 자체는 유지한 채 모바일 키보드가 보이는 영역을 줄이는 경우를 재현한다.
  await page.evaluate(() => {
    Object.defineProperties(window.visualViewport, {
      height: { value: 350 },
      offsetTop: { value: 75 },
    });
    window.visualViewport.dispatchEvent(new Event('resize'));
  });
  await expect.poll(async () => {
    const bounds = await form.boundingBox();
    return bounds !== null && bounds.x >= 0 && bounds.x + bounds.width <= 320
      && bounds.y >= 75 && bounds.y + bounds.height <= 425;
  }).toBe(true);

  await page.keyboard.press('Tab');
  await expect(form.getByLabel('경매 기간')).toBeFocused();
  await page.keyboard.press('Tab');
  await expect(register(form)).toBeFocused();
  await page.keyboard.press('Enter');
  await expect(form.getByLabel('시작가 (Gold)')).toHaveAttribute('aria-invalid', 'true');
  const close = form.getByRole('button', { name: '닫기', exact: true });
  await close.scrollIntoViewIfNeeded();
  await expect(close).toBeInViewport();
  await page.keyboard.press('Escape');
  await expect(form).toHaveCount(0);
  await expect(opener).toBeFocused();
});

test('등록 복구창을 닫으면 회원 재확인 뒤 같은 복구 버튼으로 초점이 돌아온다', async ({ page }) => {
  const checked = Promise.withResolvers();
  let delayAccountCheck = false;
  let posts = 0;
  await page.route('**/me/items', route => list(route));
  await page.route('**/auth/csrf', async route => {
    if (delayAccountCheck) await checked.promise;
    await token(route);
  });
  await page.route(saleRequests, route => {
    posts += 1;
    return route.abort('failed');
  });
  await page.goto(inventory);
  const form = await openForm(page);
  await fillForm(form);
  await register(form).click();

  const recovery = page.getByRole('button', { name: '등록 요청 복구', exact: true });
  await recovery.focus();
  await recovery.press('Enter');
  await expect(page.getByRole('dialog', { name: '등록 요청 복구' })).toBeVisible();
  try {
    delayAccountCheck = true;
    await page.keyboard.press('Escape');
    await expect(recovery).toHaveCount(0);
  } finally {
    checked.resolve();
  }
  await expect(recovery).toBeFocused();
  expect(posts).toBe(1);
});

test('탭에 돌아와 같은 회원이 확인되면 판매 등록 입력과 진행 중인 제출을 유지한다', async ({ page }) => {
  let revalidate;
  const finishSale = Promise.withResolvers();
  const salePending = Promise.withResolvers();
  await page.route('**/me/items', async route => {
    await revalidate?.promise;
    return list(route);
  });
  await page.route('**/auth/csrf', route => token(route));
  await page.route(saleRequests, async route => {
    salePending.resolve();
    await finishSale.promise;
    return receipt(route);
  });
  await page.goto(inventory);
  const form = await openForm(page);
  await fillForm(form, '650', '24');

  async function returnToInventory() {
    revalidate = Promise.withResolvers();
    await page.evaluate(() => {
      window.dispatchEvent(new Event('blur'));
      window.dispatchEvent(new Event('focus'));
    });
    await expect(form).toHaveCount(0);
    await expect(page.getByRole('listitem')).toHaveCount(0);
  }

  try {
    await returnToInventory();
    revalidate.resolve();
    await expect(form.getByLabel('시작가 (Gold)')).toHaveValue('650');
    await expect(form.getByLabel('경매 기간')).toHaveValue('24');

    await register(form).click();
    await salePending.promise;
    await returnToInventory();
    finishSale.resolve();
    revalidate.resolve();
    await expect(form.getByRole('status')).toHaveText('경매 등록 완료');
    expect(await pending(page)).toEqual([]);
  } finally {
    finishSale.resolve();
    revalidate?.resolve();
  }
});

for (const [session, memberId] of [['같은 회원', '7'], ['다른 회원', '8'], ['로그아웃', undefined]]) {
  test(`탭 복귀 조회가 503이면 대기 후 재확인한다 · ${session}`, async ({ page }) => {
    let requests = 0;
    let activeMember = '7';
    const otherItem = { ...available, itemId: '2', itemName: '다른 회원의 방패' };
    await page.clock.install({ time: new Date('2026-11-25T04:00:00Z') });
    await page.clock.pauseAt(new Date('2026-11-25T04:01:00Z'));
    await page.route('**/auth/csrf', route => token(route, activeMember ?? null));
    await page.route('**/me/items', route => {
      requests += 1;
      if (requests === 1) return list(route);
      if (requests === 2) return route.fulfill({ status: 503, headers: { 'Retry-After': '1' },
        json: { code: 'INVENTORY_QUERY_PROCESSING_TIMEOUT' } });
      if (!memberId) return route.fulfill({ status: 401, json: { code: 'AUTH_REQUIRED' } });
      return list(route, [memberId === '7' ? available : otherItem], memberId);
    });
    await page.goto(inventory);
    const form = await openForm(page);
    await fillForm(form, '650', '24');
    await page.evaluate(() => {
      window.dispatchEvent(new Event('blur'));
      window.dispatchEvent(new Event('focus'));
    });
    const retry = page.getByRole('button', { name: '다시 시도' });
    await expect(retry).toBeDisabled();
    await expect(form).toHaveCount(0);
    await expect(page.getByRole('listitem')).toHaveCount(0);
    await page.clock.runFor(999);
    await expect(retry).toBeDisabled();
    expect(requests).toBe(2);
    await page.clock.runFor(1);
    activeMember = memberId;
    await retry.click();

    if (memberId === '7') {
      await expect(form.getByLabel('시작가 (Gold)')).toHaveValue('650');
      await expect(form.getByLabel('경매 기간')).toHaveValue('24');
    } else {
      if (memberId === '8') await expect(page.getByRole('listitem')).toContainText(otherItem.itemName);
      else await expect(page.getByRole('alert')).toHaveText('인벤토리를 보려면 로그인해 주세요.');
      await expect(form).toHaveCount(0);
    }
    expect(requests).toBe(memberId ? 3 : 2);
  });
}

test('시작가 경계와 기간 직접 선택을 검증하고 중복 제출 없이 성공 안내에서 상세로 이동한다', async ({ page }) => {
  const sent = [];
  const release = Promise.withResolvers();
  await stubInventory(page);
  await page.route(saleRequests, async route => {
    sent.push({ body: route.request().postDataJSON(), csrf: route.request().headers()['x-csrf-token'] });
    await release.promise;
    return receipt(route);
  });
  await page.route('**/auctions/' + auctionId, route => route.fulfill({ json: {
    auctionId, itemName: available.itemName, phase: 'SOLD', startingBidGold: 1_000_000_000,
    highestBidGold: 1_000_000_000, listedAt: '2026-11-27T10:00:00Z', startsAt, endsAt,
    finalizedAt: '2026-11-28T10:05:01Z',
  } }));
  await page.route('**/me/wallet', route => route.fulfill({ status: 401, json: { code: 'AUTH_REQUIRED' } }));
  await page.goto(inventory);
  const form = await openForm(page);
  await expect(form).toContainText(available.itemName);
  await expect(form).toContainText('등록 후 5분');
  await expect(form.getByLabel('경매 기간')).toHaveValue('');
  await register(form).click();
  await expect(form.getByLabel('경매 기간')).toHaveAttribute('aria-invalid', 'true');
  await expect(form.getByLabel('시작가 (Gold)')).toHaveAttribute('aria-invalid', 'true');
  for (const invalid of ['0', '1.5', '1e3', '1000000001']) {
    await fillForm(form, invalid);
    await register(form).click();
    await expect(form.getByLabel('시작가 (Gold)')).toHaveAttribute('aria-invalid', 'true');
  }
  expect(sent).toHaveLength(0);
  await fillForm(form, '1000000000', '24');
  try {
    await form.locator('form').evaluate(element => { element.requestSubmit(); element.requestSubmit(); });
    await expect(form.getByRole('button', { name: '제출 중' })).toBeDisabled();
    await expect.poll(() => sent.length).toBe(1);
    const [saved] = await pending(page);
    expect(sent[0]).toEqual({ body: { itemId: available.itemId, startingBidGold: 1_000_000_000, durationHours: 24,
      requestId: expect.stringMatching(/^[0-9a-f-]{36}$/) }, csrf: csrfToken });
    expect(saved).toEqual({ memberId: '7', retryAt: expect.any(Number), request: sent[0].body });
  } finally {
    release.resolve();
  }
  await expect(form.getByRole('status')).toHaveText('경매 등록 완료');
  expect(await pending(page)).toEqual([]);
  await expect(form.locator('time')).toHaveCount(2);
  await expect(form.locator('time').first()).toHaveAttribute('datetime', startsAt);
  await form.getByRole('link', { name: '경매 상세 보기' }).click();
  await expect(page).toHaveURL('/market/' + auctionId);
  await expect(page.getByRole('heading', { name: available.itemName })).toBeVisible();
});

test('503은 새로고침 후에도 Retry-After를 지키고 그 뒤 동일 본문과 UUID로 복구한다', async ({ page }) => {
  const sent = [];
  await page.clock.install({ time: new Date('2026-11-25T04:00:00Z') });
  await page.clock.pauseAt(new Date('2026-11-25T04:01:00Z'));
  await stubInventory(page);
  await page.route(saleRequests, route => {
    sent.push(route.request().postDataJSON());
    return sent.length === 1 ? route.fulfill({ status: 503, headers: { 'Retry-After': '1' },
      json: { code: 'AUCTION_REGISTRATION_LOCK_TIMEOUT', retryable: true } }) : receipt(route);
  });
  await page.goto(inventory);
  const form = await openForm(page);
  await fillForm(form, '1');
  await register(form).click();
  const recovery = page.getByRole('button', { name: '등록 요청 복구', exact: true });
  await expect(recovery).toBeDisabled();
  await page.reload();
  await expect(recovery).toBeDisabled();
  await page.clock.runFor(999);
  await expect(recovery).toBeDisabled();
  expect(sent).toHaveLength(1);
  await page.clock.runFor(1);
  await recover(page);
  await expect(page.getByRole('status')).toHaveText('경매 등록 완료');
  expect(sent).toEqual([sent[0], sent[0]]);
  expect(sent[0].startingBidGold).toBe(1);
});

test('503의 재시도 시각 저장이 실패해도 새로고침과 재진입 후 대기 시간을 지킨다', async ({ page }) => {
  const sent = [];
  await page.clock.install({ time: new Date('2026-11-25T04:00:00Z') });
  await page.clock.pauseAt(new Date('2026-11-25T04:01:00Z'));
  await page.addInitScript(start => {
    const setItem = Storage.prototype.setItem;
    Storage.prototype.setItem = function (key, value) {
      if (key.startsWith(start) && JSON.parse(value).retryAt > Date.now()) {
        throw new DOMException('Storage quota exceeded', 'QuotaExceededError');
      }
      return setItem.call(this, key, value);
    };
  }, prefix);
  await stubInventory(page);
  await page.route('**/auctions?**', route => route.fulfill({ json: { items: [], nextCursor: null } }));
  await page.route(saleRequests, route => {
    sent.push(route.request().postDataJSON());
    return sent.length === 1 ? route.fulfill({ status: 503, headers: { 'Retry-After': '1' },
      json: { code: 'AUCTION_REGISTRATION_LOCK_TIMEOUT', retryable: true } }) : receipt(route);
  });
  await page.goto(inventory);
  const form = await openForm(page);
  await fillForm(form);
  await register(form).click();
  const retry = page.getByRole('button', { name: '등록 요청 복구', exact: true });
  await expect(retry).toBeDisabled({ timeout: 2_000 });
  await page.clock.runFor(200);
  await page.reload();
  await expect(retry).toBeDisabled({ timeout: 2_000 });
  await page.getByRole('link', { name: '경매 목록으로' }).click();
  await page.getByRole('link', { name: '내 인벤토리' }).click();
  await expect(retry).toBeDisabled({ timeout: 2_000 });
  await page.clock.runFor(799);
  await expect(retry).toBeDisabled();
  await expect(retry).toBeVisible();
  expect(sent).toHaveLength(1);
  expect((await pending(page))[0].request).toEqual(sent[0]);
  const deadlineKey = 'rpg-auction:registration-retry-at:' + sent[0].requestId;
  expect(await page.evaluate(key => localStorage.getItem(key), deadlineKey)).toMatch(/^\d+$/);
  await page.clock.runFor(1);
  await recover(page);
  await expect(page.getByRole('status')).toHaveText('경매 등록 완료');
  expect(sent).toEqual([sent[0], sent[0]]);
  expect(await page.evaluate(key => localStorage.getItem(key), deadlineKey)).toBeNull();
});

test('응답 유실과 401을 지나 다른 계정은 복구할 수 없고 원래 계정은 보관 중인 아이템을 복구한다', async ({ page }) => {
  let member = '7';
  const sent = [];
  await page.route('**/me/items', route => {
    if (!member) return route.fulfill({ status: 401, json: { code: 'AUTH_REQUIRED' } });
    return list(route, member === '7' && sent.length > 0 ? [held] : [available], member);
  });
  await page.route('**/auth/csrf', route => token(route, member));
  await page.route('**/auth/login', route => {
    member = route.request().postDataJSON().loginId === 'same-seller' ? '7' : '8';
    return route.fulfill({ json: { memberId: member } });
  });
  await page.route(saleRequests, route => {
    sent.push({ member, body: route.request().postDataJSON() });
    if (sent.length === 1) return route.abort();
    if (sent.length === 2) {
      member = null;
      return route.fulfill({ status: 401, json: { code: 'AUTH_REQUIRED' } });
    }
    return receipt(route);
  });
  await page.goto(inventory);
  const form = await openForm(page);
  await fillForm(form);
  await register(form).click();
  await expect(page.getByRole('button', { name: '등록 요청 복구' })).toBeVisible();
  await page.reload();
  await expect(page.getByText('경매 보관 중')).toBeVisible();
  await expect(page.getByRole('button', { name: '판매 등록' })).toHaveCount(0);
  await recover(page);
  await expect(page.getByRole('listitem')).toHaveCount(0);
  await login(page, 'other-seller');
  await expect(page.getByRole('button', { name: '판매 등록' })).toBeVisible();
  await expect(page.getByRole('button', { name: '등록 요청 복구' })).toHaveCount(0);
  expect(sent).toHaveLength(2);
  expect(await pending(page)).toHaveLength(1);
  member = null;
  await page.reload();
  await login(page, 'same-seller');
  await recover(page);
  await expect(page.getByRole('link', { name: '경매 상세 보기' })).toHaveAttribute('href', '/market/' + auctionId);
  expect(sent).toEqual([sent[0], sent[0], sent[0]]);
  expect(await pending(page)).toEqual([]);
});

test('모달을 연 뒤 세션의 회원이 바뀌면 저장과 신규 등록을 모두 막는다', async ({ page }) => {
  let member = '7';
  const sent = [];
  await page.route('**/me/items', route => list(route, member === '7' ? [available] : [], member));
  await page.route('**/auth/csrf', route => token(route, member));
  await page.route(saleRequests, route => { sent.push(route.request()); return receipt(route); });
  await page.goto(inventory);
  const form = await openForm(page);
  await fillForm(form);
  member = '8';
  await register(form).click();
  await expect(page.getByRole('status')).toHaveText('보유한 아이템이 없습니다.');
  expect(sent).toEqual([]);
  expect(await pending(page)).toEqual([]);
});

test('복구 모달을 열고 계정을 바꿔도 기존 요청을 전송하지 않는다', async ({ page }) => {
  let member = '7';
  const sent = [];
  await page.route('**/me/items', route => list(route, member === '7' ? [available] : [], member));
  await page.route('**/auth/csrf', route => token(route, member));
  await page.route(saleRequests, route => { sent.push(route.request().postDataJSON()); return route.abort(); });
  await page.goto(inventory);
  const form = await openForm(page);
  await fillForm(form);
  await register(form).click();
  await page.getByRole('button', { name: '등록 요청 복구' }).click();
  await expect(page.getByRole('dialog')).toContainText('500 Gold');
  member = '8';
  await page.getByRole('button', { name: '같은 요청으로 다시 제출' }).click();
  await expect(page.getByRole('status')).toHaveText('보유한 아이템이 없습니다.');
  expect(sent).toHaveLength(1);
  expect(await pending(page)).toHaveLength(1);
});

test('403이면 토큰을 갱신하고 사용자 확인 후 같은 요청을 제출한다', async ({ page }) => {
  const sent = [];
  const headers = [];
  let csrfFetches = 0;
  await stubInventory(page);
  await page.route('**/auth/csrf', route => token(route, '7', ++csrfFetches <= 3 ? 'old-token' : 'new-token'));
  await page.route(saleRequests, route => {
    sent.push(route.request().postDataJSON());
    headers.push(route.request().headers()['x-csrf-token']);
    return sent.length === 1 ? route.fulfill({ status: 403, json: { code: 'AUTH_CSRF_INVALID' } }) : receipt(route);
  });
  await page.goto(inventory);
  const form = await openForm(page);
  await fillForm(form);
  await register(form).click();
  await expect(form.getByRole('alert')).toContainText('보안 토큰을 갱신했습니다.');
  expect(csrfFetches).toBe(4);
  expect(sent).toHaveLength(1);
  await form.getByRole('button', { name: '같은 요청으로 다시 제출' }).click();
  await expect(form.getByRole('status')).toHaveText('경매 등록 완료');
  expect(headers).toEqual(['old-token', 'new-token']);
  expect(sent).toEqual([sent[0], sent[0]]);
});

test('서버 400을 입력 옆에 표시하고 수정 후 새 UUID로 제출한다', async ({ page }) => {
  const sent = [];
  await stubInventory(page);
  await page.route(saleRequests, route => {
    sent.push(route.request().postDataJSON());
    return sent.length === 1 ? route.fulfill({ status: 400, json: { code: 'AUCTION_INVALID_REQUEST',
      errors: [{ field: 'startingBidGold', code: 'OUT_OF_RANGE' }] } }) : receipt(route);
  });
  await page.goto(inventory);
  const form = await openForm(page);
  await fillForm(form);
  await register(form).click();
  await expect(form.getByLabel('시작가 (Gold)')).toHaveAttribute('aria-invalid', 'true');
  expect(await pending(page)).toEqual([]);
  await form.getByLabel('시작가 (Gold)').fill('501');
  await register(form).click();
  await expect(form.getByRole('status')).toHaveText('경매 등록 완료');
  expect(sent[1].requestId).not.toBe(sent[0].requestId);
  expect(sent[1].startingBidGold).toBe(501);
});

test('복구 중 400을 받아도 이전 등록이 확정될 때까지 같은 요청을 보존한다', async ({ page }) => {
  const sent = [];
  await stubInventory(page);
  await page.route(saleRequests, route => {
    sent.push(route.request().postDataJSON());
    if (sent.length === 1) return route.abort();
    if (sent.length === 2) return route.fulfill({ status: 400, json: { code: 'AUCTION_INVALID_REQUEST',
      errors: [{ code: 'MALFORMED_JSON' }] } });
    return receipt(route);
  });
  await page.goto(inventory);
  const form = await openForm(page);
  await fillForm(form);
  await register(form).click();
  await recover(page);
  await expect(page.getByRole('alert')).toContainText('이전 등록 결과는 아직 확인하지 못했습니다.');
  expect((await pending(page))[0].request).toEqual(sent[0]);
  await recover(page);
  await expect(page.getByRole('status')).toHaveText('경매 등록 완료');
  expect(sent).toEqual([sent[0], sent[0], sent[0]]);
  expect(await pending(page)).toEqual([]);
});

for (const [status, code, message] of [
  [404, 'AUCTION_ITEM_NOT_FOUND', '등록할 아이템을 찾을 수 없습니다.'],
  [409, 'AUCTION_ITEM_ALREADY_LISTED', '이미 경매에 보관 중인 아이템입니다.'],
  [409, 'AUCTION_REQUEST_CONFLICT', '이 요청 ID로 다른 등록 내용이 이미 확정됐습니다.'],
]) {
  test(code + '을 구분하고 확정된 요청을 자동으로 다시 보내지 않는다', async ({ page }) => {
    let sent = 0;
    await stubInventory(page);
    await page.route(saleRequests, route => {
      sent += 1;
      return route.fulfill({ status, json: { code } });
    });
    await page.goto(inventory);
    const form = await openForm(page);
    await fillForm(form);
    await register(form).click();
    await expect(form.getByRole('alert')).toContainText(message);
    expect(await pending(page)).toEqual([]);
    await form.getByRole('button', { name: '닫기' }).click();
    await expect(page.getByRole('button', { name: '판매 등록' })).toBeVisible();
    expect(sent).toBe(1);
  });
}
