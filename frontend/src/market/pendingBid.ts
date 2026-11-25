import { readAuctionId } from './marketRoutes';

export const maximumBid = 1_000_000_000;

export type PendingBid = { auctionId: string; memberId: string; requestId: string; amount: number };

const prefix = 'rpg-auction:pending-bid:';
const uuid = /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i;

function key(auctionId: string, memberId: string) {
  return `${prefix}${auctionId}:${memberId}`;
}

export function hasPendingBid(auctionId: string) {
  return Object.keys(window.sessionStorage).some(name => name.startsWith(`${prefix}${auctionId}:`));
}

export function readPendingBid(auctionId: string, memberId: string): PendingBid | null {
  const name = key(auctionId, memberId);
  const item = window.sessionStorage.getItem(name);
  if (item === null) return null;

  try {
    const bid = JSON.parse(item) as Partial<PendingBid> | null;
    if (bid?.auctionId === auctionId && bid.memberId === memberId && readAuctionId(memberId) === memberId
      && typeof bid.requestId === 'string' && uuid.test(bid.requestId)
      && typeof bid.amount === 'number' && Number.isInteger(bid.amount) && bid.amount > 0 && bid.amount <= maximumBid) {
      return { auctionId, memberId, requestId: bid.requestId, amount: bid.amount };
    }
  } catch {
    // 손상된 브라우저 기록을 서버로 전송하지 않는다.
  }
  window.sessionStorage.removeItem(name);
  return null;
}

export function savePendingBid(bid: PendingBid) {
  window.sessionStorage.setItem(key(bid.auctionId, bid.memberId), JSON.stringify(bid));
}

export function clearPendingBid(bid: PendingBid) {
  if (readPendingBid(bid.auctionId, bid.memberId)?.requestId === bid.requestId) {
    window.sessionStorage.removeItem(key(bid.auctionId, bid.memberId));
  }
}

export function clearPendingBids() {
  for (const name of Object.keys(window.sessionStorage)) {
    if (name.startsWith(prefix)) window.sessionStorage.removeItem(name);
  }
}
