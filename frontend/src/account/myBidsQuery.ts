import { isMemberId } from '../auth/authApi';
import { retryAfterSeconds } from '../httpResponse';

export type Bid = { bidId: string; auctionId: string; amount: number; acceptedAt: string };
type BidPage = { memberId: string; items: Bid[]; nextCursor: string | null };

export class MyBidsQueryError extends Error {
  constructor(readonly kind: 'login-required' | 'invalid-cursor' | 'failed', readonly retrySeconds = 0) {
    super('My bids request failed');
  }
}

export async function fetchMyBids(cursor: string | null, signal: AbortSignal): Promise<BidPage> {
  const search = cursor === null ? '' : `?${new URLSearchParams({ cursor })}`;
  const response = await fetch(`/me/bids${search}`, { signal });
  if (response.ok) {
    const page = await response.json();
    if (!isMemberId(page?.memberId)) throw new MyBidsQueryError('failed');
    return page;
  }
  if (response.status === 401) throw new MyBidsQueryError('login-required');

  if (response.status === 400 && cursor !== null) {
    const problem: { code?: string; errors?: unknown } | null = await response.json().catch(() => null);
    if (problem?.code === 'BID_LIST_INVALID_REQUEST' && Array.isArray(problem.errors)
      && problem.errors.some(error => error?.field === 'cursor' && error?.code === 'INVALID_CURSOR')) {
      throw new MyBidsQueryError('invalid-cursor');
    }
  }
  throw new MyBidsQueryError('failed', retryAfterSeconds(response));
}
