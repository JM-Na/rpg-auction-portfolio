import { expect, test } from '@playwright/test';

const auctionId = '42';
const path = '/market/42?q=연습검&phase=BIDDING';
const storageKey = 'rpg-auction:pending-bid:42:7';
const csrfHeader = 'X-CSRF-TOKEN';
const requestId = '53ea0063-0071-4bdf-b485-c9b8c17074cc';

function problem(route, status, code, headers = {}) {
  return route.fulfill({ status, json: { code }, headers });
}

function accept(route, request) {
  return route.fulfill({
    status: 201,
    json: { ...request, auctionId, bidId: '21', acceptedAt: new Date().toISOString() },
  });
}

async function setup(page, now = Date.now()) {
  const state = {
    memberId: '7', phase: 'BIDDING', highest: null, gold: 1000, posts: [], tokens: 0, detailRequests: 0,
    respond: accept, detailGate: null, tokenMember: undefined, switchAfterWallet: null,
  };
  const endsAt = new Date(now + 60_000).toISOString();
  const startsAt = new Date(now - 60_000).toISOString();
  await page.route('**/auctions/42', async route => {
    state.detailRequests += 1;
    await state.detailGate;
    return route.fulfill({ json: {
      auctionId, itemName: '새벽길 연습검', phase: state.phase, startingBidGold: 300,
      highestBidGold: state.highest, listedAt: startsAt, startsAt, endsAt, finalizedAt: null,
    } });
  });
  await page.route('**/me/wallet', route => {
    if (!state.memberId) return problem(route, 401, 'AUTH_REQUIRED');
    const wallet = { memberId: state.memberId, availableGold: state.gold, reservedGold: 1000 - state.gold, totalGold: 1000 };
    if (state.switchAfterWallet) {
      state.memberId = state.switchAfterWallet;
      state.switchAfterWallet = null;
    }
    return route.fulfill({ json: wallet });
  });
  await page.route('**/auth/csrf', route => route.fulfill({ json: {
    headerName: csrfHeader, token: 'token-' + (++state.tokens),
    memberId: (state.tokenMember === undefined ? state.memberId : state.tokenMember) ?? undefined,
  } }));
  await page.route('**/auth/logout', route => {
    state.memberId = null;
    return route.fulfill({ status: 204 });
  });
  await page.route('**/auctions/42/bids', async route => {
    const payload = route.request().postDataJSON();
    state.posts.push({ payload, memberId: state.memberId, csrf: await route.request().headerValue(csrfHeader) });
    return state.respond(route, payload);
  });
  return state;
}

function button(page, name) {
  return page.getByRole('button', { name, exact: true });
}

function savedBid(page) {
  return page.evaluate(key => JSON.parse(sessionStorage.getItem(key)), storageKey);
}

async function enterBid(page, amount = '350') {
  await button(page, '입찰하기').click();
  await page.getByLabel('입찰 금액', { exact: true }).fill(amount);
}

function announceSession(page, change) {
  return page.evaluate(event => {
    const channel = new BroadcastChannel('rpg-auction-session');
    channel.postMessage(event);
    channel.close();
  }, change);
}

function returnToTab(page) {
  return page.evaluate(() => {
    window.dispatchEvent(new Event('blur'));
    window.dispatchEvent(new Event('focus'));
  });
}

test('다른 탭에서 로그아웃하면 열린 복구 정보를 지우고 같은 회원만 저장한 입찰을 다시 확인한다', async ({ page, context }) => {
  const state = await setup(page);
  const other = await context.newPage();
  await other.goto('/login');
  await page.addInitScript(({ key, bid }) => sessionStorage.setItem(key, JSON.stringify(bid)),
    { key: storageKey, bid: { auctionId, memberId: '7', requestId, amount: 350 } });
  await page.goto(path);
  await button(page, '미확정 입찰 확인').click();
  await expect(page.getByText('원래 입찰 금액 350 Gold')).toBeVisible();

  state.memberId = null;
  await announceSession(other, 'logout');
  await expect(page.getByRole('dialog')).toHaveCount(0);
  await expect(page.getByRole('link', { name: '로그인', exact: true })).toBeVisible();
  expect((await savedBid(page)).requestId).toBe(requestId);
  state.memberId = '8';
  state.gold = 450;
  await announceSession(other, 'login');
  await button(page, '입찰하기').click();
  await expect(page.getByText('가용 Gold 450 Gold')).toBeVisible();
  await expect(page.getByText('원래 입찰 금액 350 Gold')).toHaveCount(0);

  state.memberId = '7';
  await announceSession(other, 'login');
  await button(page, '미확정 입찰 확인').click();
  await expect(page.getByText('원래 입찰 금액 350 Gold')).toBeVisible();
  expect((await savedBid(page)).requestId).toBe(requestId);
  expect(state.posts).toHaveLength(0);
});

test('탭 복귀 때 잔액과 입력을 숨기고 같은 회원일 때만 복원한다', async ({ page }) => {
  const state = await setup(page);
  const checked = Promise.withResolvers();
  const release = Promise.withResolvers();
  await page.goto(path);
  await enterBid(page, '375');
  await page.route('**/me/wallet', async route => {
    checked.resolve();
    await release.promise;
    await route.fulfill({ json: { memberId: '7', availableGold: 1000 } });
  }, { times: 1 });
  try {
    await returnToTab(page);
    await checked.promise;
    await expect(page.getByRole('dialog')).toHaveCount(0);
    await expect(page.getByText('가용 Gold 1,000 Gold')).toHaveCount(0);
  } finally {
    release.resolve();
  }
  await expect(page.getByRole('dialog').getByLabel('입찰 금액')).toHaveValue('375');
  state.memberId = null;
  await returnToTab(page);
  await expect(page.getByRole('link', { name: '로그인', exact: true })).toBeVisible();
  await expect(page.getByRole('dialog')).toHaveCount(0);
  await expect(page.getByText('가용 Gold 1,000 Gold')).toHaveCount(0);
  expect(state.posts).toHaveLength(0);
});

test('세션 전환 중에 끝난 이전 지갑 조회는 모달을 다시 열지 않는다', async ({ page, context }) => {
  const state = await setup(page);
  const other = await context.newPage();
  await other.goto('/login');
  await page.goto(path);
  await expect(page.getByText('로그인 상태', { exact: true })).toBeVisible();
  const started = Promise.withResolvers();
  const release = Promise.withResolvers();
  await page.route('**/me/wallet', async route => {
    started.resolve();
    await release.promise;
    await route.fulfill({ json: { memberId: '7', availableGold: 1000 } });
  }, { times: 1 });
  try {
    await button(page, '입찰하기').click();
    await started.promise;
    const cancelled = page.waitForEvent('requestfailed', request => new URL(request.url()).pathname === '/me/wallet');
    state.memberId = '8';
    state.gold = 450;
    await announceSession(other, 'login');
    await cancelled;
    await expect(button(page, '입찰하기')).toBeEnabled();
  } finally {
    release.resolve();
  }
  await expect(page.getByRole('dialog')).toHaveCount(0);
  await button(page, '입찰하기').click();
  await expect(page.getByText('가용 Gold 450 Gold')).toBeVisible();
  await expect(page.getByText('가용 Gold 1,000 Gold')).toHaveCount(0);
});

test('입찰 응답 전에 세션이 바뀌면 이전 성공 안내를 표시하지 않고 복구 기록을 유지한다', async ({ page, context }) => {
  const state = await setup(page);
  const other = await context.newPage();
  await other.goto('/login');
  const submitted = Promise.withResolvers();
  const reply = Promise.withResolvers();
  state.respond = async (route, payload) => {
    submitted.resolve();
    await reply.promise;
    return accept(route, payload);
  };
  await page.goto(path);
  try {
    await enterBid(page);
    await button(page, '입찰 제출').click();
    await submitted.promise;
    const cancelled = page.waitForEvent('requestfailed', request => request.method() === 'POST');
    state.memberId = '8';
    await announceSession(other, 'login');
    await cancelled;
    await expect(button(page, '입찰하기')).toBeEnabled();
  } finally {
    reply.resolve();
  }
  await expect(page.getByText('입찰 접수 완료 · 350 Gold')).toHaveCount(0);
  await expect(page.getByRole('dialog')).toHaveCount(0);
  expect((await savedBid(page)).requestId).toBe(state.posts[0].payload.requestId);
  state.memberId = '7';
  await announceSession(other, 'login');
  await button(page, '미확정 입찰 확인').click();
  await expect(page.getByText('원래 입찰 금액 350 Gold')).toBeVisible();
  expect(state.posts).toHaveLength(1);
});

test('입찰 모달의 금액에 초점을 두고 닫을 때 시작 버튼이나 경매 단계로 돌아간다', async ({ page }) => {
  const now = Date.now();
  await page.clock.install({ time: now });
  const state = await setup(page, now);
  await page.goto(path);

  const open = button(page, '입찰하기');
  const dialog = page.getByRole('dialog');
  await expect(open).toBeVisible();
  await open.focus();
  await page.keyboard.press('Enter');
  await expect(dialog.getByLabel('입찰 금액')).toBeFocused();

  await page.keyboard.press('Tab');
  await expect(button(dialog, '입찰 제출')).toBeFocused();
  await page.keyboard.press('Shift+Tab');
  await expect(dialog.getByLabel('입찰 금액')).toBeFocused();
  await page.keyboard.press('Escape');
  await expect(dialog).toHaveCount(0);
  await expect(open).toBeFocused();

  await page.keyboard.press('Space');
  await expect(dialog.getByLabel('입찰 금액')).toBeFocused();
  await button(dialog, '닫기').click();
  await expect(open).toBeFocused();

  await page.keyboard.press('Enter');
  await expect(dialog.getByLabel('입찰 금액')).toBeFocused();
  state.phase = 'PENDING_SETTLEMENT';
  await page.clock.fastForward(60_001);
  await expect(page.locator('[data-phase="PENDING_SETTLEMENT"]')).toBeVisible();
  await page.keyboard.press('Escape');
  await expect(dialog).toHaveCount(0);
  await expect(page.locator('.auction-detail-phase')).toBeFocused();
  expect(state.posts).toHaveLength(0);
});

test('좁고 짧은 화면에서 입찰 모달을 화면 안에 두고 오류와 닫기까지 스크롤할 수 있다', async ({ page }) => {
  const viewport = { width: 320, height: 350 };
  await page.setViewportSize(viewport);
  const state = await setup(page);
  await page.goto(path);
  await enterBid(page, '299');
  const dialog = page.getByRole('dialog');
  await button(dialog, '입찰 제출').click();
  const error = dialog.getByText(/300 Gold 이상/);
  await error.evaluate(element => element.scrollIntoView({ block: 'center' }));
  // 실행 환경마다 글자 높이와 스크롤 좌표의 소수점 처리에 차이가 있다.
  await expect(error).toBeInViewport({ ratio: 0.98 });
  const bounds = await dialog.boundingBox();
  expect(bounds.x).toBeGreaterThanOrEqual(0);
  expect(bounds.y).toBeGreaterThanOrEqual(0);
  expect(bounds.x + bounds.width).toBeLessThanOrEqual(viewport.width);
  expect(bounds.y + bounds.height).toBeLessThanOrEqual(viewport.height);
  await button(dialog, '닫기').click();
  await expect(dialog).toHaveCount(0);
  expect(state.posts).toHaveLength(0);
});

test('화면에 보이는 영역만 줄거나 이동하면 입찰 모달도 그 안으로 이동한다', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 });
  const state = await setup(page);
  await page.goto(path);
  await enterBid(page, '299');
  const dialog = page.getByRole('dialog');
  await page.evaluate(() => {
    Object.defineProperties(window.visualViewport, {
      height: { configurable: true, value: 300 },
      offsetTop: { configurable: true, value: 120 },
    });
    window.visualViewport.dispatchEvent(new Event('resize'));
  });
  const resized = await dialog.boundingBox();
  expect(resized.y).toBeGreaterThanOrEqual(120);
  expect(resized.y + resized.height).toBeLessThanOrEqual(420);
  expect(await page.evaluate(() => window.innerHeight)).toBe(844);

  await page.evaluate(() => {
    Object.defineProperty(window.visualViewport, 'offsetTop', { value: 165 });
    window.visualViewport.dispatchEvent(new Event('scroll'));
  });
  const moved = await dialog.boundingBox();
  expect(moved.y).toBeCloseTo(resized.y + 45, 0);
  await button(dialog, '입찰 제출').click();
  const error = dialog.getByText(/300 Gold 이상/);
  await error.evaluate(element => element.scrollIntoView({ block: 'center' }));
  const notice = await error.boundingBox();
  expect(notice.y).toBeGreaterThanOrEqual(165);
  expect(notice.y + notice.height).toBeLessThanOrEqual(465);
  await button(dialog, '닫기').click();
  await expect(dialog).toHaveCount(0);
  expect(state.posts).toHaveLength(0);
});

test('가격 검증과 중복 제출 방지 후 입찰 성공, 최고가와 지갑을 갱신한다', async ({ page }) => {
  const state = await setup(page);
  let complete;
  const responseArrives = new Promise(resolve => { complete = resolve; });
  state.respond = async (route, payload) => {
    await responseArrives;
    state.highest = payload.amount;
    state.gold -= payload.amount;
    await accept(route, payload);
  };
  await page.goto(path);
  await enterBid(page, '299');
  await expect(page.getByText('최소 입찰가 300 Gold')).toBeVisible();
  await button(page, '입찰 제출').click();
  await expect(page.getByText(/300 Gold 이상/)).toBeVisible();
  expect(state.posts).toHaveLength(0);
  await page.getByLabel('입찰 금액', { exact: true }).fill('350');
  await button(page, '입찰 제출').click();
  await expect(button(page, '제출 중')).toBeDisabled();
  await expect.poll(() => state.posts.length).toBe(1);
  expect(await savedBid(page)).toEqual({ ...state.posts[0].payload, auctionId, memberId: '7' });
  complete();
  await expect(page.getByText('입찰 접수 완료 · 350 Gold')).toBeVisible();
  expect(await savedBid(page)).toBeNull();
  await button(page, '입찰하기').click();
  await expect(page.getByText('최소 입찰가 351 Gold')).toBeVisible();
  await expect(page.getByText('가용 Gold 650 Gold')).toBeVisible();
  expect(state.posts).toHaveLength(1);
});

test('입찰 성공 안내의 링크로 내역을 열고 접수한 입찰을 확인한다', async ({ page }) => {
  const state = await setup(page);
  await page.route('**/me/bids', route => route.fulfill({ json: {
    memberId: state.memberId,
    items: state.posts.map(({ payload }) => ({
      auctionId, bidId: '21', amount: payload.amount, acceptedAt: '2026-11-25T03:00:00Z',
    })),
    nextCursor: null,
  } }));
  await page.goto(path);
  await expect(page.getByRole('link', { name: '내 입찰 내역' })).toHaveCount(0);
  await enterBid(page);
  await button(page, '입찰 제출').click();
  await expect(page.getByRole('status').getByText('입찰 접수 완료 · 350 Gold')).toBeFocused();
  const open = button(page, '입찰하기');
  const dialog = page.getByRole('dialog');
  await open.click();
  await expect(dialog.getByLabel('입찰 금액')).toBeFocused();
  await page.keyboard.press('Escape');
  await expect(open).toBeFocused();

  await page.keyboard.press('Enter');
  await expect(dialog.getByLabel('입찰 금액')).toBeFocused();
  await button(dialog, '닫기').click();
  await expect(open).toBeFocused();
  await expect(page.getByText('입찰 접수 완료 · 350 Gold')).toBeVisible();
  await page.getByRole('link', { name: '내 입찰 내역' }).click();
  await expect(page).toHaveURL('/account/bids');
  const record = page.getByRole('listitem');
  await expect(record.getByRole('heading')).toHaveText('경매 #42');
  await expect(record.getByText('350 Gold', { exact: true })).toBeVisible();
  expect(state.posts).toHaveLength(1);
});

test('응답 유실 후 새로고침과 세션 만료를 거쳐 같은 계정에서만 기존 요청을 복구한다', async ({ page }) => {
  const state = await setup(page);
  state.respond = route => route.abort('failed');
  await page.goto(path);
  await enterBid(page);
  await button(page, '입찰 제출').click();
  await expect(page.getByRole('alert')).toContainText('입찰 접수 여부를 확인 중');
  const original = await savedBid(page);

  state.memberId = null;
  await page.reload();
  await expect(page.getByRole('link', { name: '로그인', exact: true })).toBeVisible();
  expect(await savedBid(page)).toEqual(original);
  state.memberId = '8';
  await page.reload();
  await button(page, '입찰하기').click();
  await expect(page.getByText('원래 입찰 금액 350 Gold')).toHaveCount(0);
  await expect(button(page, '같은 요청으로 다시 제출')).toHaveCount(0);
  expect(state.posts).toHaveLength(1);

  state.memberId = '7';
  state.phase = 'SOLD';
  state.respond = accept;
  await page.reload();
  await button(page, '미확정 입찰 확인').click();
  await expect(page.getByText('원래 입찰 금액 350 Gold')).toBeVisible();
  expect(state.posts).toHaveLength(1);
  await button(page, '같은 요청으로 다시 제출').click();
  await expect(page.getByText('입찰 접수 완료 · 350 Gold')).toBeVisible();
  expect(state.posts.map(post => post.payload)).toEqual([
    { requestId: original.requestId, amount: original.amount }, { requestId: original.requestId, amount: original.amount },
  ]);
  expect(await savedBid(page)).toBeNull();
});

test('복원 뒤 서버 세션의 회원이 바뀌면 클릭해도 기존 입찰을 전송하지 않는다', async ({ page }) => {
  const state = await setup(page);
  await page.addInitScript(({ key, bid }) => sessionStorage.setItem(key, JSON.stringify(bid)),
    { key: storageKey, bid: { auctionId, memberId: '7', requestId, amount: 350 } });
  await page.goto(path);
  await button(page, '미확정 입찰 확인').click();
  await expect(page.getByText('원래 입찰 금액 350 Gold')).toBeVisible();
  state.memberId = '8';
  await button(page, '같은 요청으로 다시 제출').click();
  await expect(page.getByRole('alert')).toContainText('현재 로그인한 계정을 확인');
  await expect(page.getByText('원래 입찰 금액 350 Gold')).toHaveCount(0);
  expect(state.posts).toHaveLength(0);
  expect((await savedBid(page)).requestId).toBe(requestId);
});

test('새 입찰 모달을 연 뒤 계정이 바뀌면 기존 입력을 전송하지 않는다', async ({ page }) => {
  const state = await setup(page);
  await page.goto(path);
  await enterBid(page);
  state.memberId = '8';
  await button(page, '입찰 제출').click();
  await expect(page.getByRole('alert')).toContainText('현재 로그인한 계정을 확인');
  expect(state.posts).toHaveLength(0);
  expect(await savedBid(page)).toBeNull();
});

test('모달을 열기 전에 계정이 바뀌면 새 계정의 잔액으로 금액을 검증한다', async ({ page }) => {
  const state = await setup(page);
  await page.goto(path);
  await expect(page.getByText('로그인 상태', { exact: true })).toBeVisible();
  state.memberId = '8';
  state.gold = 325;
  await enterBid(page);
  await expect(page.getByText('가용 Gold 325 Gold')).toBeVisible();
  await expect(page.getByText('가용 Gold 1,000 Gold')).toHaveCount(0);
  await button(page, '입찰 제출').click();
  await expect(page.getByText('가용 Gold 이내의 금액을 입력해 주세요.')).toBeVisible();
  expect(state.posts).toHaveLength(0);
});

test('지갑을 받는 도중 계정이 바뀌면 모달을 열지 않는다', async ({ page }) => {
  const state = await setup(page);
  await page.goto(path);
  await expect(page.getByText('로그인 상태', { exact: true })).toBeVisible();
  state.switchAfterWallet = '8';
  await button(page, '입찰하기').click();
  await expect(page.getByRole('alert')).toContainText('현재 로그인한 계정을 확인');
  await expect(page.getByRole('dialog')).toHaveCount(0);
  expect(state.posts).toHaveLength(0);
});

test('지갑 조회 앞뒤의 계정이 같아도 그 사이 다른 회원의 지갑을 받으면 제출을 막는다', async ({ page }) => {
  const state = await setup(page);
  await page.goto(path);
  await expect(page.getByText('로그인 상태', { exact: true })).toBeVisible();
  await page.route('**/me/wallet', route => route.fulfill({
    json: { memberId: '8', availableGold: 325, reservedGold: 675, totalGold: 1000 },
  }), { times: 1 });
  await button(page, '입찰하기').click();
  await expect(page.getByRole('alert')).toContainText('현재 로그인한 계정을 확인');
  await expect(page.getByRole('dialog')).toHaveCount(0);
  await expect(page.getByText('가용 Gold 325 Gold')).toHaveCount(0);
  await expect(button(page, '입찰 제출')).toHaveCount(0);
  expect(state.posts).toHaveLength(0);
  await enterBid(page);
  await expect(page.getByText('가용 Gold 1,000 Gold')).toBeVisible();
});

test('판매자 본인 입찰 제한은 계정이 바뀌면 새 회원에 적용되지 않는다', async ({ page }) => {
  const state = await setup(page);
  state.respond = route => problem(route, 403, 'BID_SELLER_NOT_ALLOWED');
  await page.goto(path);
  await enterBid(page);
  await button(page, '입찰 제출').click();
  await expect(page.getByRole('alert')).toContainText('자신이 등록한 경매에는 입찰할 수 없습니다');
  await enterBid(page);
  await expect(button(page, '입찰 제출')).toBeDisabled();
  await button(page, '닫기').click();
  state.memberId = '8';
  state.respond = accept;
  await enterBid(page);
  await button(page, '입찰 제출').click();
  await expect(page.getByText('입찰 접수 완료 · 350 Gold')).toBeVisible();
  expect(state.posts.map(post => post.memberId)).toEqual(['7', '8']);
});

test('추월당한 최고 입찰자는 기존 상세 탭에서 새 최소 입찰가와 잔액으로 재입찰한다', async ({ page }) => {
  const state = await setup(page);
  state.highest = 350;
  state.gold = 650;
  state.respond = route => problem(route, 409, 'BID_ALREADY_HIGHEST');
  await page.goto(path);
  await enterBid(page, '351');
  await button(page, '입찰 제출').click();
  await expect(page.getByRole('alert')).toHaveText('이미 최고 입찰자입니다.');

  await button(page, '입찰하기').click();
  const dialog = page.getByRole('dialog');
  await expect(dialog.getByText('최소 입찰가 351 Gold')).toBeVisible();
  await expect(dialog.getByText('가용 Gold 650 Gold')).toBeVisible();
  await expect(button(page, '입찰 제출')).toBeDisabled();
  expect(state.posts).toHaveLength(1);
  await button(page, '닫기').click();

  const otherPage = await page.context().newPage();
  const other = await setup(otherPage);
  other.memberId = '8';
  other.highest = 350;
  other.respond = (route, payload) => {
    state.highest = payload.amount;
    state.gold = 1000;
    return accept(route, payload);
  };
  await otherPage.goto(path);
  await enterBid(otherPage, '450');
  await button(otherPage, '입찰 제출').click();
  await expect(otherPage.getByText('입찰 접수 완료 · 450 Gold')).toBeVisible();
  expect(other.posts[0].memberId).toBe('8');

  state.respond = accept;
  await expect(page.locator('.market-detail-facts').getByText('350 Gold', { exact: true })).toBeVisible();
  await enterBid(page, '451');
  await expect(dialog.getByText('최소 입찰가 451 Gold')).toBeVisible();
  await expect(dialog.getByText('가용 Gold 1,000 Gold')).toBeVisible();
  await expect(button(page, '입찰 제출')).toBeEnabled();
  await button(page, '입찰 제출').click();
  await expect(page.getByText('입찰 접수 완료 · 451 Gold')).toBeVisible();
  expect(state.posts.map(post => post.payload.amount)).toEqual([351, 451]);
  expect(state.posts[1].payload.requestId).not.toBe(state.posts[0].payload.requestId);
});

test('입찰 모달을 열기 전에 최신 상세가 마감 상태를 반환하면 신규 입찰을 막는다', async ({ page }) => {
  const state = await setup(page);
  await page.goto(path);
  const trigger = button(page, '입찰하기');
  await expect(trigger).toBeVisible();

  state.phase = 'SOLD';
  await trigger.click();
  await expect(page.locator('[data-phase="SOLD"]')).toBeVisible();
  await expect(trigger).toHaveCount(0);
  await expect(page.getByRole('dialog')).toHaveCount(0);
  expect(state.posts).toHaveLength(0);
  expect(await savedBid(page)).toBeNull();
});

test('입찰 모달을 열기 위한 상세 조회가 실패하면 다시 확인할 수 있다', async ({ page }) => {
  const state = await setup(page);
  await page.goto(path);
  const trigger = button(page, '입찰하기');
  await expect(trigger).toBeVisible();
  await page.route('**/auctions/42', route => problem(route, 503, 'AUCTION_QUERY_PROCESSING_TIMEOUT'), { times: 1 });

  await trigger.click();
  await expect(page.getByRole('alert')).toHaveText('경매 상태를 갱신하지 못했습니다.');
  await expect(page.getByRole('dialog')).toHaveCount(0);
  expect(state.posts).toHaveLength(0);
  await button(page, '다시 시도').click();
  await enterBid(page);
  await expect(page.getByText('최소 입찰가 300 Gold')).toBeVisible();
  await expect(button(page, '입찰 제출')).toBeEnabled();
  expect(state.posts).toHaveLength(0);
});

test('지갑 조회와 복구 사이에 세션이 만료되면 로그인으로 연결하고 요청은 보존한다', async ({ page }) => {
  const state = await setup(page);
  state.tokenMember = null;
  await page.addInitScript(({ key, bid }) => sessionStorage.setItem(key, JSON.stringify(bid)),
    { key: storageKey, bid: { auctionId, memberId: '7', requestId, amount: 350 } });
  await page.goto(path);
  await expect(page.getByRole('link', { name: '로그인', exact: true })).toBeVisible();
  await expect(button(page, '미확정 입찰 확인')).toHaveCount(0);
  expect(state.posts).toHaveLength(0);
  expect((await savedBid(page)).requestId).toBe(requestId);
});

test('탭에 돌아와도 503 Retry-After를 지킨 뒤 같은 ID와 금액을 보낸다', async ({ page }) => {
  const now = new Date();
  await page.clock.install({ time: now });
  const state = await setup(page, now.getTime());
  state.respond = (route, payload) => state.posts.length === 1
    ? problem(route, 503, 'BID_PROCESSING_TIMEOUT', { 'Retry-After': '4' }) : accept(route, payload);
  await page.goto(path);
  await enterBid(page);
  await button(page, '입찰 제출').click();
  await expect(button(page, '같은 요청으로 다시 제출')).toBeDisabled();
  await expect(page.getByRole('alert')).toContainText('입찰 접수 여부를 확인 중');
  await returnToTab(page);
  await expect.poll(() => state.tokens).toBeGreaterThan(3);
  await page.clock.fastForward(1_500);
  await expect(button(page, '같은 요청으로 다시 제출')).toBeDisabled();
  await page.clock.fastForward(4_000);
  await expect(button(page, '같은 요청으로 다시 제출')).toBeEnabled();
  expect(state.posts).toHaveLength(1);
  await button(page, '같은 요청으로 다시 제출').click();
  await expect(page.getByText('입찰 접수 완료 · 350 Gold')).toBeVisible();
  expect(state.posts[0].payload).toEqual(state.posts[1].payload);
});

test('뒤로 가기 캐시에서 복원해도 최초 입찰 Retry-After가 끝나야 재제출할 수 있다', async ({ page }) => {
  const now = new Date();
  await page.clock.install({ time: now });
  await page.clock.pauseAt(new Date(now.getTime() + 1_000));
  const state = await setup(page, now.getTime());
  state.respond = (route, payload) => state.posts.length === 1
    ? problem(route, 503, 'BID_PROCESSING_TIMEOUT', { 'Retry-After': '4' }) : accept(route, payload);
  await page.goto(path);
  await enterBid(page);
  await button(page, '입찰 제출').click();
  await expect(page.getByRole('alert')).toContainText('입찰 접수 여부를 확인 중');
  await page.clock.runFor(300);

  await page.evaluate(() => window.dispatchEvent(new PageTransitionEvent('pagehide', { persisted: true })));
  await expect(page.getByRole('dialog')).toHaveCount(0);
  await page.evaluate(() => window.dispatchEvent(new PageTransitionEvent('pageshow', { persisted: true })));
  await button(page, '미확정 입찰 확인').click();
  const submit = button(page, '같은 요청으로 다시 제출');
  await page.clock.runFor(3_699);
  await expect(submit).toBeDisabled({ timeout: 500 });
  expect(state.posts).toHaveLength(1);

  await page.clock.runFor(1);
  await expect(submit).toBeEnabled();
  expect(state.posts).toHaveLength(1);
  await submit.click();
  await expect(page.getByText('입찰 접수 완료 · 350 Gold')).toBeVisible();
  expect(state.posts[0].payload).toEqual(state.posts[1].payload);
});

test('CSRF 거절 뒤 토큰을 갱신하고 사용자의 재제출을 기다린다', async ({ page }) => {
  const state = await setup(page);
  state.respond = (route, payload) => state.posts.length === 1
    ? problem(route, 403, 'AUTH_CSRF_INVALID') : accept(route, payload);
  await page.goto(path);
  await enterBid(page);
  await button(page, '입찰 제출').click();
  await expect(page.getByRole('alert')).toContainText('보안 토큰을 갱신했습니다');
  expect(state.tokens).toBe(4);
  expect(state.posts).toHaveLength(1);
  await button(page, '같은 요청으로 다시 제출').click();
  await expect(page.getByText('입찰 접수 완료 · 350 Gold')).toBeVisible();
  expect(state.posts[0].payload).toEqual(state.posts[1].payload);
  expect(state.posts[0].csrf).not.toBe(state.posts[1].csrf);
});

test('경합으로 최고가가 오르면 현재가를 갱신하고 새 금액은 새 ID로 제출한다', async ({ page }) => {
  const state = await setup(page);
  state.respond = (route, payload) => {
    if (state.posts.length !== 1) return accept(route, payload);
    state.highest = 400;
    return problem(route, 409, 'BID_NOT_ABOVE_CURRENT_PRICE');
  };
  await page.goto(path);
  await enterBid(page);
  await button(page, '입찰 제출').click();
  await expect(page.getByRole('alert')).toContainText('최고가가 바뀌었습니다');
  await expect(page.getByText('최소 입찰가 401 Gold')).toBeVisible();
  expect(await savedBid(page)).toBeNull();
  await page.getByLabel('입찰 금액', { exact: true }).fill('450');
  await button(page, '입찰 제출').click();
  await expect(page.getByText('입찰 접수 완료 · 450 Gold')).toBeVisible();
  expect(state.posts[0].payload.requestId).not.toBe(state.posts[1].payload.requestId);
});

test('서버가 잔액 부족으로 거절하면 지갑을 다시 조회하고 확정 기록을 삭제한다', async ({ page }) => {
  const state = await setup(page);
  state.respond = route => {
    state.gold = 325;
    return problem(route, 409, 'BID_INSUFFICIENT_GOLD');
  };
  await page.goto(path);
  await enterBid(page);
  await button(page, '입찰 제출').click();
  await expect(page.getByRole('alert')).toContainText('가용 Gold가 부족합니다');
  await expect(page.getByText('가용 Gold 325 Gold')).toBeVisible();
  expect(await savedBid(page)).toBeNull();
});

test('앞선 응답을 잃은 뒤 입력 오류가 와도 미확정 요청을 보존한다', async ({ page }) => {
  const state = await setup(page);
  state.respond = route => state.posts.length === 1
    ? route.abort('failed') : problem(route, 400, 'BID_INVALID_REQUEST');
  await page.goto(path);
  await enterBid(page);
  await button(page, '입찰 제출').click();
  await expect(page.getByRole('alert')).toContainText('입찰 접수 여부를 확인 중');
  const original = await savedBid(page);
  await button(page, '같은 요청으로 다시 제출').click();
  await expect(page.getByRole('alert')).toContainText('이전 입찰의 접수 여부는 확인되지 않았습니다');
  expect(await savedBid(page)).toEqual(original);
  expect(state.posts[0].payload).toEqual(state.posts[1].payload);
});

async function withDeadlineClock(page) {
  const now = Date.parse('2026-11-24T10:00:00Z');
  await page.clock.install({ time: new Date(now - 60_000) });
  await page.clock.pauseAt(new Date(now));
  return setup(page, now);
}

test('마감 경계에서 신규 제출을 보류하고 브라우저가 앞서면 서버 단계를 다시 조회한다', async ({ page }) => {
  const state = await withDeadlineClock(page);
  await page.goto(path);
  await enterBid(page);
  const initialRequests = state.detailRequests;
  let release;
  state.detailGate = new Promise(resolve => { release = resolve; });
  try {
    await page.clock.runFor(60_001);
    await expect(button(page, '입찰 제출')).toBeDisabled();
    expect(state.posts).toHaveLength(0);
  } finally {
    release();
  }
  // 브라우저 시각이 앞서도 서버가 계속 BIDDING을 반환하면 입력을 허용한다.
  await expect(button(page, '입찰 제출')).toBeEnabled();
  state.phase = 'PENDING_SETTLEMENT';
  await page.clock.runFor(5_100);
  await expect(page.locator('[data-phase="PENDING_SETTLEMENT"]')).toBeVisible();
  await expect(button(page, '입찰 제출')).toBeDisabled();
  expect(state.posts).toHaveLength(0);
  expect(state.detailRequests).toBe(initialRequests + 2);
  await page.clock.runFor(10_000);
  expect(state.detailRequests).toBe(initialRequests + 2);
});

test('마감 자동 재조회 사이에 제출하면 새 서버 단계가 BIDDING일 때만 입찰한다', async ({ page }) => {
  const state = await withDeadlineClock(page);
  await page.goto(path);
  await enterBid(page);
  const initialRequests = state.detailRequests;
  await page.clock.runFor(60_001);
  await expect.poll(() => state.detailRequests).toBe(initialRequests + 1);
  await expect(button(page, '입찰 제출')).toBeEnabled();

  state.phase = 'PENDING_SETTLEMENT';
  await button(page, '입찰 제출').click();
  await expect(page.getByText('현재 이 경매에 입찰할 수 없습니다.')).toBeVisible();
  await expect(button(page, '입찰 제출')).toBeDisabled();
  expect(state.detailRequests).toBe(initialRequests + 2);
  expect(state.posts).toHaveLength(0);
  expect(await savedBid(page)).toBeNull();
});

test('제출 직전 마감 조회가 실패하면 모달에서 재조회하고 직접 다시 제출할 수 있다', async ({ page }) => {
  const state = await withDeadlineClock(page);
  await page.goto(path);
  await enterBid(page);
  const initialRequests = state.detailRequests;
  await page.clock.runFor(60_001);
  await expect.poll(() => state.detailRequests).toBe(initialRequests + 1);

  await page.route('**/auctions/42', route => problem(route, 503, 'AUCTION_QUERY_PROCESSING_TIMEOUT',
    { 'Retry-After': '1' }), { times: 1 });
  const modal = page.getByRole('dialog');
  const submit = modal.getByRole('button', { name: '입찰 제출', exact: true });
  const retry = modal.getByRole('button', { name: '경매 상태 다시 확인' });
  await submit.click();
  await expect(modal.getByRole('alert')).toHaveText('경매 상태를 확인하지 못했습니다.');
  await expect(submit).toBeDisabled();
  expect(state.posts).toHaveLength(0);
  expect(await savedBid(page)).toBeNull();

  const detailRequestsBeforeRetry = state.detailRequests;
  await expect(retry).toBeDisabled();
  await page.clock.runFor(999);
  await expect(retry).toBeDisabled();
  expect(state.detailRequests).toBe(detailRequestsBeforeRetry);
  await page.clock.runFor(1);
  await retry.click();
  await expect(submit).toBeEnabled();
  expect(state.detailRequests).toBe(detailRequestsBeforeRetry + 1);
  await expect(modal.getByLabel('입찰 금액')).toHaveValue('350');
  expect(state.posts).toHaveLength(0);
  await submit.click();
  await expect(page.getByText('입찰 접수 완료 · 350 Gold')).toBeVisible();
  expect(state.posts).toHaveLength(1);
});

test('명시적 로그아웃은 같은 탭의 미확정 입찰·등록·취소 요청을 삭제한다', async ({ page }) => {
  await setup(page);
  const registrationKey = 'rpg-auction:pending-registration:7:9';
  const cancellationKeys = ['rpg-auction:pending-cancellation:7:9', 'rpg-auction:pending-cancellation:8:10'];
  await page.addInitScript(({ key, bid }) => {
    sessionStorage.setItem(key, JSON.stringify(bid));
    sessionStorage.setItem('unrelated', 'saved');
  }, { key: storageKey, bid: { auctionId, memberId: '7', requestId, amount: 350 } });
  await page.goto(path);
  await page.evaluate(({ key, id }) => sessionStorage.setItem(key, JSON.stringify({ memberId: '7', retryAt: 0,
    request: { itemId: '9', startingBidGold: 350, durationHours: 12, requestId: id } })),
  { key: registrationKey, id: requestId });
  await page.evaluate(keys => {
    sessionStorage.setItem(keys[0], JSON.stringify({ memberId: '7', auctionId: '9', retryAt: 0 }));
    sessionStorage.setItem(keys[1], JSON.stringify({ memberId: '8', auctionId: '10', retryAt: 0 }));
  }, cancellationKeys);
  await expect(button(page, '미확정 입찰 확인')).toBeVisible();
  await button(page, '로그아웃').click();
  await expect(page.getByRole('link', { name: '로그인', exact: true })).toBeVisible();
  expect(await savedBid(page)).toBeNull();
  expect(await page.evaluate(key => sessionStorage.getItem(key), registrationKey)).toBeNull();
  expect(await page.evaluate(keys => keys.map(key => sessionStorage.getItem(key)), cancellationKeys)).toEqual([null, null]);
  expect(await page.evaluate(() => sessionStorage.getItem('unrelated'))).toBe('saved');
});
