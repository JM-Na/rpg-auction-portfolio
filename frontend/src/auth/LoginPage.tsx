import { useEffect, useRef, useState, type FormEvent } from 'react';
import { loginDestination, signupHref } from '../market/marketRoutes';
import { AuthPageFrame, authDestinationLabel } from './AuthPageFrame';
import { AuthRequestError, fetchCsrf, postLogin } from './authApi';
import { SignupSessionLogout } from './SignupSessionLogout';

type Notice = { message: string; fields: string[]; retrySeconds: number };

function loginFailureMessage(error: unknown) {
  if (error instanceof AuthRequestError) {
    if (error.code === 'AUTH_INVALID_CREDENTIALS') return '로그인 ID 또는 비밀번호를 확인해 주세요.';
    if (error.code === 'AUTH_INVALID_REQUEST') return '로그인 입력을 확인해 주세요.';
    if (error.code === 'AUTH_RATE_LIMITED') return '로그인 시도가 너무 많습니다.';
  }
  return '로그인을 완료하지 못했습니다.';
}

export function LoginPage() {
  const [destination] = useState(() => loginDestination(window.location.search));
  const [context] = useState(() => new URLSearchParams(window.location.search));
  const signupOutcome = context.get('signup');
  const sessionExpired = context.get('reason') === 'session-expired';
  const signupComplete = signupOutcome === 'complete';
  const fromSignup = signupComplete || signupOutcome === 'check';
  const csrf = useRef<Awaited<ReturnType<typeof fetchCsrf>> | null>(null);
  const pending = useRef(false);
  const formRef = useRef<HTMLFormElement>(null);
  const noticeRef = useRef<HTMLParagraphElement>(null);
  const [busy, setBusy] = useState(false);
  const [authenticated, setAuthenticated] = useState(false);
  const [needsLogout, setNeedsLogout] = useState(false);
  const [notice, setNotice] = useState<Notice | null>(null);
  const [retryAt, setRetryAt] = useState<number | null>(null);

  useEffect(() => {
    if (retryAt === null) return;
    const timer = window.setTimeout(() => setRetryAt(null), Math.max(0, retryAt - Date.now()));
    return () => window.clearTimeout(timer);
  }, [retryAt]);

  useEffect(() => {
    if (!notice) return;
    const invalidField = formRef.current?.querySelector<HTMLInputElement>('input[aria-invalid="true"]');
    (invalidField ?? noticeRef.current)?.focus();
  }, [notice]);

  function showNotice(message: string, error?: unknown) {
    const problem = error instanceof AuthRequestError ? error : null;
    const retrySeconds = problem?.retrySeconds ?? 0;
    setNotice({ message, fields: problem?.fields ?? [], retrySeconds });
    setRetryAt(retrySeconds > 0 ? Date.now() + retrySeconds * 1000 : null);
  }

  function beginRequest() {
    if (pending.current || (retryAt !== null && Date.now() < retryAt)) return false;
    pending.current = true;
    setBusy(true);
    setNotice(null);
    return true;
  }

  async function finishLogin() {
    try {
      // 응답을 받은 뒤에는 브라우저가 교체된 인증 세션 쿠키를 사용한다.
      csrf.current = await fetchCsrf();
      window.location.replace(destination);
    } catch (error) {
      showNotice('로그인했습니다. 보안 토큰을 발급받지 못했습니다.', error);
    }
  }

  async function refreshRejectedToken() {
    csrf.current = null;
    try {
      csrf.current = await fetchCsrf();
      showNotice('보안 토큰을 갱신했습니다. 로그인을 다시 눌러 주세요.');
    } catch (error) {
      showNotice('보안 토큰을 갱신하지 못했습니다.', error);
    }
  }

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!beginRequest()) return;
    const form = event.currentTarget;
    const fields = new FormData(form);
    try {
      try {
        csrf.current ??= await fetchCsrf();
      } catch (error) {
        showNotice('로그인에 필요한 보안 토큰을 발급받지 못했습니다.', error);
        return;
      }

      try {
        await postLogin({ loginId: String(fields.get('loginId')), password: String(fields.get('password')) }, csrf.current);
      } catch (error) {
        if (error instanceof AuthRequestError && error.status === 403 && error.code === 'AUTH_CSRF_INVALID') {
          await refreshRejectedToken();
          return;
        }
        if (!(error instanceof AuthRequestError && error.status === 409 && error.code === 'AUTH_ALREADY_AUTHENTICATED')) {
          showNotice(loginFailureMessage(error), error);
          return;
        }
        if (fromSignup) {
          csrf.current = null;
          setNeedsLogout(true);
          showNotice('이미 로그인되어 있습니다. 로그아웃한 뒤 가입한 계정으로 로그인해 주세요.');
          return;
        }
      }

      csrf.current = null;
      form.reset();
      setAuthenticated(true);
      await finishLogin();
    } finally {
      pending.current = false;
      setBusy(false);
    }
  }

  async function retryToken() {
    if (!beginRequest()) return;
    try {
      await finishLogin();
    } finally {
      pending.current = false;
      setBusy(false);
    }
  }

  const disabled = busy || retryAt !== null;
  const destinationLabel = authDestinationLabel(destination);

  return (
    <AuthPageFrame title="로그인" backHref={destination} backLabel={destinationLabel}
      destinationHint={`로그인하면 ${destinationLabel} 돌아갑니다.`}>
      {sessionExpired && !fromSignup && !authenticated && (
        <p className="auth-feedback">세션이 만료됐습니다. 다시 로그인해 주세요.</p>
      )}
      {signupComplete && !authenticated && (
        <p className="auth-feedback" role="status">회원가입이 완료되었습니다. 로그인해 주세요.</p>
      )}
      {notice && (
        <p className="auth-feedback" id="login-notice" ref={noticeRef} tabIndex={-1} role="alert">
          {notice.message}
        </p>
      )}
      {notice && retryAt !== null && <p className="auth-feedback">{notice.retrySeconds}초 후 다시 시도할 수 있습니다.</p>}
      {authenticated && notice && (
        <button className="market-primary" type="button" disabled={disabled} onClick={() => void retryToken()}>
          보안 토큰 다시 받기
        </button>
      )}
      {!authenticated && !needsLogout && (
        <form className="market-login-form" ref={formRef} onSubmit={submit}>
          <div>
            <label htmlFor="login-id">로그인 ID</label>
            <input id="login-id" name="loginId" autoComplete="username" readOnly={busy} required
              aria-invalid={notice?.fields.includes('loginId')}
              aria-describedby={notice?.fields.includes('loginId') ? 'login-notice' : undefined} />
          </div>
          <div>
            <label htmlFor="login-password">비밀번호</label>
            <input id="login-password" type="password" name="password" autoComplete="current-password" readOnly={busy} required
              aria-invalid={notice?.fields.includes('password')}
              aria-describedby={notice?.fields.includes('password') ? 'login-notice' : undefined} />
          </div>
          <button className="market-primary" type="submit" disabled={disabled}>로그인</button>
        </form>
      )}
      {needsLogout && <SignupSessionLogout onDone={cleanupFailed => {
        csrf.current = null;
        setNeedsLogout(false);
        showNotice(cleanupFailed ? '로그아웃했습니다. 저장된 경매 요청을 지우지 못했습니다.'
          : '로그아웃했습니다. 가입한 계정으로 로그인해 주세요.');
      }} />}
      {!authenticated && !needsLogout && <p className="auth-alternate">
        <a className="market-back" href={signupHref(destination)}>회원가입</a>
      </p>}
      {busy && <p role="status">{authenticated ? '로그인한 세션을 준비하는 중입니다.' : '로그인하는 중입니다.'}</p>}
    </AuthPageFrame>
  );
}
