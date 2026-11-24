import { useEffect, useState } from 'react';
import { checkSession } from './authApi';

type SessionStatus = 'checking' | 'authenticated' | 'anonymous' | 'failed';

export function DetailSession({ loginUrl }: { loginUrl: string }) {
  const [status, setStatus] = useState<SessionStatus>('checking');
  const [attempt, setAttempt] = useState(0);

  useEffect(() => {
    const controller = new AbortController();
    // 개발 모드의 효과 정리와 재실행 사이에서 취소된 조회는 시작하지 않는다.
    queueMicrotask(async () => {
      if (controller.signal.aborted) return;
      try {
        const result = await checkSession(controller.signal);
        if (!controller.signal.aborted) setStatus(result);
      } catch {
        if (!controller.signal.aborted) setStatus('failed');
      }
    });

    function restoreCachedPage(event: PageTransitionEvent) {
      if (!event.persisted) return;
      setStatus('checking');
      setAttempt(previous => previous + 1);
    }

    window.addEventListener('pageshow', restoreCachedPage);
    return () => {
      controller.abort();
      window.removeEventListener('pageshow', restoreCachedPage);
    };
  }, [attempt]);

  return (
    <div className="market-session" aria-live="polite">
      {status === 'checking' && <span>로그인 상태를 확인하는 중입니다.</span>}
      {status === 'authenticated' && <span>로그인 상태</span>}
      {status === 'anonymous' && <a href={loginUrl}>로그인</a>}
      {status === 'failed' && (
        <>
          <span>로그인 상태를 확인하지 못했습니다.</span>
          <button type="button" onClick={() => {
            setStatus('checking');
            setAttempt(previous => previous + 1);
          }}>다시 확인</button>
        </>
      )}
    </div>
  );
}
