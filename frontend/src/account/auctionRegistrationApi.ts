import { requireSuccess, type Csrf } from '../auth/authApi';
import { readAuctionId } from '../market/marketRoutes';

export const maximumStartingBid = 1_000_000_000;

export type AuctionRegistration = {
  itemId: string;
  startingBidGold: number;
  durationHours: 12 | 24;
  requestId: string;
};

export type AuctionRegistrationReceipt = {
  auctionId: string;
  startsAt: string;
  endsAt: string;
};

export async function postAuctionRegistration(
  request: AuctionRegistration, csrf: Csrf, signal: AbortSignal,
): Promise<AuctionRegistrationReceipt> {
  const response = await requireSuccess(await fetch('/auctions', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', [csrf.headerName]: csrf.token },
    body: JSON.stringify(request),
    signal,
  }));
  if (response.status !== 201) throw new Error('Unexpected auction registration response');
  const receipt = await response.json();
  if (typeof receipt?.auctionId !== 'string' || readAuctionId(receipt.auctionId) !== receipt.auctionId
    || receipt.itemId !== request.itemId || receipt.requestId !== request.requestId
    || receipt.startingBidGold !== request.startingBidGold
    || typeof receipt.startsAt !== 'string' || !Number.isFinite(Date.parse(receipt.startsAt))
    || typeof receipt.endsAt !== 'string' || !Number.isFinite(Date.parse(receipt.endsAt))) {
    throw new Error('Invalid auction registration receipt');
  }
  return { auctionId: receipt.auctionId, startsAt: receipt.startsAt, endsAt: receipt.endsAt };
}
