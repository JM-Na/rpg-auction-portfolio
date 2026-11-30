import { useEffect, useRef, useState, type FormEvent } from 'react';
import { loginDestination, loginHref } from '../market/marketRoutes';
import { AuthPageFrame, authDestinationLabel } from './AuthPageFrame';
import { AuthRequestError, fetchCsrf, postSignup, type Csrf, type SignupFields } from './authApi';
import { SignupSessionLogout } from './SignupSessionLogout';
import { signupFieldMessage, signupHints, validateSignup, type SignupErrors } from './signupValidation';

const inputs = [
  { name: 'loginId', label: '로그인 ID', autoComplete: 'username' },
  { name: 'displayName', label: '표시 이름', autoComplete: 'nickname' },
  { name: 'password', label: '비밀번호', autoComplete: 'new-password' },
  { name: 'confirmation', label: '비밀번호 확인', autoComplete: 'new-password' },
] as const;

function signupLoginHref(login: string, outcome: 'complete' | 'check') {
  const next = new URL(login, window.location.origin);
  next.searchParams.set('signup', outcome);
  return next.pathname + next.search;
}

export function SignupPage() {
  const [destination] = useState(() => loginDestination(window.location.search));
  const login = loginHref(destination);
  const csrf = useRef<Csrf | null>(null);
  const pending = useRef(false);
  const formRef = useRef<HTMLFormElement>(null);
  const noticeRef = useRef<HTMLParagraphElement>(null);
  const [busy, setBusy] = useState(false);
  const [errors, setErrors] = useState<SignupErrors>({});
  const [notice, setNotice] = useState('');
  const [retryAt, setRetryAt] = useState<number | null>(null);
  const [outcomeUnknown, setOutcomeUnknown] = useState(false);
  const [needsLogout, setNeedsLogout] = useState(false);

  useEffect(() => {
    if (retryAt === null) return;
    const timer = window.setTimeout(() => setRetryAt(null), Math.max(0, retryAt - Date.now()));
    return () => window.clearTimeout(timer);
  }, [retryAt]);

  useEffect(() => {
    const invalidField = formRef.current?.querySelector<HTMLInputElement>('input[aria-invalid="true"]');
    (invalidField ?? noticeRef.current)?.focus();
  }, [errors, notice, outcomeUnknown]);

  function showFailure(message: string, error?: AuthRequestError) {
    setNotice(message);
    const seconds = error?.retrySeconds ?? 0;
    setRetryAt(seconds > 0 ? Date.now() + seconds * 1_000 : null);
  }

  async function prepareToken() {
    try {
      csrf.current ??= await fetchCsrf();
      if (csrf.current.memberId !== undefined) {
        csrf.current = null;
        setNeedsLogout(true);
        showFailure('이미 로그인되어 있습니다. 로그아웃한 뒤 가입해 주세요.');
        return null;
      }
      return csrf.current;
    } catch (error) {
      showFailure('가입에 필요한 보안 토큰을 발급받지 못했습니다.',
        error instanceof AuthRequestError ? error : undefined);
      return null;
    }
  }

  function handleSignupFailure(error: AuthRequestError) {
    if (error.code === 'MEMBER_INVALID_REQUEST') {
      const invalid: SignupErrors = {};
      let formError = error.fieldErrors.length === 0;
      for (const { field, code } of error.fieldErrors) {
        if (field === 'loginId' || field === 'password' || field === 'displayName') {
          invalid[field] = signupFieldMessage(field, code);
        } else {
          formError = true;
        }
      }
      setErrors(invalid);
      if (formError) showFailure('가입 입력을 확인해 주세요.');
      return;
    }
    if (error.code === 'MEMBER_LOGIN_ID_TAKEN') {
      setErrors({ loginId: '이미 사용 중인 로그인 ID입니다.' });
      return;
    }
    const message = error.code === 'MEMBER_REQUEST_TOO_LARGE' ? '가입 요청이 너무 큽니다. 입력을 확인해 주세요.'
      : error.code === 'MEMBER_UNSUPPORTED_MEDIA_TYPE' ? '가입 요청 형식을 확인하지 못했습니다.'
        : '회원가입을 완료하지 못했습니다.';
    showFailure(message, error);
  }

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (pending.current || outcomeUnknown || (retryAt !== null && Date.now() < retryAt)) return;

    const form = event.currentTarget;
    const values = new FormData(form);
    const fields: SignupFields = {
      loginId: String(values.get('loginId')),
      password: String(values.get('password')),
      displayName: String(values.get('displayName')),
    };
    const invalid = validateSignup(fields, String(values.get('confirmation')));
    setErrors(invalid);
    setNotice('');
    if (Object.keys(invalid).length > 0) return;

    pending.current = true;
    setBusy(true);
    try {
      const token = await prepareToken();
      if (token === null) return;

      try {
        await postSignup(fields, token);
      } catch (error) {
        if (!(error instanceof AuthRequestError) || error.code === 'MEMBER_SIGNUP_OUTCOME_UNKNOWN'
          || error.status === 502 || error.status === 504) {
          form.reset();
          setOutcomeUnknown(true);
        } else if (error.status === 403 && error.code === 'AUTH_CSRF_INVALID') {
          csrf.current = null;
          if (await prepareToken()) showFailure('보안 토큰을 갱신했습니다. 가입을 다시 눌러 주세요.');
        } else {
          handleSignupFailure(error);
        }
        return;
      }

      form.reset();
      window.location.replace(signupLoginHref(login, 'complete'));
    } finally {
      pending.current = false;
      setBusy(false);
    }
  }

  const loginLink = outcomeUnknown ? signupLoginHref(login, 'check') : login;

  return (
    <AuthPageFrame title="회원가입" backHref={loginLink} backLabel="로그인으로"
      destinationHint={`가입한 뒤 직접 로그인하면 ${authDestinationLabel(destination)} 돌아갑니다.`}>
      {(outcomeUnknown || notice) && (
        <p className="auth-feedback" ref={noticeRef} tabIndex={-1} role="alert">
          {outcomeUnknown ? '가입 여부를 확인할 수 없습니다. 입력했던 자격 증명으로 먼저 로그인해 주세요.' : notice}
        </p>
      )}
      {!outcomeUnknown && !needsLogout && (
        <form className="market-login-form" ref={formRef} onSubmit={submit} noValidate>
          {inputs.map(({ name, label, autoComplete }) => {
            const id = `signup-${name}`;
            const hint = name === 'confirmation' ? undefined : signupHints[name];
            const error = errors[name];
            return (
              <div key={name}>
                <label htmlFor={id}>{label}</label>
                <input id={id} name={name} autoComplete={autoComplete}
                  type={autoComplete === 'new-password' ? 'password' : 'text'} readOnly={busy} required
                  aria-invalid={Boolean(error)} aria-describedby={error ? `${id}-error` : hint ? `${id}-hint` : undefined} />
                {error ? <p id={`${id}-error`} className="auth-field-error" role="alert">{error}</p>
                  : hint && <p className="auth-field-hint" id={`${id}-hint`}>{hint}</p>}
              </div>
            );
          })}
          <button className="market-primary" type="submit" disabled={busy || retryAt !== null}>가입</button>
        </form>
      )}
      {needsLogout && <SignupSessionLogout onDone={cleanupFailed => {
        csrf.current = null;
        setNeedsLogout(false);
        showFailure(cleanupFailed ? '로그아웃했습니다. 저장된 경매 요청을 지우지 못했습니다.'
          : '로그아웃했습니다. 가입 정보를 입력해 주세요.');
      }} />}
      {busy && <p role="status">가입을 처리하는 중입니다.</p>}
      {retryAt !== null && <p>잠시 후 다시 시도할 수 있습니다.</p>}
    </AuthPageFrame>
  );
}
