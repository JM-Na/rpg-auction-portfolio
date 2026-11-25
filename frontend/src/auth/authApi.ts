import { retryAfterSeconds } from '../httpResponse';
import { publishSessionChange } from './sessionChanges';

export type Csrf = { headerName: string; token: string; memberId?: string };
type Credentials = { loginId: string; password: string };
type Problem = { code?: string; errors?: unknown };
type FieldError = { field?: string; code?: string };
export type SignupFields = Credentials & { displayName: string };

export function isMemberId(value: unknown): value is string {
  return typeof value === 'string' && /^[1-9][0-9]*$/.test(value);
}

export class AuthRequestError extends Error {
  constructor(readonly status: number, readonly code: string | undefined,
    readonly fields: string[], readonly retrySeconds: number, readonly fieldErrors: FieldError[] = []) {
    super('Authentication request failed');
  }
}

export async function requireSuccess(response: Response) {
  if (response.ok) return response;
  const problem: Problem | null = await response.json().catch(() => null);
  const fieldErrors: FieldError[] = Array.isArray(problem?.errors) ? problem.errors.map(error => ({
    field: typeof error?.field === 'string' ? error.field : undefined,
    code: typeof error?.code === 'string' ? error.code : undefined,
  })) : [];
  const fields = fieldErrors.flatMap(({ field }) => field === undefined ? [] : [field]);
  throw new AuthRequestError(response.status, problem?.code, fields, retryAfterSeconds(response), fieldErrors);
}

export async function fetchCsrf(signal?: AbortSignal): Promise<Csrf> {
  const response = await requireSuccess(await fetch('/auth/csrf', { signal }));
  const csrf = await response.json();
  if (typeof csrf?.headerName !== 'string' || !csrf.headerName || typeof csrf.token !== 'string' || !csrf.token
    || (csrf.memberId !== undefined && !isMemberId(csrf.memberId))) {
    throw new Error('Invalid CSRF response');
  }
  return csrf;
}

export async function postLogin(credentials: Credentials, csrf: Csrf) {
  const response = await fetch('/auth/login', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', [csrf.headerName]: csrf.token },
    body: JSON.stringify(credentials),
  });
  await requireSuccess(response);
  publishSessionChange('login');
}

export async function postSignup(fields: SignupFields, csrf: Csrf) {
  const response = await requireSuccess(await fetch('/members', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', [csrf.headerName]: csrf.token },
    body: JSON.stringify(fields),
  }));
  if (response.status !== 201) throw new Error('Unexpected signup response');
}

export async function checkSession(signal?: AbortSignal) {
  try {
    const response = await requireSuccess(await fetch('/me/wallet', { signal }));
    const wallet = await response.json();
    if (!isMemberId(wallet?.memberId) || !Number.isSafeInteger(wallet.availableGold) || wallet.availableGold < 0) {
      throw new Error('Invalid wallet response');
    }
    return { status: 'authenticated', memberId: wallet.memberId, availableGold: wallet.availableGold as number } as const;
  } catch (error) {
    if (error instanceof AuthRequestError && error.status === 401 && error.code === 'AUTH_REQUIRED') {
      return { status: 'anonymous' } as const;
    }
    throw error;
  }
}

export async function postLogout(csrf: Csrf) {
  await requireSuccess(await fetch('/auth/logout', {
    method: 'POST', headers: { [csrf.headerName]: csrf.token },
  }));
  publishSessionChange('logout');
}

export async function logoutCurrentSession() {
  try {
    await postLogout(await fetchCsrf());
  } catch (error) {
    if (!(error instanceof AuthRequestError && error.code === 'AUTH_REQUIRED')) throw error;
  }
}
