import { inventoryPath, myBidsPath, mySalesPath, walletPath } from '../market/marketRoutes';

const links = [
  ['/market', '경매 목록으로'],
  [inventoryPath, '내 인벤토리'],
  [myBidsPath, '내 입찰 내역'],
  [mySalesPath, '내 판매 경매'],
  [walletPath, '내 Gold 지갑'],
] as const;

export function AccountHistoryNav({ current, search = '' }: {
  current: typeof myBidsPath | typeof mySalesPath | typeof walletPath;
  search?: string;
}) {
  return (
    <nav className="market-links account-history-nav" aria-label="내 경매 메뉴">
      {links.map(([href, label]) => (
        <a className="market-back" key={href}
          href={href === current ? href + search : href} aria-current={href === current ? 'page' : undefined}>
          {label}
        </a>
      ))}
    </nav>
  );
}
