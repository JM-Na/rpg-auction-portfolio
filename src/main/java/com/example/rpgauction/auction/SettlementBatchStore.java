package com.example.rpgauction.auction;

import java.time.OffsetDateTime;

import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Repository;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** 경매를 잠그지 않고 마감 후보와 미정산 지연을 읽는다. */
@Repository
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
class SettlementBatchStore {

    private final DatabaseClient db;

    /** 전체 순회의 대상 범위를 정할 PostgreSQL 시각을 읽는다. */
    Mono<OffsetDateTime> databaseTime() {
        return db.sql("SELECT clock_timestamp()").map(row -> row.get(0, OffsetDateTime.class)).one();
    }

    /** 첫 페이지 또는 마지막 시도 위치의 바로 뒤에서 마감 후보를 읽는다. */
    Flux<Candidate> findDue(OffsetDateTime cutoff, Candidate after, int limit) {
        String afterCondition = after == null ? "" : "AND (ends_at, id) > (:afterEndsAt, :afterId)";
        var query = db.sql("""
                        SELECT id, ends_at FROM auctions
                        WHERE status = 'OPEN' AND ends_at <= :cutoff
                        %s
                        ORDER BY ends_at, id LIMIT :limit
                        """.formatted(afterCondition))
                .bind("cutoff", cutoff).bind("limit", limit);
        if (after != null) {
            query = query.bind("afterEndsAt", after.endsAt()).bind("afterId", after.id());
        }
        return query.map(row -> new Candidate(row.get("id", Long.class), row.get("ends_at", OffsetDateTime.class)))
                .all();
    }

    /** 현재 DB 시각에 가장 오래 밀린 열린 경매의 지연을 밀리초로 읽는다. */
    Mono<Long> oldestOverdueMillis() {
        return db.sql("""
                        WITH observed AS MATERIALIZED (SELECT clock_timestamp() AS at)
                        SELECT floor(EXTRACT(EPOCH FROM (observed.at - ends_at)) * 1000)::bigint
                        FROM observed JOIN auctions ON auctions.ends_at <= observed.at
                        WHERE status = 'OPEN'
                        ORDER BY ends_at LIMIT 1
                        """).map(row -> row.get(0, Long.class)).one().defaultIfEmpty(0L);
    }

    /** id와 예정 마감 시각을 함께 보관해 시각이 같은 경매 사이에서도 재개할 수 있다. */
    record Candidate(long id, OffsetDateTime endsAt) {
    }
}
