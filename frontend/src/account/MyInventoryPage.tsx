import { inventoryPath, loginHref, readAuctionId } from '../market/marketRoutes';
import { fetchAccountPage } from './accountPageQuery';
import { useAccountPage } from './useAccountPage';
import '../market/market.css';

type InventoryItem = { itemId: string; itemName: string } & (
  { status: 'AVAILABLE'; holdingAuctionId: null }
  | { status: 'AUCTION_HELD'; holdingAuctionId: string }
);

function fetchInventory(cursor: string | null, signal: AbortSignal) {
  return fetchAccountPage<InventoryItem>('/me/items', 'INVENTORY_QUERY_INVALID_REQUEST', cursor, signal);
}

function InventoryResults({ items }: { items: InventoryItem[] }) {
  return (
    <ul className="market-results" aria-label="보유 아이템">
      {items.map(({ itemId, itemName, status, holdingAuctionId }) => {
        const auctionId = status === 'AUCTION_HELD' && typeof holdingAuctionId === 'string'
          ? readAuctionId(holdingAuctionId) : null;
        return (
          <li className="market-row inventory-row" key={itemId}>
            <div className="market-item">
              <h2>{itemName}</h2>
              <span className="market-phase" data-status={status}>
                {status === 'AUCTION_HELD' ? '경매 보관 중' : '판매 가능'}
              </span>
            </div>
            {auctionId !== null && <a className="market-back" href={`/market/${auctionId}`}>경매 상세</a>}
          </li>
        );
      })}
    </ul>
  );
}

export function MyInventoryPage() {
  const { view, load, retryBlocked } = useAccountPage(fetchInventory);

  return (
    <main className="market">
      <header className="market-heading">
        <div className="market-heading-content">
          <span className="market-brand">RPG 경매장</span>
          <h1>내 인벤토리</h1>
        </div>
      </header>
      <div className="market-content">
        <a className="market-back" href="/market">경매 목록으로</a>
        {view.status === 'loading' && <p className="market-message" role="status">인벤토리를 불러오는 중입니다.</p>}
        {view.status === 'login-required' && (
          <div className="market-message">
            <p role="alert">인벤토리를 보려면 로그인해 주세요.</p>
            <a className="market-back" href={loginHref(inventoryPath)}>로그인</a>
          </div>
        )}
        {view.status === 'failed' && (
          <div className="market-message">
            <p role="alert">인벤토리를 불러오지 못했습니다.</p>
            <button type="button" disabled={retryBlocked} onClick={() => void load()}>다시 시도</button>
          </div>
        )}
        {view.status === 'ready' && (view.items.length > 0 ? <InventoryResults items={view.items} /> : (
          <p className="market-message" role="status">보유한 아이템이 없습니다.</p>
        ))}
        {view.status === 'ready' && view.nextCursor !== null && (
          <div className="market-pagination">
            {view.more === 'invalid-cursor' ? (
              <>
                <p role="alert">이 페이지를 이어 볼 수 없습니다.</p>
                <button type="button" onClick={() => void load()}>첫 페이지부터 다시 조회</button>
              </>
            ) : (
              <>
                {view.more === 'failed' && <p role="alert">다음 아이템을 불러오지 못했습니다.</p>}
                <button type="button" disabled={view.more === 'loading' || retryBlocked}
                  onClick={() => void load(view.nextCursor, view.memberId)}>
                  {view.more === 'loading' ? '불러오는 중' : view.more === 'failed' ? '다시 시도' : '더 보기'}
                </button>
              </>
            )}
          </div>
        )}
      </div>
    </main>
  );
}
