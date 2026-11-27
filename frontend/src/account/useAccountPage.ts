import { useCallback, useEffect, useRef, useState } from 'react';
import { flushSync } from 'react-dom';
import { subscribeToSessionChanges } from '../auth/sessionChanges';
import { AccountPageError, type AccountPage } from './accountPageQuery';

type View<Item> = { status: 'loading' | 'failed' | 'login-required' } | {
  status: 'ready';
  memberId: string;
  items: Item[];
  nextCursor: string | null;
  more: 'idle' | 'loading' | 'failed' | 'invalid-cursor';
};

export function useAccountPage<Item>(
  readPage: (cursor: string | null, signal: AbortSignal, memberId?: string) => Promise<AccountPage<Item>>,
  { watchSession = false }: { watchSession?: boolean } = {},
) {
  const [view, setView] = useState<View<Item>>({ status: 'loading' });
  const [retryBlocked, setRetryBlocked] = useState(false);
  const [sessionCheck, setSessionCheck] = useState<'loading' | 'failed' | null>(null);
  const pending = useRef<AbortController | null>(null);
  const retry = useRef<{ timer: number; onElapsed?: () => void } | null>(null);

  const abortRequest = useCallback(() => {
    pending.current?.abort();
    pending.current = null;
  }, []);

  const cancel = useCallback(() => {
    abortRequest();
    if (retry.current !== null) {
      window.clearTimeout(retry.current.timer);
      retry.current = null;
    }
  }, [abortRequest]);

  const load = useCallback(async (cursor: string | null = null, memberId?: string,
    { keepView = false }: { keepView?: boolean } = {}) => {
    if (pending.current || retry.current !== null) return;
    const controller = new AbortController();
    pending.current = controller;
    setRetryBlocked(false);
    setSessionCheck(keepView ? 'loading' : null);
    if (!keepView) {
      setView(previous => cursor !== null && previous.status === 'ready'
        ? { ...previous, more: 'loading' } : { status: 'loading' });
    }

    try {
      let page: AccountPage<Item>;
      try {
        page = await readPage(cursor, controller.signal, memberId);
      } catch (error) {
        if (cursor === null || !(error instanceof AccountPageError) || error.kind !== 'member-changed') throw error;
        if (controller.signal.aborted) return;
        // 회원이 바뀌었다면 기존 커서를 지우고 새 회원의 첫 페이지부터 검증한다.
        cursor = null;
        setView({ status: 'loading' });
        page = await readPage(cursor, controller.signal);
      }
      if (controller.signal.aborted) return;
      setView(previous => ({
        status: 'ready',
        memberId: page.memberId,
        items: cursor !== null && previous.status === 'ready' ? [...previous.items, ...page.items] : page.items,
        nextCursor: page.nextCursor,
        more: 'idle',
      }));
      setSessionCheck(null);
    } catch (error) {
      if (controller.signal.aborted) return;
      const failure = error instanceof AccountPageError ? error : null;
      if (failure?.kind === 'login-required') {
        setView({ status: 'login-required' });
        setSessionCheck(null);
        return;
      }
      if (failure && failure.retrySeconds > 0) {
        setRetryBlocked(true);
        const timer = window.setTimeout(() => {
          const onElapsed = retry.current?.onElapsed;
          retry.current = null;
          setRetryBlocked(false);
          onElapsed?.();
        }, failure.retrySeconds * 1_000);
        retry.current = { timer };
      }
      const clearView = failure?.kind === 'session-unverified' || failure?.kind === 'member-changed';
      if (keepView && !clearView) {
        // 조회 실패 중에도 입력은 숨긴 채 유지하고, 재조회 결과로 회원을 확인한다.
        setSessionCheck('failed');
        return;
      }
      setSessionCheck(null);
      setView(previous => !clearView && cursor !== null && previous.status === 'ready'
        ? { ...previous, more: failure?.kind === 'invalid-cursor' ? 'invalid-cursor' : 'failed' }
        : { status: 'failed' });
    } finally {
      if (pending.current === controller) pending.current = null;
    }
  }, [readPage]);

  const revalidate = useCallback(() => void load(null, undefined, { keepView: true }), [load]);

  const reload = useCallback(({ respectRetryAfter = false }: { respectRetryAfter?: boolean } = {}) => {
    if (respectRetryAfter && retry.current !== null) return;
    cancel();
    void load();
  }, [cancel, load]);

  const expireSession = useCallback(() => {
    cancel();
    setRetryBlocked(false);
    setSessionCheck(null);
    setView({ status: 'login-required' });
  }, [cancel]);

  useEffect(() => {
    let mounted = true;
    let wasAway = document.visibilityState === 'hidden';
    queueMicrotask(() => { if (mounted) void load(); });

    function hideCachedPage(event: PageTransitionEvent) {
      if (!event.persisted) return;
      abortRequest();
      // 응답은 버리고 Retry-After 대기는 유지한다. 캐시에서 복원된 뒤에만 후속 조회를 예약한다.
      if (retry.current !== null) delete retry.current.onElapsed;
      // 뒤로 가기 캐시에서 회원의 목록을 다시 표시하기 전에 현재 세션으로 조회한다.
      flushSync(() => {
        setSessionCheck(null);
        setView({ status: 'loading' });
      });
    }

    function restoreCachedPage(event: PageTransitionEvent) {
      if (!event.persisted) return;
      wasAway = false;
      if (retry.current !== null) {
        retry.current.onElapsed = () => void load();
        return;
      }
      void load();
    }

    function markAway() {
      wasAway = true;
    }

    function revalidateOnReturn() {
      if (!wasAway || document.visibilityState !== 'visible') return;
      wasAway = false;
      // 확인 중에는 기존 목록을 가리고, 같은 회원이면 판매 등록 입력을 이어서 사용한다.
      setSessionCheck('loading');
      if (retry.current !== null) {
        retry.current.onElapsed = revalidate;
        return;
      }
      cancel();
      revalidate();
    }

    function visibilityChanged() {
      if (document.visibilityState === 'hidden') markAway();
      else revalidateOnReturn();
    }

    window.addEventListener('pagehide', hideCachedPage);
    window.addEventListener('pageshow', restoreCachedPage);
    const unsubscribe = watchSession ? subscribeToSessionChanges(change => {
      if (change === 'logout') expireSession();
      else reload();
    }) : undefined;
    if (watchSession) {
      window.addEventListener('blur', markAway);
      window.addEventListener('focus', revalidateOnReturn);
      document.addEventListener('visibilitychange', visibilityChanged);
    }
    return () => {
      mounted = false;
      cancel();
      unsubscribe?.();
      window.removeEventListener('blur', markAway);
      window.removeEventListener('focus', revalidateOnReturn);
      document.removeEventListener('visibilitychange', visibilityChanged);
      window.removeEventListener('pagehide', hideCachedPage);
      window.removeEventListener('pageshow', restoreCachedPage);
    };
  }, [abortRequest, cancel, expireSession, load, reload, revalidate, watchSession]);

  const retryFirstPage = sessionCheck === 'failed' ? revalidate : () => void load();
  return { view, load, retryBlocked, sessionCheck, retryFirstPage, reload, expireSession };
}
