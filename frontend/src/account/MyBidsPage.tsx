import { AuctionHeading } from '../market/AuctionArsenal';
import { goldFormat, timeFormat } from '../market/auctionPresentation';
import { loginHref, myBidsPath } from '../market/marketRoutes';
import { AccountHistoryNav } from './AccountHistoryNav';
import { fetchMyBids, type Bid } from './myBidsQuery';
import { useAccountPage } from './useAccountPage';

const bidStatusLabels = new Map([
  ['LEADING', '최고 입찰 중'],
  ['OUTBID', '추월'],
  ['PENDING_SETTLEMENT', '정산 대기'],
  ['WON', '낙찰'],
  ['LOST', '미낙찰'],
]);

function BidResults({ items }: { items: Bid[] }) {
  return (
    <ul className="market-results" aria-label="입찰 기록">
      {items.map(({ bidId, auctionId, amount, acceptedAt, bidStatus }) => {
        const label = bidStatusLabels.get(bidStatus ?? '');
        return (
          <li className="market-row account-bid-row" key={bidId}>
            <div className="market-price">
              <span>입찰 금액</span>
              <strong>{goldFormat.format(amount)} <small>Gold</small></strong>
            </div>
            <div className="market-item">
              <h2>경매 #{auctionId}</h2>
              {label && <span className="market-phase" data-bid-status={bidStatus}>입찰 결과 · {label}</span>}
              <a href={`/market/${auctionId}`} aria-label={`경매 ${auctionId} 상세`}>경매 상세</a>
            </div>
            <div className="market-time">
              승인 시각 <time dateTime={acceptedAt}>{timeFormat.format(new Date(acceptedAt))}</time>
            </div>
          </li>
        );
      })}
    </ul>
  );
}

export function MyBidsPage() {
  const { view, load, retryBlocked, sessionCheck, retryFirstPage } = useAccountPage(fetchMyBids, { watchSession: true });
  const visibleStatus = sessionCheck ?? view.status;

  return (
    <main className="market auction-arsenal account-arsenal">
      <AuctionHeading title="내 입찰 내역" />
      <div className="market-content">
        <AccountHistoryNav current={myBidsPath} />
        {visibleStatus === 'loading' && (
          <p className="market-message account-history-message" role="status">입찰 내역을 불러오는 중입니다.</p>
        )}
        {visibleStatus === 'login-required' && (
          <div className="market-message account-history-message">
            <p role="alert">입찰 내역을 보려면 로그인해 주세요.</p>
            <a className="market-back" href={loginHref(myBidsPath)}>로그인</a>
          </div>
        )}
        {visibleStatus === 'failed' && (
          <div className="market-message account-history-message">
            <p role="alert">입찰 내역을 불러오지 못했습니다.</p>
            <button type="button" disabled={retryBlocked} onClick={retryFirstPage}>다시 시도</button>
            {retryBlocked && <p role="status">잠시 후 다시 시도할 수 있습니다.</p>}
          </div>
        )}
        {sessionCheck === null && view.status === 'ready' && (view.items.length > 0 ? <BidResults items={view.items} /> : (
          <div className="market-message account-history-message">
            <p role="status">아직 접수된 입찰이 없습니다.</p>
            <a className="market-back" href="/market">경매 둘러보기</a>
          </div>
        ))}
        {sessionCheck === null && view.status === 'ready' && view.nextCursor !== null && (
          <div className="market-message account-history-message">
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
                {view.more === 'failed' && retryBlocked && <p role="status">잠시 후 다시 시도할 수 있습니다.</p>}
              </>
            )}
          </div>
        )}
      </div>
    </main>
  );
}
