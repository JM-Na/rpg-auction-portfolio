import { useCallback, useEffect, useRef, useState } from 'react';
import { flushSync } from 'react-dom';
import { subscribeToSessionChanges } from '../auth/sessionChanges';
import { AuctionHeading, AuctionItemArt } from '../market/AuctionArsenal';
import { goldFormat, timeFormat } from '../market/auctionPresentation';
import { phases, type AuctionDetail } from '../market/auctionQuery';
import { inventoryPath, loginHref, mySalesPath, readMySalesPhase } from '../market/marketRoutes';
import { AccountHistoryNav } from './AccountHistoryNav';
import { fetchMySales } from './mySalesQuery';
import { clearPendingCancellation, readPendingCancellations, type PendingCancellation } from './pendingCancellation';
import { SaleCancellationDialog, type CancellationNotice, type CancellationTarget } from './SaleCancellationDialog';
import { useAccountPage } from './useAccountPage';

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
          <li className="market-row account-sale-row" key={auction.auctionId}>
            <div className="account-item">
              <AuctionItemArt itemName={auction.itemName} />
              <div className="market-item">
                <h2><a href={`/market/${auction.auctionId}`}>{auction.itemName}</a></h2>
                <span className="market-phase" data-phase={auction.phase}>{phases[auction.phase]}</span>
              </div>
            </div>
            <div className="market-price">
              <span>{priceLabel}</span>
              <strong>{goldFormat.format(auction.highestBidGold ?? auction.startingBidGold)} <small>Gold</small></strong>
              {canCancel && <button type="button" onClick={() => onCancel(auction)}>판매 취소</button>}
            </div>
            <div className="market-time sales-timing">
              <time dateTime={date}>{label} {timeFormat.format(new Date(date))}</time>
              <time dateTime={auction.listedAt}>등록 {timeFormat.format(new Date(auction.listedAt))}</time>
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
  const resultStatus = useRef<HTMLParagraphElement>(null);
  const recoveryFocus = useRef<Pick<PendingCancellation, 'memberId' | 'auctionId'> | null>(null);
  // 취소 POST 전 CSRF 대기는 판매 화면에서 확인창을 다시 열어도 유지한다.
  const csrfRetryDeadlines = useRef(new Map<string, number>());
  const readPage = useCallback((cursor: string | null, signal: AbortSignal, memberId: string | undefined,
    onRetryDeadline: (retryAt: number) => void) => fetchMySales(phase, cursor, signal, memberId, onRetryDeadline), [phase]);
  const closeCancellation = useCallback(() => {
    // 세션을 다시 확인할 때 화면의 취소 상태를 닫는다. 미확정 기록은 회원별 복구에 사용한다.
    recoveryFocus.current = null;
    setTarget(null);
    setCancellationNotice(null);
  }, []);
  const { view, load, reload, expireSession, retryBlocked, sessionCheck, retryFirstPage, revalidateWhenReady } =
    useAccountPage(readPage, { onTabReturn: closeCancellation });
  const search = phase === undefined ? '' : `?${new URLSearchParams({ phase })}`;
  const login = loginHref(mySalesPath, search);
  const visibleStatus = sessionCheck ?? view.status;
  // 같은 조회에서 확인한 목록·커서·복구 기록만 함께 노출한다.
  const verifiedSales = sessionCheck === null && view.status === 'ready' ? view : null;
  const unconfirmed = verifiedSales ? readPendingCancellations(verifiedSales.memberId).map(record => ({
    ...record,
    label: verifiedSales.items.find(sale => sale.auctionId === record.auctionId)?.itemName ?? '경매 #' + record.auctionId,
    recovering: true,
  })) : [];

  useEffect(() => {
    // 취소 후 목록에서 시작 버튼이 사라질 수 있으므로 결과 안내를 다음 초점으로 사용한다.
    if (cancellationNotice) resultStatus.current?.focus();
  }, [cancellationNotice]);

  useEffect(() => {
    const unsubscribe = subscribeToSessionChanges(change => {
      closeCancellation();
      csrfRetryDeadlines.current.clear();
      if (change === 'logout') expireSession();
      else revalidateWhenReady();
    });
    function hideCachedDialog(event: PageTransitionEvent) {
      if (event.persisted) flushSync(closeCancellation);
    }
    window.addEventListener('pagehide', hideCachedDialog);
    return () => {
      unsubscribe();
      window.removeEventListener('pagehide', hideCachedDialog);
    };
  }, [closeCancellation, expireSession, revalidateWhenReady]);

  function sessionChanged(expired: boolean) {
    recoveryFocus.current = null;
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
    <main className="market auction-arsenal account-arsenal">
      <AuctionHeading title="내 판매 경매" />
      <div className="market-content">
        <AccountHistoryNav current={mySalesPath} search={search} />
        <form className="market-filters account-sale-filter" action={mySalesPath} method="get">
          <div className="market-select">
            <label htmlFor="sales-phase">경매 단계</label>
            <select id="sales-phase" name="phase" defaultValue={phase ?? ''}>
              <option value="">전체</option>
              {Object.entries(phases).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
            </select>
          </div>
          <button type="submit">적용</button>
        </form>
        {sessionCheck === null && cancellationNotice && (
          <div className="market-message account-result">
            <p ref={resultStatus} tabIndex={-1} role={cancellationNotice.role}>{cancellationNotice.message}</p>
            {cancellationNotice.role === 'status' && <a className="market-back" href={inventoryPath}>반환 아이템 확인</a>}
          </div>
        )}
        {unconfirmed.length > 0 && (
          <section className="market-message account-recovery" aria-labelledby="sales-recovery-heading">
            <h2 id="sales-recovery-heading">미확정 판매 취소</h2>
            {unconfirmed.map(sale => (
              <div className="inventory-recovery" key={sale.auctionId}>
                <span role="status">{sale.label}의 취소 결과를 확인하지 못했습니다.</span>
                <button type="button" aria-label={`${sale.label} 취소 결과 다시 확인`}
                  ref={button => {
                    // 재조회 뒤 같은 회원의 취소 기록을 찾되 사용자가 옮긴 초점은 유지한다.
                    const expected = recoveryFocus.current;
                    if (!button || expected?.memberId !== sale.memberId || expected.auctionId !== sale.auctionId) return;
                    recoveryFocus.current = null;
                    if (document.activeElement === document.body) button.focus();
                  }}
                  onClick={() => {
                    setCancellationNotice(null);
                    setTarget(sale);
                  }}>취소 결과 다시 확인</button>
              </div>
            ))}
          </section>
        )}
        {visibleStatus === 'loading' && (
          <p className="market-message account-history-message" role="status">판매 경매를 불러오는 중입니다.</p>
        )}
        {visibleStatus === 'login-required' && (
          <div className="market-message account-history-message">
            <p role="alert">판매 경매를 보려면 로그인해 주세요.</p>
            <a className="market-back" href={login}>로그인</a>
          </div>
        )}
        {visibleStatus === 'failed' && (
          <div className="market-message account-history-message">
            <p role="alert">판매 경매를 불러오지 못했습니다.</p>
            <button type="button" disabled={retryBlocked} onClick={retryFirstPage}>다시 시도</button>
            {retryBlocked && <p role="status">잠시 후 다시 시도할 수 있습니다.</p>}
          </div>
        )}
        {verifiedSales && (verifiedSales.items.length > 0 ? (
          <SaleResults items={verifiedSales.items} unconfirmed={unconfirmed} onCancel={({ auctionId, itemName }) => {
            setCancellationNotice(null);
            setTarget({ auctionId, label: itemName, memberId: verifiedSales.memberId,
              retryAt: csrfRetryDeadlines.current.get(auctionId) ?? 0, recovering: false });
          }} />
        ) : (
          <div className="market-message account-history-message">
            <p role="status">{phase === undefined ? '아직 등록한 경매가 없습니다.' : '이 단계의 판매 경매가 없습니다.'}</p>
            {phase === undefined ? <a className="market-back" href={inventoryPath}>판매할 아이템 보기</a>
              : <a className="market-back" href={mySalesPath}>전체 판매 경매 보기</a>}
          </div>
        ))}
        {verifiedSales && verifiedSales.nextCursor !== null && (
          <div className="market-message account-history-message">
            {verifiedSales.more === 'invalid-cursor' ? (
              <>
                <p role="alert">이 페이지를 이어 볼 수 없습니다.</p>
                <button type="button" onClick={() => void load()}>첫 페이지부터 다시 조회</button>
              </>
            ) : (
              <>
                {verifiedSales.more === 'failed' && <p role="alert">다음 판매 경매를 불러오지 못했습니다.</p>}
                <button type="button" disabled={verifiedSales.more === 'loading' || retryBlocked}
                  onClick={() => void load(verifiedSales.nextCursor, verifiedSales.memberId)}>
                  {verifiedSales.more === 'loading' ? '불러오는 중' : verifiedSales.more === 'failed' ? '다시 시도' : '더 보기'}
                </button>
                {verifiedSales.more === 'failed' && retryBlocked && <p role="status">잠시 후 다시 시도할 수 있습니다.</p>}
              </>
            )}
          </div>
        )}
        {target && sessionCheck === null && (view.status === 'loading' || verifiedSales?.memberId === target.memberId) && (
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
              if (refresh) {
                recoveryFocus.current = target.recovering ? target : null;
                reload({ respectRetryAfter: true });
              }
            }}
            onSessionChange={sessionChanged} />
        )}
      </div>
    </main>
  );
}
