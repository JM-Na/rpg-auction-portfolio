import { AuthRequestError, fetchCsrf, isMemberId } from '../auth/authApi';
import { retryAfterSeconds } from '../httpResponse';

export type AccountPage<Item> = { memberId: string; items: Item[]; nextCursor: string | null };
type AccountPageResponse<Item> = Omit<AccountPage<Item>, 'memberId'> & { memberId?: unknown };

export class AccountPageError extends Error {
  constructor(readonly kind: 'login-required' | 'invalid-cursor' | 'failed' | 'session-unverified',
    readonly retrySeconds = 0) {
    super('Account page request failed');
  }
}

export async function sessionMember(signal: AbortSignal) {
  const csrf = await fetchCsrf(signal).catch((error: unknown) => {
    const retrySeconds = error instanceof AuthRequestError ? error.retrySeconds : 0;
    throw new AccountPageError('session-unverified', retrySeconds);
  });
  if (csrf.memberId === undefined) throw new AccountPageError('login-required');
  return csrf.memberId;
}

export async function fetchAccountPage<Item>(
  path: string, invalidRequestCode: string, cursor: string | null, signal: AbortSignal,
): Promise<AccountPage<Item>> {
  const params = new URLSearchParams();
  if (cursor !== null) params.set('cursor', cursor);
  const page = await fetchAccountPageResponse<Item>(path, invalidRequestCode, params, signal);
  if (!isMemberId(page.memberId)) throw new AccountPageError('failed');
  return { ...page, memberId: page.memberId };
}

export async function fetchAccountPageResponse<Item>(
  path: string, invalidRequestCode: string, params: URLSearchParams, signal: AbortSignal,
): Promise<AccountPageResponse<Item>> {
  const search = params.toString();
  const response = await fetch(search ? `${path}?${search}` : path, { signal });
  if (response.ok) {
    const page = await response.json();
    if (!Array.isArray(page?.items)
      || (page.nextCursor !== null && typeof page.nextCursor !== 'string')) {
      throw new AccountPageError('failed');
    }
    return page;
  }
  if (response.status === 401) throw new AccountPageError('login-required');

  if (response.status === 400 && params.has('cursor')) {
    const problem: { code?: string; errors?: unknown } | null = await response.json().catch(() => null);
    if (problem?.code === invalidRequestCode && Array.isArray(problem.errors)
      && problem.errors.some(error => error?.field === 'cursor' && error?.code === 'INVALID_CURSOR')) {
      throw new AccountPageError('invalid-cursor');
    }
  }
  throw new AccountPageError('failed', retryAfterSeconds(response));
}
