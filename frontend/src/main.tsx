import { StrictMode } from 'react';
import { createRoot } from 'react-dom/client';
import { MyBidsPage } from './account/MyBidsPage';
import { MyInventoryPage } from './account/MyInventoryPage';
import { MySalesPage } from './account/MySalesPage';
import { MyWalletPage } from './account/MyWalletPage';
import { LoginPage } from './auth/LoginPage';
import { SignupPage } from './auth/SignupPage';
import { AuctionDetailPage } from './market/AuctionDetailPage';
import { AuctionMarket } from './market/AuctionMarket';
import { detailRouteId, inventoryPath, myBidsPath, mySalesPath, signupPath, walletPath } from './market/marketRoutes';
// 기본 스타일, 성채 병기고 테마, 화면별 스타일 순으로 한 번씩 적용한다.
import './market/market.css';
import './market/auction-arsenal.css';
import './account/account-arsenal.css';
import './auth/auth-page.css';

const root = document.getElementById('root');

if (!root) {
  throw new Error('Missing application root');
}

const pathname = window.location.pathname;
const routeId = detailRouteId(pathname);

createRoot(root).render(
  <StrictMode>
    {routeId !== undefined ? <AuctionDetailPage routeId={routeId} /> : /^\/market\/?$/.test(pathname) ? <AuctionMarket />
      : pathname === myBidsPath ? <MyBidsPage /> : pathname === inventoryPath ? <MyInventoryPage />
      : pathname === mySalesPath ? <MySalesPage />
      : pathname === walletPath ? <MyWalletPage />
      : pathname === signupPath ? <SignupPage />
      : /^\/login\/?$/.test(pathname) ? <LoginPage /> : (
      <main>
        <h1>RPG 경매장</h1>
        <a href="/market">경매 목록</a>
      </main>
    )}
  </StrictMode>,
);
