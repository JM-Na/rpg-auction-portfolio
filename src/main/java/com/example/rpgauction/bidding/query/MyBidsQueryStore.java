package com.example.rpgauction.bidding.query;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Repository;
import reactor.core.publisher.Flux;

/** 같은 조회에서 본인 입찰 조건과 최신순 페이지 범위를 적용한다. */
@Repository
class MyBidsQueryStore {
    private final DatabaseClient db;

    MyBidsQueryStore(DatabaseClient db) {
        this.db = db;
    }

    /** 세션에서 받은 회원 ID는 모든 페이지에 바인딩하고, 커서는 조회 위치에만 사용한다. */
    Flux<Bid> findOwned(long memberId, Position after, int limit) {
        var query = db.sql(pageSql(after != null)).bind("memberId", memberId).bind("limit", limit);
        if (after != null) {
            query = query.bind("lastAcceptedAt", after.acceptedAt().atOffset(ZoneOffset.UTC))
                    .bind("lastBidId", after.bidId());
        }
        return query.map((row, metadata) -> new Bid(row.get("id", Long.class), row.get("auction_id", Long.class),
                row.get("amount", Long.class), row.get("accepted_at", OffsetDateTime.class).toInstant())).all();
    }

    /** 최신순에서 마지막으로 반환한 시각과 ID보다 작은 행부터 이어 읽는다. */
    static String pageSql(boolean after) {
        String boundary = after ? " AND (accepted_at, id) < (:lastAcceptedAt, :lastBidId)" : "";
        return "SELECT id, auction_id, amount, accepted_at FROM bids WHERE bidder_id = :memberId"
                + boundary + " ORDER BY accepted_at DESC, id DESC LIMIT :limit";
    }

    record Position(Instant acceptedAt, long bidId) {
    }

    record Bid(long id, long auctionId, long amount, Instant acceptedAt) {
    }
}
