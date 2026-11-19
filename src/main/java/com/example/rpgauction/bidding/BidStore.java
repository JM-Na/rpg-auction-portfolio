package com.example.rpgauction.bidding;

import java.time.OffsetDateTime;
import java.util.UUID;

import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Repository;
import reactor.core.publisher.Mono;

@Repository
class BidStore {

    private final DatabaseClient db;

    BidStore(DatabaseClient db) {
        this.db = db;
    }

    Mono<Void> setTimeouts(long remainingMillis) {
        return db.sql("""
                        SELECT set_config('lock_timeout', '2s', true),
                               set_config('transaction_timeout', :remaining, true)
                        """)
                .bind("remaining", remainingMillis + "ms")
                .then();
    }

    Mono<Auction> lockAuction(long auctionId) {
        return db.sql("""
                        SELECT seller_id, starting_bid_gold, status, starts_at, ends_at, current_bid_id
                        FROM auctions WHERE id = :id FOR NO KEY UPDATE
                        """)
                .bind("id", auctionId)
                .map(row -> new Auction(row.get("seller_id", Long.class),
                        row.get("starting_bid_gold", Long.class), row.get("status", String.class),
                        row.get("starts_at", OffsetDateTime.class), row.get("ends_at", OffsetDateTime.class),
                        row.get("current_bid_id", Long.class)))
                .one();
    }

    Mono<StoredRequest> findRequest(long memberId, long auctionId, UUID requestId) {
        return bindKey(db.sql("""
                        SELECT r.requested_amount, r.outcome, r.bid_id, b.accepted_at
                        FROM bid_requests r LEFT JOIN bids b ON b.id = r.bid_id
                        WHERE r.member_id = :memberId AND r.auction_id = :auctionId
                          AND r.request_id = :requestId
                        """), memberId, auctionId, requestId)
                .map(row -> new StoredRequest(row.get("requested_amount", Long.class),
                        row.get("outcome", String.class), row.get("bid_id", Long.class),
                        row.get("accepted_at", OffsetDateTime.class)))
                .one();
    }

    Mono<HighestBid> findHighestBid(long bidId) {
        return db.sql("SELECT bidder_id, amount FROM bids WHERE id = :id")
                .bind("id", bidId)
                .map(row -> new HighestBid(row.get("bidder_id", Long.class), row.get("amount", Long.class)))
                .one()
                .switchIfEmpty(Mono.error(() -> new IllegalStateException("Missing current bid: " + bidId)));
    }

    Mono<Long> lockWallet(long memberId) {
        return db.sql("SELECT available_gold FROM wallets WHERE member_id = :id FOR NO KEY UPDATE")
                .bind("id", memberId)
                .map(row -> row.get("available_gold", Long.class))
                .one()
                .switchIfEmpty(Mono.error(() -> new IllegalStateException("Missing wallet: " + memberId)));
    }

    Mono<OffsetDateTime> databaseTime() {
        return db.sql("SELECT clock_timestamp() AS decision_at")
                .map(row -> row.get("decision_at", OffsetDateTime.class))
                .one();
    }

    Mono<Void> changeReservation(long memberId, long delta) {
        return expectOneRow(db.sql("""
                        UPDATE wallets
                        SET available_gold = available_gold - :delta, reserved_gold = reserved_gold + :delta
                        WHERE member_id = :id
                        """).bind("delta", delta).bind("id", memberId));
    }

    Mono<Long> insertBid(long memberId, long auctionId, long amount, OffsetDateTime acceptedAt) {
        return db.sql("""
                        INSERT INTO bids (auction_id, bidder_id, amount, accepted_at)
                        VALUES (:auctionId, :memberId, :amount, :acceptedAt)
                        RETURNING id
                        """)
                .bind("auctionId", auctionId)
                .bind("memberId", memberId)
                .bind("amount", amount)
                .bind("acceptedAt", acceptedAt)
                .map(row -> row.get("id", Long.class))
                .one()
                .switchIfEmpty(Mono.error(() -> new IllegalStateException("Bid insert returned no ID")));
    }

    Mono<Void> setCurrentBid(long auctionId, long bidId) {
        return expectOneRow(db.sql("UPDATE auctions SET current_bid_id = :bidId WHERE id = :auctionId")
                .bind("bidId", bidId).bind("auctionId", auctionId));
    }

    Mono<Void> insertResult(long memberId, long auctionId, UUID requestId, long amount,
            String outcome, Long bidId) {
        var statement = bindKey(db.sql("""
                        INSERT INTO bid_requests (member_id, auction_id, request_id, requested_amount, outcome, bid_id)
                        VALUES (:memberId, :auctionId, :requestId, :amount, :outcome, :bidId)
                        """), memberId, auctionId, requestId)
                .bind("amount", amount)
                .bind("outcome", outcome);
        return expectOneRow(bidId == null ? statement.bindNull("bidId", Long.class) : statement.bind("bidId", bidId));
    }

    private DatabaseClient.GenericExecuteSpec bindKey(DatabaseClient.GenericExecuteSpec statement,
            long memberId, long auctionId, UUID requestId) {
        return statement.bind("memberId", memberId).bind("auctionId", auctionId).bind("requestId", requestId);
    }

    private Mono<Void> expectOneRow(DatabaseClient.GenericExecuteSpec statement) {
        return statement.fetch().rowsUpdated()
                .flatMap(count -> count == 1L
                        ? Mono.empty()
                        : Mono.error(new IllegalStateException("Expected one affected row, got " + count)));
    }

    record Auction(long sellerId, long startingPrice, String status,
            OffsetDateTime startsAt, OffsetDateTime endsAt, Long currentBidId) {
    }

    record StoredRequest(long amount, String outcome, Long bidId, OffsetDateTime acceptedAt) {
    }

    record HighestBid(long memberId, long amount) {
    }
}
