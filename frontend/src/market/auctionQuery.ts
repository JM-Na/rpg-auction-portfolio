import { retryAfterSeconds } from '../httpResponse';

export const phases = {
  WAITING: '입찰 시작 전',
  BIDDING: '입찰 진행 중',
  PENDING_SETTLEMENT: '정산 중',
  SOLD: '낙찰 완료',
  UNSOLD: '유찰',
  CANCELLED: '취소',
} as const;

export type Phase = keyof typeof phases;
export type Filters = { q: string; phase: Phase };
export const defaultFilters: Filters = { q: '', phase: 'BIDDING' };

export type Auction = {
  auctionId: string;
  itemName: string;
  phase: Phase;
  startingBidGold: number;
  highestBidGold: number | null;
  startsAt: string;
  endsAt: string;
};

export type AuctionDetail = Auction & {
  listedAt: string;
  finalizedAt: string | null;
};

type AuctionPage = {
  items: Auction[];
  nextCursor: string | null;
};

export function readFilters(): Filters {
  const params = new URLSearchParams(window.location.search);
  const phase = params.get('phase');
  return {
    q: params.get('q')?.trim() ?? '',
    phase: phase && Object.hasOwn(phases, phase) ? phase as Phase : defaultFilters.phase,
  };
}

export function filterParams({ q, phase }: Filters) {
  const params = new URLSearchParams({ phase });
  if (q) params.set('q', q);
  return params;
}

export class AuctionQueryError extends Error {
  constructor(readonly invalidCursor: boolean, readonly retrySeconds: number) {
    super('Auction list request failed');
  }
}

export class AuctionDetailQueryError extends Error {
  constructor(readonly retrySeconds: number) {
    super('Auction detail request failed');
  }
}

export async function fetchAuctionPage(filters: Filters, cursor: string | null, signal: AbortSignal): Promise<AuctionPage> {
  const params = filterParams(filters);
  if (cursor !== null) params.set('cursor', cursor);

  const response = await fetch(`/auctions?${params}`, { signal });
  if (!response.ok) {
    const problem: { errors?: unknown } | null = response.status === 400
      ? await response.json().catch(() => null)
      : null;
    const invalidCursor = Array.isArray(problem?.errors)
      && problem.errors.some(error => error?.field === 'cursor' && error?.code === 'INVALID_CURSOR');
    const retrySeconds = response.status === 503 ? retryAfterSeconds(response) : 0;
    throw new AuctionQueryError(invalidCursor, retrySeconds);
  }
  return response.json();
}

export async function fetchAuctionDetail(auctionId: string, signal: AbortSignal) {
  const response = await fetch(`/auctions/${auctionId}`, { signal });
  if (response.status === 400) return { status: 'invalid-id' } as const;
  if (response.status === 404) return { status: 'missing' } as const;
  if (!response.ok) throw new AuctionDetailQueryError(retryAfterSeconds(response));

  const auction: AuctionDetail = await response.json();
  return { status: 'ready', auction } as const;
}
