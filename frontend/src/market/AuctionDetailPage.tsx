import { useCallback, useEffect, useRef, useState, type Ref } from 'react';
import { clearPendingCancellations } from '../account/pendingCancellation';
import { clearPendingRegistrations } from '../account/pendingRegistration';
import { DetailSession, useDetailSession } from '../auth/DetailSession';
import { AuctionHeading, AuctionItemArt } from './AuctionArsenal';
import { AuctionBid } from './AuctionBid';
import { goldFormat, remainingTime, timeFormat } from './auctionPresentation';
import { AuctionDetailQueryError, fetchAuctionDetail, filterParams, hasSpecFilters, phases, readFilters,
  type AuctionDetail, type DetailedItemSpec, type PublicAuctionDetail } from './auctionQuery';
import { loginHref, readAuctionId } from './marketRoutes';
import { clearPendingBids } from './pendingBid';

type DetailView = { status: 'loading' | 'invalid-id' | 'missing' | 'failed' } | {
  status: 'ready';
  auction: PublicAuctionDetail;
  refresh: 'idle' | 'loading' | 'failed';
};

const biddingBoundaryRetryMs = 5_000;
const optionPercent = new Intl.NumberFormat('ko-KR', { style: 'percent', maximumFractionDigits: 2 });

function marketHref() {
  const params = new URLSearchParams(window.location.search);
  const filters = readFilters(window.location.search);
  return params.has('q') || params.has('phase') || hasSpecFilters(filters.spec)
    ? `/market?${filterParams(filters)}` : '/market';
}

function AuctionItemSpec({ spec }: { spec: DetailedItemSpec }) {
  return (
    <section className="arsenal-spec-panel" aria-labelledby="auction-spec-heading">
      <h2 id="auction-spec-heading">아이템 강화·옵션</h2>
      <dl>
        <div><dt>강화 단계</dt><dd className="arsenal-enhancement">+{spec.enhancementLevel}</dd></div>
        {spec.options.length === 0 && <div><dt>옵션</dt><dd>옵션 없음</dd></div>}
        {spec.options.map(option => (
          <div key={option.code}>
            <dt>{option.name}</dt>
            <dd>{option.unit === 'BASIS_POINTS'
              ? optionPercent.format(option.value / 10_000) : `${goldFormat.format(option.value)}점`}</dd>
          </div>
        ))}
      </dl>
    </section>
  );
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

function AuctionSummary({ auction, phaseRef }: { auction: AuctionDetail; phaseRef: Ref<HTMLDivElement> }) {
  return (
    <dl className="market-detail-facts auction-detail-summary">
      <div className="auction-detail-phase" ref={phaseRef} tabIndex={-1}>
        <dt>경매 단계</dt>
        <dd aria-live="polite"><span className="market-phase" data-phase={auction.phase}>{phases[auction.phase]}</span></dd>
      </div>
      <div><dt>시작가</dt><dd className="arsenal-detail-summary-price">{goldFormat.format(auction.startingBidGold)} Gold</dd></div>
      <div>
        <dt>{auction.phase === 'SOLD' ? '낙찰가' : '최고가'}</dt>
        <dd className={auction.highestBidGold === null ? undefined : 'arsenal-detail-summary-price'}>{auction.highestBidGold === null ? '아직 입찰 없음' : `${goldFormat.format(auction.highestBidGold)} Gold`}</dd>
      </div>
      {auction.phase === 'WAITING' && (
        <div><dt>입찰 시작 시각</dt><dd><DisplayTime value={auction.startsAt} /></dd></div>
      )}
      {auction.phase === 'BIDDING' && (
        <div><dt>마감까지 남은 시간</dt><dd><Countdown endsAt={auction.endsAt} /></dd></div>
      )}
      {auction.phase === 'PENDING_SETTLEMENT' && (
        <div><dt>마감 시각</dt><dd><DisplayTime value={auction.endsAt} /></dd></div>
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

function AuctionTimingFacts({ auction }: { auction: AuctionDetail }) {
  return (
    <dl className="market-detail-facts">
      <div><dt>등록 시각</dt><dd><DisplayTime value={auction.listedAt} /></dd></div>
      {auction.phase !== 'WAITING' && (
        <div><dt>입찰 시작 시각</dt><dd><DisplayTime value={auction.startsAt} /></dd></div>
      )}
      {auction.phase !== 'PENDING_SETTLEMENT' && (
        <div><dt>마감 시각</dt><dd><DisplayTime value={auction.endsAt} /></dd></div>
      )}
    </dl>
  );
}

export function AuctionDetailPage({ routeId }: { routeId: string }) {
  const auctionId = readAuctionId(routeId);
  const [view, setView] = useState<DetailView>({ status: auctionId === null ? 'invalid-id' : 'loading' });
  const [logoutCleanupFailed, setLogoutCleanupFailed] = useState(false);
  const [accountChangedNotice, setAccountChangedNotice] = useState(false);
  const [queryRetryBlocked, setQueryRetryBlocked] = useState(false);
  const pending = useRef<AbortController | null>(null);
  const queryRetryTimer = useRef<number | null>(null);
  // 페이지 캐시에서 복원할 때 모달이 초기화되어도 서버가 정한 요청별 대기 시각은 유지한다.
  const bidRetryDeadlines = useRef(new Map<string, number>());
  const currentAuction = useRef<AuctionDetail | null>(null);
  const checkedBoundary = useRef<string | null>(null);
  const phaseRef = useRef<HTMLDivElement>(null);

  const load = useCallback(async (replace = false) => {
    if (auctionId === null || queryRetryTimer.current !== null || (pending.current && !replace)) return null;
    pending.current?.abort();

    const controller = new AbortController();
    pending.current = controller;
    currentAuction.current = null;
    setQueryRetryBlocked(false);
    setView(previous => previous.status === 'ready' ? { ...previous, refresh: 'loading' } : { status: 'loading' });

    try {
      const result = await fetchAuctionDetail(auctionId, controller.signal);
      if (controller.signal.aborted) return null;
      const latest = result.status === 'ready' ? result.auction : null;
      currentAuction.current = latest;
      setView(result.status === 'ready' ? { ...result, refresh: 'idle' } : result);
      return latest;
    } catch (error) {
      if (!controller.signal.aborted) {
        if (error instanceof AuctionDetailQueryError && error.retrySeconds > 0) {
          setQueryRetryBlocked(true);
          queryRetryTimer.current = window.setTimeout(() => {
            queryRetryTimer.current = null;
            setQueryRetryBlocked(false);
          }, error.retrySeconds * 1_000);
        }
        setView(previous => previous.status === 'ready' ? { ...previous, refresh: 'failed' } : { status: 'failed' });
      }
    } finally {
      if (pending.current === controller) pending.current = null;
    }
    return null;
  }, [auctionId]);

  useEffect(() => {
    void load();
    return () => {
      pending.current?.abort();
      pending.current = null;
      if (queryRetryTimer.current !== null) {
        window.clearTimeout(queryRetryTimer.current);
        queryRetryTimer.current = null;
      }
    };
  }, [load]);

  const auction = view.status === 'ready' ? view.auction : null;
  const { status: sessionStatus, scope, refresh: refreshSession, expire, restart, rememberVerifiedMember, ownsMember } =
    useDetailSession(auction?.auctionId ?? null);
  const onBidSessionExpired = useCallback(() => {
    setAccountChangedNotice(false);
    expire(true);
  }, [expire]);
  const onBidAccountChanged = useCallback(() => {
    setAccountChangedNotice(true);
    restart();
  }, [restart]);
  const onBidMemberVerified = useCallback((memberId: string, signal: AbortSignal) => {
    if (signal.aborted) return;
    rememberVerifiedMember(memberId, signal);
    setAccountChangedNotice(false);
  }, [rememberVerifiedMember]);
  const phase = auction?.phase;
  const boundary = phase === 'WAITING' ? auction?.startsAt : phase === 'BIDDING' ? auction?.endsAt : undefined;
  const refresh = view.status === 'ready' ? view.refresh : null;

  useEffect(() => {
    const boundaryKey = `${phase}:${boundary}`;
    const alreadyChecked = checkedBoundary.current === boundaryKey;
    if (!boundary || refresh !== 'idle' || (alreadyChecked && phase !== 'BIDDING')) return;

    const boundaryTime = Date.parse(boundary);
    let timer: number;
    function scheduleCheck() {
      const delay = boundaryTime - Date.now();
      if (delay > 0) {
        timer = window.setTimeout(scheduleCheck, Math.min(delay, 2_147_483_647));
        return;
      }
      checkedBoundary.current = boundaryKey;
      void load();
    }

    // 마감 시각이 지났는데 서버가 BIDDING을 반환하면 간격을 두고 다시 확인한다.
    timer = window.setTimeout(scheduleCheck, alreadyChecked ? biddingBoundaryRetryMs : 0);
    return () => window.clearTimeout(timer);
  }, [auction, boundary, load, phase, refresh]);

  const showRefresh = phase === 'PENDING_SETTLEMENT' || (boundary !== undefined && Date.parse(boundary) <= Date.now());
  function canStartBid() {
    // CSRF 발급을 기다리는 동안 마감 재조회가 시작되면 새 입찰을 보류한다.
    const current = currentAuction.current;
    if (current?.phase !== 'BIDDING') return false;
    return Date.now() < Date.parse(current.endsAt) || checkedBoundary.current === `BIDDING:${current.endsAt}`;
  }

  async function confirmBidPhase() {
    const current = currentAuction.current;
    if (current?.phase !== 'BIDDING') return false;
    if (Date.now() < Date.parse(current.endsAt)) return true;

    // 자동 조회 사이에 제출할 때도 직전 상세 응답으로 서버 단계를 확인한다.
    await load();
    return currentAuction.current?.phase === 'BIDDING';
  }

  return (
    <main className="market market-detail auction-arsenal">
      <AuctionHeading title={auction?.itemName ?? '경매 상세'} />
      <div className="market-content">
        <div className="market-detail-nav">
          <a className="market-back" href={marketHref()}>목록으로</a>
        </div>
        {logoutCleanupFailed && <p role="alert">브라우저에 저장된 경매 요청을 지우지 못했습니다.</p>}
        {accountChangedNotice && (sessionStatus === 'checking' || sessionStatus === 'authenticated')
          && <p role="alert">현재 로그인한 계정을 확인해 주세요.</p>}
        {view.status === 'loading' && <p className="market-message" role="status">경매 상세를 불러오는 중입니다.</p>}
        {view.status === 'invalid-id' && <p className="market-message" role="alert">잘못된 경매 번호입니다.</p>}
        {view.status === 'missing' && <p className="market-message" role="alert">해당 경매를 찾을 수 없습니다.</p>}
        {auction && (
          <div className="auction-detail-overview">
            <figure className="arsenal-appraisal">
              <AuctionItemArt itemName={auction.itemName} large />
              <figcaption className="arsenal-lot-number">경매 #{auction.auctionId}</figcaption>
            </figure>
            <div className="arsenal-detail-panel">
              <AuctionSummary auction={auction} phaseRef={phaseRef} />
              <div className="auction-detail-actions">
                <DetailSession loginUrl={loginHref(window.location.pathname, window.location.search,
                  sessionStatus === 'expired' ? 'session-expired' : undefined)}
                  status={sessionStatus} onRefresh={() => refreshSession()} onLogout={() => {
                    try {
                      clearPendingBids();
                      clearPendingRegistrations();
                      clearPendingCancellations();
                    } catch {
                      setLogoutCleanupFailed(true);
                    }
                    bidRetryDeadlines.current.clear();
                    setAccountChangedNotice(false);
                    expire();
                  }} />
                <AuctionBid key={scope.id} auction={auction} auctionRefreshFailed={refresh === 'failed'}
                  auctionRetryBlocked={queryRetryBlocked}
                  canStartBid={canStartBid} confirmBidPhase={confirmBidPhase}
                  signedIn={sessionStatus === 'authenticated'} sessionSignal={scope.controller.signal}
                  retryDeadlines={bidRetryDeadlines.current}
                  ownsMember={ownsMember} onMemberVerified={onBidMemberVerified} onAccountChanged={onBidAccountChanged}
                  onAuctionRefresh={() => load(true)} onSessionExpired={onBidSessionExpired} phaseRef={phaseRef} />
              </div>
            </div>
          </div>
        )}
        {refresh === 'loading' && <p role="status">경매 상태를 확인하는 중입니다.</p>}
        {(view.status === 'failed' || refresh === 'failed') && (
          <div className="market-message">
            <p role="alert">{auction ? '경매 상태를 갱신하지 못했습니다.' : '경매 상세를 불러오지 못했습니다.'}</p>
            <button type="button" disabled={queryRetryBlocked} onClick={() => void load()}>다시 시도</button>
          </div>
        )}
        {showRefresh && refresh !== 'failed' && (
          <button type="button" disabled={refresh === 'loading'} onClick={() => void load()}>상태 새로고침</button>
        )}
        {auction?.itemSpec && <AuctionItemSpec spec={auction.itemSpec} />}
        {auction && <AuctionTimingFacts auction={auction} />}
      </div>
    </main>
  );
}
