import type { ReactNode } from 'react';
import { AuctionHeading } from '../market/AuctionArsenal';
import { inventoryPath, myBidsPath, mySalesPath, walletPath } from '../market/marketRoutes';
import '../market/market.css';
import './auth-page.css';

export function authDestinationLabel(destination: string) {
  switch (destination.split('?')[0]) {
    case '/market': return '경매 목록으로';
    case myBidsPath: return '내 입찰 내역으로';
    case inventoryPath: return '내 인벤토리로';
    case walletPath: return '내 Gold 지갑으로';
    case mySalesPath: return '내 판매 경매로';
    default: return '경매 상세로';
  }
}

type Props = {
  title: string;
  backHref: string;
  backLabel: string;
  destinationHint: string;
  children: ReactNode;
};

export function AuthPageFrame({ title, backHref, backLabel, destinationHint, children }: Props) {
  return (
    <main className="market auction-arsenal market-auth">
      <AuctionHeading title={title} />
      <div className="market-content market-auth-content">
        <nav className="market-links" aria-label="돌아가기">
          <a className="market-back" href={backHref}>{backLabel}</a>
        </nav>
        <div className="market-login-panel">
          <p className="auth-destination">{destinationHint}</p>
          {children}
        </div>
      </div>
    </main>
  );
}
