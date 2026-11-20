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

@Repository
@RequiredArgsConstructor
class AuctionQueryStore {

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

    Flux<Auction> list(Phase phase, int limit, Position after) {
        String boundary = after == null ? "" : " AND (ends_at, id) > (:endsAt, :id)";
        var query = db.sql("SELECT * FROM (" + AUCTIONS + " WHERE a.status = :status) AS auctions"
                + " WHERE phase = :phase" + boundary + " ORDER BY ends_at, id LIMIT :limit")
                .bind("status", phase.status)
                .bind("phase", phase.name())
                .bind("limit", limit);
        if (after != null) {
            query = query.bind("endsAt", after.endsAt().atOffset(ZoneOffset.UTC)).bind("id", after.id());
        }
        return query.map((row, metadata) -> read(row)).all();
    }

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
}
