package com.example.rpgauction.bidding;

import java.time.Instant;
import java.util.UUID;

public sealed interface BidResult {

    record Accepted(long bidId, long auctionId, UUID requestId, long amount, Instant acceptedAt)
            implements BidResult {
    }

    record Failure(Code code) implements BidResult {
    }

    enum Code {
        BID_INVALID_REQUEST,
        BID_AUCTION_NOT_FOUND,
        BID_REQUEST_CONFLICT,
        BID_INSUFFICIENT_GOLD,
        BID_BELOW_STARTING_PRICE,
        BID_NOT_ABOVE_CURRENT_PRICE,
        BID_AUCTION_NOT_STARTED,
        BID_AUCTION_ENDED,
        BID_AUCTION_CANCELLED,
        BID_ALREADY_HIGHEST,
        BID_SELLER_NOT_ALLOWED,
        BID_LOCK_TIMEOUT,
        BID_RETRY_EXHAUSTED,
        BID_PROCESSING_TIMEOUT
    }
}
