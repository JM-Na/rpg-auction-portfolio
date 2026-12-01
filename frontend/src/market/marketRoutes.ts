import { filterParams, phases, readFilters, type Phase } from './auctionQuery';

export const myBidsPath = '/account/bids';
export const inventoryPath = '/account/inventory';
export const mySalesPath = '/account/auctions';
export const walletPath = '/account/wallet';
export const signupPath = '/signup';

export function detailRouteId(pathname: string) {
  return /^\/market\/([^/]+)\/?$/.exec(pathname)?.[1];
}

export function readAuctionId(routeId: string) {
  if (!/^[0-9]+$/.test(routeId)) return null;
  const id = routeId.replace(/^0+/, '');
  const maxId = '9223372036854775807';
  // BIGINT의 전체 범위를 비교하고 전달할 때 문자열 정밀도를 유지한다.
  if (id === '' || id.length > maxId.length || (id.length === maxId.length && id > maxId)) return null;
  return id;
}

function detailReturnPath(path: string) {
  if (path.includes('#')) return null;
  const queryStart = path.indexOf('?');
  const pathname = queryStart < 0 ? path : path.slice(0, queryStart);
  const routeId = detailRouteId(pathname);
  const auctionId = routeId === undefined ? null : readAuctionId(routeId);
  if (auctionId === null) return null;

  const query = queryStart < 0 ? '' : path.slice(queryStart + 1);
  const criteria = readFilters(query);
  const filters = new URLSearchParams();
  if (criteria.q) filters.set('q', criteria.q);
  const applied = filterParams(criteria);
  applied.delete('q');
  if (!new URLSearchParams(query).has('phase')) applied.delete('phase');
  // 목록과 같은 직렬화를 사용해 반복 옵션은 보존하고 커서와 미지원 키는 제외한다.
  applied.forEach((value, key) => filters.append(key, value));
  const search = filters.toString();
  return `/market/${auctionId}${search ? `?${search}` : ''}`;
}

function returnPath(path: string) {
  if (path === myBidsPath || path === inventoryPath || path === walletPath) return path;
  if (!path.includes('#') && (path === mySalesPath || path.startsWith(`${mySalesPath}?`))) {
    const phase = readMySalesPhase(path.slice(mySalesPath.length));
    return phase === undefined ? mySalesPath : `${mySalesPath}?${new URLSearchParams({ phase })}`;
  }
  return detailReturnPath(path);
}

export function readMySalesPhase(search: string): Phase | undefined {
  const phase = new URLSearchParams(search).get('phase');
  return phase !== null && Object.hasOwn(phases, phase) ? phase as Phase : undefined;
}

function authHref(path: string, destination: string, reason?: 'session-expired') {
  const params = new URLSearchParams();
  const returnTo = returnPath(destination);
  if (returnTo !== null) params.set('returnTo', returnTo);
  if (reason) params.set('reason', reason);
  return params.size > 0 ? `${path}?${params}` : path;
}

export function loginHref(pathname: string, search = '', reason?: 'session-expired') {
  return authHref('/login', pathname + search, reason);
}

export function signupHref(destination: string) {
  return authHref(signupPath, destination);
}

export function loginDestination(search: string) {
  const targets = new URLSearchParams(search).getAll('returnTo');
  return targets.length === 1 ? returnPath(targets[0]) ?? '/market' : '/market';
}
