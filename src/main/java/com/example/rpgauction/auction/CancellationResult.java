package com.example.rpgauction.auction;

import java.time.Instant;

/** 취소 트랜잭션의 확정 결과를 HTTP 계층과 분리한다. */
public sealed interface CancellationResult {

    /** 최초 취소와 재요청에서 반환하는 경매 ID와 최초 취소 시각이다. */
    record Cancelled(long auctionId, Instant cancelledAt) implements CancellationResult {
    }

    /** 취소를 거절했거나 일시적으로 처리하지 못한 사유를 전달한다. */
    record Failure(Code code) implements CancellationResult {
    }

    enum Code {
        AUCTION_CANCEL_INVALID_REQUEST,
        AUCTION_NOT_FOUND,
        AUCTION_CANCEL_FORBIDDEN,
        AUCTION_CANCEL_ALREADY_CLOSED,
        AUCTION_CANCEL_WINDOW_EXPIRED,
        AUCTION_CANCEL_LOCK_TIMEOUT,
        AUCTION_CANCEL_PROCESSING_TIMEOUT,
        AUCTION_CANCEL_DEADLOCK
    }
}
