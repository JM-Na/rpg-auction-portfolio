import { useCallback, useEffect, useRef, useState } from 'react';
import { AuctionHeading, AuctionItemArt } from './AuctionArsenal';
import { AuctionSpecFilters, type SpecFilterError } from './AuctionSpecFilters';
import { goldFormat, remainingTime, timeFormat } from './auctionPresentation';
import {
  auctionFilterKey, AuctionQueryError, defaultFilters, emptySpecFilters, fetchAuctionPage, filterParams, hasSpecFilters,
  phases, readFilters,
  type Auction, type Filters, type Phase, type PublicAuction, type SpecFilters,
} from './auctionQuery';
import { inventoryPath, mySalesPath, walletPath } from './marketRoutes';

type MarketView = { status: 'loading' | 'error' } | {
  status: 'ready';
  items: PublicAuction[];
  cursor: string | null;
  more: 'idle' | 'loading' | 'error' | 'invalid-cursor';
};

function AuctionTiming({ auction, now }: { auction: Auction; now: number }) {
  switch (auction.phase) {
    case 'WAITING':
      return <time dateTime={auction.startsAt}>시작 {timeFormat.format(new Date(auction.startsAt))}</time>;
    case 'BIDDING':
      return <time dateTime={auction.endsAt}>{remainingTime(Date.parse(auction.endsAt) - now)}</time>;
    case 'PENDING_SETTLEMENT':
      return <time dateTime={auction.endsAt}>마감 {timeFormat.format(new Date(auction.endsAt))}</time>;
    default:
      return null;
  }
}

function AuctionResults({ items, filters }: { items: PublicAuction[]; filters: Filters }) {
  const [now, setNow] = useState(Date.now);
  const hasCountdown = items.some(({ phase }) => phase === 'BIDDING');
  const search = filterParams(filters).toString();

  useEffect(() => {
    if (!hasCountdown) return;
    const timer = window.setInterval(() => setNow(Date.now()), 15_000);
    return () => window.clearInterval(timer);
  }, [hasCountdown]);

  return (
    <ul className="market-results" aria-label="경매 결과">
      {items.map(auction => (
        <li className="market-row" key={auction.auctionId}>
          <AuctionItemArt itemName={auction.itemName} />
          <div className="market-item">
            <h2><a href={`/market/${auction.auctionId}?${search}`}>{auction.itemName}</a></h2>
            {auction.itemSpec && (
              <div className="market-item-spec">
                <span className="arsenal-enhancement">강화 +{auction.itemSpec.enhancementLevel}</span>
                <span>{auction.itemSpec.optionCount > 0 ? `옵션 ${auction.itemSpec.optionCount}개` : '옵션 없음'}</span>
              </div>
            )}
            <span className="arsenal-lot-number">경매 #{auction.auctionId}</span>
            <span className="market-phase" data-phase={auction.phase}>{phases[auction.phase]}</span>
          </div>
          <div className="market-time"><AuctionTiming auction={auction} now={now} /></div>
          <div className="market-price">
            <span>{auction.highestBidGold === null ? '시작가' : auction.phase === 'SOLD' ? '낙찰가' : '최고가'}</span>
            <strong>{goldFormat.format(auction.highestBidGold ?? auction.startingBidGold)} <small>Gold</small></strong>
          </div>
        </li>
      ))}
    </ul>
  );
}

export function AuctionMarket() {
  const [filters, setFilters] = useState(readFilters);
  const [draft, setDraft] = useState(filters.q);
  const [specDraft, setSpecDraft] = useState(filters.spec);
  const [specError, setSpecError] = useState<SpecFilterError | null>(null);
  const [view, setView] = useState<MarketView>({ status: 'loading' });
  const [retryBlocked, setRetryBlocked] = useState(false);
  const pending = useRef<AbortController | null>(null);
  const activeFilterKey = useRef<string | null>(null);
  const retryTimers = useRef(new Map<string, number>());

  const load = useCallback(async (criteria: Filters, cursor: string | null = null) => {
    const filterKey = auctionFilterKey(criteria);
    const waiting = retryTimers.current.has(filterKey);
    if ((waiting && activeFilterKey.current === filterKey) || (cursor !== null && pending.current)) return;
    pending.current?.abort();
    activeFilterKey.current = filterKey;
    setRetryBlocked(waiting);
    // 다른 조건을 둘러보고 돌아와도 이 조건에 적용된 대기 시간은 유지한다.
    if (waiting) {
      pending.current = null;
      setView({ status: 'error' });
      return;
    }
    const controller = new AbortController();
    pending.current = controller;

    setView(previous => cursor !== null && previous.status === 'ready'
      ? { ...previous, more: 'loading' }
      : { status: 'loading' });

    try {
      const page = await fetchAuctionPage(criteria, cursor, controller.signal);
      if (controller.signal.aborted) return;
      setView(previous => ({
        status: 'ready',
        items: cursor !== null && previous.status === 'ready' ? [...previous.items, ...page.items] : page.items,
        cursor: page.nextCursor,
        more: 'idle',
      }));
    } catch (error) {
      if (controller.signal.aborted) return;
      const failure = error instanceof AuctionQueryError ? error : null;
      if (failure && failure.retrySeconds > 0) {
        const retryAt = Date.now() + failure.retrySeconds * 1_000;
        function releaseRetry() {
          const remaining = retryAt - Date.now();
          if (remaining > 0) {
            retryTimers.current.set(filterKey, window.setTimeout(releaseRetry, Math.min(remaining, 2_147_483_647)));
            return;
          }
          retryTimers.current.delete(filterKey);
          if (activeFilterKey.current === filterKey) setRetryBlocked(false);
        }
        setRetryBlocked(true);
        releaseRetry();
      }
      setView(previous => cursor !== null && previous.status === 'ready'
        ? { ...previous, more: failure?.invalidCursor ? 'invalid-cursor' : 'error' }
        : { status: 'error' });
    } finally {
      if (pending.current === controller) pending.current = null;
    }
  }, []);

  useEffect(() => {
    function restoreFromUrl() {
      const restored = readFilters();
      setFilters(restored);
      setDraft(restored.q);
      setSpecDraft(restored.spec);
      setSpecError(null);
      void load(restored);
    }

    function restoreCachedPage(event: PageTransitionEvent) {
      if (event.persisted) restoreFromUrl();
    }

    restoreFromUrl();
    window.addEventListener('popstate', restoreFromUrl);
    window.addEventListener('pageshow', restoreCachedPage);
    return () => {
      window.removeEventListener('popstate', restoreFromUrl);
      window.removeEventListener('pageshow', restoreCachedPage);
      pending.current?.abort();
      pending.current = null;
      activeFilterKey.current = null;
      for (const timer of retryTimers.current.values()) window.clearTimeout(timer);
      retryTimers.current.clear();
    };
  }, [load]);

  function applyFilters(next: Filters, reload = false) {
    const search = filterParams(next).toString();
    if (!reload && search === filterParams(filters).toString()) return;
    const sameSearch = auctionFilterKey(next) === auctionFilterKey(filters);
    const url = new URL(window.location.href);
    if (url.search.slice(1) !== search) {
      url.search = search;
      window.history.pushState(null, '', url);
    }
    setFilters(next);
    if (reload || !sameSearch) void load(next);
  }

  function clearFilters() {
    setDraft('');
    updateSpecDraft(emptySpecFilters);
    applyFilters(defaultFilters, true);
  }

  function updateSpecDraft(next: SpecFilters) {
    setSpecDraft(next);
    setSpecError(null);
  }

  const specApplied = hasSpecFilters(filters.spec);
  const filtered = filters.q !== '' || filters.phase !== defaultFilters.phase || specApplied;

  return (
    <main className="market auction-market auction-arsenal">
      <AuctionHeading title="경매 목록" />
      <div className="market-content">
        <nav className="market-links" aria-label="내 경매 메뉴">
          <a className="market-back" href={inventoryPath}>내 인벤토리</a>
          <a className="market-back" href={mySalesPath}>내 판매 경매</a>
          <a className="market-back" href={walletPath}>내 Gold 지갑</a>
        </nav>
        <div className="market-filters">
          <form className="market-search" role="search" aria-label="이름 검색" onSubmit={event => {
            event.preventDefault();
            const q = draft.trim();
            setDraft(q);
            applyFilters({ ...filters, q });
          }}>
            <label htmlFor="market-search">아이템 이름</label>
            <div className="market-search-controls">
              <input id="market-search" type="search" value={draft} onChange={event => setDraft(event.target.value)} />
              <button className="market-primary" type="submit">검색</button>
            </div>
          </form>
          <div className="market-select">
            <label htmlFor="market-phase">경매 단계</label>
            <select id="market-phase" value={filters.phase}
              onChange={event => applyFilters({ ...filters, phase: event.target.value as Phase })}>
              {Object.entries(phases).map(([phase, label]) => <option key={phase} value={phase}>{label}</option>)}
            </select>
          </div>
          <button type="button" onClick={clearFilters}>조건 초기화</button>
          <AuctionSpecFilters draft={specDraft} applied={specApplied} error={specError}
            onChange={updateSpecDraft} onError={setSpecError} onApply={spec => {
              updateSpecDraft(spec);
              applyFilters({ ...filters, spec });
            }} />
        </div>

        {view.status === 'loading' && <p className="market-message" role="status">경매 목록을 불러오는 중입니다.</p>}
        {view.status === 'error' && (
          <div className="market-message">
            <p role="alert">경매 목록을 불러오지 못했습니다.</p>
            <button type="button" disabled={retryBlocked} onClick={() => void load(filters)}>다시 시도</button>
          </div>
        )}
        {view.status === 'ready' && (view.items.length > 0 ? <AuctionResults items={view.items} filters={filters} /> : (
          <div className="market-message">
            <p role="status">{filtered ? '조건에 맞는 경매가 없습니다.' : '현재 입찰할 수 있는 경매가 없습니다.'}</p>
            {!filtered && <button type="button" onClick={() => void load(filters)}>새로고침</button>}
          </div>
        ))}

        {retryBlocked && <p role="status">잠시 후 다시 시도할 수 있습니다.</p>}
        {view.status === 'ready' && view.cursor !== null && (
          <div className="market-pagination">
            {view.more === 'error' && <p role="alert">다음 경매를 불러오지 못했습니다.</p>}
            {view.more === 'invalid-cursor' ? (
              <>
                <p role="alert">이 페이지를 이어 볼 수 없습니다.</p>
                <button type="button" onClick={() => void load(filters)}>첫 페이지부터 다시 조회</button>
              </>
            ) : (
              <button type="button" disabled={view.more === 'loading' || retryBlocked} onClick={() => void load(filters, view.cursor)}>
                {view.more === 'loading' ? '불러오는 중' : view.more === 'error' ? '다시 시도' : '더 보기'}
              </button>
            )}
          </div>
        )}
      </div>
    </main>
  );
}
