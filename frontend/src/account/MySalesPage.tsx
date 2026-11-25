import { useCallback, useEffect, useState } from 'react';
import { subscribeToSessionChanges } from '../auth/sessionChanges';
import { goldFormat, timeFormat } from '../market/auctionPresentation';
import { phases, type AuctionDetail } from '../market/auctionQuery';
import { inventoryPath, loginHref, mySalesPath, readMySalesPhase } from '../market/marketRoutes';
import { fetchMySales } from './mySalesQuery';
import { useAccountPage } from './useAccountPage';
import '../market/market.css';

function saleTiming(auction: AuctionDetail) {
  if (auction.finalizedAt !== null) {
    return { label: auction.phase === 'CANCELLED' ? '취소' : '정산', date: auction.finalizedAt };
  }
  if (auction.phase === 'WAITING') return { label: '시작', date: auction.startsAt };
  return { label: '마감', date: auction.endsAt };
}

function SaleResults({ items }: { items: AuctionDetail[] }) {
  return (
    <ul className="market-results" aria-label="판매 경매">
      {items.map(auction => {
        const { label, date } = saleTiming(auction);
        const priceLabel = auction.phase === 'SOLD' ? '낙찰가'
          : auction.highestBidGold === null ? '시작가' : '최고가';
        return (
          <li className="market-row" key={auction.auctionId}>
            <div className="market-item">
              <h2><a href={`/market/${auction.auctionId}`}>{auction.itemName}</a></h2>
              <span className="market-phase" data-phase={auction.phase}>{phases[auction.phase]}</span>
            </div>
            <div className="market-time sales-timing">
              <time dateTime={auction.listedAt}>등록 {timeFormat.format(new Date(auction.listedAt))}</time>
              <time dateTime={date}>{label} {timeFormat.format(new Date(date))}</time>
            </div>
            <div className="market-price">
              <span>{priceLabel}</span>
              <strong>{goldFormat.format(auction.highestBidGold ?? auction.startingBidGold)} <small>Gold</small></strong>
            </div>
          </li>
        );
      })}
    </ul>
  );
}

export function MySalesPage() {
  const [phase] = useState(() => readMySalesPhase(window.location.search));
  const readPage = useCallback((cursor: string | null, signal: AbortSignal, memberId?: string) =>
    fetchMySales(phase, cursor, signal, memberId), [phase]);
  const { view, load, reload, expireSession, retryBlocked } = useAccountPage(readPage);
  const login = loginHref(mySalesPath, phase === undefined ? '' : `?${new URLSearchParams({ phase })}`);

  useEffect(() => {
    function revalidateOnFocus() {
      if (document.visibilityState === 'visible') reload({ respectRetryAfter: true });
    }

    const unsubscribe = subscribeToSessionChanges(change => {
      if (change === 'logout') expireSession();
      else reload();
    });
    window.addEventListener('focus', revalidateOnFocus);
    return () => {
      unsubscribe();
      window.removeEventListener('focus', revalidateOnFocus);
    };
  }, [expireSession, reload]);

  return (
    <main className="market">
      <header className="market-heading">
        <div className="market-heading-content">
          <span className="market-brand">RPG 경매장</span>
          <h1>내 판매 경매</h1>
        </div>
      </header>
      <div className="market-content">
        <nav className="market-links" aria-label="경매 메뉴">
          <a className="market-back" href="/market">경매 목록으로</a>
          <a className="market-back" href={inventoryPath}>내 인벤토리</a>
        </nav>
        <form className="market-filters" action={mySalesPath} method="get">
          <div className="market-select">
            <label htmlFor="sales-phase">경매 단계</label>
            <select id="sales-phase" name="phase" defaultValue={phase ?? ''}>
              <option value="">전체</option>
              {Object.entries(phases).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
            </select>
          </div>
          <button type="submit">적용</button>
        </form>
        {view.status === 'loading' && <p className="market-message" role="status">판매 경매를 불러오는 중입니다.</p>}
        {view.status === 'login-required' && (
          <div className="market-message">
            <p role="alert">판매 경매를 보려면 로그인해 주세요.</p>
            <a className="market-back" href={login}>로그인</a>
          </div>
        )}
        {view.status === 'failed' && (
          <div className="market-message">
            <p role="alert">판매 경매를 불러오지 못했습니다.</p>
            <button type="button" disabled={retryBlocked} onClick={() => void load()}>다시 시도</button>
          </div>
        )}
        {view.status === 'ready' && (view.items.length > 0 ? <SaleResults items={view.items} /> : (
          <p className="market-message" role="status">
            {phase === undefined ? '아직 등록한 경매가 없습니다.' : '이 단계의 판매 경매가 없습니다.'}
          </p>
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
                {view.more === 'failed' && <p role="alert">다음 판매 경매를 불러오지 못했습니다.</p>}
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
