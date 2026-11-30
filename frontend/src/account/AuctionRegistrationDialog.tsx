import { useCallback, useEffect, useRef, useState, type FormEvent } from 'react';
import { AuthRequestError, fetchCsrf } from '../auth/authApi';
import { AuctionItemArt } from '../market/AuctionArsenal';
import { goldFormat, timeFormat } from '../market/auctionPresentation';
import { trackDialogViewport } from '../market/dialogViewport';
import { maximumStartingBid, postAuctionRegistration, type AuctionRegistrationReceipt } from './auctionRegistrationApi';
import { clearPendingRegistration, delayPendingRegistration, readPendingRegistration, savePendingRegistration,
  type PendingRegistration } from './pendingRegistration';

export type RegistrationSelection = { kind: 'new'; itemId: string; itemName: string }
  | { kind: 'recovery'; record: PendingRegistration };

type Props = {
  selection: RegistrationSelection;
  memberId: string;
  visible: boolean;
  onClose: (refreshInventory: boolean) => void;
  onDeferred: (message: string) => void;
  onSessionChange: (expired: boolean) => void;
};

const invalidGold = '시작가는 1~1,000,000,000 Gold의 정수로 입력해 주세요.';
const invalidDuration = '경매 기간을 12시간 또는 24시간으로 선택해 주세요.';
const rejections = {
  AUCTION_ITEM_NOT_FOUND: '등록할 아이템을 찾을 수 없습니다.',
  AUCTION_ITEM_ALREADY_LISTED: '이미 경매에 보관 중인 아이템입니다.',
  AUCTION_REQUEST_CONFLICT: '이 요청 ID로 다른 등록 내용이 이미 확정됐습니다. 인벤토리를 확인해 주세요.',
} as const;

export function AuctionRegistrationDialog({ selection, memberId, visible, onClose, onDeferred, onSessionChange }: Props) {
  const [gold, setGold] = useState('');
  const [hours, setHours] = useState('');
  const [errors, setErrors] = useState({ gold: '', hours: '' });
  const [attempt, setAttempt] = useState(selection.kind === 'recovery' ? selection.record : null);
  const [busy, setBusy] = useState(false);
  const [notice, setNotice] = useState('');
  const [receipt, setReceipt] = useState<AuctionRegistrationReceipt | null>(null);
  const [rejected, setRejected] = useState(false);
  const pending = useRef<AbortController | null>(null);
  const dialogElement = useRef<HTMLDialogElement | null>(null);
  const receiptStatus = useRef<HTMLParagraphElement>(null);

  // 계정 재확인 중에는 모달을 숨기되, 같은 회원이 돌아오면 현재 입력과 제출 상태를 이어간다.
  const updateDialog = useCallback((dialog: HTMLDialogElement | null) => {
    dialogElement.current = dialog;
    if (!dialog) return;
    if (!visible) {
      if (dialog.open) dialog.close();
      return;
    }
    if (!dialog.open) {
      dialog.showModal();
      dialog.querySelector<HTMLElement>('[data-registration-focus]')?.focus();
    }
    return trackDialogViewport(dialog);
  }, [visible]);

  useEffect(() => () => pending.current?.abort(), []);
  useEffect(() => {
    if (receipt && visible) receiptStatus.current?.focus();
  }, [receipt, visible]);

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (pending.current || receipt || rejected || (attempt && attempt.retryAt > Date.now())) return;

    const startingBidGold = Number(gold);
    const validGold = /^[0-9]+$/.test(gold) && startingBidGold >= 1 && startingBidGold <= maximumStartingBid;
    const durationHours = hours === '12' ? 12 : hours === '24' ? 24 : null;
    if (!attempt && (!validGold || durationHours === null)) {
      setErrors({
        gold: validGold ? '' : invalidGold,
        hours: durationHours === null ? invalidDuration : '',
      });
      return;
    }

    const controller = new AbortController();
    pending.current = controller;
    setBusy(true);
    setNotice('');
    setErrors({ gold: '', hours: '' });

    async function verifySession() {
      const csrf = await fetchCsrf(controller.signal);
      if (controller.signal.aborted) return null;
      if (csrf.memberId !== memberId) {
        onSessionChange(csrf.memberId === undefined);
        return null;
      }
      return csrf;
    }

    try {
      const csrf = await verifySession();
      if (!csrf) return;

      let record = attempt;
      if (!record && selection.kind === 'new' && durationHours !== null) {
        try {
          if (readPendingRegistration(memberId, selection.itemId)) {
            onDeferred('저장된 등록 요청을 복구해 주세요.');
            return;
          }
          // 처음부터 시각을 저장해 이후 Retry-After를 기록할 때 레코드 크기가 커지지 않도록 한다.
          record = { memberId, retryAt: Date.now(), request: {
            itemId: selection.itemId, startingBidGold, durationHours, requestId: crypto.randomUUID(),
          } };
          // 응답을 받기 전에 화면이 닫혀도 원래 본문과 UUID로 등록 결과를 확인할 수 있어야 한다.
          savePendingRegistration(record);
          setAttempt(record);
        } catch {
          setNotice('브라우저에 등록 요청을 보존할 수 없어 제출을 시작하지 못했습니다.');
          return;
        }
      }
      if (!record) return;

      let created;
      try {
        created = await postAuctionRegistration(record.request, csrf, controller.signal);
      } catch (error) {
        if (controller.signal.aborted) return;
        if (error instanceof AuthRequestError && error.status === 401) {
          onSessionChange(true);
          return;
        }
        if (error instanceof AuthRequestError && error.status === 403 && error.code === 'AUTH_CSRF_INVALID') {
          if (await verifySession()) setNotice('보안 토큰을 갱신했습니다. 등록을 다시 제출해 주세요.');
          return;
        }
        const invalid = error instanceof AuthRequestError && error.status === 400 && error.code === 'AUCTION_INVALID_REQUEST'
          ? error : null;
        const rejection = error instanceof AuthRequestError && (error.status === 404 || error.status === 409)
          && error.code && Object.hasOwn(rejections, error.code)
          ? rejections[error.code as keyof typeof rejections] : null;
        if (invalid && selection.kind === 'recovery') {
          // 서버의 입력 검증은 멱등성 조회보다 먼저 실행되므로 복구 중 400은 앞선 결과를 확정하지 않는다.
          onDeferred('다시 보낸 요청의 입력 오류가 발생했습니다. 이전 등록 결과는 아직 확인하지 못했습니다.');
          return;
        }
        if (invalid || rejection) {
          clearPendingRegistration(record);
          if (invalid) {
            setAttempt(null);
            setErrors({
              gold: invalid.fields.includes('startingBidGold') ? invalidGold : '',
              hours: invalid.fields.includes('durationHours') ? invalidDuration : '',
            });
          } else {
            setRejected(true);
          }
          setNotice(rejection ?? '경매 등록 요청의 입력값을 확인해 주세요.');
          return;
        }

        if (error instanceof AuthRequestError && error.retrySeconds > 0) {
          const retryAt = Date.now() + error.retrySeconds * 1_000;
          if (Number.isSafeInteger(retryAt)) delayPendingRegistration(record, retryAt);
        }
        onDeferred('등록 결과를 확인하지 못했습니다. 저장된 요청을 복구해 주세요.');
        return;
      }

      if (controller.signal.aborted) return;
      setReceipt(created);
      try {
        clearPendingRegistration(record);
      } catch {
        setNotice('브라우저에 저장된 등록 요청을 지우지 못했습니다.');
      }
    } catch {
      if (!controller.signal.aborted) setNotice('등록 요청을 확인하지 못했습니다. 다시 시도해 주세요.');
    } finally {
      pending.current = null;
      if (!controller.signal.aborted) setBusy(false);
    }
  }

  function close() {
    if (pending.current) return;
    // 네이티브 닫기 동작이 모달을 연 버튼으로 초점을 돌린 다음 화면 상태를 갱신한다.
    dialogElement.current?.close();
    onClose(receipt !== null || rejected);
  }

  return (
    <dialog className="market-action-dialog account-sale-dialog" ref={updateDialog} aria-labelledby="registration-title" onCancel={event => {
      event.preventDefault();
      close();
    }}>
      <h2 id="registration-title" tabIndex={-1} data-registration-focus={selection.kind === 'recovery' ? '' : undefined}>
        {selection.kind === 'new' ? '판매 등록' : '등록 요청 복구'}
      </h2>
      {selection.kind === 'new' && (
        <div className="account-item account-dialog-item">
          <AuctionItemArt itemName={selection.itemName} />
          <p>{selection.itemName}</p>
        </div>
      )}
      {receipt ? (
        <>
          <p ref={receiptStatus} tabIndex={-1} role="status">경매 등록 완료</p>
          <dl className="market-detail-facts">
            <div><dt>입찰 시작</dt><dd><time dateTime={receipt.startsAt}>{timeFormat.format(new Date(receipt.startsAt))}</time></dd></div>
            <div><dt>마감</dt><dd><time dateTime={receipt.endsAt}>{timeFormat.format(new Date(receipt.endsAt))}</time></dd></div>
          </dl>
          {notice && <p role="alert">{notice}</p>}
          <div className="market-dialog-actions">
            <a className="market-back" href={'/market/' + receipt.auctionId}>경매 상세 보기</a>
            <button type="button" onClick={close}>닫기</button>
          </div>
        </>
      ) : (
        <form className="market-login-form" noValidate onSubmit={submit}>
          {attempt ? (
            <p>아이템 #{attempt.request.itemId} · {goldFormat.format(attempt.request.startingBidGold)} Gold · {attempt.request.durationHours}시간</p>
          ) : (
            <>
              <div>
                <label htmlFor="registration-gold">시작가 (Gold)</label>
                <input id="registration-gold" inputMode="numeric" value={gold} readOnly={busy} data-registration-focus=""
                  aria-invalid={Boolean(errors.gold)} aria-describedby={errors.gold ? 'registration-gold-error' : undefined}
                  onChange={event => { setGold(event.target.value); setErrors(previous => ({ ...previous, gold: '' })); }} />
                {errors.gold && <p id="registration-gold-error">{errors.gold}</p>}
              </div>
              <div>
                <label htmlFor="registration-duration">경매 기간</label>
                <select id="registration-duration" value={hours} disabled={busy} aria-invalid={Boolean(errors.hours)}
                  aria-describedby={errors.hours ? 'registration-duration-error' : undefined}
                  onChange={event => { setHours(event.target.value); setErrors(previous => ({ ...previous, hours: '' })); }}>
                  <option value="">기간을 선택해 주세요</option>
                  <option value="12">12시간</option>
                  <option value="24">24시간</option>
                </select>
                {errors.hours && <p id="registration-duration-error">{errors.hours}</p>}
              </div>
              <p className="account-sale-guidance">등록 후 5분 뒤 입찰이 시작됩니다. 경매 기간은 입찰 시작부터 계산합니다.</p>
            </>
          )}
          {notice && <p role="alert">{notice}</p>}
          <div className="market-dialog-actions">
            {!rejected && <button className="market-primary" type="submit" disabled={busy}>
              {busy ? '제출 중' : attempt ? '같은 요청으로 다시 제출' : '경매 등록'}
            </button>}
            <button type="button" disabled={busy} onClick={close}>닫기</button>
          </div>
        </form>
      )}
    </dialog>
  );
}
