import { useRef, useState } from 'react';
import { clearPendingCancellations } from '../account/pendingCancellation';
import { clearPendingRegistrations } from '../account/pendingRegistration';
import { clearPendingBids } from '../market/pendingBid';
import { logoutCurrentSession } from './authApi';

export function SignupSessionLogout({ onDone }: { onDone: (cleanupFailed: boolean) => void }) {
  const pending = useRef(false);
  const [status, setStatus] = useState<'idle' | 'busy' | 'failed'>('idle');

  async function logout() {
    if (pending.current) return;
    pending.current = true;
    setStatus('busy');
    try {
      await logoutCurrentSession();
    } catch {
      pending.current = false;
      setStatus('failed');
      return;
    }

    let cleanupFailed = false;
    try {
      clearPendingBids();
      clearPendingRegistrations();
      clearPendingCancellations();
    } catch {
      cleanupFailed = true;
    }
    onDone(cleanupFailed);
  }

  return (
    <>
      <button type="button" disabled={status === 'busy'} onClick={() => void logout()}>로그아웃</button>
      {status === 'failed' && <p role="alert">로그아웃을 완료하지 못했습니다. 다시 시도해 주세요.</p>}
    </>
  );
}
