import { useEffect, useRef, useState, type FormEvent } from 'react';
import { AuthRequestError } from '../auth/authApi';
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
  if (dialog && !dialog.open) dialog.showModal();
}

type Props = {
  auction: AuctionDetail;
  signedIn: boolean;
  auctionRefreshFailed: boolean;
  auctionRetryBlocked: boolean;
  canStartBid: () => boolean;
  confirmBidPhase: () => Promise<boolean>;
  onAuctionRefresh: () => Promise<AuctionDetail | null>;
  onWalletRefresh: () => void;
  onSessionExpired: () => void;
};

type BidRestriction = { memberId: string; action: 'seller' | 'highest'; highestBidGold: number | null };

export function AuctionBid({ auction, signedIn, auctionRefreshFailed, auctionRetryBlocked, canStartBid, confirmBidPhase,
  onAuctionRefresh, onWalletRefresh, onSessionExpired }: Props) {
  const { auctionId, startingBidGold, highestBidGold } = auction;
  const canBid = canStartBid();
  const minimum = highestBidGold === null ? startingBidGold : highestBidGold + 1;
  const sending = useRef(false);
  const [open, setOpen] = useState(false);
  const [wallet, setWallet] = useState<Awaited<ReturnType<typeof fetchBidWallet>>>(null);
  const [busy, setBusy] = useState(false);
  const [pendingBid, setPendingBid] = useState<PendingBid | null>(null);
  const [checkingRecovery, setCheckingRecovery] = useState(false);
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
    queueMicrotask(async () => {
      if (controller.signal.aborted) return;
      setPendingBid(null);
      setRecoveryFailed(false);
      setCheckingRecovery(true);
      try {
        if (!hasPendingBid(auctionId)) return;
        const csrf = await fetchBidCsrf(controller.signal);
        if (controller.signal.aborted) return;
        const recovered = readPendingBid(auctionId, csrf.memberId);
        setPendingBid(recovered);
        // 새로고침 후에는 서버 계약의 1초 대기를 다시 적용한다.
        if (recovered) setRetryAt(Date.now() + 1_000);
      } catch (error) {
        if (!controller.signal.aborted) {
          if (error instanceof AuthRequestError && error.code === 'AUTH_REQUIRED') {
            setOpen(false);
            onSessionExpired();
          } else {
            setRecoveryFailed(true);
          }
        }
      } finally {
        if (!controller.signal.aborted) setCheckingRecovery(false);
      }
    });
    return () => controller.abort();
  }, [auctionId, onSessionExpired, recoveryAttempt, signedIn]);

  useEffect(() => {
    if (retryAt === null) return;
    const timer = window.setTimeout(() => setRetryAt(null), Math.max(0, retryAt - Date.now()));
    return () => window.clearTimeout(timer);
  }, [retryAt]);

  function requireLogin() {
    setOpen(false);
    setPendingBid(null);
    setNotice('세션이 만료됐습니다. 로그인해 주세요.');
    onSessionExpired();
  }

  function accountChanged() {
    setOpen(false);
    setPendingBid(null);
    setAccepted(null);
    setNotice('현재 로그인한 계정을 확인해 주세요.');
    setRecoveryAttempt(attempt => attempt + 1);
    onWalletRefresh();
  }

  async function openBid() {
    if (!signedIn || sending.current) return;
    sending.current = true;
    setBusy(true);
    setAmount('');
    setAmountError('');
    setNotice('');
    try {
      // 새 입찰은 상세를 갱신하고, 미확정 입찰은 마감 뒤에도 원래 요청으로 확인한다.
      if (!recorded) {
        const latest = await onAuctionRefresh();
        if (latest?.phase !== 'BIDDING' || latest.highestBidGold === maximumBid) return;
      }
      const currentWallet = await fetchBidWallet(recorded?.memberId);
      if (!currentWallet) {
        accountChanged();
        return;
      }
      if (!recorded && !canStartBid()) return;
      if (wallet && currentWallet.memberId !== wallet.memberId) setAccepted(null);
      setWallet(currentWallet);
      setOpen(true);
    } catch (error) {
      if (error instanceof AuthRequestError && error.code === 'AUTH_REQUIRED') requireLogin();
      else setNotice('입찰을 준비하지 못했습니다. 다시 시도해 주세요.');
    } finally {
      sending.current = false;
      setBusy(false);
    }
  }

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!signedIn || !wallet || sending.current || (retryAt !== null && Date.now() < retryAt)) return;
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
      const csrf = await fetchBidCsrf();
      if (wallet.memberId !== csrf.memberId || (recorded && recorded.memberId !== csrf.memberId)) {
        accountChanged();
        return;
      }
      const previous = readPendingBid(auctionId, csrf.memberId);
      if (recorded && (previous?.requestId !== recorded.requestId || previous.amount !== recorded.amount)) {
        accountChanged();
        return;
      }
      if (!recorded && previous) {
        setPendingBid(previous);
        setNotice('먼저 저장된 입찰의 접수 여부를 확인해 주세요.');
        return;
      }
      if (!recorded && !(await confirmBidPhase())) return;
      const request = previous ?? { auctionId, memberId: csrf.memberId, requestId: crypto.randomUUID(), amount: gold };
      savePendingBid(request);
      bid = request;
      setPendingBid(request);

      const acceptedAmount = await postBid(request, csrf);
      clearPendingBid(request);
      setPendingBid(null);
      setAccepted(acceptedAmount);
      setOpen(false);
      void onAuctionRefresh();
      onWalletRefresh();
    } catch (error) {
      if (error instanceof AuthRequestError && error.code === 'AUTH_REQUIRED') {
        requireLogin();
        return;
      }
      if (!bid) {
        setNotice('입찰을 준비하지 못했습니다. 다시 시도해 주세요.');
        return;
      }
      if (error instanceof AuthRequestError && error.code === 'AUTH_CSRF_INVALID') {
        try {
          const csrf = await fetchBidCsrf();
          if (csrf.memberId !== bid.memberId) accountChanged();
          else setNotice('보안 토큰을 갱신했습니다. 같은 금액으로 다시 제출해 주세요.');
        } catch (refreshError) {
          if (refreshError instanceof AuthRequestError && refreshError.code === 'AUTH_REQUIRED') requireLogin();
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
        setPendingBid(null);
        setNotice(refused.message);
        if (refused.action === 'edit') setAmountError(refused.message);
        if (refused.action === 'close' || refused.action === 'phase' || refused.action === 'seller' || refused.action === 'highest') {
          setOpen(false);
        }
        if (refused.action === 'price' || refused.action === 'phase' || refused.action === 'highest') void onAuctionRefresh();
        if (refused.action === 'wallet') {
          try {
            const currentWallet = await fetchBidWallet(bid.memberId);
            if (currentWallet) setWallet(currentWallet);
            else accountChanged();
          } catch (refreshError) {
            if (refreshError instanceof AuthRequestError && refreshError.code === 'AUTH_REQUIRED') requireLogin();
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
      if (seconds > 0) setRetryAt(Date.now() + seconds * 1_000);
      setNotice('입찰 접수 여부를 확인 중입니다. 같은 금액으로 다시 제출해 주세요.');
    } finally {
      sending.current = false;
      setBusy(false);
    }
  }

  const newBidAvailable = canBid && minimum <= maximumBid;
  const showTrigger = signedIn && !checkingRecovery && !recoveryFailed && (recorded || newBidAvailable);
  const phaseCheckFailed = auction.phase === 'BIDDING' && auctionRefreshFailed;

  return (
    <section aria-label="입찰">
      {showTrigger && (
        <button className="market-primary" type="button" disabled={busy} onClick={() => void openBid()}>
          {recorded ? '미확정 입찰 확인' : '입찰하기'}
        </button>
      )}
      {signedIn && canBid && !recorded && minimum > maximumBid && <p>입찰 금액이 상한에 도달했습니다.</p>}
      {signedIn && recoveryFailed && (
        <>
          <p role="alert">미확정 입찰을 확인하지 못했습니다.</p>
          <button type="button" onClick={() => setRecoveryAttempt(attempt => attempt + 1)}>입찰 정보 다시 확인</button>
        </>
      )}
      {accepted !== null && signedIn && (
        <div>
          <p role="status">입찰 접수 완료 · {money(accepted)}</p>
          <a className="market-back" href={myBidsPath}>내 입찰 내역</a>
        </div>
      )}
      {(!open || !signedIn) && notice && <p role="alert">{notice}</p>}
      {open && signedIn && wallet && (
        <dialog className="market-action-dialog" ref={showDialog} aria-labelledby="bid-title" onCancel={event => {
          event.preventDefault();
          if (!sending.current) setOpen(false);
        }}>
          <h2 id="bid-title">{recorded ? '미확정 입찰 확인' : '입찰하기'}</h2>
          <p>가용 Gold {money(wallet.availableGold)}</p>
          <form className="market-login-form" noValidate onSubmit={submit}>
            {recorded ? <p>원래 입찰 금액 {money(recorded.amount)}</p> : (
              <div>
                <p>최소 입찰가 {money(minimum)}</p>
                <label htmlFor="bid-amount">입찰 금액</label>
                <input id="bid-amount" inputMode="numeric" value={amount} readOnly={busy}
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
              <button type="button" disabled={busy} onClick={() => setOpen(false)}>닫기</button>
            </div>
          </form>
        </dialog>
      )}
    </section>
  );
}
