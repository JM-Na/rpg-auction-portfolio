package com.example.rpgauction.auction;

import static com.example.rpgauction.db.PostgresTimeouts.cleanupTimeoutMillis;

import java.time.OffsetDateTime;
import java.util.concurrent.TimeoutException;

import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.ReactiveTransactionManager;
import org.springframework.transaction.reactive.TransactionalOperator;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** 경매를 잠그지 않고 마감 후보와 미정산 지연을 읽는다. */
@Repository
class SettlementBatchStore {

    private final DatabaseClient db;
    private final TransactionalOperator readTransaction;

    /** 후보 페이지와 지연 통계는 각각 쓰기 정산과 분리된 읽기 트랜잭션을 사용한다. */
    SettlementBatchStore(DatabaseClient db, ReactiveTransactionManager transactionManager) {
        this.db = db;
        var definition = new DefaultTransactionDefinition();
        definition.setReadOnly(true);
        this.readTransaction = TransactionalOperator.create(transactionManager, definition);
    }

    /** 연결을 얻고 남은 시간으로 DB 정리 시한을 설정한다. 설정은 현재 읽기 트랜잭션에만 적용한다. */
    <T> Mono<T> readWithCleanupTimeout(long deadline, Mono<T> query) {
        return Mono.defer(() -> {
            long remainingNanos = deadline - System.nanoTime();
            if (remainingNanos <= 0) {
                return Mono.<T>error(new TimeoutException());
            }
            // 앱에서 읽기를 취소해도 SQL이 대기 중일 수 있으므로 DB에도 정리 시한을 둔다.
            return db.sql("SELECT set_config('transaction_timeout', :timeout, true)")
                    .bind("timeout", cleanupTimeoutMillis(remainingNanos) + "ms")
                    .then()
                    .then(query);
        }).as(readTransaction::transactional);
    }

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

    /** 마감에 도달한 열린 경매의 최대 지연을 밀리초로 읽는다. 결과가 없을 때만 0이다. */
    Mono<Long> oldestOverdueMillis() {
        return db.sql("""
                        WITH observed AS MATERIALIZED (SELECT clock_timestamp() AS at)
                        SELECT GREATEST(1, floor(EXTRACT(EPOCH FROM (observed.at - ends_at)) * 1000)::bigint)
                        FROM observed JOIN auctions ON auctions.ends_at <= observed.at
                        WHERE status = 'OPEN'
                        ORDER BY ends_at LIMIT 1
                        """).map(row -> row.get(0, Long.class)).one().defaultIfEmpty(0L);
    }

    /** id와 예정 마감 시각을 함께 보관해 시각이 같은 경매 사이에서도 재개할 수 있다. */
    record Candidate(long id, OffsetDateTime endsAt) {
    }
}
