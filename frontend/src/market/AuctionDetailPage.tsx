import { useCallback, useEffect, useRef, useState } from 'react';
import { goldFormat, remainingTime, timeFormat } from './auctionPresentation';
import { fetchAuctionDetail, filterParams, phases, readFilters, type AuctionDetail } from './auctionQuery';
import './market.css';

type DetailView = { status: 'loading' | 'invalid-id' | 'missing' | 'failed' } | {
  status: 'ready';
  auction: AuctionDetail;
  refresh: 'idle' | 'loading' | 'failed';
};

function readAuctionId(routeId: string) {
  if (!/^[0-9]+$/.test(routeId)) return null;
  const id = routeId.replace(/^0+/, '');
  const maxId = '9223372036854775807';
  // BIGINT의 전체 범위를 비교하고 전달할 때 문자열 정밀도를 유지한다.
  if (id === '' || id.length > maxId.length || (id.length === maxId.length && id > maxId)) return null;
  return id;
}

function marketHref() {
  const params = new URLSearchParams(window.location.search);
  return params.has('q') || params.has('phase') ? `/market?${filterParams(readFilters())}` : '/market';
}

function DisplayTime({ value }: { value: string }) {
  return <time dateTime={value}>{timeFormat.format(new Date(value))}</time>;
}

function Countdown({ endsAt }: { endsAt: string }) {
  const [now, setNow] = useState(Date.now);

  useEffect(() => {
    const timer = window.setInterval(() => setNow(Date.now()), 1_000);
    return () => window.clearInterval(timer);
  }, []);

  return <time dateTime={endsAt}>{remainingTime(Date.parse(endsAt) - now)}</time>;
}

function AuctionFacts({ auction }: { auction: AuctionDetail }) {
  return (
    <dl className="market-detail-facts">
      <div>
        <dt>경매 단계</dt>
        <dd aria-live="polite"><span className="market-phase" data-phase={auction.phase}>{phases[auction.phase]}</span></dd>
      </div>
      <div><dt>시작가</dt><dd>{goldFormat.format(auction.startingBidGold)} Gold</dd></div>
      <div>
        <dt>{auction.phase === 'SOLD' ? '낙찰가' : '최고가'}</dt>
        <dd>{auction.highestBidGold === null ? '아직 입찰 없음' : `${goldFormat.format(auction.highestBidGold)} Gold`}</dd>
      </div>
      <div><dt>등록 시각</dt><dd><DisplayTime value={auction.listedAt} /></dd></div>
      <div><dt>입찰 시작 시각</dt><dd><DisplayTime value={auction.startsAt} /></dd></div>
      <div><dt>마감 시각</dt><dd><DisplayTime value={auction.endsAt} /></dd></div>
      {auction.phase === 'BIDDING' && (
        <div><dt>마감까지 남은 시간</dt><dd><Countdown endsAt={auction.endsAt} /></dd></div>
      )}
      {auction.finalizedAt !== null && (
        <div>
          <dt>{auction.phase === 'CANCELLED' ? '취소 확정 시각' : '정산 확정 시각'}</dt>
          <dd><DisplayTime value={auction.finalizedAt} /></dd>
        </div>
      )}
    </dl>
  );
}

export function AuctionDetailPage({ routeId }: { routeId: string }) {
  const auctionId = readAuctionId(routeId);
  const [view, setView] = useState<DetailView>({ status: auctionId === null ? 'invalid-id' : 'loading' });
  const pending = useRef<AbortController | null>(null);
  const checkedBoundary = useRef<string | null>(null);

  const load = useCallback(async () => {
    if (auctionId === null || pending.current) return;

    const controller = new AbortController();
    pending.current = controller;
    setView(previous => previous.status === 'ready' ? { ...previous, refresh: 'loading' } : { status: 'loading' });

    try {
      const result = await fetchAuctionDetail(auctionId, controller.signal);
      if (!controller.signal.aborted) {
        setView(result.status === 'ready' ? { ...result, refresh: 'idle' } : result);
      }
    } catch {
      if (!controller.signal.aborted) {
        setView(previous => previous.status === 'ready' ? { ...previous, refresh: 'failed' } : { status: 'failed' });
      }
    } finally {
      if (pending.current === controller) pending.current = null;
    }
  }, [auctionId]);

  useEffect(() => {
    void load();
    return () => {
      pending.current?.abort();
      pending.current = null;
    };
  }, [load]);

  const auction = view.status === 'ready' ? view.auction : null;
  const phase = auction?.phase;
  const boundary = phase === 'WAITING' ? auction?.startsAt : phase === 'BIDDING' ? auction?.endsAt : undefined;
  const refresh = view.status === 'ready' ? view.refresh : null;

  useEffect(() => {
    const boundaryKey = `${phase}:${boundary}`;
    if (!boundary || refresh !== 'idle' || checkedBoundary.current === boundaryKey) return;

    const boundaryTime = Date.parse(boundary);
    let timer: number;
    function scheduleCheck() {
      const delay = boundaryTime - Date.now();
      if (delay > 0) {
        timer = window.setTimeout(scheduleCheck, Math.min(delay, 2_147_483_647));
        return;
      }
      // 서버가 같은 단계를 반환해도 같은 시각에 자동 재조회를 반복하지 않는다.
      checkedBoundary.current = boundaryKey;
      void load();
    }

    timer = window.setTimeout(scheduleCheck, 0);
    return () => window.clearTimeout(timer);
  }, [boundary, load, phase, refresh]);

  const showRefresh = phase === 'PENDING_SETTLEMENT' || (boundary !== undefined && Date.parse(boundary) <= Date.now());

  return (
    <main className="market market-detail">
      <header className="market-heading">
        <div className="market-heading-content">
          <span className="market-brand">RPG 경매장</span>
          <h1>{auction?.itemName ?? '경매 상세'}</h1>
        </div>
      </header>
      <div className="market-content">
        <a className="market-back" href={marketHref()}>목록으로</a>
        {view.status === 'loading' && <p className="market-message" role="status">경매 상세를 불러오는 중입니다.</p>}
        {view.status === 'invalid-id' && <p className="market-message" role="alert">잘못된 경매 번호입니다.</p>}
        {view.status === 'missing' && <p className="market-message" role="alert">해당 경매를 찾을 수 없습니다.</p>}
        {auction && <AuctionFacts auction={auction} />}
        {refresh === 'loading' && <p role="status">경매 상태를 확인하는 중입니다.</p>}
        {(view.status === 'failed' || refresh === 'failed') && (
          <div className="market-message">
            <p role="alert">{auction ? '경매 상태를 갱신하지 못했습니다.' : '경매 상세를 불러오지 못했습니다.'}</p>
            <button type="button" onClick={() => void load()}>다시 시도</button>
          </div>
        )}
        {showRefresh && refresh !== 'failed' && (
          <button type="button" disabled={refresh === 'loading'} onClick={() => void load()}>상태 새로고침</button>
        )}
      </div>
    </main>
  );
}
