import { StrictMode } from 'react';
import { createRoot } from 'react-dom/client';
import { MyBidsPage } from './account/MyBidsPage';
import { LoginPage } from './auth/LoginPage';
import { SignupPage } from './auth/SignupPage';
import { AuctionDetailPage } from './market/AuctionDetailPage';
import { AuctionMarket } from './market/AuctionMarket';
import { detailRouteId, myBidsPath, signupPath } from './market/marketRoutes';

const root = document.getElementById('root');

if (!root) {
  throw new Error('Missing application root');
}

const pathname = window.location.pathname;
const routeId = detailRouteId(pathname);

createRoot(root).render(
  <StrictMode>
    {routeId !== undefined ? <AuctionDetailPage routeId={routeId} /> : /^\/market\/?$/.test(pathname) ? <AuctionMarket />
      : pathname === myBidsPath ? <MyBidsPage /> : pathname === signupPath ? <SignupPage />
      : /^\/login\/?$/.test(pathname) ? <LoginPage /> : (
      <main>
        <h1>RPG 경매장</h1>
        <a href="/market">경매 목록</a>
      </main>
    )}
  </StrictMode>,
);
