import { goldFormat } from '../market/auctionPresentation';
import { inventoryPath, loginHref, myBidsPath, mySalesPath, walletPath } from '../market/marketRoutes';
import { fetchMyWallet, type WalletBalance } from './myWalletQuery';
import { useAccountPage } from './useAccountPage';
import '../market/market.css';

function WalletAmounts({ availableGold, reservedGold, totalGold }: WalletBalance) {
  return (
    <dl className="market-detail-facts" aria-label="Gold 잔액">
      <div><dt>가용 Gold</dt><dd>{goldFormat.format(availableGold)} Gold</dd></div>
      <div><dt>예약 Gold</dt><dd>{goldFormat.format(reservedGold)} Gold</dd></div>
      <div><dt>총 Gold</dt><dd>{goldFormat.format(totalGold)} Gold</dd></div>
    </dl>
  );
}

export function MyWalletPage() {
  const { view, retryBlocked, sessionCheck, retryFirstPage } = useAccountPage(fetchMyWallet, { watchSession: true });
  const visibleStatus = sessionCheck ?? view.status;
  const balance = sessionCheck === null && view.status === 'ready' ? view.items[0] : undefined;

  return (
    <main className="market">
      <header className="market-heading">
        <div className="market-heading-content">
          <span className="market-brand">RPG 경매장</span>
          <h1>내 Gold 지갑</h1>
        </div>
      </header>
      <div className="market-content">
        <nav className="market-links" aria-label="경매 메뉴">
          <a className="market-back" href="/market">경매 목록으로</a>
          <a className="market-back" href={inventoryPath}>내 인벤토리</a>
          <a className="market-back" href={mySalesPath}>내 판매 경매</a>
          <a className="market-back" href={myBidsPath}>내 입찰 내역</a>
        </nav>
        {visibleStatus === 'loading' && <p className="market-message" role="status">Gold 잔액을 불러오는 중입니다.</p>}
        {visibleStatus === 'login-required' && (
          <div className="market-message">
            <p role="alert">Gold 잔액을 보려면 로그인해 주세요.</p>
            <a className="market-back" href={loginHref(walletPath)}>로그인</a>
          </div>
        )}
        {visibleStatus === 'failed' && (
          <div className="market-message">
            <p role="alert">Gold 잔액을 불러오지 못했습니다.</p>
            <button type="button" disabled={retryBlocked} onClick={retryFirstPage}>다시 시도</button>
            {retryBlocked && <p role="status">잠시 후 다시 시도할 수 있습니다.</p>}
          </div>
        )}
        {balance !== undefined && <WalletAmounts {...balance} />}
      </div>
    </main>
  );
}
