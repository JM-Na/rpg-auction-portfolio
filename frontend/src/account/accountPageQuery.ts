import { isMemberId } from '../auth/authApi';
import { retryAfterSeconds } from '../httpResponse';

export type AccountPage<Item> = { memberId: string; items: Item[]; nextCursor: string | null };

export class AccountPageError extends Error {
  constructor(readonly kind: 'login-required' | 'invalid-cursor' | 'failed', readonly retrySeconds = 0) {
    super('Account page request failed');
  }
}

export async function fetchAccountPage<Item>(
  path: string, invalidRequestCode: string, cursor: string | null, signal: AbortSignal,
): Promise<AccountPage<Item>> {
  const search = cursor === null ? '' : `?${new URLSearchParams({ cursor })}`;
  const response = await fetch(path + search, { signal });
  if (response.ok) {
    const page = await response.json();
    if (!isMemberId(page?.memberId) || !Array.isArray(page.items)
      || (page.nextCursor !== null && typeof page.nextCursor !== 'string')) {
      throw new AccountPageError('failed');
    }
    return page;
  }
  if (response.status === 401) throw new AccountPageError('login-required');

  if (response.status === 400 && cursor !== null) {
    const problem: { code?: string; errors?: unknown } | null = await response.json().catch(() => null);
    if (problem?.code === invalidRequestCode && Array.isArray(problem.errors)
      && problem.errors.some(error => error?.field === 'cursor' && error?.code === 'INVALID_CURSOR')) {
      throw new AccountPageError('invalid-cursor');
    }
  }
  throw new AccountPageError('failed', retryAfterSeconds(response));
}
