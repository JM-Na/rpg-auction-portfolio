import { goldFormat, timeFormat } from '../market/auctionPresentation';
import { loginHref, myBidsPath, walletPath } from '../market/marketRoutes';
import { fetchMyBids, type Bid } from './myBidsQuery';
import { useAccountPage } from './useAccountPage';
import '../market/market.css';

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
  const { view, load, retryBlocked, sessionCheck, retryFirstPage } = useAccountPage(fetchMyBids, { watchSession: true });
  const visibleStatus = sessionCheck ?? view.status;

  return (
    <main className="market">
      <header className="market-heading">
        <div className="market-heading-content">
          <span className="market-brand">RPG 경매장</span>
          <h1>내 입찰 내역</h1>
        </div>
      </header>
      <div className="market-content">
        <nav className="market-links" aria-label="경매 메뉴">
          <a className="market-back" href="/market">경매 목록으로</a>
          <a className="market-back" href={walletPath}>내 Gold 지갑</a>
        </nav>
        {visibleStatus === 'loading' && <p className="market-message" role="status">입찰 내역을 불러오는 중입니다.</p>}
        {visibleStatus === 'login-required' && (
          <div className="market-message">
            <p role="alert">입찰 내역을 보려면 로그인해 주세요.</p>
            <a className="market-back" href={loginHref(myBidsPath, '')}>로그인</a>
          </div>
        )}
        {visibleStatus === 'failed' && (
          <div className="market-message">
            <p role="alert">입찰 내역을 불러오지 못했습니다.</p>
            <button type="button" disabled={retryBlocked} onClick={retryFirstPage}>다시 시도</button>
          </div>
        )}
        {sessionCheck === null && view.status === 'ready' && (view.items.length > 0 ? <BidResults items={view.items} /> : (
          <p className="market-message" role="status">아직 접수된 입찰이 없습니다.</p>
        ))}
        {sessionCheck === null && view.status === 'ready' && view.nextCursor !== null && (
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
