import { useCallback, useEffect, useRef, useState } from 'react';
import { flushSync } from 'react-dom';
import { checkSession, logoutCurrentSession } from './authApi';
import { subscribeToSessionChanges } from './sessionChanges';

type SessionStatus = 'checking' | 'anonymous' | 'expired' | 'failed' | 'authenticated';

export function useDetailSession(auctionId: string | null) {
  const [status, setStatus] = useState<SessionStatus>('checking');
  const [scope, setScope] = useState(() => ({ id: 0, controller: new AbortController() }));
  const currentScope = useRef(scope);
  const member = useRef<string | null>(null);
  const sessionExpired = useRef(false);
  const verification = useRef<AbortController | null>(null);

  const clearMember = useCallback(() => {
    currentScope.current.controller.abort();
    const next = { id: currentScope.current.id + 1, controller: new AbortController() };
    currentScope.current = next;
    member.current = null;
    setScope(next);
  }, []);

  const expire = useCallback((showNotice = false) => {
    verification.current?.abort();
    clearMember();
    sessionExpired.current = showNotice;
    setStatus(showNotice ? 'expired' : 'anonymous');
  }, [clearMember]);

  const refresh = useCallback((showLoading = true) => {
    verification.current?.abort();
    const controller = new AbortController();
    verification.current = controller;
    if (showLoading) setStatus('checking');
    // 개발 모드의 효과 정리와 재실행 사이에서 취소된 조회는 시작하지 않는다.
    queueMicrotask(async () => {
      if (controller.signal.aborted) return;
      try {
        const result = await checkSession(controller.signal);
        if (controller.signal.aborted) return;
        if (result.status === 'anonymous') {
          // 재확인 중 기존 회원이 초기화돼도 이미 확인한 세션 만료를 기억한다.
          sessionExpired.current ||= member.current !== null;
          clearMember();
          setStatus(sessionExpired.current ? 'expired' : 'anonymous');
          return;
        }
        if (member.current !== null && member.current !== result.memberId) clearMember();
        member.current = result.memberId;
        sessionExpired.current = false;
        setStatus('authenticated');
      } catch {
        if (!controller.signal.aborted) setStatus('failed');
      } finally {
        if (verification.current === controller) verification.current = null;
      }
    });
  }, [clearMember]);

  const restart = useCallback(() => {
    clearMember();
    refresh();
  }, [clearMember, refresh]);

  const rememberVerifiedMember = useCallback((memberId: string, signal: AbortSignal) => {
    if (signal !== currentScope.current.controller.signal || signal.aborted) return;
    if (member.current === memberId) return;
    member.current = memberId;
    if (verification.current) refresh(false);
  }, [refresh]);

  const ownsMember = useCallback((memberId: string) => member.current === memberId, []);

  useEffect(() => {
    if (auctionId === null) return;
    refresh();
    let wasAway = document.visibilityState === 'hidden';

    function markAway() {
      wasAway = true;
    }

    function revalidateOnReturn() {
      if (!wasAway || document.visibilityState !== 'visible') return;
      wasAway = false;
      // 확인을 기다리는 동안 모달과 입찰 결과를 숨긴다. 같은 회원이면 입력을 이어갈 수 있다.
      refresh();
    }

    function visibilityChanged() {
      if (document.visibilityState === 'hidden') markAway();
      else revalidateOnReturn();
    }

    function hideCachedPage(event: PageTransitionEvent) {
      if (!event.persisted) return;
      verification.current?.abort();
      // 뒤로 가기 캐시에 이전 회원의 모달과 결과를 남기지 않는다.
      flushSync(() => {
        clearMember();
        setStatus('checking');
      });
    }

    function restoreCachedPage(event: PageTransitionEvent) {
      if (!event.persisted) return;
      wasAway = false;
      refresh();
    }

    const unsubscribe = subscribeToSessionChanges(change => {
      if (change === 'logout') expire();
      else restart();
    });
    window.addEventListener('blur', markAway);
    window.addEventListener('focus', revalidateOnReturn);
    document.addEventListener('visibilitychange', visibilityChanged);
    window.addEventListener('pagehide', hideCachedPage);
    window.addEventListener('pageshow', restoreCachedPage);
    return () => {
      verification.current?.abort();
      unsubscribe();
      window.removeEventListener('blur', markAway);
      window.removeEventListener('focus', revalidateOnReturn);
      document.removeEventListener('visibilitychange', visibilityChanged);
      window.removeEventListener('pagehide', hideCachedPage);
      window.removeEventListener('pageshow', restoreCachedPage);
    };
  }, [auctionId, clearMember, expire, refresh, restart]);

  return { status, scope, refresh, expire, restart, rememberVerifiedMember, ownsMember };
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
      await logoutCurrentSession();
    } catch {
      setLogoutState('failed');
      return;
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
      {status === 'expired' && <span role="alert">세션이 만료됐습니다. 로그인해 주세요.</span>}
      {(status === 'anonymous' || status === 'expired') && <a href={loginUrl}>로그인</a>}
      {status === 'failed' && (
        <>
          <span>로그인 상태를 확인하지 못했습니다.</span>
          <button type="button" onClick={onRefresh}>다시 확인</button>
        </>
      )}
    </div>
  );
}
