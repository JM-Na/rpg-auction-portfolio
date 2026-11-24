type Csrf = { headerName: string; token: string };
type Credentials = { loginId: string; password: string };
type Problem = { code?: string; errors?: unknown };

export class AuthRequestError extends Error {
  constructor(readonly status: number, readonly code: string | undefined,
    readonly fields: string[], readonly retrySeconds: number) {
    super('Authentication request failed');
  }
}

async function requireSuccess(response: Response) {
  if (response.ok) return response;
  const problem: Problem | null = await response.json().catch(() => null);
  const fields = Array.isArray(problem?.errors)
    ? problem.errors.flatMap(error => typeof error?.field === 'string' ? [error.field] : [])
    : [];
  const retrySeconds = Number(response.headers.get('Retry-After'));
  throw new AuthRequestError(response.status, problem?.code, fields,
    Number.isSafeInteger(retrySeconds) && retrySeconds > 0 ? retrySeconds : 0);
}

export async function fetchCsrf(): Promise<Csrf> {
  const response = await requireSuccess(await fetch('/auth/csrf'));
  const csrf = await response.json();
  if (typeof csrf?.headerName !== 'string' || !csrf.headerName || typeof csrf.token !== 'string' || !csrf.token) {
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
}

export async function checkSession(signal: AbortSignal) {
  try {
    await requireSuccess(await fetch('/me/wallet', { signal }));
    return 'authenticated' as const;
  } catch (error) {
    if (error instanceof AuthRequestError && error.status === 401 && error.code === 'AUTH_REQUIRED') {
      return 'anonymous' as const;
    }
    throw error;
  }
}
