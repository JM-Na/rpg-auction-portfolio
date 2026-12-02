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
  readPage: (cursor: string | null, signal: AbortSignal, memberId: string | undefined,
    onRetryDeadline: (retryAt: number) => void) => Promise<AccountPage<Item>>,
  { watchSession = false, onTabReturn }: { watchSession?: boolean; onTabReturn?: () => void } = {},
) {
  const [view, setView] = useState<View<Item>>({ status: 'loading' });
  const [retryBlocked, setRetryBlocked] = useState(false);
  const [sessionCheck, setSessionCheck] = useState<'loading' | 'failed' | null>(null);
  const pending = useRef<AbortController | null>(null);
  const retry = useRef<{ retryAt: number; timer: number; onElapsed?: () => void } | null>(null);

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

  const waitForRetry = useCallback((retryAt: number) => {
    const previous = retry.current;
    if (retryAt <= Date.now() || (previous !== null && previous.retryAt >= retryAt)) return;
    if (previous !== null) window.clearTimeout(previous.timer);
    setRetryBlocked(true);
    const waiting = { retryAt, timer: 0, onElapsed: previous?.onElapsed };
    retry.current = waiting;

    function finishAtDeadline() {
      const remaining = retryAt - Date.now();
      if (remaining > 0) {
        waiting.timer = window.setTimeout(finishAtDeadline, Math.min(remaining, 2_147_483_647));
        return;
      }
      retry.current = null;
      setRetryBlocked(false);
      waiting.onElapsed?.();
    }
    finishAtDeadline();
  }, []);

  const load = useCallback(async (cursor: string | null = null, memberId?: string,
    { keepView = false }: { keepView?: boolean } = {}) => {
    if (pending.current || retry.current !== null) return;
    const controller = new AbortController();
    pending.current = controller;
    const onRetryDeadline = (retryAt: number) => {
      if (!controller.signal.aborted) waitForRetry(retryAt);
    };
    setRetryBlocked(false);
    setSessionCheck(keepView ? 'loading' : null);
    if (!keepView) {
      setView(previous => cursor !== null && previous.status === 'ready'
        ? { ...previous, more: 'loading' } : { status: 'loading' });
    }

    try {
      let page: AccountPage<Item>;
      try {
        page = await readPage(cursor, controller.signal, memberId, onRetryDeadline);
      } catch (error) {
        if (cursor === null || !(error instanceof AccountPageError) || error.kind !== 'member-changed') throw error;
        if (controller.signal.aborted) return;
        // 회원이 바뀌었다면 기존 커서를 지우고 새 회원의 첫 페이지부터 검증한다.
        cursor = null;
        setView({ status: 'loading' });
        page = await readPage(cursor, controller.signal, undefined, onRetryDeadline);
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
        cancel();
        setRetryBlocked(false);
        setView({ status: 'login-required' });
        setSessionCheck(null);
        return;
      }
      if (failure?.retryAt) waitForRetry(failure.retryAt);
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
  }, [cancel, readPage, waitForRetry]);

  const revalidate = useCallback(() => void load(null, undefined, { keepView: true }), [load]);

  const revalidateWhenReady = useCallback(() => {
    // 이전 응답을 버리고 화면을 먼저 가린다. 대기가 남아 있으면 기존 타이머에 첫 페이지 조회를 연결한다.
    abortRequest();
    setSessionCheck('loading');
    if (retry.current !== null && retry.current.retryAt > Date.now()) {
      retry.current.onElapsed = () => {
        if (document.visibilityState === 'visible') revalidate();
      };
      return;
    }
    if (retry.current !== null) cancel();
    revalidate();
  }, [abortRequest, cancel, revalidate]);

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
    let inPageCache = false;
    queueMicrotask(() => { if (mounted) void load(); });

    function markAway() {
      wasAway = true;
      // 보류 시간은 유지하고 자동 조회 예약만 지워, 다음 복귀에 다시 연결한다.
      if (retry.current !== null) delete retry.current.onElapsed;
    }

    function hideCachedPage(event: PageTransitionEvent) {
      if (!event.persisted) return;
      inPageCache = true;
      markAway();
      abortRequest();
      // 뒤로 가기 캐시에서 회원의 목록을 다시 표시하기 전에 현재 세션으로 조회한다.
      flushSync(() => {
        setSessionCheck(null);
        setView({ status: 'loading' });
      });
    }

    function restoreCachedPage(event: PageTransitionEvent) {
      if (!event.persisted) return;
      inPageCache = false;
      revalidateOnReturn();
    }

    function revalidateOnReturn() {
      // focus, visibilitychange, pageshow가 연달아 와도 한 번의 이탈만 소비한다.
      if (!wasAway || inPageCache || document.visibilityState !== 'visible') return;
      wasAway = false;
      onTabReturn?.();
      revalidateWhenReady();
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
    window.addEventListener('blur', markAway);
    window.addEventListener('focus', revalidateOnReturn);
    document.addEventListener('visibilitychange', visibilityChanged);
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
  }, [abortRequest, cancel, expireSession, load, onTabReturn, reload, revalidateWhenReady, watchSession]);

  const retryFirstPage = sessionCheck === 'failed' ? revalidate : () => void load();
  return { view, load, retryBlocked, sessionCheck, retryFirstPage, reload, expireSession, revalidateWhenReady };
}
