import { readAuctionId } from '../market/marketRoutes';

export type PendingCancellation = { memberId: string; auctionId: string; retryAt: number };

const prefix = 'rpg-auction:pending-cancellation:';

function key({ memberId, auctionId }: Pick<PendingCancellation, 'memberId' | 'auctionId'>) {
  return prefix + memberId + ':' + auctionId;
}

export function readPendingCancellations(memberId: string) {
  const memberPrefix = prefix + memberId + ':';
  try {
    return Object.keys(window.sessionStorage).filter(name => name.startsWith(memberPrefix)).flatMap(name => {
      const auctionId = name.slice(memberPrefix.length);
      if (readAuctionId(auctionId) !== auctionId) return [];
      try {
        const raw = window.sessionStorage.getItem(name);
        const record = raw === null ? null : JSON.parse(raw) as Partial<PendingCancellation> | null;
        if (record?.memberId !== memberId || record.auctionId !== auctionId
          || typeof record.retryAt !== 'number' || !Number.isSafeInteger(record.retryAt) || record.retryAt < 0) {
          return [];
        }
        return [{ memberId, auctionId, retryAt: record.retryAt }];
      } catch {
        return [];
      }
    });
  } catch {
    return [];
  }
}

export function savePendingCancellation(record: PendingCancellation) {
  window.sessionStorage.setItem(key(record), JSON.stringify(record));
}

export function clearPendingCancellation(target: Pick<PendingCancellation, 'memberId' | 'auctionId'>) {
  window.sessionStorage.removeItem(key(target));
}

export function clearPendingCancellations() {
  for (const name of Object.keys(window.sessionStorage)) {
    if (name.startsWith(prefix)) window.sessionStorage.removeItem(name);
  }
}
