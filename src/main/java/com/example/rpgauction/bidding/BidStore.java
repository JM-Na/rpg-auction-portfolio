package com.example.rpgauction.bidding;

import java.time.OffsetDateTime;
import java.util.UUID;

import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Repository;
import reactor.core.publisher.Mono;

/** 입찰 트랜잭션의 PostgreSQL 조회와 쓰기를 실행한다. */
@Repository
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
class BidStore {

    private final DatabaseClient db;

    /** 현재 트랜잭션에 락 대기 한도와 요청의 남은 처리 시간을 설정한다. */
    Mono<Void> setTimeouts(long remainingMillis) {
        // set_config의 true는 범위를 현재 트랜잭션으로 제한한다. 전체 시간 초과 뒤 DB 락도 해제될 수 있게 한다.
        return db.sql("""
                        SELECT set_config('lock_timeout', '2s', true),
                               set_config('transaction_timeout', :remaining, true)
                        """)
                .bind("remaining", remainingMillis + "ms")
                .then();
    }

    /** 경매 행의 쓰기 락을 얻고 상태, 가격, 시간, 최고 입찰 참조를 읽는다. */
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

    /** 회원·경매·요청 키로 기존 결과와 성공 당시의 DB 시각을 읽는다. */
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

    /** 경매가 가리키는 입찰의 회원과 금액을 읽고, 참조 대상이 없으면 내부 오류로 처리한다. */
    Mono<HighestBid> findHighestBid(long bidId) {
        return db.sql("SELECT bidder_id, amount FROM bids WHERE id = :id")
                .bind("id", bidId)
                .map(row -> new HighestBid(row.get("bidder_id", Long.class), row.get("amount", Long.class)))
                .one()
                .switchIfEmpty(Mono.error(() -> new IllegalStateException("Missing current bid: " + bidId)));
    }

    /** 지갑의 쓰기 락을 얻고 가용 Gold를 읽는다. */
    Mono<Long> lockWallet(long memberId) {
        return db.sql("SELECT available_gold FROM wallets WHERE member_id = :id FOR NO KEY UPDATE")
                .bind("id", memberId)
                .map(row -> row.get("available_gold", Long.class))
                .one()
                .switchIfEmpty(Mono.error(() -> new IllegalStateException("Missing wallet: " + memberId)));
    }

    /** 필요한 락을 얻은 시점의 실제 PostgreSQL 시각을 읽는다. */
    Mono<OffsetDateTime> databaseTime() {
        return db.sql("SELECT clock_timestamp() AS decision_at")
                .map(row -> row.get("decision_at", OffsetDateTime.class))
                .one();
    }

    /** delta만큼 가용 Gold와 예약 Gold 사이에서 잔액을 이동한다. */
    Mono<Void> changeReservation(long memberId, long delta) {
        // 양수 delta는 예약, 음수 delta는 해제다. 두 잔액의 합은 유지된다.
        return expectOneRow(db.sql("""
                        UPDATE wallets
                        SET available_gold = available_gold - :delta, reserved_gold = reserved_gold + :delta
                        WHERE member_id = :id
                        """).bind("delta", delta).bind("id", memberId));
    }

    /** 입찰 이력과 승인 시각을 저장하고 생성된 입찰 ID를 반환한다. */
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

    /** 경매가 가리키는 최고 입찰을 갱신한다. */
    Mono<Void> setCurrentBid(long auctionId, long bidId) {
        return expectOneRow(db.sql("UPDATE auctions SET current_bid_id = :bidId WHERE id = :auctionId")
                .bind("bidId", bidId).bind("auctionId", auctionId));
    }

    /** 성공 또는 정상 거절 결과를 저장한다. 거절이면 bidId를 SQL NULL로 저장한다. */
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

    /** 입찰 멱등성 복합 키를 SQL의 이름 있는 매개변수에 바인딩한다. */
    private DatabaseClient.GenericExecuteSpec bindKey(DatabaseClient.GenericExecuteSpec statement,
            long memberId, long auctionId, UUID requestId) {
        return statement.bind("memberId", memberId).bind("auctionId", auctionId).bind("requestId", requestId);
    }

    /** 쓰기가 정확히 한 행에 적용됐는지 검사하고, 기대와 다르면 트랜잭션이 실패하도록 한다. */
    private Mono<Void> expectOneRow(DatabaseClient.GenericExecuteSpec statement) {
        return statement.fetch().rowsUpdated()
                .flatMap(count -> count == 1L
                        ? Mono.empty()
                        : Mono.error(new IllegalStateException("Expected one affected row, got " + count)));
    }

    /** 입찰 판정에 필요한 잠긴 경매 행의 값이다. */
    record Auction(long sellerId, long startingPrice, String status,
            OffsetDateTime startsAt, OffsetDateTime endsAt, Long currentBidId) {
    }

    /** 재생·충돌 판정에 필요한 요청 금액, 결과, 그리고 성공 입찰의 참조를 담는다. */
    record StoredRequest(long amount, String outcome, Long bidId, OffsetDateTime acceptedAt) {
    }

    /** 현재 최고 입찰의 회원과 예약 해제에 사용할 금액이다. */
    record HighestBid(long memberId, long amount) {
    }
}
