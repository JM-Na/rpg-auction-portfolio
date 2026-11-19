package com.example.rpgauction.bidding;

import java.time.Instant;
import java.util.UUID;

/** 입찰 트랜잭션이 호출자에게 전달하는 성공 또는 실패 결과다. */
public sealed interface BidResult {

    /** 입찰 승인 시각을 포함하는 커밋된 입찰 값이다. 동일 요청의 재응답에도 사용한다. */
    record Accepted(long bidId, long auctionId, UUID requestId, long amount, Instant acceptedAt)
            implements BidResult {
    }

    /** 입찰의 정상 거절이나 일시적 실패를 사유 코드로 전달한다. */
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
