import { useCallback, useEffect, useRef, useState } from 'react';
import { flushSync } from 'react-dom';
import { subscribeToSessionChanges } from '../auth/sessionChanges';
import { goldFormat, timeFormat } from '../market/auctionPresentation';
import { phases, type AuctionDetail } from '../market/auctionQuery';
import { inventoryPath, loginHref, mySalesPath, readMySalesPhase, walletPath } from '../market/marketRoutes';
import { fetchMySales } from './mySalesQuery';
import { clearPendingCancellation, readPendingCancellations, type PendingCancellation } from './pendingCancellation';
import { SaleCancellationDialog, type CancellationNotice, type CancellationTarget } from './SaleCancellationDialog';
import { useAccountPage } from './useAccountPage';
import '../market/market.css';

function saleTiming(auction: AuctionDetail) {
  if (auction.finalizedAt !== null) {
    return { label: auction.phase === 'CANCELLED' ? '취소' : '정산', date: auction.finalizedAt };
  }
  if (auction.phase === 'WAITING') return { label: '시작', date: auction.startsAt };
  return { label: '마감', date: auction.endsAt };
}

function SaleResults({ items, unconfirmed, onCancel }: {
  items: AuctionDetail[];
  unconfirmed: PendingCancellation[];
  onCancel: (auction: AuctionDetail) => void;
}) {
  return (
    <ul className="market-results" aria-label="판매 경매">
      {items.map(auction => {
        const { label, date } = saleTiming(auction);
        const canCancel = auction.phase === 'WAITING' && !unconfirmed.some(target => target.auctionId === auction.auctionId);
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
              {canCancel && <button type="button" onClick={() => onCancel(auction)}>판매 취소</button>}
            </div>
          </li>
        );
      })}
    </ul>
  );
}

export function MySalesPage() {
  const [phase] = useState(() => readMySalesPhase(window.location.search));
  const [target, setTarget] = useState<CancellationTarget | null>(null);
  const [cancellationNotice, setCancellationNotice] = useState<CancellationNotice | null>(null);
  // 취소 POST 전 CSRF 대기는 판매 화면에서 확인창을 다시 열어도 유지한다.
  const csrfRetryDeadlines = useRef(new Map<string, number>());
  const readPage = useCallback((cursor: string | null, signal: AbortSignal, memberId?: string) =>
    fetchMySales(phase, cursor, signal, memberId), [phase]);
  const { view, load, reload, expireSession, retryBlocked } = useAccountPage(readPage);
  const login = loginHref(mySalesPath, phase === undefined ? '' : `?${new URLSearchParams({ phase })}`);
  // 판매 목록 조회를 마친 회원의 복구 기록만 읽는다.
  const unconfirmed = view.status === 'ready' ? readPendingCancellations(view.memberId).map(record => ({
    ...record,
    label: view.items.find(sale => sale.auctionId === record.auctionId)?.itemName ?? '경매 #' + record.auctionId,
    recovering: true,
  })) : [];

  useEffect(() => {
    function revalidateOnFocus() {
      if (document.visibilityState === 'visible') reload({ respectRetryAfter: true });
    }

    const unsubscribe = subscribeToSessionChanges(change => {
      setTarget(null);
      setCancellationNotice(null);
      csrfRetryDeadlines.current.clear();
      if (change === 'logout') expireSession();
      else reload();
    });
    function hideCachedDialog(event: PageTransitionEvent) {
      if (!event.persisted) return;
      flushSync(() => {
        setTarget(null);
        setCancellationNotice(null);
      });
    }
    window.addEventListener('focus', revalidateOnFocus);
    window.addEventListener('pagehide', hideCachedDialog);
    return () => {
      unsubscribe();
      window.removeEventListener('focus', revalidateOnFocus);
      window.removeEventListener('pagehide', hideCachedDialog);
    };
  }, [expireSession, reload]);

  function sessionChanged(expired: boolean) {
    setTarget(null);
    csrfRetryDeadlines.current.clear();
    if (expired) {
      setCancellationNotice(null);
      expireSession();
    } else {
      setCancellationNotice({ role: 'alert', message: '로그인한 계정이 바뀌었습니다. 현재 계정의 판매 경매를 확인해 주세요.' });
      reload();
    }
  }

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
          <a className="market-back" href={walletPath}>내 Gold 지갑</a>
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
        {cancellationNotice && <p className="market-message" role={cancellationNotice.role}>
          {cancellationNotice.message}
        </p>}
        {unconfirmed.map(sale => (
          <div className="market-message" key={sale.auctionId}>
            <p role="status">{sale.label}의 취소 결과를 확인하지 못했습니다.</p>
            <button type="button" aria-label={`${sale.label} 취소 결과 다시 확인`} onClick={() => {
              setCancellationNotice(null);
              setTarget(sale);
            }}>취소 결과 다시 확인</button>
          </div>
        ))}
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
        {view.status === 'ready' && (view.items.length > 0 ? (
          <SaleResults items={view.items} unconfirmed={unconfirmed} onCancel={({ auctionId, itemName }) => {
            setCancellationNotice(null);
            setTarget({ auctionId, label: itemName, memberId: view.memberId,
              retryAt: csrfRetryDeadlines.current.get(auctionId) ?? 0, recovering: false });
          }} />
        ) : (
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
        {target && (view.status === 'loading' || (view.status === 'ready' && view.memberId === target.memberId)) && (
          <SaleCancellationDialog key={target.auctionId} target={target}
            onCsrfRetryDelay={deadline => csrfRetryDeadlines.current.set(target.auctionId, deadline)}
            onFinish={notice => {
              csrfRetryDeadlines.current.delete(target.auctionId);
              setTarget(null);
              try {
                clearPendingCancellation(target);
                setCancellationNotice(notice);
              } catch {
                setCancellationNotice({ role: 'alert', message: notice.message + ' 저장된 취소 기록을 지우지 못했습니다.' });
              }
              reload();
            }}
            onDismiss={refresh => {
              setTarget(null);
              if (refresh) reload({ respectRetryAfter: true });
            }}
            onSessionChange={sessionChanged} />
        )}
      </div>
    </main>
  );
}
