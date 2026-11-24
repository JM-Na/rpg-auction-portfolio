package com.example.rpgauction.auction.query;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

import io.r2dbc.spi.Row;
import lombok.RequiredArgsConstructor;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Repository;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** 읽기 전용 SQL에서 경매 상태·입찰 시각·최고가를 합쳐 목록과 상세에 공통으로 쓰는 조회 결과를 만든다. */
@Repository
@RequiredArgsConstructor
class AuctionQueryStore {

    // OPEN 경매의 단계는 한 SQL 안에서 고정된 statement_timestamp()로 시작·마감 경계를 판정한다.
    private static final String AUCTIONS = """
            SELECT a.id, a.item_id, d.name AS item_name, a.status, a.starting_bid_gold,
                   b.amount AS highest_bid_gold, a.listed_at, a.starts_at, a.ends_at, a.finalized_at,
                   CASE
                       WHEN a.status = 'CANCELLED' THEN 'CANCELLED'
                       WHEN a.status = 'CLOSED' AND a.current_bid_id IS NOT NULL THEN 'SOLD'
                       WHEN a.status = 'CLOSED' THEN 'UNSOLD'
                       WHEN statement_timestamp() < a.starts_at THEN 'WAITING'
                       WHEN statement_timestamp() < a.ends_at THEN 'BIDDING'
                       ELSE 'PENDING_SETTLEMENT'
                   END AS phase
            FROM auctions a
            JOIN item_instances i ON i.id = a.item_id
            JOIN item_definitions d ON d.id = i.item_definition_id
            LEFT JOIN bids b ON b.auction_id = a.id AND b.id = a.current_bid_id
            """;

    private final DatabaseClient db;

    /** 선택적인 이름 검색과 단계 조건을 적용한 뒤 마감 시각·ID 순서로 읽는다. */
    Flux<Auction> list(Phase phase, String name, int limit, Position after) {
        var query = db.sql(publicPageSql(name != null, after != null))
                .bind("status", phase.status)
                .bind("phase", phase.name())
                .bind("limit", limit);
        if (name != null) {
            query = query.bind("name", name);
        }
        if (after != null) {
            query = query.bind("endsAt", after.endsAt().atOffset(ZoneOffset.UTC)).bind("id", after.id());
        }
        return query.map((row, metadata) -> read(row)).all();
    }

    /** 영문만 접은 뒤 문자열 위치를 찾으므로 입력의 %, _, 역슬래시도 문자 그대로 비교한다. */
    private static String publicPageSql(boolean searched, boolean after) {
        String search = searched ? " AND strpos(translate(d.name, 'ABCDEFGHIJKLMNOPQRSTUVWXYZ',"
                + " 'abcdefghijklmnopqrstuvwxyz'), :name) > 0" : "";
        String boundary = after ? " AND (ends_at, id) > (:endsAt, :id)" : "";
        return "SELECT * FROM (" + AUCTIONS + " WHERE a.status = :status" + search + ") AS auctions"
                + " WHERE phase = :phase" + boundary + " ORDER BY ends_at, id LIMIT :limit";
    }

    /** 각 페이지의 판매자 범위는 세션 회원 ID로 고정하고 커서는 정렬 위치에만 사용한다. */
    Flux<Auction> listOwned(long sellerId, Phase phase, int limit, OwnedPosition after) {
        var query = db.sql(ownedPageSql(phase != null, after != null))
                .bind("sellerId", sellerId).bind("limit", limit);
        if (phase != null) {
            query = query.bind("status", phase.status).bind("phase", phase.name());
        }
        if (after != null) {
            query = query.bind("listedAt", after.listedAt().atOffset(ZoneOffset.UTC)).bind("id", after.id());
        }
        return query.map((row, metadata) -> read(row)).all();
    }

    /** 최신순 페이지의 마지막 등록 시각과 ID보다 작은 행을 이어 읽는다. */
    static String ownedPageSql(boolean filtered, boolean after) {
        String status = filtered ? " AND a.status = :status" : "";
        String boundary = after ? " AND (a.listed_at, a.id) < (:listedAt, :id)" : "";
        String phase = filtered ? " WHERE phase = :phase" : "";
        return "SELECT * FROM (" + AUCTIONS + " WHERE a.seller_id = :sellerId" + status + boundary
                + ") AS owned_auctions" + phase + " ORDER BY listed_at DESC, id DESC LIMIT :limit";
    }

    /** 상세에는 단계 필터를 적용하지 않는다. 행이 없으면 컨트롤러가 404를 응답한다. */
    Mono<Auction> find(long id) {
        return db.sql(AUCTIONS + " WHERE a.id = :id")
                .bind("id", id)
                .map((row, metadata) -> read(row))
                .one();
    }

    private static Auction read(Row row) {
        return new Auction(
                row.get("id", Long.class), row.get("item_id", Long.class), row.get("item_name", String.class),
                row.get("status", String.class), Phase.valueOf(row.get("phase", String.class)),
                row.get("starting_bid_gold", Long.class), row.get("highest_bid_gold", Long.class),
                instant(row, "listed_at"), instant(row, "starts_at"), instant(row, "ends_at"),
                instant(row, "finalized_at"));
    }

    private static Instant instant(Row row, String column) {
        OffsetDateTime value = row.get(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    enum Phase {
        WAITING("OPEN"), BIDDING("OPEN"), PENDING_SETTLEMENT("OPEN"),
        SOLD("CLOSED"), UNSOLD("CLOSED"), CANCELLED("CANCELLED");

        private final String status;

        Phase(String status) {
            this.status = status;
        }
    }

    record Auction(long id, long itemId, String itemName, String status, Phase phase, long startingBidGold,
                   Long highestBidGold, Instant listedAt, Instant startsAt, Instant endsAt, Instant finalizedAt) {
    }

    record Position(Instant endsAt, long id) {
    }

    record OwnedPosition(Instant listedAt, long id) {
    }
}
