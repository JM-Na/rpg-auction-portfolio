import { expect, test } from '@playwright/test';

const bid = { bidId: '8', auctionId: '9223372036854775807', amount: 999_999_999_500_000,
  acceptedAt: '2026-11-25T10:30:00Z' };
const sale = { auctionId: bid.auctionId, itemName: '성채병기고의새벽길장검'.repeat(4), phase: 'SOLD',
  startingBidGold: 100, highestBidGold: bid.amount, listedAt: '2026-11-24T10:00:00Z', startsAt: '2026-11-24T11:00:00Z',
  endsAt: '2026-11-25T11:00:00Z', finalizedAt: '2026-11-25T11:00:01Z' };

function supplyPage(route, item) {
  return route.fulfill({ json: { memberId: '7', items: [item], nextCursor: null } });
}

async function expectFits(locator) {
  await expect(locator).toBeInViewport();
  const dimensions = await locator.evaluate(element => ({
    content: element.scrollWidth,
    box: element.clientWidth,
    page: document.documentElement.scrollWidth,
    viewport: document.documentElement.clientWidth,
  }));
  expect(dimensions.content).toBeLessThanOrEqual(dimensions.box);
  expect(dimensions.page).toBe(dimensions.viewport);
}

for (const viewport of [{ width: 1440, height: 900 }, { width: 390, height: 844 }, { width: 320, height: 650 }]) {
  test(`${viewport.width}px에서 계정 메뉴, 입찰 금액, 낙찰 결과와 지갑 잔액을 확인할 수 있다`, async ({ page }) => {
    await page.setViewportSize(viewport);
    await page.route('**/auth/csrf', route => route.fulfill({ json: {
      headerName: 'X-CSRF-TOKEN', token: 'test-csrf', memberId: '7',
    } }));
    await page.route('**/me/bids', route => supplyPage(route, bid));
    await page.route('**/me/auctions', route => supplyPage(route, sale));
    await page.route('**/me/wallet', route => route.fulfill({ json: {
      memberId: '7', availableGold: bid.amount, reservedGold: 500_000, totalGold: 1_000_000_000_000_000,
    } }));

    await page.goto('/account/bids');
    await expect(page.getByText('성채 병기고', { exact: true })).toBeVisible();
    const nav = page.getByRole('navigation', { name: '내 경매 메뉴' });
    await expect(nav.getByRole('link', { name: '내 입찰 내역' })).toHaveAttribute('aria-current', 'page');
    await page.keyboard.press('Tab');
    const marketLink = nav.getByRole('link', { name: '경매 목록으로' });
    await expect(marketLink).toBeFocused();
    await expect(marketLink).toHaveCSS('outline-style', 'solid');
    await expect(marketLink).toHaveCSS('outline-color', 'rgb(255, 213, 161)');
    await expect(page.getByText('999,999,999,500,000 Gold', { exact: true })).toBeVisible();
    await expect(page.getByText('입찰 금액', { exact: true })).toBeVisible();
    await expectFits(page.getByRole('list', { name: '입찰 기록' }));

    await nav.getByRole('link', { name: '내 판매 경매' }).click();
    await expect(nav.getByRole('link', { name: '내 판매 경매' })).toHaveAttribute('aria-current', 'page');
    const saleList = page.getByRole('list', { name: '판매 경매' });
    await expect(saleList.getByRole('link', { name: sale.itemName })).toBeVisible();
    await expect(saleList.getByText('낙찰 완료', { exact: true })).toBeVisible();
    await expect(saleList.getByText('낙찰가', { exact: true })).toBeVisible();
    await expect(saleList.getByText('999,999,999,500,000 Gold', { exact: true })).toBeVisible();
    await expect(saleList.getByText(/^정산 /)).toHaveAttribute('datetime', sale.finalizedAt);
    await page.evaluate(() => document.fonts.ready.then(() => undefined));
    await expectFits(saleList);

    await nav.getByRole('link', { name: '내 Gold 지갑' }).click();
    await expect(nav.getByRole('link', { name: '내 Gold 지갑' })).toHaveAttribute('aria-current', 'page');
    const balances = page.getByLabel('Gold 잔액');
    await expect(balances.locator('dt')).toHaveText(['가용 Gold', '예약 Gold', '총 Gold']);
    await expect(balances.locator('dd')).toHaveText(['999,999,999,500,000 Gold', '500,000 Gold', '1,000,000,000,000,000 Gold']);
    await page.evaluate(() => document.fonts.ready.then(() => undefined));
    await expectFits(balances);
  });
}
