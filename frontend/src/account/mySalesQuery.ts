import { AuthRequestError, fetchCsrf } from '../auth/authApi';
import { phases, type AuctionDetail, type Phase } from '../market/auctionQuery';
import { readAuctionId } from '../market/marketRoutes';
import { AccountPageError, fetchAccountPageResponse } from './accountPageQuery';

async function sessionMember(signal: AbortSignal) {
  const csrf = await fetchCsrf(signal).catch((error: unknown) => {
    const retrySeconds = error instanceof AuthRequestError ? error.retrySeconds : 0;
    throw new AccountPageError('session-unverified', retrySeconds);
  });
  if (csrf.memberId === undefined) throw new AccountPageError('login-required');
  return csrf.memberId;
}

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
  phase: Phase | undefined, cursor: string | null, signal: AbortSignal, previousMember?: string,
) {
  // 판매 목록 응답에는 회원 ID가 없으므로 조회 전후의 인증 회원으로 계정을 확인한다.
  const memberId = await sessionMember(signal);
  if (previousMember !== undefined && memberId !== previousMember) {
    throw new AccountPageError('session-unverified');
  }

  const params = new URLSearchParams();
  if (phase !== undefined) params.set('phase', phase);
  if (cursor !== null) params.set('cursor', cursor);
  const result = await fetchAccountPageResponse<AuctionDetail>('/me/auctions', 'AUCTION_LIST_INVALID_REQUEST', params, signal)
    .then(page => ({ page }), (error: unknown) => ({ error }));
  if ('error' in result && result.error instanceof AccountPageError && result.error.kind === 'login-required') {
    throw result.error;
  }
  if (await sessionMember(signal) !== memberId) throw new AccountPageError('session-unverified');
  if ('error' in result) throw result.error;

  const { items, nextCursor } = result.page;
  if (!items.every(isSale)) throw new AccountPageError('failed');
  return { memberId, items, nextCursor };
}
