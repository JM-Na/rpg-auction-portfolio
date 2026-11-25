import { useCallback, useEffect, useRef, useState } from 'react';
import { AuthRequestError, checkSession, fetchCsrf, postLogout } from './authApi';

type SessionStatus = 'checking' | 'anonymous' | 'failed' | 'authenticated';

export function useDetailSession(auctionId: string | null) {
  const [status, setStatus] = useState<SessionStatus>('checking');
  const [attempt, setAttempt] = useState(0);
  const active = useRef<AbortController | null>(null);

  function refresh(showLoading = true) {
    active.current?.abort();
    if (showLoading) setStatus('checking');
    setAttempt(previous => previous + 1);
  }

  const expire = useCallback(() => {
    active.current?.abort();
    setStatus('anonymous');
  }, []);

  useEffect(() => {
    if (auctionId === null) return;
    const controller = new AbortController();
    active.current = controller;
    // 개발 모드의 효과 정리와 재실행 사이에서 취소된 조회는 시작하지 않는다.
    queueMicrotask(async () => {
      if (controller.signal.aborted) return;
      try {
        const result = await checkSession(controller.signal);
        if (!controller.signal.aborted) setStatus(result.status);
      } catch {
        if (!controller.signal.aborted) setStatus('failed');
      }
    });

    function restoreCachedPage(event: PageTransitionEvent) {
      if (!event.persisted) return;
      controller.abort();
      setStatus('checking');
      setAttempt(previous => previous + 1);
    }

    window.addEventListener('pageshow', restoreCachedPage);
    return () => {
      controller.abort();
      window.removeEventListener('pageshow', restoreCachedPage);
    };
  }, [auctionId, attempt]);

  return { status, refresh, expire };
}

export function DetailSession({ loginUrl, status, onRefresh, onLogout }: {
  loginUrl: string;
  status: SessionStatus;
  onRefresh: () => void;
  onLogout: () => void;
}) {
  const [logoutState, setLogoutState] = useState<'idle' | 'busy' | 'failed'>('idle');

  async function logout() {
    setLogoutState('busy');
    try {
      await postLogout(await fetchCsrf());
    } catch (error) {
      if (!(error instanceof AuthRequestError && error.code === 'AUTH_REQUIRED')) {
        setLogoutState('failed');
        return;
      }
    }
    setLogoutState('idle');
    onLogout();
  }

  return (
    <div className="market-session" aria-live="polite">
      {status === 'checking' && <span>로그인 상태를 확인하는 중입니다.</span>}
      {status === 'authenticated' && (
        <>
          <span>로그인 상태</span>
          <button type="button" disabled={logoutState === 'busy'} onClick={() => void logout()}>로그아웃</button>
          {logoutState === 'failed' && <span>로그아웃을 완료하지 못했습니다.</span>}
        </>
      )}
      {status === 'anonymous' && <a href={loginUrl}>로그인</a>}
      {status === 'failed' && (
        <>
          <span>로그인 상태를 확인하지 못했습니다.</span>
          <button type="button" onClick={onRefresh}>다시 확인</button>
        </>
      )}
    </div>
  );
}
