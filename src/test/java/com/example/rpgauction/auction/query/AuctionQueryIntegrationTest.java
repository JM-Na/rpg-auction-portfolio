package com.example.rpgauction.auction.query;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.flyway.autoconfigure.FlywayConnectionDetails;
import org.springframework.boot.r2dbc.autoconfigure.R2dbcConnectionDetails;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
class AuctionQueryIntegrationTest {

    private static final Duration WAIT = Duration.ofSeconds(10);

    @Container
    @ServiceConnection(type = {R2dbcConnectionDetails.class, FlywayConnectionDetails.class})
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17");

    @Autowired private DatabaseClient db;
    @Autowired private AuctionQueryController query;

    private WebTestClient client;
    private OffsetDateTime now;
    private long seller;

    @BeforeEach
    void setUp() {
        db.sql("TRUNCATE TABLE members, item_definitions RESTART IDENTITY CASCADE")
                .fetch().rowsUpdated().block(WAIT);
        now = db.sql("SELECT statement_timestamp() AS db_now")
                .map((row, metadata) -> row.get("db_now", OffsetDateTime.class)).one().block(WAIT);
        seller = member("seller");
        client = WebTestClient.bindToController(query).build();
    }

    @Test
    void listsAndReadsEveryPhaseWithCommittedPrices() {
        long waiting = auction("OPEN", now.plusHours(1), now.plusHours(13));
        long bidding = auction("OPEN", now, now.plusHours(1));
        long pending = auction("OPEN", now.minusHours(12), now);
        long sold = auction("CLOSED", now.minusHours(13), now.minusHours(1));
        long unsold = auction("CLOSED", now.minusHours(13), now.minusHours(1));
        long cancelled = auction("CANCELLED", now.plusHours(1), now.plusHours(13));

        assertPhase(waiting, "OPEN", "WAITING", null);
        assertPhase(bidding, "OPEN", "BIDDING", null);
        assertPhase(pending, "OPEN", "PENDING_SETTLEMENT", null);
        setHighestBid(bidding, 550);
        assertPhase(bidding, "OPEN", "BIDDING", 550);
        setHighestBid(bidding, 725);
        assertPhase(bidding, "OPEN", "BIDDING", 725);
        setHighestBid(sold, 700);
        assertPhase(sold, "CLOSED", "SOLD", 700);
        assertPhase(unsold, "CLOSED", "UNSOLD", null);
        assertPhase(cancelled, "CANCELLED", "CANCELLED", null);

        client.get().uri("/auctions").exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.items.length()").isEqualTo(1)
                .jsonPath("$.items[0].auctionId").isEqualTo(Long.toString(bidding))
                .jsonPath("$.items[0].highestBidGold").isEqualTo(725)
                .jsonPath("$.items[0].listedAt").doesNotHaveJsonPath()
                .jsonPath("$.items[0].finalizedAt").doesNotHaveJsonPath();
    }

    @Test
    void cursorUsesFullTimestampAndNumericIdOrderAcrossPages() {
        var tiedEnd = now.plusMinutes(10).withNano(123_456_000);
        long earliest = auction("OPEN", now, tiedEnd.minusNanos(1000));
        long tiedFirst = auction("OPEN", now, tiedEnd);
        for (int count = 0; count < 8; count++) {
            auction("OPEN", now.plusHours(1), now.plusHours(13));
        }
        long tiedSecond = auction("OPEN", now, tiedEnd);
        assertThat(tiedSecond).isGreaterThan(10);

        var cursor = new AtomicReference<String>();
        client.get().uri("/auctions?limit=2").exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.items.length()").isEqualTo(2)
                .jsonPath("$.items[0].auctionId").isEqualTo(Long.toString(earliest))
                .jsonPath("$.items[1].auctionId").isEqualTo(Long.toString(tiedFirst))
                .jsonPath("$.nextCursor").value(String.class, value -> {
                    assertThat(value).isNotBlank();
                    cursor.set(value);
                });

        client.get().uri("/auctions?limit=1&cursor={cursor}", cursor.get()).exchange()
                .expectStatus().isOk().expectBody()
                .jsonPath("$.items.length()").isEqualTo(1)
                .jsonPath("$.items[0].auctionId").isEqualTo(Long.toString(tiedSecond))
                .jsonPath("$.nextCursor").value(value -> assertThat(value).isNull());

        client.get().uri("/auctions?phase=WAITING&cursor={cursor}", cursor.get()).exchange()
                .expectStatus().isBadRequest().expectBody()
                .jsonPath("$.errors[0].code").isEqualTo("INVALID_CURSOR");
        client.get().uri("/auctions?phase=SOLD").exchange().expectStatus().isOk()
                .expectBody().json("{\"items\":[],\"nextCursor\":null}");
    }

    /** V6 적용 후 실제 페이지 SQL의 전체 단계·후속 페이지·필터 실행 계획을 확인한다. */
    @Test
    void sellerPagesUseTheV6IndexForUnfilteredPagination() {
        db.sql("""
                INSERT INTO members (display_name, created_at)
                SELECT 'plan-seller-' || n, now() FROM generate_series(1, 49) AS n
                """).then().block(WAIT);
        db.sql("""
                INSERT INTO auctions (seller_id, item_id, starting_bid_gold, status,
                                      listed_at, starts_at, ends_at, finalized_at)
                SELECT m.id, :item, 100, CASE WHEN n % 2 = 0 THEN 'CANCELLED' ELSE 'CLOSED' END,
                       :now - interval '2 days' - n * interval '1 minute', :now - interval '1 day',
                       :now - interval '1 hour', :now
                FROM members m CROSS JOIN generate_series(1, 200) AS n
                """).bind("item", item()).bind("now", now).then().block(WAIT);
        db.sql("ANALYZE auctions").then().block(WAIT);

        var first = sellerPagePlan(null, false);
        var next = sellerPagePlan(now.minusDays(2).minusMinutes(20), false);
        var filtered = sellerPagePlan(null, true);
        assertThat(first).contains("auctions_seller_listed_at_id_idx", "Index Cond:", "seller_id");
        assertThat(next).contains("auctions_seller_listed_at_id_idx", "ROW(listed_at, id)");
        // 선택 필터의 계획은 통계와 선택도에 따라 달라질 수 있다.
        assertThat(filtered).contains("CANCELLED", "Execution Time:");
    }

    /** 운영 조회와 같은 SQL과 파라미터로 PostgreSQL 계획을 읽는다. */
    private String sellerPagePlan(OffsetDateTime after, boolean filtered) {
        var query = db.sql("EXPLAIN (ANALYZE, BUFFERS, COSTS OFF) "
                        + AuctionQueryStore.ownedPageSql(filtered, after != null))
                .bind("sellerId", seller).bind("limit", 21);
        if (after != null) {
            query = query.bind("listedAt", after).bind("id", Long.MAX_VALUE);
        }
        if (filtered) {
            query = query.bind("status", "CANCELLED").bind("phase", "CANCELLED");
        }
        return query.map(row -> row.get(0, String.class)).all().collectList()
                .map(lines -> String.join("\n", lines)).block(WAIT);
    }

    private void assertPhase(long id, String status, String phase, Integer highest) {
        client.get().uri("/auctions?phase={phase}", phase).exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.items.length()").isEqualTo(1)
                .jsonPath("$.items[0].auctionId").isEqualTo(Long.toString(id))
                .jsonPath("$.items[0].status").isEqualTo(status)
                .jsonPath("$.items[0].phase").isEqualTo(phase)
                .jsonPath("$.items[0].highestBidGold").value(value -> assertThat(value).isEqualTo(highest));
        var detail = client.get().uri("/auctions/{id}", id).exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.status").isEqualTo(status)
                .jsonPath("$.phase").isEqualTo(phase)
                .jsonPath("$.startingBidGold").isEqualTo(500)
                .jsonPath("$.highestBidGold").value(value -> assertThat(value).isEqualTo(highest));
        if (status.equals("OPEN")) {
            detail.jsonPath("$.finalizedAt").value(value -> assertThat(value).isNull());
        } else {
            detail.jsonPath("$.finalizedAt").isEqualTo(now.toInstant().toString());
        }
    }

    private long auction(String status, OffsetDateTime starts, OffsetDateTime ends) {
        return number(db.sql("""
                INSERT INTO auctions (seller_id, item_id, starting_bid_gold, status,
                                      listed_at, starts_at, ends_at, finalized_at)
                VALUES (:seller, :item, 500, :status, :listed, :starts, :ends,
                        CASE WHEN :status = 'OPEN' THEN NULL ELSE :now END)
                RETURNING id
                """).bind("seller", seller).bind("item", item()).bind("status", status)
                .bind("listed", starts.minusMinutes(5)).bind("starts", starts).bind("ends", ends)
                .bind("now", now));
    }

    private void setHighestBid(long auction, long amount) {
        long bidder = member("bidder");
        long bid = number(db.sql("""
                INSERT INTO bids (auction_id, bidder_id, amount, accepted_at)
                VALUES (:auction, :bidder, :amount, :now) RETURNING id
                """).bind("auction", auction).bind("bidder", bidder).bind("amount", amount).bind("now", now));
        db.sql("UPDATE auctions SET current_bid_id = :bid WHERE id = :auction")
                .bind("bid", bid).bind("auction", auction).fetch().rowsUpdated().block(WAIT);
    }

    private long member(String name) {
        return number(db.sql("INSERT INTO members (display_name, created_at) VALUES (:name, statement_timestamp()) RETURNING id")
                .bind("name", name));
    }

    private long item() {
        long definition = number(db.sql("INSERT INTO item_definitions (code, name) VALUES (:code, 'Sword') RETURNING id")
                .bind("code", UUID.randomUUID().toString()));
        return number(db.sql("""
                INSERT INTO item_instances (item_definition_id, owner_member_id) VALUES (:definition, :owner) RETURNING id
                """).bind("definition", definition).bind("owner", seller));
    }

    private static long number(DatabaseClient.GenericExecuteSpec query) {
        return query.map((row, metadata) -> row.get("id", Long.class)).one().block(WAIT);
    }
}
