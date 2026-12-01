import { fetchAccountPage } from './accountPageQuery';

// 앱 복귀 시 이전 API가 상태 필드 없이 승인 기록만 반환할 수 있다.
export type Bid = { bidId: string; auctionId: string; amount: number; acceptedAt: string; bidStatus?: string };

export function fetchMyBids(cursor: string | null, signal: AbortSignal, previousMember?: string) {
  return fetchAccountPage<Bid>('/me/bids', 'BID_LIST_INVALID_REQUEST', cursor, signal, previousMember);
}
