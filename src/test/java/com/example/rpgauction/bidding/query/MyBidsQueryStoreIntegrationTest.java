package com.example.rpgauction.bidding.query;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.ZoneOffset;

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
                """).fetch().rowsUpdated().block(WAIT);
        Long memberId = db.sql("SELECT id FROM members WHERE display_name = 'plan-bidder-100'")
                .map(row -> row.get("id", Long.class)).one().block(WAIT);
        assertThat(db.sql("""
                WITH definition AS (
                    INSERT INTO item_definitions (code, name) VALUES ('plan-item', 'Sword') RETURNING id
                ), item AS (
                    INSERT INTO item_instances (item_definition_id, owner_member_id)
                    SELECT definition.id, members.id FROM definition, members
                    WHERE members.display_name = 'plan-bidder-1'
                    RETURNING id, owner_member_id
                ), auction AS (
                    INSERT INTO auctions (seller_id, item_id, starting_bid_gold, status, listed_at, starts_at, ends_at)
                    SELECT owner_member_id, id, 500, 'OPEN', now() - interval '2 hours',
                           now() - interval '1 hour', now() + interval '1 hour' FROM item
                    RETURNING id
                )
                INSERT INTO bids (auction_id, bidder_id, amount, accepted_at)
                SELECT auction.id, members.id, 500 + n, now() - n * interval '1 second'
                FROM auction CROSS JOIN members CROSS JOIN generate_series(1, 250) AS n
                """).fetch().rowsUpdated().block(WAIT)).isEqualTo(50_000L);
        db.sql("ANALYZE bids").then().block(WAIT);

        var firstPage = store.findOwned(memberId, null, 21).collectList().block(WAIT);
        assertThat(firstPage).hasSize(21);
        var last = firstPage.get(19);
        String first = explain(memberId, null);
        String next = explain(memberId, new MyBidsQueryStore.Position(last.acceptedAt(), last.id()));
        System.out.println("First page plan:\n" + first + "\nNext page plan:\n" + next);
        assertThat(first).contains("Index Scan using bids_bidder_accepted_at_id_idx", "Index Cond:", "bidder_id")
                .doesNotContain("Sort");
        assertThat(next).contains("Index Scan using bids_bidder_accepted_at_id_idx", "Index Cond:", "bidder_id",
                        "ROW(accepted_at, id)")
                .doesNotContain("Sort");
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
