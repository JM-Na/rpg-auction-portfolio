import { useCallback, useEffect, useRef, useState } from 'react';
import { flushSync } from 'react-dom';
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
) {
  const [view, setView] = useState<View<Item>>({ status: 'loading' });
  const [retryBlocked, setRetryBlocked] = useState(false);
  const pending = useRef<AbortController | null>(null);
  const retryTimer = useRef<number | null>(null);

  const cancel = useCallback(() => {
    pending.current?.abort();
    pending.current = null;
    if (retryTimer.current !== null) {
      window.clearTimeout(retryTimer.current);
      retryTimer.current = null;
    }
  }, []);

  const load = useCallback(async (cursor: string | null = null, memberId?: string) => {
    if (pending.current || retryTimer.current !== null) return;
    const controller = new AbortController();
    pending.current = controller;
    setRetryBlocked(false);
    setView(previous => cursor !== null && previous.status === 'ready'
      ? { ...previous, more: 'loading' } : { status: 'loading' });

    try {
      let page = await readPage(cursor, controller.signal, memberId);
      if (controller.signal.aborted) return;
      if (cursor !== null && memberId !== page.memberId) {
        // 다른 회원의 응답에 사용한 커서는 현재 회원의 첫 페이지를 가리키지 않는다.
        cursor = null;
        setView({ status: 'loading' });
        page = await readPage(cursor, controller.signal);
        if (controller.signal.aborted) return;
      }
      setView(previous => ({
        status: 'ready',
        memberId: page.memberId,
        items: cursor !== null && previous.status === 'ready' ? [...previous.items, ...page.items] : page.items,
        nextCursor: page.nextCursor,
        more: 'idle',
      }));
    } catch (error) {
      if (controller.signal.aborted) return;
      const failure = error instanceof AccountPageError ? error : null;
      if (failure?.kind === 'login-required') {
        setView({ status: 'login-required' });
        return;
      }
      if (failure && failure.retrySeconds > 0) {
        setRetryBlocked(true);
        retryTimer.current = window.setTimeout(() => {
          retryTimer.current = null;
          setRetryBlocked(false);
        }, failure.retrySeconds * 1_000);
      }
      setView(previous => failure?.kind !== 'session-unverified' && cursor !== null && previous.status === 'ready'
        ? { ...previous, more: failure?.kind === 'invalid-cursor' ? 'invalid-cursor' : 'failed' }
        : { status: 'failed' });
    } finally {
      if (pending.current === controller) pending.current = null;
    }
  }, [readPage]);

  useEffect(() => {
    let mounted = true;
    queueMicrotask(() => { if (mounted) void load(); });

    function hideCachedPage(event: PageTransitionEvent) {
      if (!event.persisted) return;
      cancel();
      // 뒤로 가기 캐시에서 회원의 목록을 다시 표시하기 전에 현재 세션으로 조회한다.
      flushSync(() => setView({ status: 'loading' }));
    }

    function restoreCachedPage(event: PageTransitionEvent) {
      if (event.persisted) void load();
    }

    window.addEventListener('pagehide', hideCachedPage);
    window.addEventListener('pageshow', restoreCachedPage);
    return () => {
      mounted = false;
      cancel();
      window.removeEventListener('pagehide', hideCachedPage);
      window.removeEventListener('pageshow', restoreCachedPage);
    };
  }, [cancel, load]);

  const reload = useCallback(({ respectRetryAfter = false }: { respectRetryAfter?: boolean } = {}) => {
    if (respectRetryAfter && retryTimer.current !== null) return;
    cancel();
    void load();
  }, [cancel, load]);

  const expireSession = useCallback(() => {
    cancel();
    setRetryBlocked(false);
    setView({ status: 'login-required' });
  }, [cancel]);

  return { view, load, retryBlocked, reload, expireSession };
}
