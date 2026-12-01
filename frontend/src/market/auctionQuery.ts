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

export const optionLabels = {
  ATTACK_POWER: '공격력 최소값 (점)',
  CRITICAL_RATE: '치명타 확률 최소값 (bp)',
} as const;
export const optionCodes = Object.keys(optionLabels) as (keyof typeof optionLabels)[];

export type SpecFilters = {
  minEnhancement: string;
  maxEnhancement: string;
  hasOptions: '' | 'true' | 'false';
  ATTACK_POWER: string;
  CRITICAL_RATE: string;
};
export const emptySpecFilters: SpecFilters = {
  minEnhancement: '', maxEnhancement: '', hasOptions: '', ATTACK_POWER: '', CRITICAL_RATE: '',
};

export type Filters = { q: string; phase: Phase; spec: SpecFilters };
export const defaultFilters: Filters = { q: '', phase: 'BIDDING', spec: emptySpecFilters };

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

export type ItemSpec = { enhancementLevel: number; optionCount: number };
type ItemOption = { code: string; name: string; unit: 'POINTS' | 'BASIS_POINTS'; value: number };
export type DetailedItemSpec = ItemSpec & { options: ItemOption[] };
export type PublicAuction = Auction & { itemSpec?: ItemSpec };
export type PublicAuctionDetail = AuctionDetail & { itemSpec?: DetailedItemSpec };

type AuctionPage = {
  items: PublicAuction[];
  nextCursor: string | null;
};

export function filterInteger(raw: string, minimum: number, maximum: number) {
  const value = Number(raw);
  return raw && !/[^0-9]/.test(raw) && value >= minimum && value <= maximum ? String(value) : '';
}

export function hasSpecFilters(spec: SpecFilters) {
  return Object.values(spec).some(Boolean);
}

export function readFilters(search = window.location.search): Filters {
  const params = new URLSearchParams(search);
  const phase = params.get('phase');
  const spec = { ...emptySpecFilters };
  spec.minEnhancement = filterInteger(params.get('minEnhancement') ?? '', 0, 15);
  spec.maxEnhancement = filterInteger(params.get('maxEnhancement') ?? '', 0, 15);
  if (spec.minEnhancement && spec.maxEnhancement && Number(spec.minEnhancement) > Number(spec.maxEnhancement)) {
    spec.minEnhancement = spec.maxEnhancement = '';
  }
  const hasOptions = params.get('hasOptions');
  if (hasOptions === 'true' || hasOptions === 'false') spec.hasOptions = hasOptions;
  if (spec.hasOptions !== 'false') {
    for (const option of params.getAll('option')) {
      const [code, value, extra] = option.split(':');
      if (extra === undefined && value !== undefined && Object.hasOwn(optionLabels, code)) {
        const optionCode = code as keyof typeof optionLabels;
        spec[optionCode] ||= filterInteger(value, 1, 10_000);
      }
    }
  }
  return {
    q: params.get('q')?.trim() ?? '',
    phase: phase && Object.hasOwn(phases, phase) ? phase as Phase : defaultFilters.phase,
    spec,
  };
}

export function filterParams({ q, phase, spec }: Filters) {
  const params = new URLSearchParams({ phase });
  if (q) params.set('q', q);
  if (spec.minEnhancement) params.set('minEnhancement', spec.minEnhancement);
  if (spec.maxEnhancement) params.set('maxEnhancement', spec.maxEnhancement);
  if (spec.hasOptions) params.set('hasOptions', spec.hasOptions);
  for (const code of optionCodes) {
    // append를 사용해 서로 다른 두 옵션 조건을 같은 이름의 파라미터로 보낸다.
    if (spec[code]) params.append('option', `${code}:${spec[code]}`);
  }
  return params;
}

export function auctionFilterKey(filters: Filters) {
  const params = filterParams(filters);
  // 서버의 커서와 같은 조건을 비교한다. 화면 URL에는 사용자가 고른 옵션 유무를 남긴다.
  if (params.has('option') && params.get('hasOptions') === 'true') params.delete('hasOptions');
  if (filters.q) params.set('q', filters.q.replace(/[A-Z]/g, letter => letter.toLowerCase()));
  return params.toString();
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

  const auction: PublicAuctionDetail = await response.json();
  return { status: 'ready', auction } as const;
}
