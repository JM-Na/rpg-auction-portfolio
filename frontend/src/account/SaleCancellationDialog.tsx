import { useEffect, useRef, useState, type FormEvent } from 'react';
import { AuthRequestError, fetchCsrf, requireSuccess, type Csrf } from '../auth/authApi';
import { trackDialogViewport } from '../market/dialogViewport';
import { savePendingCancellation, type PendingCancellation } from './pendingCancellation';

export type CancellationTarget = PendingCancellation & { label: string; recovering: boolean };
export type CancellationNotice = { role: 'status' | 'alert'; message: string };

type Props = {
  target: CancellationTarget;
  onCsrfRetryDelay: (deadline: number) => void;
  onFinish: (notice: CancellationNotice) => void;
  onDismiss: (refresh: boolean) => void;
  onSessionChange: (expired: boolean) => void;
};

const rejections = {
  AUCTION_CANCEL_WINDOW_EXPIRED: '취소 유예 시간이 끝났습니다.',
  AUCTION_CANCEL_ALREADY_CLOSED: '이미 마감된 경매입니다.',
  AUCTION_CANCEL_FORBIDDEN: '판매자만 경매를 취소할 수 있습니다.',
  AUCTION_NOT_FOUND: '취소할 경매를 찾을 수 없습니다.',
  AUCTION_CANCEL_INVALID_REQUEST: '경매 정보를 확인할 수 없습니다.',
} as const;

async function postCancellation(auctionId: string, csrf: Csrf, signal: AbortSignal) {
  const response = await requireSuccess(await fetch(`/auctions/${auctionId}/cancel`, {
    method: 'POST',
    headers: { [csrf.headerName]: csrf.token },
    signal,
  }));
  const receipt = await response.json();
  if (response.status !== 200 || receipt?.auctionId !== auctionId || receipt.status !== 'CANCELLED'
    || typeof receipt.cancelledAt !== 'string' || !Number.isFinite(Date.parse(receipt.cancelledAt))) {
    throw new Error('Invalid auction cancellation receipt');
  }
}

function showDialog(dialog: HTMLDialogElement | null) {
  if (!dialog) return;
  if (!dialog.open) dialog.showModal();
  return trackDialogViewport(dialog);
}

export function SaleCancellationDialog({ target, onCsrfRetryDelay, onFinish, onDismiss, onSessionChange }: Props) {
  const { memberId, auctionId, label, recovering, retryAt } = target;
  const [busy, setBusy] = useState(false);
  const [notice, setNotice] = useState('');
  const [deadline, setDeadline] = useState(() => retryAt > Date.now() ? retryAt : 0);
  const pending = useRef<AbortController | null>(null);
  const unconfirmed = useRef(recovering);

  useEffect(() => () => pending.current?.abort(), []);

  useEffect(() => {
    if (deadline === 0) return;
    let timer: number;
    function waitUntilDeadline() {
      const remaining = deadline - Date.now();
      if (remaining <= 0) setDeadline(0);
      else timer = window.setTimeout(waitUntilDeadline, Math.min(remaining, 2_147_483_647));
    }
    waitUntilDeadline();
    return () => window.clearTimeout(timer);
  }, [deadline]);

  function dismiss(dialog: HTMLDialogElement | null) {
    if (pending.current) return;
    // 닫기 자체는 취소 요청을 전송하지 않고, 원래 버튼의 초점을 복원한다.
    dialog?.close();
    onDismiss(unconfirmed.current);
  }

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (pending.current || deadline > Date.now()) return;
    const controller = new AbortController();
    pending.current = controller;
    setBusy(true);
    setNotice('');
    let submitted = false;
    try {
      const csrf = await fetchCsrf(controller.signal);
      if (controller.signal.aborted) return;
      if (csrf.memberId !== memberId) {
        onSessionChange(csrf.memberId === undefined);
        return;
      }

      try {
        savePendingCancellation({ memberId, auctionId, retryAt: deadline });
      } catch {
        setNotice('브라우저에 취소 요청을 저장하지 못했습니다. 다시 시도해 주세요.');
        return;
      }
      unconfirmed.current = true;
      submitted = true;
      await postCancellation(auctionId, csrf, controller.signal);
      if (!controller.signal.aborted) onFinish({ role: 'status', message: '판매 경매를 취소했습니다.' });
    } catch (error) {
      if (controller.signal.aborted) return;
      if (error instanceof AuthRequestError) {
        if (error.status === 401) {
          onSessionChange(true);
          return;
        }
        if (submitted && error.code && Object.hasOwn(rejections, error.code)) {
          onFinish({ role: 'alert', message: rejections[error.code as keyof typeof rejections] });
          return;
        }
        if (error.retrySeconds > 0) {
          const nextAttempt = Math.min(Date.now() + error.retrySeconds * 1_000, Number.MAX_SAFE_INTEGER);
          setDeadline(nextAttempt);
          if (unconfirmed.current) {
            try {
              savePendingCancellation({ memberId, auctionId, retryAt: nextAttempt });
            } catch {
              setNotice('브라우저에 취소 재시도 시각을 저장하지 못했습니다.');
              return;
            }
          } else {
            onCsrfRetryDelay(nextAttempt);
          }
        }
        if (error.code === 'AUTH_CSRF_INVALID') {
          setNotice('보안 토큰을 확인하지 못했습니다. 다시 시도해 주세요.');
          return;
        }
      }
      setNotice(unconfirmed.current ? '취소 결과를 확인하지 못했습니다. 같은 경매에서 다시 시도해 주세요.'
        : '취소 요청을 준비하지 못했습니다. 다시 시도해 주세요.');
    } finally {
      if (pending.current === controller) pending.current = null;
      if (!controller.signal.aborted) setBusy(false);
    }
  }

  return (
    <dialog className="market-action-dialog account-sale-dialog" aria-labelledby="sale-cancellation-heading"
      aria-describedby="sale-cancellation-description" ref={showDialog}
      onCancel={event => { event.preventDefault(); dismiss(event.currentTarget); }}>
      <h2 id="sale-cancellation-heading">{recovering ? '판매 취소 결과 확인' : '판매 취소 확인'}</h2>
      <p id="sale-cancellation-description" className="account-sale-guidance">
        <strong>{label}</strong>{recovering ? '에 보낸 취소 요청을 다시 보낼까요?' : '의 판매 등록을 취소할까요?'}
        {' '}취소가 완료되면 보관 중인 아이템은 인벤토리로 돌아갑니다.</p>
      <form onSubmit={submit}>
        {notice && <p role="alert">{notice}</p>}
        {deadline !== 0 && <p role="status">서버가 안내한 재시도 시간을 기다리는 중입니다.</p>}
        <div className="market-dialog-actions">
          <button type="button" autoFocus disabled={busy} onClick={event => dismiss(event.currentTarget.closest('dialog'))}>닫기</button>
          <button className="market-primary" type="submit" disabled={busy || deadline !== 0}>
            {busy ? '취소 중' : recovering ? '다시 확인' : '취소 확정'}
          </button>
        </div>
      </form>
    </dialog>
  );
}
