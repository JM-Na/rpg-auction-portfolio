import { inventoryPath, loginHref, mySalesPath, walletPath } from '../market/marketRoutes';
import { fetchAccountPage } from './accountPageQuery';
import { InventorySales, type InventoryItem } from './InventorySales';
import { useAccountPage } from './useAccountPage';
import '../market/market.css';

function fetchInventory(cursor: string | null, signal: AbortSignal, previousMember?: string) {
  return fetchAccountPage<InventoryItem>('/me/items', 'INVENTORY_QUERY_INVALID_REQUEST', cursor, signal, previousMember);
}

export function MyInventoryPage() {
  const { view, load, retryBlocked, sessionCheck, retryFirstPage, reload, expireSession } =
    useAccountPage(fetchInventory, { watchSession: true });
  const visibleStatus = sessionCheck ?? view.status;

  return (
    <main className="market">
      <header className="market-heading">
        <div className="market-heading-content">
          <span className="market-brand">RPG 경매장</span>
          <h1>내 인벤토리</h1>
        </div>
      </header>
      <div className="market-content">
        <nav className="market-links" aria-label="경매 메뉴">
          <a className="market-back" href="/market">경매 목록으로</a>
          <a className="market-back" href={mySalesPath}>내 판매 경매</a>
          <a className="market-back" href={walletPath}>내 Gold 지갑</a>
        </nav>
        {visibleStatus === 'loading' && <p className="market-message" role="status">인벤토리를 불러오는 중입니다.</p>}
        {visibleStatus === 'login-required' && (
          <div className="market-message">
            <p role="alert">인벤토리를 보려면 로그인해 주세요.</p>
            <a className="market-back" href={loginHref(inventoryPath)}>로그인</a>
          </div>
        )}
        {visibleStatus === 'failed' && (
          <div className="market-message">
            <p role="alert">인벤토리를 불러오지 못했습니다.</p>
            <button type="button" disabled={retryBlocked} onClick={retryFirstPage}>다시 시도</button>
          </div>
        )}
        {view.status === 'ready' && <InventorySales key={view.memberId} memberId={view.memberId}
          items={view.items} hidden={sessionCheck !== null}
          onRefresh={reload} onSessionExpired={expireSession} />}
        {sessionCheck === null && view.status === 'ready' && view.nextCursor !== null && (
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
