package com.example.rpgauction.auction;

import java.time.OffsetDateTime;
import java.util.UUID;

import io.r2dbc.spi.Readable;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Repository;
import reactor.core.publisher.Mono;

import com.example.rpgauction.auction.RegistrationResult.Registered;

/** 경매 등록 트랜잭션의 PostgreSQL 조회와 쓰기를 실행한다. */
@Repository
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
class RegistrationStore {

    private final DatabaseClient db;

    /** 락 대기 제한과 현재 요청에서 남은 시간을 현재 DB 트랜잭션에 설정한다. */
    Mono<Void> setTimeouts(long remainingMillis) {
        // set_config의 세 번째 인자 true는 두 제한을 현재 트랜잭션에만 적용한다.
        // 락마다 최대 2초를 기다리며 전체 요청 예산이 먼저 소진되면 PostgreSQL이 실행 중인 작업을 중단한다.
        return db.sql("""
                        SELECT set_config('lock_timeout', '2s', true),
                               set_config('transaction_timeout', :remaining, true)
                        """)
                .bind("remaining", remainingMillis + "ms")
                .then();
    }

    /** 판매자·요청 키로 최초 응답을 재구성할 경매 행을 조회한다. */
    Mono<Registered> findRegistration(long sellerId, UUID requestId) {
        return db.sql("""
                        SELECT id, item_id, registration_request_id, starting_bid_gold, listed_at, starts_at, ends_at
                        FROM auctions WHERE seller_id = :sellerId AND registration_request_id = :requestId
                        """)
                .bind("sellerId", sellerId)
                .bind("requestId", requestId)
                .map(RegistrationStore::registered)
                .one();
    }

    /** 판매자에게 거래에 필요한 지갑이 존재하는지 조회한다. */
    Mono<Boolean> walletExists(long sellerId) {
        return db.sql("SELECT EXISTS (SELECT 1 FROM wallets WHERE member_id = :sellerId) AS present")
                .bind("sellerId", sellerId)
                .map(row -> row.get("present", Boolean.class))
                .one();
    }

    /** 아이템 행을 잠그고 락 획득 시점의 소유자를 반환한다. */
    Mono<Long> lockItemAndReadOwner(long itemId) {
        // 상태 변경과 보관 여부 확인을 직렬화하는 공유 기준은 아이템 행이다.
        return db.sql("""
                        SELECT owner_member_id FROM item_instances WHERE id = :itemId FOR NO KEY UPDATE
                        """)
                .bind("itemId", itemId)
                .map(row -> row.get("owner_member_id", Long.class))
                .one();
    }

    /** 아이템에 연결된 OPEN 경매가 있어 보관 중인지 확인한다. */
    Mono<Boolean> hasOpenAuction(long itemId) {
        // 락을 얻은 뒤 별도 SQL로 조회한다. 마감 예정 시각이 지났어도 상태가 OPEN이면 보관 중이다.
        return db.sql("""
                        SELECT EXISTS (
                            SELECT 1 FROM auctions WHERE item_id = :itemId AND status = 'OPEN'
                        ) AS present
                        """)
                .bind("itemId", itemId)
                .map(row -> row.get("present", Boolean.class))
                .one();
    }

    /** DB 시각을 기준으로 경매를 생성하고, 요청 키가 선점된 경우 빈 결과를 반환한다. */
    Mono<Registered> insert(long sellerId, long itemId, long startingBidGold, int durationHours, UUID requestId) {
        // 락과 등록 조건 확인을 마친 뒤 DB 시각을 한 번 읽고 listed_at, starts_at, ends_at의 공통 기준으로 쓴다.
        // 판매자별 요청 키 경합만 빈 결과로 처리한다. 아이템당 OPEN 한 건 제약은 독립적으로 적용된다.
        return db.sql("""
                        WITH registration_time AS MATERIALIZED (SELECT clock_timestamp() AS listed_at)
                        INSERT INTO auctions (seller_id, item_id, starting_bid_gold, registration_request_id,
                                              status, listed_at, starts_at, ends_at, item_enhancement_level)
                        SELECT :sellerId, :itemId, :startingBidGold, :requestId, 'OPEN', listed_at,
                               listed_at + INTERVAL '5 minutes',
                               listed_at + INTERVAL '5 minutes' + make_interval(hours => :durationHours),
                               i.enhancement_level
                        FROM registration_time CROSS JOIN item_instances i
                        WHERE i.id = :itemId
                        ON CONFLICT ON CONSTRAINT auctions_seller_registration_request_key DO NOTHING
                        RETURNING id, item_id, registration_request_id, starting_bid_gold, listed_at, starts_at, ends_at
                        """)
                .bind("sellerId", sellerId)
                .bind("itemId", itemId)
                .bind("startingBidGold", startingBidGold)
                .bind("requestId", requestId)
                .bind("durationHours", durationHours)
                .map(RegistrationStore::registered)
                .one()
                // 아이템 락을 유지한 채 새 경매에만 옵션을 복사한다. 복사 실패 시 경매 삽입까지 롤백된다.
                .flatMap(registered -> db.sql("""
                                INSERT INTO auction_item_options (auction_id, option_code, value)
                                SELECT :auctionId, option_code, value
                                FROM item_instance_options WHERE item_id = :itemId
                                """)
                        .bind("auctionId", registered.auctionId())
                        .bind("itemId", itemId)
                        .then()
                        .thenReturn(registered));
    }

    /** 삽입 또는 조회 결과를 재사용 가능한 등록 응답 값으로 옮긴다. */
    private static Registered registered(Readable row) {
        return new Registered(row.get("id", Long.class), row.get("item_id", Long.class),
                row.get("registration_request_id", UUID.class), row.get("starting_bid_gold", Long.class),
                row.get("listed_at", OffsetDateTime.class).toInstant(),
                row.get("starts_at", OffsetDateTime.class).toInstant(),
                row.get("ends_at", OffsetDateTime.class).toInstant());
    }
}
