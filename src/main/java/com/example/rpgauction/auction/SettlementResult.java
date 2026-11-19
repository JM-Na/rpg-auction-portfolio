package com.example.rpgauction.auction;

import java.time.Instant;

/** 경매 한 건의 낙찰, 유찰, 건너뜀 또는 일시적 실패를 나타낸다. */
public sealed interface SettlementResult {

    /** 낙찰자와 확정된 낙찰 대금 및 마감 시각이다. */
    record Sold(long auctionId, long winnerId, long amount, Instant finalizedAt) implements SettlementResult {
    }

    /** 입찰 없이 마감됐을 때 확정된 마감 시각이다. */
    record Unsold(long auctionId, Instant finalizedAt) implements SettlementResult {
    }

    /** DB를 변경하지 않고 종료한 이유다. */
    record Skipped(SkipReason reason) implements SettlementResult {
    }

    /** 다음 순회의 운영 로그에 사용할 실패 사유와 확인 가능한 PostgreSQL 코드다. */
    record Failed(FailureReason reason, String sqlState) implements SettlementResult {
    }

    enum SkipReason {
        NOT_FOUND,
        NOT_DUE,
        ALREADY_CLOSED,
        CANCELLED
    }

    enum FailureReason {
        LOCK_TIMEOUT,
        PROCESSING_TIMEOUT,
        DEADLOCK
    }
}
