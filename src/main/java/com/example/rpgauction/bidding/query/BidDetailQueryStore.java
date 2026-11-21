package com.example.rpgauction.bidding.query;

import java.time.Instant;
import java.time.OffsetDateTime;

import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Repository;
import reactor.core.publisher.Mono;

/** 현재 경매 상태와 관계없이 승인 당시 저장한 입찰 금액과 시각을 읽는다. */
@Repository
class BidDetailQueryStore {
    private final DatabaseClient db;

    BidDetailQueryStore(DatabaseClient db) {
        this.db = db;
    }

    /** 경매·입찰·소유자 조건을 같은 SQL에 적용한다. 일치하는 행이 없으면 빈 Mono로 끝난다. */
    Mono<AcceptedBid> findOwned(long memberId, long auctionId, long bidId) {
        return db.sql("""
                SELECT amount, accepted_at
                FROM bids
                WHERE auction_id = :auctionId AND id = :bidId AND bidder_id = :memberId
                """)
                .bind("auctionId", auctionId)
                .bind("bidId", bidId)
                .bind("memberId", memberId)
                .map((row, metadata) -> new AcceptedBid(row.get("amount", Long.class),
                        row.get("accepted_at", OffsetDateTime.class).toInstant()))
                .one();
    }

    record AcceptedBid(long amount, Instant acceptedAt) {
    }
}
