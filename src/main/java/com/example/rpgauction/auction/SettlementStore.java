package com.example.rpgauction.auction;

import java.time.Instant;
import java.time.OffsetDateTime;

import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Repository;
import reactor.core.publisher.Mono;

/** 경매 한 건을 마감하는 데 필요한 PostgreSQL 조회와 갱신을 제공한다. */
@Repository
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
class SettlementStore {

    private final DatabaseClient db;

    /** 락 대기 제한과 남은 DB 정리 시간을 현재 트랜잭션에만 설정한다. */
    Mono<Void> setTimeouts(long cleanupMillis) {
        return db.sql("""
                        SELECT set_config('lock_timeout', '2s', true),
                               set_config('transaction_timeout', :remaining, true)
                        """).bind("remaining", cleanupMillis + "ms").then();
    }

    /** 경매 행을 잠그고 상태, 입찰 마감 시각, 최고 입찰 참조를 읽는다. */
    Mono<LockedAuction> lockAuction(long auctionId) {
        return db.sql("""
                        SELECT seller_id, item_id, status, ends_at, current_bid_id
                        FROM auctions WHERE id = :auctionId FOR NO KEY UPDATE
                        """).bind("auctionId", auctionId)
                .map(row -> new LockedAuction(row.get("seller_id", Long.class), row.get("item_id", Long.class),
                        row.get("status", String.class), row.get("ends_at", OffsetDateTime.class),
                        row.get("current_bid_id", Long.class))).one();
    }

    /** 경매 락을 얻은 뒤 PostgreSQL 시각으로 마감 가능 여부를 확인한다. */
    Mono<Boolean> isDue(OffsetDateTime endsAt) {
        return db.sql("SELECT :endsAt <= clock_timestamp()")
                .bind("endsAt", endsAt).map(row -> row.get(0, Boolean.class)).one();
    }

    /** 현재 최고 입찰의 낙찰자와 금액을 해당 경매 범위에서 읽는다. */
    Mono<HighestBid> highestBid(long auctionId, long bidId) {
        return db.sql("SELECT bidder_id, amount FROM bids WHERE auction_id = :auctionId AND id = :bidId")
                .bind("auctionId", auctionId).bind("bidId", bidId)
                .map(row -> new HighestBid(row.get("bidder_id", Long.class), row.get("amount", Long.class)))
                .one()
                .switchIfEmpty(Mono.error(() -> new SettlementInvariantViolation("highest_bid", "Missing highest bid: " + bidId)));
    }

    /** 지갑 행을 잠그고 거래에 필요한 지갑이 존재하는지 확인한다. */
    Mono<Void> lockWallet(long memberId) {
        return db.sql("SELECT member_id FROM wallets WHERE member_id = :memberId FOR NO KEY UPDATE")
                .bind("memberId", memberId).map(row -> row.get(0, Long.class)).one()
                .switchIfEmpty(Mono.error(() -> new SettlementInvariantViolation("wallet_lock", "Missing wallet during settlement: " + memberId)))
                .then();
    }

    /** 보관 아이템을 잠그고 현재 소유권을 읽는다. */
    Mono<Long> lockItemAndReadOwner(long itemId) {
        return db.sql("SELECT owner_member_id FROM item_instances WHERE id = :itemId FOR NO KEY UPDATE")
                .bind("itemId", itemId).map(row -> row.get(0, Long.class)).one()
                .switchIfEmpty(Mono.error(() -> new SettlementInvariantViolation("item_ownership", "Missing item during settlement: " + itemId)));
    }

    /** 다른 경매의 예약을 건드리지 않도록 이번 낙찰 금액만 예약 잔액에서 차감한다. */
    Mono<Void> debitReservation(long winnerId, long amount) {
        return expectOneRow(db.sql("""
                        UPDATE wallets SET reserved_gold = reserved_gold - :amount
                        WHERE member_id = :winnerId AND reserved_gold >= :amount
                        """).bind("winnerId", winnerId).bind("amount", amount),
                "reservation_debit", "Insufficient reserved Gold for winner " + winnerId);
    }

    /** 낙찰 대금을 판매자의 가용 지갑에 더한다. */
    Mono<Void> creditSeller(long sellerId, long amount) {
        return expectOneRow(db.sql("""
                        UPDATE wallets SET available_gold = available_gold + :amount
                        WHERE member_id = :sellerId
                        """).bind("sellerId", sellerId).bind("amount", amount),
                "seller_credit", "Could not credit seller wallet " + sellerId);
    }

    /** 판매자가 보관 중인 아이템의 소유권을 낙찰자에게 이전한다. */
    Mono<Void> transferItem(long itemId, long sellerId, long winnerId) {
        return expectOneRow(db.sql("""
                        UPDATE item_instances SET owner_member_id = :winnerId
                        WHERE id = :itemId AND owner_member_id = :sellerId
                        """).bind("itemId", itemId).bind("sellerId", sellerId).bind("winnerId", winnerId),
                "item_transfer", "Could not transfer auction item " + itemId);
    }

    /** 최고 입찰 참조를 보존하면서 상태와 처리 시각을 함께 기록한다. */
    Mono<Instant> closeAuction(long auctionId) {
        return db.sql("""
                        UPDATE auctions SET status = 'CLOSED', finalized_at = clock_timestamp()
                        WHERE id = :auctionId AND status = 'OPEN' RETURNING finalized_at
                        """).bind("auctionId", auctionId)
                .map(row -> row.get("finalized_at", OffsetDateTime.class).toInstant()).one()
                .switchIfEmpty(Mono.error(() -> new SettlementInvariantViolation("auction_close", "Could not close auction " + auctionId)));
    }

    /** 예상한 행이 갱신되지 않으면 전체 정산을 롤백할 수 있게 오류를 전파한다. */
    private Mono<Void> expectOneRow(DatabaseClient.GenericExecuteSpec statement, String stage, String failureMessage) {
        return statement.fetch().rowsUpdated().flatMap(count -> count == 1
                ? Mono.empty()
                : Mono.error(new SettlementInvariantViolation(stage, failureMessage)));
    }

    /** 잠긴 경매 행에서 읽은 마감 판정의 기준 값이다. */
    record LockedAuction(long sellerId, long itemId, String status, OffsetDateTime endsAt, Long currentBidId) {
    }

    /** 확정할 최고 입찰의 회원과 금액이다. */
    record HighestBid(long bidderId, long amount) {
    }
}
