import { expect, test } from '@playwright/test';

const bidsApi = /\/me\/bids(?:\?|$)/;
const itemsApi = /\/me\/items(?:\?|$)/;
const oldBid = { bidId: '91', auctionId: '7', amount: 100, acceptedAt: '2026-11-25T03:00:00Z' };
const newBid = { ...oldBid, bidId: '92', auctionId: '8' };
const oldItem = { itemId: '2', itemName: '이전 회원의 검', status: 'AVAILABLE', holdingAuctionId: null };
const newItem = { ...oldItem, itemId: '3', itemName: '현재 회원의 방패' };

function sendPage(route, memberId, items, nextCursor = null) {
  return route.fulfill({ json: { memberId, items, nextCursor } });
}

function search(request) {
  return new URL(request.url()).search;
}

for (const [path, api, firstItem, secondItem, firstLabel, secondLabel] of [
  ['/account/bids', bidsApi, oldBid, newBid, '경매 #7', '경매 #8'],
  ['/account/inventory', itemsApi, oldItem, newItem, oldItem.itemName, newItem.itemName],
]) {
  test(path + '에서 첫 페이지 응답이 늦으면 최신 회원을 확인한 뒤 표시한다', async ({ page }) => {
    let memberId = '10';
    const started = Promise.withResolvers();
    const finish = Promise.withResolvers();
    await page.route('**/auth/csrf', route => route.fulfill({ json: {
      headerName: 'X-CSRF-TOKEN', token: 'test-csrf', memberId,
    } }));
    await page.route(api, async route => {
      const fetchedFor = memberId;
      if (fetchedFor === '10') {
        started.resolve();
        await finish.promise;
      }
      return sendPage(route, fetchedFor, fetchedFor === '10' ? [firstItem] : [secondItem]);
    });

    try {
      await page.goto(path);
      await started.promise;
      memberId = '11';
    } finally {
      finish.resolve();
    }
    await expect(page.getByRole('button', { name: '다시 시도' })).toBeVisible();
    await expect(page.getByRole('listitem')).toHaveCount(0);
    await expect(page.getByText(firstLabel, { exact: true })).toHaveCount(0);
    await page.getByRole('button', { name: '다시 시도' }).click();
    await expect(page.getByRole('listitem').getByRole('heading')).toHaveText(secondLabel);
  });
}

test('다른 탭에서 로그아웃하고 로그인하면 이전 회원의 목록과 진행 중인 조회를 버린다', async ({ page: bids, context }) => {
  const inventory = await context.newPage();
  const slowInventory = await context.newPage();
  const account = await context.newPage();
  const finishOldPages = Promise.withResolvers();
  const oldBidsPending = Promise.withResolvers();
  const oldItemsPending = Promise.withResolvers();
  const newRequests = [];
  let memberId = '10';

  await context.route('**/auth/csrf', route => route.fulfill({ json: {
    headerName: 'X-CSRF-TOKEN', token: 'test-csrf', memberId,
  } }));
  await context.route('**/auth/logout', async route => {
    memberId = undefined;
    await route.fulfill({ status: 204 });
  });
  await context.route('**/auth/login', async route => {
    memberId = '11';
    await route.fulfill({ json: {} });
  });
  await context.route('**/me/wallet', route => memberId === undefined
    ? route.fulfill({ status: 401, json: { code: 'AUTH_REQUIRED' } })
    : route.fulfill({ json: { memberId, availableGold: 500 } }));
  await context.route('**/auctions/7', route => route.fulfill({ json: {
    auctionId: '7', itemName: '연습검', phase: 'OPEN', startingBidGold: 100, highestBidGold: null,
    listedAt: '2026-11-25T03:00:00Z', startsAt: '2026-11-25T03:05:00Z',
    endsAt: '2026-11-25T15:05:00Z', finalizedAt: null,
  } }));

  await context.route(bidsApi, async route => {
    const query = search(route.request());
    if (memberId === '11') {
      newRequests.push(['bids', query]);
      return sendPage(route, memberId, [newBid]);
    }
    if (memberId === undefined) return route.fulfill({ status: 401 });
    if (!query) return sendPage(route, memberId, [oldBid], 'old-bids-cursor');
    oldBidsPending.resolve();
    await finishOldPages.promise;
    return sendPage(route, '10', [{ ...oldBid, bidId: '90', auctionId: '6' }]);
  });
  await context.route(itemsApi, async route => {
    const query = search(route.request());
    if (memberId === '11') {
      newRequests.push(['items', query]);
      return sendPage(route, memberId, [newItem]);
    }
    if (memberId === undefined) return route.fulfill({ status: 401 });
    if (route.request().frame().page() !== slowInventory) return sendPage(route, memberId, [oldItem], 'old-items-cursor');
    oldItemsPending.resolve();
    await finishOldPages.promise;
    return sendPage(route, '10', [oldItem]);
  });

  try {
    await bids.goto('/account/bids');
    await inventory.goto('/account/inventory');
    await slowInventory.goto('/account/inventory');
    await account.goto('/market/7');
    await expect(bids.getByRole('listitem')).toContainText('경매 #7');
    await expect(inventory.getByRole('listitem')).toContainText(oldItem.itemName);
    await inventory.getByRole('button', { name: '판매 등록' }).click();
    await expect(inventory.getByRole('dialog')).toContainText(oldItem.itemName);
    await bids.getByRole('button', { name: '더 보기' }).click();
    await Promise.all([oldBidsPending.promise, oldItemsPending.promise]);

    const aborted = [
      bids.waitForEvent('requestfailed', request => bidsApi.test(request.url()) && !!search(request)),
      slowInventory.waitForEvent('requestfailed', request => itemsApi.test(request.url())),
    ];
    await account.getByRole('button', { name: '로그아웃' }).click();
    for (const tab of [bids, inventory, slowInventory]) {
      await expect(tab.getByRole('alert')).toContainText('로그인해 주세요.');
      await expect(tab.getByRole('listitem')).toHaveCount(0);
      await expect(tab.getByRole('button', { name: '더 보기' })).toHaveCount(0);
    }
    await expect(inventory.getByRole('dialog')).toHaveCount(0);
    await Promise.all(aborted);

    await account.getByRole('link', { name: '로그인', exact: true }).click();
    await account.getByLabel('로그인 ID').fill('second-member');
    await account.getByLabel('비밀번호').fill('SecondPass!234');
    await account.getByRole('button', { name: '로그인', exact: true }).click();
    const newRecord = bids.getByRole('listitem');
    await expect(newRecord.getByRole('heading')).toHaveText('경매 #8');
    await expect(newRecord.getByText('100 Gold', { exact: true })).toBeVisible();
    for (const tab of [inventory, slowInventory]) {
      await expect(tab.getByRole('listitem').getByRole('heading')).toHaveText([newItem.itemName]);
    }
    expect(newRequests.sort()).toEqual([['bids', ''], ['items', ''], ['items', '']]);
  } finally {
    finishOldPages.resolve();
  }
});

test('세션 알림을 받지 못해도 탭으로 돌아오면 기존 목록을 비우고 조회 대기를 지킨다', async ({ page }) => {
  const requests = [];
  let loggedIn = true;
  await page.clock.install({ time: new Date('2026-11-25T04:00:00Z') });
  await page.clock.pauseAt(new Date('2026-11-25T04:01:00Z'));
  await page.route('**/auth/csrf', route => route.fulfill({ json: {
    headerName: 'X-CSRF-TOKEN', token: 'test-csrf', memberId: loggedIn ? '10' : undefined,
  } }));
  await page.route(itemsApi, route => {
    const query = search(route.request());
    requests.push(query);
    if (!loggedIn) return route.fulfill({ status: 401, json: { code: 'AUTH_REQUIRED' } });
    if (!query) return sendPage(route, '10', [oldItem], 'old-items-cursor');
    return route.fulfill({ status: 503, headers: { 'Retry-After': '5' },
      json: { code: 'INVENTORY_QUERY_PROCESSING_TIMEOUT' } });
  });
  await page.goto('/account/inventory');
  await page.getByRole('button', { name: '더 보기' }).click();
  await expect(page.getByRole('button', { name: '다시 시도' })).toBeDisabled();
  await expect(page.getByRole('listitem')).toContainText(oldItem.itemName);
  loggedIn = false;
  await page.evaluate(() => {
    window.dispatchEvent(new Event('blur'));
    window.dispatchEvent(new Event('focus'));
    document.dispatchEvent(new Event('visibilitychange'));
  });

  await expect(page.getByRole('listitem')).toHaveCount(0);
  await page.clock.runFor(4_999);
  expect(requests).toEqual(['', '?cursor=old-items-cursor']);
  await page.clock.runFor(1);
  await expect(page.getByRole('alert')).toHaveText('인벤토리를 보려면 로그인해 주세요.');
  expect(requests).toEqual(['', '?cursor=old-items-cursor']);
});
