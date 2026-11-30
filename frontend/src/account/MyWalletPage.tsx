import { AuctionHeading } from '../market/AuctionArsenal';
import { goldFormat } from '../market/auctionPresentation';
import { loginHref, walletPath } from '../market/marketRoutes';
import { AccountHistoryNav } from './AccountHistoryNav';
import { fetchMyWallet, type WalletBalance } from './myWalletQuery';
import { useAccountPage } from './useAccountPage';

function WalletAmounts({ availableGold, reservedGold, totalGold }: WalletBalance) {
  return (
    <dl className="account-wallet-balances" aria-label="Gold 잔액">
      <div className="account-wallet-available">
        <dt>가용 Gold</dt>
        <dd>{goldFormat.format(availableGold)} <small>Gold</small></dd>
      </div>
      <div>
        <dt>예약 Gold</dt>
        <dd>{goldFormat.format(reservedGold)} <small>Gold</small></dd>
      </div>
      <div>
        <dt>총 Gold</dt>
        <dd>{goldFormat.format(totalGold)} <small>Gold</small></dd>
      </div>
    </dl>
  );
}

export function MyWalletPage() {
  const { view, retryBlocked, sessionCheck, retryFirstPage } = useAccountPage(fetchMyWallet, { watchSession: true });
  const visibleStatus = sessionCheck ?? view.status;
  const balance = sessionCheck === null && view.status === 'ready' ? view.items[0] : undefined;

  return (
    <main className="market auction-arsenal account-arsenal">
      <AuctionHeading title="내 Gold 지갑" />
      <div className="market-content">
        <AccountHistoryNav current={walletPath} />
        {visibleStatus === 'loading' && (
          <p className="market-message account-history-message" role="status">Gold 잔액을 불러오는 중입니다.</p>
        )}
        {visibleStatus === 'login-required' && (
          <div className="market-message account-history-message">
            <p role="alert">Gold 잔액을 보려면 로그인해 주세요.</p>
            <a className="market-back" href={loginHref(walletPath)}>로그인</a>
          </div>
        )}
        {visibleStatus === 'failed' && (
          <div className="market-message account-history-message">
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
