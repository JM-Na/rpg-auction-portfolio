import { AuthRequestError, fetchCsrf } from '../auth/authApi';
import { retryAfterSeconds } from '../httpResponse';

export type AccountPage<Item> = { memberId: string; items: Item[]; nextCursor: string | null };
type AccountPageResponse<Item> = Omit<AccountPage<Item>, 'memberId'> & { memberId?: unknown };

export class AccountPageError extends Error {
  constructor(readonly kind: 'login-required' | 'invalid-cursor' | 'failed' | 'session-unverified' | 'member-changed',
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
  path: string, invalidRequestCode: string, cursor: string | null, signal: AbortSignal, previousMember?: string,
): Promise<AccountPage<Item>> {
  const memberId = await sessionMember(signal);
  if (previousMember !== undefined && previousMember !== memberId) {
    throw new AccountPageError('member-changed');
  }
  const params = new URLSearchParams();
  if (cursor !== null) params.set('cursor', cursor);
  const result = await fetchAccountPageResponse<Item>(path, invalidRequestCode, params, signal)
    .then(page => ({ page }), (error: unknown) => ({ error }));
  const failure = 'error' in result && result.error instanceof AccountPageError ? result.error : undefined;
  if (failure?.kind === 'login-required') throw failure;

  // 실패 응답에서 기존 목록을 유지할 때도 현재 회원을 확인하고 서버의 대기 시간을 보존한다.
  const currentMember = await sessionMember(signal).catch((error: unknown) => {
    if (failure?.retrySeconds && error instanceof AccountPageError && error.kind !== 'login-required') {
      throw new AccountPageError('session-unverified', Math.max(failure.retrySeconds, error.retrySeconds));
    }
    throw error;
  });
  if (currentMember !== memberId) {
    throw failure?.retrySeconds ? new AccountPageError('session-unverified', failure.retrySeconds)
      : new AccountPageError('member-changed');
  }
  if ('error' in result) throw result.error;
  if (result.page.memberId !== memberId) throw new AccountPageError('session-unverified');
  return { ...result.page, memberId };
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
