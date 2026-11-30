import { useEffect, useRef, useState } from 'react';
import { fetchCsrf } from '../auth/authApi';
import { AuctionItemArt } from '../market/AuctionArsenal';
import { readAuctionId } from '../market/marketRoutes';
import { AuctionRegistrationDialog, type RegistrationSelection } from './AuctionRegistrationDialog';
import { readPendingRegistrations, type PendingRegistration } from './pendingRegistration';

export type InventoryItem = { itemId: string; itemName: string } & (
  { status: 'AVAILABLE'; holdingAuctionId: null }
  | { status: 'AUCTION_HELD'; holdingAuctionId: string }
);

type Props = {
  items: InventoryItem[];
  memberId: string;
  hidden: boolean;
  onRefresh: () => void;
  onSessionExpired: () => void;
};

export function InventorySales({ items, memberId, hidden, onRefresh, onSessionExpired }: Props) {
  const [selection, setSelection] = useState<RegistrationSelection | null>(null);
  const [records, setRecords] = useState<PendingRegistration[]>([]);
  const [verificationFailed, setVerificationFailed] = useState(false);
  const [notice, setNotice] = useState('');
  const [revision, setRevision] = useState(0);
  const [now, setNow] = useState(Date.now);
  const [checking, setChecking] = useState(false);
  const recoveryCheck = useRef<AbortController | null>(null);
  const recoveryFocus = useRef<string | null>(null);

  useEffect(() => {
    const controller = new AbortController();

    async function verifyRecords() {
      try {
        const saved = readPendingRegistrations(memberId);
        if (saved.length === 0) return;
        // 목록을 읽은 뒤 계정이 바뀌었으면 저장된 요청 내용을 표시하지 않는다.
        const csrf = await fetchCsrf(controller.signal);
        if (!controller.signal.aborted && csrf.memberId === memberId) setRecords(saved);
      } catch {
        if (!controller.signal.aborted) setVerificationFailed(true);
      }
    }

    void verifyRecords();
    return () => controller.abort();
  }, [memberId, revision]);

  useEffect(() => () => recoveryCheck.current?.abort(), []);

  const nextRetryAt = records.reduce((earliest, record) =>
    record.retryAt > now ? Math.min(earliest, record.retryAt) : earliest, Infinity);

  useEffect(() => {
    if (!Number.isFinite(nextRetryAt)) return;
    const wait = Math.min(Math.max(0, nextRetryAt - Date.now()), 2_147_483_647);
    const timer = window.setTimeout(() => setNow(Date.now()), wait);
    return () => window.clearTimeout(timer);
  }, [nextRetryAt, now]);

  function checkSavedRequests() {
    setRecords([]);
    setVerificationFailed(false);
    setNow(Date.now());
    setRevision(previous => previous + 1);
  }

  function sessionChanged(expired: boolean) {
    recoveryFocus.current = null;
    setSelection(null);
    setRecords([]);
    if (expired) onSessionExpired();
    else onRefresh();
  }

  async function openRecovery(record: PendingRegistration) {
    if (recoveryCheck.current || record.retryAt > Date.now()) return;
    const controller = new AbortController();
    recoveryCheck.current = controller;
    setChecking(true);
    setNotice('');
    try {
      const csrf = await fetchCsrf(controller.signal);
      if (controller.signal.aborted) return;
      if (csrf.memberId !== record.memberId) {
        sessionChanged(csrf.memberId === undefined);
        return;
      }
      setSelection({ kind: 'recovery', record });
    } catch {
      if (!controller.signal.aborted) setNotice('현재 계정을 확인하지 못했습니다. 복구를 다시 시도해 주세요.');
    } finally {
      recoveryCheck.current = null;
      if (!controller.signal.aborted) setChecking(false);
    }
  }

  return (
    <div hidden={hidden}>
      {notice && <p className="market-message" role="alert">{notice}</p>}
      {verificationFailed && (
        <div className="market-message">
          <p role="alert">저장된 등록 요청의 계정을 확인하지 못했습니다.</p>
          <button type="button" onClick={checkSavedRequests}>계정 확인 다시 시도</button>
        </div>
      )}
      {records.length > 0 && (
        <section className="market-message account-recovery" aria-labelledby="inventory-recovery-heading">
          <h2 id="inventory-recovery-heading">미확정 판매 등록</h2>
          <p>보낸 요청으로 등록 결과를 다시 확인할 수 있습니다.</p>
          {records.map(record => (
            <div className="inventory-recovery" key={record.request.requestId}>
              <span>아이템 #{record.request.itemId}</span>
              <button type="button" disabled={checking || record.retryAt > now}
                ref={button => {
                  // 회원 확인 중에는 버튼이 사라진다. 같은 요청이 다시 표시될 때만 초점을 복원한다.
                  if (!button || hidden || recoveryFocus.current !== record.request.requestId) return;
                  recoveryFocus.current = null;
                  if (!button.disabled && document.activeElement === document.body) button.focus();
                }}
                onClick={() => void openRecovery(record)}>
                등록 요청 복구
              </button>
              {record.retryAt > now && <span>잠시 후 다시 시도할 수 있습니다.</span>}
            </div>
          ))}
        </section>
      )}
      {items.length > 0 ? (
        <ul className="market-results" aria-label="보유 아이템">
          {items.map(({ itemId, itemName, status, holdingAuctionId }) => {
            const auctionId = status === 'AUCTION_HELD' && typeof holdingAuctionId === 'string'
              ? readAuctionId(holdingAuctionId) : null;
            return (
              <li className="market-row inventory-row" key={itemId}>
                <div className="account-item">
                  <AuctionItemArt itemName={itemName} />
                  <div className="market-item">
                    <h2>{itemName}</h2>
                    <span className="market-phase" data-status={status}>
                      {status === 'AUCTION_HELD' ? '경매 보관 중' : '판매 가능'}
                    </span>
                  </div>
                </div>
                {auctionId !== null && <a className="market-back" href={'/market/' + auctionId}>경매 상세</a>}
                {status === 'AVAILABLE' && !records.some(record => record.request.itemId === itemId) && (
                  <button className="market-primary" type="button" disabled={checking} onClick={() => {
                    setNotice('');
                    setSelection({ kind: 'new', itemId, itemName });
                  }}>판매 등록</button>
                )}
              </li>
            );
          })}
        </ul>
      ) : (
        <div className="market-message">
          <p role="status">보유한 아이템이 없습니다.</p>
          <a className="market-back" href="/market">경매 목록 보기</a>
        </div>
      )}
      {selection && <AuctionRegistrationDialog selection={selection} memberId={memberId}
        visible={!hidden}
        onSessionChange={sessionChanged} onDeferred={message => {
          setSelection(null);
          setNotice(message);
          checkSavedRequests();
        }} onClose={refresh => {
          setSelection(null);
          if (refresh) onRefresh();
          else {
            recoveryFocus.current = selection.kind === 'recovery' ? selection.record.request.requestId : null;
            checkSavedRequests();
          }
        }} />}
    </div>
  );
}
