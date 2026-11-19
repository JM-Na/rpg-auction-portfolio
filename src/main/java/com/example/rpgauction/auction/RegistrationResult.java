package com.example.rpgauction.auction;

import java.time.Instant;
import java.util.UUID;

/** 경매 등록의 성공 또는 실패를 HTTP 응답과 분리한 서비스 결과다. */
public sealed interface RegistrationResult {

    /** 최초 성공과 재요청에 공통으로 사용하는 등록 당시의 값이다. */
    record Registered(long auctionId, long itemId, UUID requestId, long startingBidGold,
            Instant listedAt, Instant startsAt, Instant endsAt) implements RegistrationResult {
    }

    /** 등록 조건 거절 또는 일시적 처리 실패의 사유를 HTTP 계층에 전달한다. */
    record Failure(Code code) implements RegistrationResult {
    }

    enum Code {
        AUCTION_INVALID_REQUEST,
        AUCTION_ITEM_NOT_FOUND,
        AUCTION_ITEM_ALREADY_LISTED,
        AUCTION_REQUEST_CONFLICT,
        AUCTION_REGISTRATION_LOCK_TIMEOUT,
        AUCTION_REGISTRATION_PROCESSING_TIMEOUT,
        AUCTION_REGISTRATION_DEADLOCK
    }
}
