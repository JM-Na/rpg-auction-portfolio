import { AuthRequestError, checkSession, fetchCsrf, requireSuccess, type Csrf } from '../auth/authApi';
import type { PendingBid } from './pendingBid';

export async function fetchBidCsrf(signal?: AbortSignal) {
  const csrf = await fetchCsrf(signal);
  if (!csrf.memberId) throw new AuthRequestError(401, 'AUTH_REQUIRED', [], 0);
  return { ...csrf, memberId: csrf.memberId };
}

export async function fetchBidWallet(expectedMemberId?: string, signal?: AbortSignal) {
  const before = await fetchBidCsrf(signal);
  if (expectedMemberId !== undefined && before.memberId !== expectedMemberId) return null;

  const wallet = await checkSession(signal);
  if (wallet.status === 'anonymous') throw new AuthRequestError(401, 'AUTH_REQUIRED', [], 0);
  // 조회 앞뒤의 계정이 같아도 조회 중 다른 계정을 거쳤다면 해당 지갑은 사용하지 않는다.
  if (wallet.memberId !== before.memberId) return null;

  const after = await fetchBidCsrf(signal);
  return wallet.memberId === after.memberId
    ? { memberId: wallet.memberId, availableGold: wallet.availableGold }
    : null;
}

export async function postBid(bid: PendingBid, csrf: Csrf, signal: AbortSignal) {
  const { auctionId, requestId, amount } = bid;
  const response = await requireSuccess(await fetch(`/auctions/${auctionId}/bids`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', [csrf.headerName]: csrf.token },
    body: JSON.stringify({ requestId, amount }),
    signal,
  }));
  const accepted = await response.json();
  if (response.status !== 201 || accepted?.auctionId !== auctionId || accepted.requestId !== requestId
    || accepted.amount !== amount || typeof accepted.bidId !== 'string' || typeof accepted.acceptedAt !== 'string') {
    throw new Error('Invalid bid response');
  }
  return amount;
}
