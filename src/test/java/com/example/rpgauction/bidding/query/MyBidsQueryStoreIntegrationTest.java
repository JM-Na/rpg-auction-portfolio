package com.example.rpgauction.bidding.query;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

import com.example.rpgauction.bidding.query.MyBidsQueryStore.BidStatus;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.flyway.autoconfigure.FlywayConnectionDetails;
import org.springframework.boot.r2dbc.autoconfigure.R2dbcConnectionDetails;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.r2dbc.core.DatabaseClient;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
class MyBidsQueryStoreIntegrationTest {
    private static final Duration WAIT = Duration.ofSeconds(30);

    @Container
    @ServiceConnection(type = {R2dbcConnectionDetails.class, FlywayConnectionDetails.class})
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17");

    @Autowired private DatabaseClient db;
    @Autowired private MyBidsQueryStore store;

    /** 200명·5만 건을 넣고 통계를 갱신해 실제 페이지 SQL의 기본 실행 계획을 확인한다. */
    @Test
    void firstAndNextPagesUseBidderTimeIdIndex() {
        db.sql("""
                INSERT INTO members (display_name, created_at)
                SELECT 'plan-bidder-' || n, now() FROM generate_series(1, 200) AS n
                UNION ALL SELECT 'plan-seller', now()
                """).fetch().rowsUpdated().block(WAIT);
        Long memberId = db.sql("SELECT id FROM members WHERE display_name = 'plan-bidder-100'")
                .map(row -> row.get("id", Long.class)).one().block(WAIT);
        assertThat(db.sql("""
                WITH definition AS (
                    INSERT INTO item_definitions (code, name) VALUES ('plan-item', 'Sword') RETURNING id
                ), item AS (
                    INSERT INTO item_instances (item_definition_id, owner_member_id)
                    SELECT definition.id, members.id FROM definition, members, generate_series(1, 250)
                    WHERE members.display_name = 'plan-seller'
                    RETURNING id, owner_member_id
                ), auction AS (
                    INSERT INTO auctions (seller_id, item_id, starting_bid_gold, status, listed_at, starts_at, ends_at)
                    SELECT owner_member_id, id, 500, 'OPEN', now() - interval '2 hours',
                           now() - interval '1 hour', now() + interval '1 hour' FROM item
                    RETURNING id
                )
                INSERT INTO bids (auction_id, bidder_id, amount, accepted_at)
                SELECT auction.id, members.id, 500 + members.id, now() - auction.id * interval '1 second'
                FROM auction CROSS JOIN members WHERE members.display_name LIKE 'plan-bidder-%'
                """).fetch().rowsUpdated().block(WAIT)).isEqualTo(50_000L);
        db.sql("""
                UPDATE auctions a SET current_bid_id = highest.id
                FROM (SELECT DISTINCT ON (auction_id) auction_id, id FROM bids ORDER BY auction_id, amount DESC) highest
                WHERE highest.auction_id = a.id
                """).then().block(WAIT);
        db.sql("ANALYZE bids, auctions").then().block(WAIT);

        var firstPage = store.findOwned(memberId, null, 21).collectList().block(WAIT);
        assertThat(firstPage).hasSize(21);
        assertThat(firstPage).extracting(MyBidsQueryStore.Bid::bidStatus).containsOnly(BidStatus.OUTBID);
        var last = firstPage.get(19);
        String first = explain(memberId, null);
        String next = explain(memberId, new MyBidsQueryStore.Position(last.acceptedAt(), last.id()));
        System.out.println("First page plan:\n" + first + "\nNext page plan:\n" + next);
        assertThat(first).contains("Index Scan using bids_bidder_accepted_at_id_idx", "Index Cond:", "bidder_id",
                "Index Scan using auctions_pkey", "Limit", "rows=21 loops=1").doesNotContain("Seq Scan on auctions");
        assertThat(next).contains("Index Scan using bids_bidder_accepted_at_id_idx", "Index Cond:", "bidder_id",
                "ROW(accepted_at, id)", "Index Scan using auctions_pkey", "Limit", "rows=21 loops=1")
                .doesNotContain("Seq Scan on auctions");
    }

    /** 조회가 받은 PostgreSQL 시각의 마이크로초 경계에 실제 상태 판정 함수를 적용한다. */
    @Test
    void highestBidBecomesPendingExactlyAtPostgresDeadline() {
        OffsetDateTime endsAt = db.sql("SELECT statement_timestamp() AS ends_at")
                .map(row -> row.get("ends_at", OffsetDateTime.class)).one().block(WAIT);
        OffsetDateTime startsAt = endsAt.minusHours(12);

        assertThat(MyBidsQueryStore.bidStatus(10, 10L, "OPEN", startsAt, endsAt, endsAt.minusNanos(1_000)))
                .isEqualTo(BidStatus.LEADING);
        assertThat(MyBidsQueryStore.bidStatus(10, 10L, "OPEN", startsAt, endsAt, endsAt))
                .isEqualTo(BidStatus.PENDING_SETTLEMENT);
        assertThat(MyBidsQueryStore.bidStatus(8, 10L, "OPEN", startsAt, endsAt, endsAt))
                .isEqualTo(BidStatus.OUTBID);
    }

    private String explain(long memberId, MyBidsQueryStore.Position after) {
        var statement = db.sql("EXPLAIN (ANALYZE, BUFFERS, COSTS OFF) " + MyBidsQueryStore.pageSql(after != null))
                .bind("memberId", memberId).bind("limit", 21);
        if (after != null) {
            statement = statement.bind("lastAcceptedAt", after.acceptedAt().atOffset(ZoneOffset.UTC))
                    .bind("lastBidId", after.bidId());
        }
        return statement.map(row -> row.get(0, String.class)).all().collectList()
                .map(lines -> String.join("\n", lines)).block(WAIT);
    }
}
