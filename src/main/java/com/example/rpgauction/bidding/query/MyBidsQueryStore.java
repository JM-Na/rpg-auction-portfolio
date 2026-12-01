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
        return query.map((row, metadata) -> {
            long id = row.get("id", Long.class);
            var status = bidStatus(id, row.get("current_bid_id", Long.class), row.get("auction_status", String.class),
                    row.get("starts_at", OffsetDateTime.class), row.get("ends_at", OffsetDateTime.class),
                    row.get("observed_at", OffsetDateTime.class));
            return new Bid(id, row.get("auction_id", Long.class), row.get("amount", Long.class),
                    row.get("accepted_at", OffsetDateTime.class).toInstant(), status);
        }).all();
    }

    /** 최신순에서 마지막으로 반환한 시각과 ID보다 작은 행부터 이어 읽는다. */
    static String pageSql(boolean after) {
        String boundary = after ? " AND (accepted_at, id) < (:lastAcceptedAt, :lastBidId)" : "";
        // 본인 페이지를 먼저 자르고 행마다 PK로 경매 한 건을 읽는다. 전체 경매를 읽는 조인 계획을 피한다.
        // 상태와 기준 시각은 한 SQL에서 함께 가져온다.
        return """
                SELECT page.id, page.auction_id, page.amount, page.accepted_at,
                       a.status AS auction_status, a.current_bid_id, a.starts_at, a.ends_at,
                       statement_timestamp() AS observed_at
                FROM (
                    SELECT id, auction_id, amount, accepted_at
                    FROM bids WHERE bidder_id = :memberId%s
                    ORDER BY accepted_at DESC, id DESC LIMIT :limit
                ) page
                JOIN LATERAL (
                    SELECT status, current_bid_id, starts_at, ends_at
                    FROM auctions WHERE id = page.auction_id LIMIT 1
                ) a ON TRUE
                ORDER BY page.accepted_at DESC, page.id DESC
                """.formatted(boundary);
    }

    /** 정산은 최고 입찰 ID를 보존한다. 회원이 같아도 앞서 제출한 입찰 행의 결과는 별도로 판정한다. */
    static BidStatus bidStatus(long bidId, Long currentBidId, String auctionStatus,
            OffsetDateTime startsAt, OffsetDateTime endsAt, OffsetDateTime observedAt) {
        if (currentBidId == null) {
            throw new IllegalStateException("Missing highest bid for bid " + bidId);
        }
        boolean closed = "CLOSED".equals(auctionStatus);
        // 입찰 시작 전 승인 행은 종료 상태와 관계없이 불일치다.
        if (observedAt.isBefore(startsAt) || (!closed && !"OPEN".equals(auctionStatus))) {
            throw new IllegalStateException("Unexpected auction state for bid " + bidId + ": " + auctionStatus);
        }
        boolean highest = bidId == currentBidId;
        if (closed) {
            return highest ? BidStatus.WON : BidStatus.LOST;
        }
        if (!highest) {
            return BidStatus.OUTBID;
        }
        return observedAt.isBefore(endsAt) ? BidStatus.LEADING : BidStatus.PENDING_SETTLEMENT;
    }

    record Position(Instant acceptedAt, long bidId) {
    }

    record Bid(long id, long auctionId, long amount, Instant acceptedAt, BidStatus bidStatus) {
    }

    enum BidStatus {
        LEADING, OUTBID, PENDING_SETTLEMENT, WON, LOST
    }
}
