package com.example.rpgauction.auction;

import java.util.OptionalLong;
import java.util.UUID;

/** 완료된 배치에서 운영 로그와 알림 판정이 함께 읽는 결과다. */
record SettlementBatchSummary(UUID batchId, int fetched, int sold, int unsold, int skipped, int failed,
                              long elapsedMs, OptionalLong oldestOverdueMs, QueryStatus candidateQuery,
                              QueryStatus lagQuery) {

    boolean hasObservedLag() {
        return lagQuery == QueryStatus.OK && oldestOverdueMs.isPresent() && oldestOverdueMs.getAsLong() >= 0;
    }

    boolean hasConsistentLag() {
        return lagQuery == QueryStatus.OK ? hasObservedLag() : oldestOverdueMs.isEmpty();
    }

    String loggedLag() {
        return hasObservedLag() ? Long.toString(oldestOverdueMs.getAsLong()) : "unavailable";
    }

    /** 후보 쿼리와 통계 쿼리의 결과는 개별 경매 실패 건수와 별도로 유지한다. */
    enum QueryStatus {
        OK, ERROR, TIMEOUT, SKIPPED;

        boolean failed() {
            return this == ERROR || this == TIMEOUT;
        }
    }
}
