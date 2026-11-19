package com.example.rpgauction.auction;

import java.time.Instant;
import java.time.OffsetDateTime;

import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Repository;
import reactor.core.publisher.Mono;

/** 경매 취소의 PostgreSQL 락과 상태 변경을 수행한다. */
@Repository
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
class CancellationStore {

    private final DatabaseClient db;

    /** 현재 트랜잭션에 락 대기 한도와 DB 정리 제한을 적용한다. */
    Mono<Void> setTimeouts(long cleanupMillis) {
        return db.sql("""
                        SELECT set_config('lock_timeout', '2s', true),
                               set_config('transaction_timeout', :remaining, true)
                        """)
                .bind("remaining", cleanupMillis + "ms")
                .then();
    }

    /** 취소와 입찰을 같은 경매 행에서 직렬화하고 판매자와 상태를 읽는다. */
    Mono<LockedAuction> lockAuction(long auctionId) {
        return db.sql("""
                        SELECT seller_id, item_id, status, finalized_at
                        FROM auctions WHERE id = :auctionId FOR NO KEY UPDATE
                        """)
                .bind("auctionId", auctionId)
                .map(row -> {
                    var finalizedAt = row.get("finalized_at", OffsetDateTime.class);
                    return new LockedAuction(row.get("seller_id", Long.class), row.get("item_id", Long.class),
                            row.get("status", String.class), finalizedAt == null ? null : finalizedAt.toInstant());
                })
                .one();
    }

    /** 등록 및 인벤토리 변경과 보관 해제 순서를 맞추기 위해 아이템 행을 잠근다. */
    Mono<Void> lockItem(long itemId) {
        return db.sql("SELECT id FROM item_instances WHERE id = :itemId FOR NO KEY UPDATE")
                .bind("itemId", itemId)
                .map(row -> row.get("id", Long.class))
                .one()
                .switchIfEmpty(Mono.error(() -> new IllegalStateException("Missing item for auction: " + itemId)))
                .then();
    }

    /** 유예 중이면 취소를 저장하고, 유예가 끝났으면 빈 결과를 반환한다. */
    Mono<Instant> cancelBeforeStartsAt(long auctionId) {
        // 경매와 아이템을 모두 잠근 뒤 실행한다. 한 번 읽은 DB 시각을 유예 판정과 저장에 함께 사용한다.
        return db.sql("""
                        WITH decision AS MATERIALIZED (SELECT clock_timestamp() AS cancelled_at)
                        UPDATE auctions
                        SET status = 'CANCELLED', finalized_at = decision.cancelled_at
                        FROM decision
                        WHERE id = :auctionId AND status = 'OPEN' AND decision.cancelled_at < starts_at
                        RETURNING finalized_at
                        """)
                .bind("auctionId", auctionId)
                .map(row -> row.get("finalized_at", OffsetDateTime.class).toInstant())
                .one();
    }

    /** 잠긴 경매에서 권한 판정, 아이템 락, 취소 결과 재생에 필요한 값이다. */
    record LockedAuction(long sellerId, long itemId, String status, Instant finalizedAt) {
    }
}
