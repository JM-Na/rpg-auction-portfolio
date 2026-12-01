package com.example.rpgauction.auction.query;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import com.example.rpgauction.auction.query.AuctionItemSpecFilter.Option;
import com.example.rpgauction.auction.query.AuctionQueryStore.Phase;
import com.example.rpgauction.auction.query.AuctionQueryStore.Position;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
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
    private static final AuctionItemSpecFilter NO_FILTER = new AuctionItemSpecFilter(null, null, null, List.of());

    @Container
    @ServiceConnection(type = {R2dbcConnectionDetails.class, FlywayConnectionDetails.class})
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17");

    @Autowired private DatabaseClient db;
    @Autowired private AuctionQueryController query;
    @Autowired private AuctionQueryStore store;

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
                .jsonPath("$.items[0].itemSpec.enhancementLevel").isEqualTo(0)
                .jsonPath("$.items[0].itemSpec.optionCount").isEqualTo(0)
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

    /** PostgreSQL의 실제 이름 검색과 기본 단계·선택 단계의 조합을 확인한다. */
    @Test
    void searchesLiteralSubstringsWithinTheRequestedPhase() {
        long sword = auction("철제 장검 Iron  Sword", "OPEN", now, now.plusHours(1));
        long waiting = auction("훈련 검 Sword", "OPEN", now.plusHours(1), now.plusHours(13));
        long literal = auction("장식 %_\\ Banner", "OPEN", now, now.plusHours(2));
        auction("장식 XX Banner", "OPEN", now, now.plusHours(3));

        assertOnlySearchResult("검", sword);
        assertOnlySearchResult("\t iRoN  sWoRD \t", sword);
        for (String symbol : new String[] {"%", "_", "\\", "%_\\"}) {
            assertOnlySearchResult(symbol, literal);
        }
        client.get().uri("/auctions?q={q}", "Iron Sword").exchange().expectStatus().isOk()
                .expectBody().json("{\"items\":[],\"nextCursor\":null}");
        client.get().uri("/auctions?phase=WAITING&q={q}", "검").exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.items.length()").isEqualTo(1)
                .jsonPath("$.items[0].auctionId").isEqualTo(Long.toString(waiting));
    }

    /** 동일 조건의 검색 페이지를 이어 읽고 다른 조건이나 기존 커서를 잘못 섞으면 거절한다. */
    @Test
    void searchCursorUsesNormalizedNameAndPreservesLegacyCursorsWithoutSearch() throws Exception {
        var end = now.plusHours(1).withNano(123_456_000);
        long first = auction("Iron Sword", "OPEN", now, end);
        long unrelated = auction("Iron Shield", "OPEN", now, end);
        long last = auction("Steel Sword", "OPEN", now, end);

        var next = new AtomicReference<String>();
        client.get().uri("/auctions?limit=1&q={q}", " Sword ").exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.items.length()").isEqualTo(1)
                .jsonPath("$.items[0].auctionId").isEqualTo(Long.toString(first))
                .jsonPath("$.nextCursor").value(String.class, next::set);
        var encoder = Base64.getUrlEncoder().withoutPadding();
        String legacyNameHash = encoder.encodeToString(MessageDigest.getInstance("SHA-256")
                .digest("sword".getBytes(StandardCharsets.UTF_8)));
        assertThat(new String(Base64.getUrlDecoder().decode(next.get()), StandardCharsets.UTF_8))
                .isEqualTo("2|BIDDING|" + legacyNameHash + "|" + end.toInstant() + "|" + first);
        client.get().uri("/auctions?phase=BIDDING&q=sWoRd&cursor={cursor}", next.get())
                .exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.items.length()").isEqualTo(1)
                .jsonPath("$.items[0].auctionId").isEqualTo(Long.toString(last))
                .jsonPath("$.nextCursor").value(value -> assertThat(value).isNull());
        assertInvalidSearchCursor("/auctions?q=shield&cursor={cursor}", next.get());
        assertInvalidSearchCursor("/auctions?q=sword&phase=WAITING&cursor={cursor}", next.get());
        assertInvalidSearchCursor("/auctions?cursor={cursor}", next.get());

        String legacy = encoder.encodeToString(
                ("1|BIDDING|" + end.toInstant() + "|" + first).getBytes(StandardCharsets.UTF_8));
        client.get().uri("/auctions?cursor={cursor}", legacy).exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.items.length()").isEqualTo(2)
                .jsonPath("$.items[0].auctionId").isEqualTo(Long.toString(unrelated))
                .jsonPath("$.items[1].auctionId").isEqualTo(Long.toString(last))
                .jsonPath("$.nextCursor").value(value -> assertThat(value).isNull());
        assertInvalidSearchCursor("/auctions?q=sword&cursor={cursor}", legacy);
        assertInvalidSearchCursor("/auctions?minEnhancement=0&cursor={cursor}", legacy);
        assertInvalidSearchCursor("/auctions?q=sword&minEnhancement=0&cursor={cursor}", next.get());
    }

    /** 강화와 옵션 필터가 현재 아이템 값 대신 등록 시 사양으로 같은 경매를 고른다. */
    @Test
    void publicSpecComesFromTheAuctionAndCombinesFiltersWithNameAndPhase() {
        var end = now.plusHours(1);
        long legacy = auction("Sword", "OPEN", now, end);
        long enhanced = auction("Sword", "OPEN", now, end);
        long attackOnly = auction("Sword", "OPEN", now, end);
        long both = auction("Iron Sword", "OPEN", now, end);
        long lower = auction("Iron Sword", "OPEN", now, end);
        long waiting = auction("Iron Sword", "OPEN", now.plusMinutes(10), end);
        db.sql("UPDATE item_instances SET enhancement_level = 15 WHERE id = (SELECT item_id FROM auctions WHERE id = :id)")
                .bind("id", legacy).then().block(WAIT);
        db.sql("""
                INSERT INTO item_instance_options (item_id, option_code, value)
                SELECT item_id, 'ATTACK_POWER', 100 FROM auctions WHERE id = :id
                """).bind("id", legacy).then().block(WAIT);
        db.sql("UPDATE auctions SET item_enhancement_level = 4 WHERE id <> :legacy")
                .bind("legacy", legacy).then().block(WAIT);
        auctionOption(attackOnly, "ATTACK_POWER", 10);
        auctionOption(both, "CRITICAL_RATE", 250);
        auctionOption(both, "ATTACK_POWER", 10);
        auctionOption(lower, "ATTACK_POWER", 10);
        auctionOption(lower, "CRITICAL_RATE", 249);
        auctionOption(waiting, "ATTACK_POWER", 15);
        auctionOption(waiting, "CRITICAL_RATE", 300);

        assertItems("/auctions?hasOptions=false&maxEnhancement=0", legacy)
                .jsonPath("$.items[0].itemSpec").isEqualTo(Map.of("enhancementLevel", 0, "optionCount", 0));
        assertItems("/auctions?hasOptions=false&minEnhancement=4&maxEnhancement=4", enhanced);
        assertItems("/auctions?hasOptions=true", attackOnly, both, lower);
        assertItems("/auctions?option=ATTACK_POWER:10", attackOnly, both, lower);
        String query = "&q=IRON&minEnhancement=4&maxEnhancement=4&option=ATTACK_POWER%3A10&option=CRITICAL_RATE%3A250";
        assertItems("/auctions?phase=BIDDING" + query, both)
                .jsonPath("$.items[0].itemSpec.enhancementLevel").isEqualTo(4)
                .jsonPath("$.items[0].itemSpec.optionCount").isEqualTo(2)
                .jsonPath("$.items[0].itemSpec.options").doesNotHaveJsonPath();
        assertItems("/auctions?phase=WAITING" + query, waiting);
        assertItems("/auctions?minEnhancement=15");
        client.get().uri("/auctions/{id}", legacy).exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.itemSpec.enhancementLevel").isEqualTo(0)
                .jsonPath("$.itemSpec.optionCount").isEqualTo(0)
                .jsonPath("$.itemSpec.options").isEmpty();
        client.get().uri("/auctions/{id}", both).exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.itemSpec").isEqualTo(Map.of("enhancementLevel", 4, "optionCount", 2,
                        "options", List.of(
                                Map.of("code", "ATTACK_POWER", "name", "공격력", "unit", "POINTS", "value", 10),
                                Map.of("code", "CRITICAL_RATE", "name", "치명타 확률",
                                        "unit", "BASIS_POINTS", "value", 250))));
    }

    /** 정규화한 v3 조건은 같은 시각의 엄격한 ID 경계를 이어 가고 변경된 조건의 커서를 거절한다. */
    @Test
    void v3CursorBindsTheCanonicalFiltersAndPreservesTieOrder() throws Exception {
        var end = now.plusHours(1).withNano(123_456_000);
        long first = auction("Iron Sword", "OPEN", now, end);
        long excluded = auction("Steel Sword", "OPEN", now, end);
        long last = auction("Steel Sword", "OPEN", now, end);
        for (long entry : new long[] {first, excluded, last}) {
            auctionOption(entry, "ATTACK_POWER", 10);
        }
        auctionOption(first, "CRITICAL_RATE", 250);
        auctionOption(last, "CRITICAL_RATE", 251);

        String filters = "/auctions?q=SWORD&minEnhancement=00&option=CRITICAL_RATE:0250&option=ATTACK_POWER:10";
        var cursor = new AtomicReference<String>();
        assertItems(filters + "&limit=1", first).jsonPath("$.nextCursor").value(String.class, cursor::set);
        var encoder = Base64.getUrlEncoder().withoutPadding();
        String canonical = "[\"BIDDING\",\"sword\",0,null,null,[[\"ATTACK_POWER\",10],[\"CRITICAL_RATE\",250]]]";
        String hash = encoder.encodeToString(MessageDigest.getInstance("SHA-256")
                .digest(canonical.getBytes(StandardCharsets.UTF_8)));
        assertThat(new String(Base64.getUrlDecoder().decode(cursor.get()), StandardCharsets.UTF_8))
                .isEqualTo("3|" + hash + "|" + end.toInstant() + "|" + first);
        assertItems("/auctions?phase=BIDDING&q=%20sword%20&minEnhancement=0&hasOptions=true"
                        + "&option=ATTACK_POWER:010&option=CRITICAL_RATE:250&limit=2&cursor=" + cursor.get(), last)
                .jsonPath("$.nextCursor").value(value -> assertThat(value).isNull());
        assertInvalidSearchCursor(filters.replace(":0250", ":251") + "&cursor={cursor}", cursor.get());
        assertInvalidSearchCursor(filters.replace("&minEnhancement=00", "") + "&cursor={cursor}", cursor.get());
        assertInvalidSearchCursor(filters + "&maxEnhancement=15&cursor={cursor}", cursor.get());
        assertInvalidSearchCursor(filters + "&phase=WAITING&cursor={cursor}", cursor.get());
        assertInvalidSearchCursor("/auctions?q=sword&cursor={cursor}", cursor.get());
        assertInvalidSearchCursor("/auctions?cursor={cursor}", cursor.get());
    }

    private WebTestClient.BodyContentSpec assertItems(String uri, long... ids) {
        var body = client.get().uri(URI.create(uri)).exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.items.length()").isEqualTo(ids.length);
        for (int index = 0; index < ids.length; index++) {
            body.jsonPath("$.items[%d].auctionId".formatted(index)).isEqualTo(Long.toString(ids[index]));
        }
        return body;
    }

    private void auctionOption(long auction, String code, int value) {
        db.sql("INSERT INTO auction_item_options (auction_id, option_code, value) VALUES (:auction, :code, :value)")
                .bind("auction", auction).bind("code", code).bind("value", value).then().block(WAIT);
    }

    private void assertOnlySearchResult(String term, long auctionId) {
        client.get().uri("/auctions?q={q}", term).exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.items.length()").isEqualTo(1)
                .jsonPath("$.items[0].auctionId").isEqualTo(Long.toString(auctionId));
    }

    private void assertInvalidSearchCursor(String uri, String cursor) {
        client.get().uri(uri, cursor).exchange().expectStatus().isBadRequest().expectBody()
                .jsonPath("$.code").isEqualTo("AUCTION_QUERY_INVALID_REQUEST")
                .jsonPath("$.errors[0].field").isEqualTo("cursor")
                .jsonPath("$.errors[0].code").isEqualTo("INVALID_CURSOR");
    }

    /** 실제 페이지 SQL의 첫 페이지, 첫 응답의 커서, 뒤쪽 커서에서 필터별 읽기 비용을 비교한다. */
    @ParameterizedTest
    @ValueSource(ints = {5_000, 50_000})
    void explainsFirstAndFollowingPublicPages(int size) {
        seedPublicPlanData(size);
        var attack = new Option("ATTACK_POWER", 100);
        var critical = new Option("CRITICAL_RATE", 250);
        var cases = List.of(
                new PlanCase("default", Phase.BIDDING, null, NO_FILTER),
                new PlanCase("name-only", Phase.BIDDING, "sword", NO_FILTER),
                new PlanCase("no-options", Phase.BIDDING, null,
                        new AuctionItemSpecFilter(null, null, false, List.of())),
                new PlanCase("attack", Phase.BIDDING, null,
                        new AuctionItemSpecFilter(null, null, null, List.of(attack))),
                new PlanCase("attack-and-critical", Phase.BIDDING, null,
                        new AuctionItemSpecFilter(null, null, null, List.of(attack, critical))),
                new PlanCase("enhancement-range", Phase.BIDDING, null,
                        new AuctionItemSpecFilter(4, 8, null, List.of())),
                new PlanCase("waiting-name-range-option", Phase.WAITING, "sword",
                        new AuctionItemSpecFilter(4, 8, null, List.of(new Option("ATTACK_POWER", 1)))));
        var deep = new Position(now.plusHours(1).plusSeconds(size * 9L / 10).toInstant(), size * 9L / 10);
        for (var scenario : cases) {
            String first = publicPlan(size, scenario, "first", null);
            var rows = store.list(scenario.phase(), scenario.name(), scenario.spec(), 21, null).collectList().block(WAIT);
            assertThat(rows).isNotEmpty();
            // 실제 다음 페이지가 없는 선택도에서도 첫 페이지의 행을 경계로 SQL을 비교한다.
            var last = rows.get(Math.min(20, rows.size()) - 1).auction();
            String next = publicPlan(size, scenario, "next", new Position(last.endsAt(), last.id()));
            publicPlan(size, scenario, "deep", deep);
            if (scenario.label().equals("default")) {
                assertThat(first).contains("SubPlan", "auction_item_options_pkey")
                        .containsPattern("Aggregate \\(actual time=[^\\n]+ rows=1 loops=21\\)");
                assertThat(next).containsPattern("ROW\\((?:a\\.)?ends_at, (?:a\\.)?id\\)");
            }
        }
    }

    private void seedPublicPlanData(int size) {
        db.sql("""
                WITH definitions AS (
                    INSERT INTO item_definitions (code, name) VALUES ('sword', 'Iron Sword'), ('shield', 'Shield')
                    RETURNING id, code
                ), items AS (
                    INSERT INTO item_instances (item_definition_id, owner_member_id)
                    SELECT d.id, :seller FROM generate_series(1, :size) AS n
                    JOIN definitions d ON d.code = CASE WHEN n % 5 = 0 OR n % 250 = 1 THEN 'sword' ELSE 'shield' END
                    ORDER BY n RETURNING id
                ), numbered AS (
                    SELECT id, row_number() OVER (ORDER BY id) AS n FROM items
                )
                INSERT INTO auctions (seller_id, item_id, starting_bid_gold, status, item_enhancement_level,
                                      listed_at, starts_at, ends_at)
                SELECT :seller, id, 500, 'OPEN', n % 16, :now - interval '1 hour',
                       :now + CASE WHEN n % 5 = 0 THEN interval '30 minutes' ELSE interval '-10 minutes' END,
                       :now + interval '1 hour' + n * interval '1 second' FROM numbered ORDER BY n
                """).bind("seller", seller).bind("size", size).bind("now", now).then().block(WAIT);
        db.sql("""
                INSERT INTO auction_item_options (auction_id, option_code, value)
                SELECT id, 'ATTACK_POWER', CASE WHEN id % 37 = 0 THEN 100 ELSE 10 END FROM auctions WHERE id % 2 = 0
                UNION ALL SELECT id, 'CRITICAL_RATE', 250 FROM auctions WHERE id % 7 = 0
                """).then().block(WAIT);
        db.sql("ANALYZE auctions, item_instances, item_definitions, auction_item_options, bids").then().block(WAIT);
    }

    private String publicPlan(int size, PlanCase scenario, String page, Position after) {
        var sql = AuctionQueryStore.publicPageSql(scenario.phase(), scenario.name() != null, scenario.spec(), after != null);
        var query = AuctionQueryStore.bindPublicPage(db.sql("EXPLAIN (ANALYZE, BUFFERS, COSTS OFF) " + sql),
                scenario.phase(), scenario.name(), scenario.spec(), 21, after);
        String plan = query.map(row -> row.get(0, String.class)).all().collectList()
                .map(lines -> String.join("\n", lines)).block(WAIT);
        assertThat(plan).contains("Limit", "Buffers:", "Execution Time:");
        LoggerFactory.getLogger(AuctionQueryIntegrationTest.class)
                .info("Public plan {} {} {}\n{}", size, scenario.label(), page, plan);
        return plan;
    }

    private record PlanCase(String label, Phase phase, String name, AuctionItemSpecFilter spec) {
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
        return auction("Sword", status, starts, ends);
    }

    private long auction(String itemName, String status, OffsetDateTime starts, OffsetDateTime ends) {
        return number(db.sql("""
                INSERT INTO auctions (seller_id, item_id, starting_bid_gold, status,
                                      listed_at, starts_at, ends_at, finalized_at)
                VALUES (:seller, :item, 500, :status, :listed, :starts, :ends,
                        CASE WHEN :status = 'OPEN' THEN NULL ELSE :now END)
                RETURNING id
                """).bind("seller", seller).bind("item", item(itemName)).bind("status", status)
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
        return item("Sword");
    }

    private long item(String name) {
        long definition = number(db.sql("INSERT INTO item_definitions (code, name) VALUES (:code, :name) RETURNING id")
                .bind("code", UUID.randomUUID().toString()).bind("name", name));
        return number(db.sql("""
                INSERT INTO item_instances (item_definition_id, owner_member_id) VALUES (:definition, :owner) RETURNING id
                """).bind("definition", definition).bind("owner", seller));
    }

    private static long number(DatabaseClient.GenericExecuteSpec query) {
        return query.map((row, metadata) -> row.get("id", Long.class)).one().block(WAIT);
    }
}
