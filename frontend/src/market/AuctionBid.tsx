import { useEffect, useRef, useState, type FormEvent, type RefObject } from 'react';
import { AuthRequestError, checkSession } from '../auth/authApi';
import { AuctionItemArt } from './AuctionArsenal';
import { goldFormat } from './auctionPresentation';
import type { AuctionDetail } from './auctionQuery';
import { fetchBidCsrf, fetchBidWallet, postBid } from './bidApi';
import { myBidsPath } from './marketRoutes';
import { clearPendingBid, hasPendingBid, maximumBid, readPendingBid, savePendingBid, type PendingBid } from './pendingBid';

const rejections = {
  BID_INVALID_REQUEST: { message: '입찰 금액을 확인해 주세요.', action: 'edit' },
  BID_AUCTION_NOT_FOUND: { message: '해당 경매를 찾을 수 없습니다.', action: 'close' },
  BID_BELOW_STARTING_PRICE: { message: '현재 최소 입찰가를 확인해 주세요.', action: 'price' },
  BID_NOT_ABOVE_CURRENT_PRICE: { message: '최고가가 바뀌었습니다. 새 최소 입찰가를 확인해 주세요.', action: 'price' },
  BID_INSUFFICIENT_GOLD: { message: '가용 Gold가 부족합니다.', action: 'wallet' },
  BID_AUCTION_NOT_STARTED: { message: '입찰이 아직 시작되지 않았습니다.', action: 'phase' },
  BID_AUCTION_ENDED: { message: '이미 종료된 경매입니다.', action: 'phase' },
  BID_AUCTION_CANCELLED: { message: '취소된 경매입니다.', action: 'phase' },
  BID_ALREADY_HIGHEST: { message: '이미 최고 입찰자입니다.', action: 'highest' },
  BID_SELLER_NOT_ALLOWED: { message: '자신이 등록한 경매에는 입찰할 수 없습니다.', action: 'seller' },
} as const;

function money(amount: number) {
  return goldFormat.format(amount) + ' Gold';
}

function rejection(error: unknown) {
  if (error instanceof AuthRequestError && error.code && Object.hasOwn(rejections, error.code)) {
    return rejections[error.code as keyof typeof rejections];
  }
  return null;
}

function showDialog(dialog: HTMLDialogElement | null) {
  if (!dialog) return;
  if (!dialog.open) {
    dialog.showModal();
    dialog.querySelector<HTMLElement>('[data-bid-initial-focus]')?.focus();
  }

  const viewport = window.visualViewport;
  if (!viewport) return;
  const positionDialog = () => {
    // 모바일 키보드가 레이아웃 크기를 유지해도 실제로 보이는 영역을 기준으로 한다.
    dialog.style.setProperty('--bid-viewport-height', `${viewport.height}px`);
    dialog.style.setProperty('--bid-viewport-center', `${viewport.offsetTop + viewport.height / 2}px`);
  };
  positionDialog();
  viewport.addEventListener('resize', positionDialog);
  viewport.addEventListener('scroll', positionDialog);
  return () => {
    viewport.removeEventListener('resize', positionDialog);
    viewport.removeEventListener('scroll', positionDialog);
  };
}

function retryKey({ auctionId, memberId, requestId }: PendingBid) {
  return `${auctionId}:${memberId}:${requestId}`;
}

type Props = {
  auction: AuctionDetail;
  signedIn: boolean;
  sessionSignal: AbortSignal;
  ownsMember: (memberId: string) => boolean;
  retryDeadlines: Map<string, number>;
  auctionRefreshFailed: boolean;
  auctionRetryBlocked: boolean;
  canStartBid: () => boolean;
  confirmBidPhase: () => Promise<boolean>;
  onAuctionRefresh: () => Promise<AuctionDetail | null>;
  onMemberVerified: (memberId: string, signal: AbortSignal) => void;
  onAccountChanged: () => void;
  onSessionExpired: () => void;
  phaseRef: RefObject<HTMLDivElement | null>;
};

type BidRestriction = { memberId: string; action: 'seller' | 'highest'; highestBidGold: number | null };

export function AuctionBid({ auction, signedIn, sessionSignal, ownsMember, retryDeadlines, auctionRefreshFailed, auctionRetryBlocked,
  canStartBid, confirmBidPhase, onAuctionRefresh, onMemberVerified, onAccountChanged, onSessionExpired, phaseRef }: Props) {
  const { auctionId, startingBidGold, highestBidGold } = auction;
  const canBid = canStartBid();
  const minimum = highestBidGold === null ? startingBidGold : highestBidGold + 1;
  const sending = useRef(false);
  const triggerRef = useRef<HTMLButtonElement>(null);
  const resultRef = useRef<HTMLParagraphElement>(null);
  const wasOpen = useRef(false);
  const dismissed = useRef(false);
  const [open, setOpen] = useState(false);
  const [wallet, setWallet] = useState<Awaited<ReturnType<typeof fetchBidWallet>>>(null);
  const [busy, setBusy] = useState(false);
  const [pendingBid, setPendingBid] = useState<PendingBid | null>(null);
  const [checkingRecovery, setCheckingRecovery] = useState(true);
  const [recoveryAttempt, setRecoveryAttempt] = useState(0);
  const [recoveryFailed, setRecoveryFailed] = useState(false);
  const [amount, setAmount] = useState('');
  const [amountError, setAmountError] = useState('');
  const [notice, setNotice] = useState('');
  const [accepted, setAccepted] = useState<number | null>(null);
  const [retryAt, setRetryAt] = useState<number | null>(null);
  const [restriction, setRestriction] = useState<BidRestriction | null>(null);
  const recorded = signedIn ? pendingBid : null;
  const blocked = restriction !== null && restriction.memberId === wallet?.memberId
    && (restriction.action === 'seller' || restriction.highestBidGold === highestBidGold);

  useEffect(() => {
    if (!signedIn) return;
    const controller = new AbortController();
    const signal = AbortSignal.any([controller.signal, sessionSignal]);
    queueMicrotask(async () => {
      if (signal.aborted) return;
      setPendingBid(null);
      setRecoveryFailed(false);
      setCheckingRecovery(true);
      try {
        if (!hasPendingBid(auctionId)) return;
        const csrf = await fetchBidCsrf(signal);
        if (signal.aborted) return;
        if (!ownsMember(csrf.memberId)) {
          onAccountChanged();
          return;
        }
        const recovered = readPendingBid(auctionId, csrf.memberId);
        setPendingBid(recovered);
        // 이전 응답의 대기 시각이 있으면 모달을 다시 열 때도 같은 시각을 적용한다.
        if (recovered) {
          const now = Date.now();
          const recoveryWait = retryDeadlines.get(retryKey(recovered)) ?? now + 1_000;
          setRetryAt(recoveryWait > now ? recoveryWait : null);
        }
      } catch (error) {
        if (!signal.aborted) {
          if (error instanceof AuthRequestError && error.code === 'AUTH_REQUIRED') {
            setOpen(false);
            onSessionExpired();
          } else {
            setRecoveryFailed(true);
          }
        }
      } finally {
        if (!signal.aborted) setCheckingRecovery(false);
      }
    });
    return () => controller.abort();
  }, [auctionId, onAccountChanged, onSessionExpired, ownsMember, recoveryAttempt, retryDeadlines, sessionSignal, signedIn]);

  useEffect(() => {
    if (retryAt === null) return;
    const timer = window.setTimeout(() => setRetryAt(null), Math.max(0, retryAt - Date.now()));
    return () => window.clearTimeout(timer);
  }, [retryAt]);

  useEffect(() => {
    if (wasOpen.current && !open) {
      // 사용자가 닫았을 때는 이전 입찰 안내가 남아 있어도 원래 위치로 돌아간다.
      const result = dismissed.current ? null : resultRef.current;
      const trigger = triggerRef.current;
      (result ?? (trigger && !trigger.disabled ? trigger : phaseRef.current))?.focus();
    }
    wasOpen.current = open;
  }, [open, phaseRef]);

  function dismissBid() {
    if (sending.current) return;
    dismissed.current = true;
    setOpen(false);
  }

  async function openBid() {
    if (!signedIn || sessionSignal.aborted || sending.current) return;
    sending.current = true;
    setBusy(true);
    setAmount('');
    setAmountError('');
    setNotice('');
    try {
      // 새 입찰은 상세를 갱신하고, 미확정 입찰은 마감 뒤에도 원래 요청으로 확인한다.
      if (!recorded) {
        const latest = await onAuctionRefresh();
        if (sessionSignal.aborted || latest?.phase !== 'BIDDING' || latest.highestBidGold === maximumBid) return;
      }
      const currentWallet = await fetchBidWallet(recorded?.memberId, sessionSignal);
      if (sessionSignal.aborted) return;
      if (!currentWallet) {
        onAccountChanged();
        return;
      }
      if (!recorded && !canStartBid()) return;
      if (!ownsMember(currentWallet.memberId)) {
        setAccepted(null);
        setRestriction(null);
        setRetryAt(null);
      }
      onMemberVerified(currentWallet.memberId, sessionSignal);
      setWallet(currentWallet);
      dismissed.current = false;
      setOpen(true);
    } catch (error) {
      if (sessionSignal.aborted) return;
      if (error instanceof AuthRequestError && error.code === 'AUTH_REQUIRED') onSessionExpired();
      else setNotice('입찰을 준비하지 못했습니다. 다시 시도해 주세요.');
    } finally {
      sending.current = false;
      if (!sessionSignal.aborted) setBusy(false);
    }
  }

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!signedIn || sessionSignal.aborted || !wallet || sending.current || (retryAt !== null && Date.now() < retryAt)) return;
    const gold = recorded?.amount ?? Number(amount);
    if (!recorded) {
      if (!canStartBid() || blocked) return;
      if (!/^[0-9]+$/.test(amount) || !Number.isSafeInteger(gold) || gold < minimum || gold > maximumBid) {
        setAmountError(money(minimum) + ' 이상 ' + money(maximumBid) + ' 이하의 정수를 입력해 주세요.');
        return;
      }
      if (gold > wallet.availableGold) {
        setAmountError('가용 Gold 이내의 금액을 입력해 주세요.');
        return;
      }
    }

    sending.current = true;
    setBusy(true);
    setAmountError('');
    setNotice('');
    setAccepted(null);
    let bid: PendingBid | null = null;
    try {
      const csrf = await fetchBidCsrf(sessionSignal);
      if (sessionSignal.aborted) return;
      if (wallet.memberId !== csrf.memberId || (recorded && recorded.memberId !== csrf.memberId)) {
        onAccountChanged();
        return;
      }
      const previous = readPendingBid(auctionId, csrf.memberId);
      if (recorded && (previous?.requestId !== recorded.requestId || previous.amount !== recorded.amount)) {
        onAccountChanged();
        return;
      }
      if (!recorded && previous) {
        setPendingBid(previous);
        setNotice('먼저 저장된 입찰의 접수 여부를 확인해 주세요.');
        return;
      }
      if (!recorded && !(await confirmBidPhase())) return;
      if (sessionSignal.aborted) return;
      const request = previous ?? { auctionId, memberId: csrf.memberId, requestId: crypto.randomUUID(), amount: gold };
      savePendingBid(request);
      bid = request;
      setPendingBid(request);

      const acceptedAmount = await postBid(request, csrf, sessionSignal);
      if (sessionSignal.aborted) return;
      // 응답이 늦어지는 동안 세션이 바뀌었다면 성공 안내를 표시하지 않고 같은 요청의 복구를 남긴다.
      const session = await checkSession(sessionSignal);
      if (sessionSignal.aborted) return;
      if (session.status === 'anonymous') {
        onSessionExpired();
        return;
      }
      if (session.memberId !== request.memberId) {
        onAccountChanged();
        return;
      }
      clearPendingBid(request);
      retryDeadlines.delete(retryKey(request));
      setPendingBid(null);
      setAccepted(acceptedAmount);
      setOpen(false);
      void onAuctionRefresh();
    } catch (error) {
      if (sessionSignal.aborted) return;
      if (error instanceof AuthRequestError && error.code === 'AUTH_REQUIRED') {
        onSessionExpired();
        return;
      }
      if (!bid) {
        setNotice('입찰을 준비하지 못했습니다. 다시 시도해 주세요.');
        return;
      }
      if (error instanceof AuthRequestError && error.code === 'AUTH_CSRF_INVALID') {
        try {
          const csrf = await fetchBidCsrf(sessionSignal);
          if (sessionSignal.aborted) return;
          if (csrf.memberId !== bid.memberId) onAccountChanged();
          else setNotice('보안 토큰을 갱신했습니다. 같은 금액으로 다시 제출해 주세요.');
        } catch (refreshError) {
          if (sessionSignal.aborted) return;
          if (refreshError instanceof AuthRequestError && refreshError.code === 'AUTH_REQUIRED') onSessionExpired();
          else setNotice('보안 토큰을 갱신하지 못했습니다. 다시 시도해 주세요.');
        }
        return;
      }
      const refused = rejection(error);
      if (refused) {
        // 입력·대상 오류는 이번 요청의 거절이다. 앞선 요청의 저장된 결과를 재생한 응답은 아니다.
        if (recorded && (refused.action === 'edit' || refused.action === 'close')) {
          setNotice(refused.message + ' 이전 입찰의 접수 여부는 확인되지 않았습니다.');
          return;
        }
        clearPendingBid(bid);
        retryDeadlines.delete(retryKey(bid));
        setPendingBid(null);
        setNotice(refused.message);
        if (refused.action === 'edit') setAmountError(refused.message);
        if (refused.action === 'close' || refused.action === 'phase' || refused.action === 'seller' || refused.action === 'highest') {
          setOpen(false);
        }
        if (refused.action === 'price' || refused.action === 'phase' || refused.action === 'highest') void onAuctionRefresh();
        if (refused.action === 'wallet') {
          try {
            const currentWallet = await fetchBidWallet(bid.memberId, sessionSignal);
            if (sessionSignal.aborted) return;
            if (currentWallet) setWallet(currentWallet);
            else onAccountChanged();
          } catch (refreshError) {
            if (sessionSignal.aborted) return;
            if (refreshError instanceof AuthRequestError && refreshError.code === 'AUTH_REQUIRED') onSessionExpired();
            else {
              setOpen(false);
              setNotice('가용 Gold를 다시 불러오지 못했습니다. 입찰 화면을 다시 열어 주세요.');
            }
          }
        }
        if (refused.action === 'seller' || refused.action === 'highest') {
          setRestriction({ memberId: bid.memberId, action: refused.action, highestBidGold });
        }
        return;
      }
      if (error instanceof AuthRequestError && error.code === 'BID_REQUEST_CONFLICT') {
        setNotice('저장된 요청의 금액과 서버의 기록이 일치하지 않습니다.');
        return;
      }
      const seconds = error instanceof AuthRequestError ? error.retrySeconds : 0;
      if (seconds > 0) {
        const deadline = Date.now() + seconds * 1_000;
        retryDeadlines.set(retryKey(bid), deadline);
        setRetryAt(deadline);
      }
      setNotice('입찰 접수 여부를 확인 중입니다. 같은 금액으로 다시 제출해 주세요.');
    } finally {
      sending.current = false;
      if (!sessionSignal.aborted) setBusy(false);
    }
  }

  if (!signedIn || sessionSignal.aborted) return null;
  const newBidAvailable = canBid && minimum <= maximumBid;
  const showTrigger = !checkingRecovery && !recoveryFailed && (recorded || newBidAvailable);
  const phaseCheckFailed = auction.phase === 'BIDDING' && auctionRefreshFailed;

  return (
    <section aria-label="입찰">
      {showTrigger && (
        <button ref={triggerRef} className="market-primary" type="button" disabled={busy} onClick={() => void openBid()}>
          {recorded ? '미확정 입찰 확인' : '입찰하기'}
        </button>
      )}
      {canBid && !recorded && minimum > maximumBid && <p>입찰 금액이 상한에 도달했습니다.</p>}
      {recoveryFailed && (
        <>
          <p role="alert">미확정 입찰을 확인하지 못했습니다.</p>
          <button type="button" onClick={() => setRecoveryAttempt(attempt => attempt + 1)}>입찰 정보 다시 확인</button>
        </>
      )}
      {accepted !== null && (
        <div>
          <p ref={notice ? undefined : resultRef} tabIndex={-1} role="status">입찰 접수 완료 · {money(accepted)}</p>
          <a className="market-back" href={myBidsPath}>내 입찰 내역</a>
        </div>
      )}
      {!open && notice && <p ref={resultRef} tabIndex={-1} role="alert">{notice}</p>}
      {open && wallet && (
        <dialog className="market-action-dialog auction-bid-dialog" ref={showDialog} aria-labelledby="bid-title" onCancel={event => {
          event.preventDefault();
          dismissBid();
        }}>
          <h2 id="bid-title" tabIndex={-1} data-bid-initial-focus={recorded ? '' : undefined}>
            {recorded ? '미확정 입찰 확인' : '입찰하기'}
          </h2>
          <div className="arsenal-bid-item">
            <AuctionItemArt itemName={auction.itemName} />
            <span>{auction.itemName}</span>
          </div>
          <form className="market-login-form" noValidate onSubmit={submit}>
            <div className="auction-bid-prices">
              <p>가용 Gold <strong>{money(wallet.availableGold)}</strong></p>
              {!recorded && <p>최소 입찰가 <strong>{money(minimum)}</strong></p>}
            </div>
            {recorded ? <p>원래 입찰 금액 {money(recorded.amount)}</p> : (
              <div>
                <label htmlFor="bid-amount">입찰 금액</label>
                <input id="bid-amount" inputMode="numeric" data-bid-initial-focus value={amount} readOnly={busy}
                  aria-invalid={Boolean(amountError)} aria-describedby={amountError ? 'bid-amount-error' : undefined}
                  onChange={event => { setAmount(event.target.value); setAmountError(''); }} />
              </div>
            )}
            {amountError && <p id="bid-amount-error">{amountError}</p>}
            {notice && <p role="alert">{notice}</p>}
            {!recorded && blocked && !notice && <p>{restriction.action === 'seller'
              ? rejections.BID_SELLER_NOT_ALLOWED.message : rejections.BID_ALREADY_HIGHEST.message}</p>}
            {retryAt !== null && <p role="status">잠시 후 다시 제출할 수 있습니다.</p>}
            {!recorded && !canBid && (phaseCheckFailed ? (
              <>
                <p role="alert">경매 상태를 확인하지 못했습니다.</p>
                <button type="button" disabled={busy || auctionRetryBlocked} onClick={onAuctionRefresh}>
                  경매 상태 다시 확인
                </button>
              </>
            ) : (
              <p>{auction.phase === 'BIDDING' ? '경매 상태를 확인하고 있습니다.' : '현재 이 경매에 입찰할 수 없습니다.'}</p>
            ))}
            <div className="market-dialog-actions">
              <button className="market-primary" type="submit"
                disabled={busy || retryAt !== null || (!recorded && (!newBidAvailable || blocked))}>
                {busy ? '제출 중' : recorded ? '같은 요청으로 다시 제출' : '입찰 제출'}
              </button>
              <button type="button" disabled={busy} onClick={dismissBid}>닫기</button>
            </div>
          </form>
        </dialog>
      )}
    </section>
  );
}
