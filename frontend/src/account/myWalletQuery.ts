import { retryAfterSeconds } from '../httpResponse';
import { AccountPageError, retryDeadline, sessionMember, type AccountPage } from './accountPageQuery';

export type WalletBalance = { availableGold: number; reservedGold: number; totalGold: number };
type WalletResponse = Partial<Record<keyof WalletBalance | 'memberId', unknown>>;

function isGold(value: unknown): value is number {
  return typeof value === 'number' && Number.isSafeInteger(value) && value >= 0;
}

export async function fetchMyWallet(_cursor: string | null, signal: AbortSignal): Promise<AccountPage<WalletBalance>> {
  const memberId = await sessionMember(signal);
  const response = await fetch('/me/wallet', { signal });
  if (response.status === 401) throw new AccountPageError('login-required');
  if (!response.ok) {
    throw new AccountPageError('failed', response.status === 503 ? retryDeadline(retryAfterSeconds(response)) : 0);
  }

  const wallet: WalletResponse | null = await response.json();
  // 요청 사이 계정이 바뀌어도 시작·응답·현재 회원이 모두 일치한 잔액만 표시한다.
  if (wallet?.memberId !== memberId || await sessionMember(signal) !== memberId) {
    throw new AccountPageError('session-unverified');
  }
  const { availableGold, reservedGold, totalGold } = wallet;
  if (!isGold(availableGold) || !isGold(reservedGold) || !isGold(totalGold) || availableGold + reservedGold !== totalGold) {
    throw new AccountPageError('failed');
  }
  return { memberId, items: [{ availableGold, reservedGold, totalGold }], nextCursor: null };
}
