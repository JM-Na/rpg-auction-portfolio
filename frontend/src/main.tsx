import { StrictMode } from 'react';
import { createRoot } from 'react-dom/client';
import { AuctionDetailPage } from './market/AuctionDetailPage';
import { AuctionMarket } from './market/AuctionMarket';

const root = document.getElementById('root');

if (!root) {
  throw new Error('Missing application root');
}

const pathname = window.location.pathname;
const detailRoute = /^\/market\/([^/]+)\/?$/.exec(pathname);

createRoot(root).render(
  <StrictMode>
    {detailRoute ? <AuctionDetailPage routeId={detailRoute[1]} /> : /^\/market\/?$/.test(pathname) ? <AuctionMarket /> : (
      <main>
        <h1>RPG 경매장</h1>
        <a href="/market">경매 목록</a>
      </main>
    )}
  </StrictMode>,
);
