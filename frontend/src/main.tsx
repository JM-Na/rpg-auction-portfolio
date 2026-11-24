import { StrictMode } from 'react';
import { createRoot } from 'react-dom/client';
import { AuctionMarket } from './market/AuctionMarket';

const root = document.getElementById('root');

if (!root) {
  throw new Error('Missing application root');
}

createRoot(root).render(
  <StrictMode>
    {/^\/market\/?$/.test(window.location.pathname) ? <AuctionMarket /> : (
      <main>
        <h1>RPG 경매장</h1>
        <a href="/market">경매 목록</a>
      </main>
    )}
  </StrictMode>,
);
