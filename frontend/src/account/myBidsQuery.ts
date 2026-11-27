import { fetchAccountPage } from './accountPageQuery';

export type Bid = { bidId: string; auctionId: string; amount: number; acceptedAt: string };

export function fetchMyBids(cursor: string | null, signal: AbortSignal, previousMember?: string) {
  return fetchAccountPage<Bid>('/me/bids', 'BID_LIST_INVALID_REQUEST', cursor, signal, previousMember);
}
