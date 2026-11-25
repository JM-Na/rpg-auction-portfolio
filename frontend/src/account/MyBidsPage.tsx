import { useCallback, useEffect, useRef, useState } from 'react';
import { flushSync } from 'react-dom';
import { goldFormat, timeFormat } from '../market/auctionPresentation';
import { loginHref, myBidsPath } from '../market/marketRoutes';
import { fetchMyBids, MyBidsQueryError, type Bid } from './myBidsQuery';
import '../market/market.css';

type View = { status: 'loading' | 'failed' | 'login-required' } | {
  status: 'ready';
  memberId: string;
  items: Bid[];
  nextCursor: string | null;
  more: 'idle' | 'loading' | 'failed' | 'invalid-cursor';
};

function BidResults({ items }: { items: Bid[] }) {
  return (
    <ul className="market-results" aria-label="입찰 기록">
      {items.map(({ bidId, auctionId, amount, acceptedAt }) => (
        <li className="market-row" key={bidId}>
          <div className="market-item">
            <h2>경매 #{auctionId}</h2>
            <a href={`/market/${auctionId}`} aria-label={`경매 ${auctionId} 상세`}>경매 상세</a>
          </div>
          <div className="market-time">
            승인 <time dateTime={acceptedAt}>{timeFormat.format(new Date(acceptedAt))}</time>
          </div>
          <div className="market-price">
            <span>입찰 금액</span>
            <strong>{goldFormat.format(amount)} <small>Gold</small></strong>
          </div>
        </li>
      ))}
    </ul>
  );
}

export function MyBidsPage() {
  const [view, setView] = useState<View>({ status: 'loading' });
  const [retryBlocked, setRetryBlocked] = useState(false);
  const pending = useRef<AbortController | null>(null);
  const retryTimer = useRef<number | null>(null);

  const load = useCallback(async (cursor: string | null = null, memberId?: string) => {
    if (pending.current || retryTimer.current !== null) return;
    const controller = new AbortController();
    pending.current = controller;
    setRetryBlocked(false);
    setView(previous => cursor !== null && previous.status === 'ready'
      ? { ...previous, more: 'loading' } : { status: 'loading' });

    try {
      let page = await fetchMyBids(cursor, controller.signal);
      if (controller.signal.aborted) return;
      if (cursor !== null && memberId !== page.memberId) {
        // 다른 회원의 응답에 사용한 커서는 현재 회원의 첫 페이지를 가리키지 않는다.
        cursor = null;
        setView({ status: 'loading' });
        page = await fetchMyBids(cursor, controller.signal);
        if (controller.signal.aborted) return;
      }
      setView(previous => ({
        status: 'ready',
        memberId: page.memberId,
        items: cursor !== null && previous.status === 'ready' ? [...previous.items, ...page.items] : page.items,
        nextCursor: page.nextCursor,
        more: 'idle',
      }));
    } catch (error) {
      if (controller.signal.aborted) return;
      const failure = error instanceof MyBidsQueryError ? error : null;
      if (failure?.kind === 'login-required') {
        setView({ status: 'login-required' });
        return;
      }
      if (failure && failure.retrySeconds > 0) {
        setRetryBlocked(true);
        retryTimer.current = window.setTimeout(() => {
          retryTimer.current = null;
          setRetryBlocked(false);
        }, failure.retrySeconds * 1_000);
      }
      setView(previous => cursor !== null && previous.status === 'ready'
        ? { ...previous, more: failure?.kind === 'invalid-cursor' ? 'invalid-cursor' : 'failed' }
        : { status: 'failed' });
    } finally {
      if (pending.current === controller) pending.current = null;
    }
  }, []);

  useEffect(() => {
    let mounted = true;
    queueMicrotask(() => { if (mounted) void load(); });

    function cancel() {
      pending.current?.abort();
      pending.current = null;
      if (retryTimer.current !== null) {
        window.clearTimeout(retryTimer.current);
        retryTimer.current = null;
      }
    }

    function hideCachedPage(event: PageTransitionEvent) {
      if (!event.persisted) return;
      cancel();
      // 뒤로 가기 캐시에 회원의 입찰 기록이 표시된 화면을 남기지 않는다.
      flushSync(() => setView({ status: 'loading' }));
    }

    function restoreCachedPage(event: PageTransitionEvent) {
      if (event.persisted) void load();
    }

    window.addEventListener('pagehide', hideCachedPage);
    window.addEventListener('pageshow', restoreCachedPage);
    return () => {
      mounted = false;
      cancel();
      window.removeEventListener('pagehide', hideCachedPage);
      window.removeEventListener('pageshow', restoreCachedPage);
    };
  }, [load]);

  return (
    <main className="market">
      <header className="market-heading">
        <div className="market-heading-content">
          <span className="market-brand">RPG 경매장</span>
          <h1>내 입찰 내역</h1>
        </div>
      </header>
      <div className="market-content">
        <a className="market-back" href="/market">경매 목록으로</a>
        {view.status === 'loading' && <p className="market-message" role="status">입찰 내역을 불러오는 중입니다.</p>}
        {view.status === 'login-required' && (
          <div className="market-message">
            <p role="alert">입찰 내역을 보려면 로그인해 주세요.</p>
            <a className="market-back" href={loginHref(myBidsPath, '')}>로그인</a>
          </div>
        )}
        {view.status === 'failed' && (
          <div className="market-message">
            <p role="alert">입찰 내역을 불러오지 못했습니다.</p>
            <button type="button" disabled={retryBlocked} onClick={() => void load()}>다시 시도</button>
          </div>
        )}
        {view.status === 'ready' && (view.items.length > 0 ? <BidResults items={view.items} /> : (
          <p className="market-message" role="status">아직 접수된 입찰이 없습니다.</p>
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
                {view.more === 'failed' && <p role="alert">다음 입찰 내역을 불러오지 못했습니다.</p>}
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
