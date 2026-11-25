import { readAuctionId } from '../market/marketRoutes';
import { maximumStartingBid, type AuctionRegistration } from './auctionRegistrationApi';

export type PendingRegistration = {
  memberId: string;
  request: AuctionRegistration;
  retryAt: number;
};

const prefix = 'rpg-auction:pending-registration:';
const retryPrefix = 'rpg-auction:registration-retry-at:';
const uuid = /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i;
const historyRetryKey = 'rpgAuctionRegistrationRetryAt';
let pageRetryAt = 0;

function key(memberId: string, itemId: string) {
  return prefix + memberId + ':' + itemId;
}

function historyRetryAt() {
  const saved = window.history.state?.[historyRetryKey];
  return Number.isSafeInteger(saved) ? Math.max(pageRetryAt, saved) : pageRetryAt;
}

function storedRetryAt(requestId: string) {
  try {
    const name = retryPrefix + requestId;
    const retryAt = Number(window.localStorage.getItem(name));
    if (Number.isSafeInteger(retryAt) && retryAt > Date.now()) return retryAt;
    if (retryAt !== 0) window.localStorage.removeItem(name);
  } catch {
    // 보조 저장소를 읽을 수 없어도 기존 등록 기록과 페이지 대기 시각을 사용할 수 있다.
  }
  return 0;
}

function clearStoredRetryAt(requestId: string) {
  try {
    window.localStorage.removeItem(retryPrefix + requestId);
  } catch {
    // 보조 대기 시각은 시간이 지나면 적용되지 않는다.
  }
}

export function readPendingRegistration(memberId: string, itemId: string): PendingRegistration | null {
  const name = key(memberId, itemId);
  const item = window.sessionStorage.getItem(name);
  if (item === null) return null;

  try {
    const saved = JSON.parse(item) as Partial<PendingRegistration> | null;
    const request = saved?.request;
    if (saved?.memberId === memberId && readAuctionId(memberId) === memberId
      && request?.itemId === itemId && readAuctionId(itemId) === itemId
      && typeof request.requestId === 'string' && uuid.test(request.requestId)
      && Number.isInteger(request.startingBidGold) && request.startingBidGold > 0
      && request.startingBidGold <= maximumStartingBid
      && (request.durationHours === 12 || request.durationHours === 24)
      && typeof saved.retryAt === 'number' && Number.isSafeInteger(saved.retryAt) && saved.retryAt >= 0) {
      const { startingBidGold, durationHours, requestId } = request;
      const retryAt = Math.max(saved.retryAt, storedRetryAt(requestId), historyRetryAt());
      return { memberId, request: { itemId, startingBidGold, durationHours, requestId }, retryAt };
    }
  } catch {
    // 손상된 브라우저 기록은 복구 요청에 사용하지 않는다.
  }
  window.sessionStorage.removeItem(name);
  return null;
}

export function readPendingRegistrations(memberId: string) {
  const memberPrefix = key(memberId, '');
  return Object.keys(window.sessionStorage)
    .filter(name => name.startsWith(memberPrefix))
    .map(name => readPendingRegistration(memberId, name.slice(memberPrefix.length)))
    .filter(record => record !== null);
}

export function savePendingRegistration(record: PendingRegistration) {
  window.sessionStorage.setItem(key(record.memberId, record.request.itemId), JSON.stringify(record));
}

export function delayPendingRegistration(record: PendingRegistration, retryAt: number) {
  try {
    savePendingRegistration({ ...record, retryAt });
    return;
  } catch {
    // 다른 페이지를 거쳐 돌아와도 같은 요청의 대기 시각을 확인할 수 있게 한다.
  }
  try {
    for (const name of Object.keys(window.localStorage)) {
      if (name.startsWith(retryPrefix) && Number(window.localStorage.getItem(name)) <= Date.now()) {
        window.localStorage.removeItem(name);
      }
    }
    window.localStorage.setItem(retryPrefix + record.request.requestId, String(retryAt));
    return;
  } catch {
    pageRetryAt = Math.max(historyRetryAt(), retryAt);
  }
  try {
    window.history.replaceState({ ...window.history.state, [historyRetryKey]: pageRetryAt }, '');
  } catch {
    // 브라우저가 페이지 기록도 갱신하지 못하면 열린 페이지에 대기 시각을 유지한다.
  }
}

export function clearPendingRegistration(record: PendingRegistration) {
  const { memberId, request } = record;
  if (readPendingRegistration(memberId, request.itemId)?.request.requestId === request.requestId) {
    window.sessionStorage.removeItem(key(memberId, request.itemId));
    clearStoredRetryAt(request.requestId);
  }
}

export function clearPendingRegistrations() {
  for (const name of Object.keys(window.sessionStorage)) {
    if (!name.startsWith(prefix)) continue;
    const [memberId, itemId] = name.slice(prefix.length).split(':');
    const record = readPendingRegistration(memberId, itemId);
    window.sessionStorage.removeItem(name);
    if (record) clearStoredRetryAt(record.request.requestId);
  }
}
