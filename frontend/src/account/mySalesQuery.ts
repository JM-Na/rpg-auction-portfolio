import { phases, type AuctionDetail, type Phase } from '../market/auctionQuery';
import { readAuctionId } from '../market/marketRoutes';
import { AccountPageError, fetchAccountPageResponse, sessionMember } from './accountPageQuery';

function isValidTime(value: unknown) {
  return typeof value === 'string' && Number.isFinite(Date.parse(value));
}

function isSale(item: AuctionDetail) {
  return item && typeof item.auctionId === 'string' && readAuctionId(item.auctionId) === item.auctionId
    && Object.hasOwn(phases, item.phase) && typeof item.itemName === 'string'
    && Number.isSafeInteger(item.startingBidGold)
    && (item.highestBidGold === null || Number.isSafeInteger(item.highestBidGold))
    && [item.listedAt, item.startsAt, item.endsAt].every(isValidTime)
    && (item.finalizedAt === null || isValidTime(item.finalizedAt));
}

export async function fetchMySales(
  phase: Phase | undefined, cursor: string | null, signal: AbortSignal, previousMember: string | undefined,
  onRetryDeadline: (retryAt: number) => void,
) {
  // 조회 전후의 세션과 응답을 함께 확인해 중간에 조회한 다른 회원의 페이지를 거른다.
  const memberId = await sessionMember(signal);
  if (previousMember !== undefined && memberId !== previousMember) {
    throw new AccountPageError('session-unverified');
  }

  const params = new URLSearchParams();
  if (phase !== undefined) params.set('phase', phase);
  if (cursor !== null) params.set('cursor', cursor);
  const result = await fetchAccountPageResponse<AuctionDetail>('/me/auctions', 'AUCTION_LIST_INVALID_REQUEST', params, signal)
    .then(page => ({ page }), (error: unknown) => ({ error }));
  const failure = 'error' in result && result.error instanceof AccountPageError ? result.error : undefined;
  if (failure?.kind === 'login-required') throw failure;
  // 조회 후 세션 응답을 기다리는 중에 복귀해도, 이미 받은 목록의 대기 시간을 지킨다.
  if (failure?.retryAt) onRetryDeadline(failure.retryAt);
  // 세션 확인을 못 해 기존 화면을 비우는 경우에도 목록 조회의 Retry-After가 적용된다.
  if (await sessionMember(signal, failure?.retryAt) !== memberId) {
    throw new AccountPageError('session-unverified', failure?.retryAt);
  }
  if ('error' in result) throw result.error;

  const { memberId: responseMemberId, items, nextCursor } = result.page;
  if (responseMemberId !== memberId) throw new AccountPageError('session-unverified');
  if (!items.every(isSale)) throw new AccountPageError('failed');
  return { memberId, items, nextCursor };
}
