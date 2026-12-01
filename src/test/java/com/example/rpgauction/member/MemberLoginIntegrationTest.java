package com.example.rpgauction.member;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Base64;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import com.example.rpgauction.auction.AuctionSettlementService;
import com.example.rpgauction.auction.SettlementResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.flyway.autoconfigure.FlywayConnectionDetails;
import org.springframework.boot.r2dbc.autoconfigure.R2dbcConnectionDetails;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.server.session.InMemoryWebSessionStore;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class MemberLoginIntegrationTest {
    private static final String PASSWORD = "correct long password";
    private static final Duration WAIT = Duration.ofSeconds(10);
    private static final AtomicLong LOGIN_ATTEMPT_CLOCK = new AtomicLong();

    @Container
    @ServiceConnection(type = {R2dbcConnectionDetails.class, FlywayConnectionDetails.class})
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17");

    @Autowired private DatabaseClient db;
    @Autowired private AuctionSettlementService settlement;
    @Autowired private InMemoryWebSessionStore sessions;
    @TestBean(methodName = "testLoginAttempts", enforceOverride = true)
    private LoginAttempts loginAttempts;
    @LocalServerPort private int port;

    private static LoginAttempts testLoginAttempts() {
        return new LoginAttempts(LOGIN_ATTEMPT_CLOCK::get);
    }

    /** 공용 IP의 로그인 기록이 다음 테스트에 영향을 주지 않도록 테스트 사이에서만 시간창을 만료시킨다. */
    @BeforeEach
    void expirePreviousLoginAttempts() {
        LOGIN_ATTEMPT_CLOCK.addAndGet(Duration.ofMinutes(6).toNanos());
    }

    @Test
    void rotatesSessionAndTokenAndRequiresLogoutBeforeSwitchingAccounts() {
        var anonymous = csrf(null);
        client().get().uri("/auth/csrf").cookie("SESSION", anonymous.cookie()).exchange()
                .expectStatus().isOk()
                .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
                .expectBody().jsonPath("$.memberId").doesNotHaveJsonPath();
        String firstId = signup(anonymous, "sessionfirst");
        String secondId = signup(anonymous, "sessionsecond");

        problem(login(anonymous, "sessionfirst", "incorrect password"), 401, "AUTH_INVALID_CREDENTIALS");
        problem(login(anonymous, "missingmember", PASSWORD), 401, "AUTH_INVALID_CREDENTIALS");
        assertThat(sessions.getSessions().get(anonymous.cookie()).getMaxIdleTime()).isEqualTo(Duration.ofMinutes(10));
        String cookie = loginCookie(anonymous, " SESSIONFIRST ", firstId);
        assertThat(cookie).isNotEqualTo(anonymous.cookie());
        assertThat(sessions.getSessions()).doesNotContainKey(anonymous.cookie());
        assertThat(sessions.getSessions().get(cookie).getMaxIdleTime()).isEqualTo(Duration.ofMinutes(30));

        var stale = new Csrf(cookie, anonymous.header(), anonymous.token());
        problem(post(stale, "/auth/logout").exchange(), 403, "AUTH_CSRF_INVALID");
        var current = csrf(cookie);
        client().get().uri("/auth/csrf").cookie("SESSION", cookie).exchange()
                .expectStatus().isOk()
                .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
                .expectBody().jsonPath("$.memberId").value(String.class, id -> assertThat(id).isEqualTo(firstId));
        problem(post(stale, "/auth/login").exchange(), 403, "AUTH_CSRF_INVALID");
        problem(login(current, "sessionfirst", PASSWORD), 409, "AUTH_ALREADY_AUTHENTICATED");
        problem(login(current, "sessionsecond", PASSWORD), 409, "AUTH_ALREADY_AUTHENTICATED");
        problem(login(current, "sessionfirst", "incorrect password"), 409, "AUTH_ALREADY_AUTHENTICATED");
        problem(post(current, "/auth/login").contentType(MediaType.TEXT_PLAIN).bodyValue("not JSON").exchange(),
                409, "AUTH_ALREADY_AUTHENTICATED");
        assertThat(sessions.getSessions()).containsKey(cookie);
        post(current, "/auth/logout").exchange().expectStatus().isNoContent()
                .expectCookie().maxAge("SESSION", Duration.ZERO);
        assertThat(sessions.getSessions()).doesNotContainKey(cookie);
        problem(post(current, "/auth/logout").exchange(), 401, "AUTH_REQUIRED");

        var next = csrf(null);
        String nextCookie = loginCookie(next, "sessionsecond", secondId);
        assertThat(nextCookie).isNotEqualTo(cookie);
        client().get().uri("/auth/csrf").cookie("SESSION", nextCookie).exchange()
                .expectStatus().isOk().expectBody()
                .jsonPath("$.memberId").value(String.class, id -> assertThat(id).isEqualTo(secondId));
    }

    @Test
    void authenticatesAuctionWritesUsingDatabaseMemberIdAndEnforcesExpiry() {
        var seller = csrf(null);
        String sellerId = signup(seller, "auctionseller");
        seller = csrf(loginCookie(seller, "auctionseller", sellerId));
        var bidder = csrf(null);
        String bidderId = signup(bidder, "auctionbidder");
        bidder = csrf(loginCookie(bidder, "auctionbidder", bidderId));
        assertWallet(wallet(bidder.cookie()).exchange(), bidderId, 1000, 0, 1000);

        String cancellable = register(seller, item(Long.parseLong(sellerId)));
        problem(post(bidder, cancellable + "/cancel").header("X-Member-Id", sellerId).exchange(),
                403, "AUCTION_CANCEL_FORBIDDEN");
        post(seller, cancellable + "/cancel").exchange().expectStatus().isOk();

        String open = register(seller, item(Long.parseLong(sellerId)));
        long auction = Long.parseLong(open.substring("/auctions/".length()));
        db.sql("""
                UPDATE auctions SET listed_at = now() - interval '10 minutes',
                  starts_at = now() - interval '5 minutes', ends_at = now() + interval '1 hour'
                WHERE id = :id
                """).bind("id", auction).fetch().rowsUpdated().block(WAIT);
        post(bidder, open + "/bids").header("X-Member-Id", sellerId).contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("requestId", UUID.randomUUID(), "amount", 500))
                .exchange().expectStatus().isCreated();
        assertWallet(wallet(bidder.cookie()).exchange(), bidderId, 500, 500, 1000);
        assertThat(db.sql("SELECT bidder_id FROM bids WHERE auction_id = :id").bind("id", auction)
                .map((row, meta) -> row.get(0, Long.class)).one().block(WAIT)).isEqualTo(Long.parseLong(bidderId));
        client().get().uri(open).exchange().expectStatus().isOk();

        var originalClock = sessions.getClock();
        try {
            sessions.setClock(java.time.Clock.fixed(Instant.now().plus(Duration.ofMinutes(31)), ZoneOffset.UTC));
            problem(post(bidder, open + "/bids").contentType(MediaType.APPLICATION_JSON).bodyValue("{}").exchange(),
                    401, "AUTH_REQUIRED");
            problem(post(bidder, "/auth/logout").exchange(), 401, "AUTH_REQUIRED");
        } finally {
            sessions.setClock(originalClock);
        }
    }

    @Test
    void followsRealRegistrationLocationAnonymously() {
        var anonymous = csrf(null);
        String sellerId = signup(anonymous, "queryseller");
        var seller = csrf(loginCookie(anonymous, "queryseller", sellerId));
        long item = item(Long.parseLong(sellerId));
        db.sql("UPDATE item_instances SET enhancement_level = 7 WHERE id = :item").bind("item", item).then().block(WAIT);
        db.sql("""
                INSERT INTO item_instance_options (item_id, option_code, value) VALUES (:item, 'ATTACK_POWER', 123)
                """).bind("item", item).then().block(WAIT);
        String location = register(seller, item);
        assertThat(location).startsWith("/auctions/");

        client().get().uri(location).exchange().expectStatus().isOk()
                .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
                .expectBody()
                .jsonPath("$.auctionId").isEqualTo(location.substring("/auctions/".length()))
                .jsonPath("$.itemId").isEqualTo(Long.toString(item))
                .jsonPath("$.itemName").isEqualTo("Sword")
                .jsonPath("$.phase").isEqualTo("WAITING")
                .jsonPath("$.itemSpec.enhancementLevel").isEqualTo(7)
                .jsonPath("$.itemSpec.optionCount").isEqualTo(1)
                .jsonPath("$.itemSpec.options[0].code").isEqualTo("ATTACK_POWER")
                .jsonPath("$.itemSpec.options[0].value").isEqualTo(123)
                .jsonPath("$.listedAt").value(String.class, value -> assertThat(value).endsWith("Z"))
                .jsonPath("$.startsAt").value(String.class, value -> assertThat(value).endsWith("Z"))
                .jsonPath("$.endsAt").value(String.class, value -> assertThat(value).endsWith("Z"))
                .jsonPath("$.sellerId").doesNotHaveJsonPath()
                .jsonPath("$.requestId").doesNotHaveJsonPath()
                .jsonPath("$.bidderId").doesNotHaveJsonPath()
                .jsonPath("$.currentBidId").doesNotHaveJsonPath();

        client().get().uri("/auctions?phase=WAITING&minEnhancement=7&option=ATTACK_POWER:123")
                .exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.items.length()").isEqualTo(1)
                .jsonPath("$.items[0].auctionId").isEqualTo(location.substring("/auctions/".length()))
                .jsonPath("$.items[0].itemSpec.enhancementLevel").isEqualTo(7)
                .jsonPath("$.items[0].itemSpec.optionCount").isEqualTo(1)
                .jsonPath("$.items[0].itemSpec.options").doesNotHaveJsonPath();
    }

    @Test
    void concurrentLoginOnOneAnonymousSessionIssuesOnlyOneAuthenticatedCookie() throws Exception {
        var session = csrf(null);
        signup(session, "concurrentfirst");
        signup(session, "concurrentsecond");
        var first = CompletableFuture.supplyAsync(() ->
                login(session, "concurrentfirst", PASSWORD).expectBody().returnResult());
        var second = CompletableFuture.supplyAsync(() ->
                login(session, "concurrentsecond", PASSWORD).expectBody().returnResult());
        var results = java.util.List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
        assertThat(results).as("concurrent login statuses: %s", results.stream().map(result -> result.getStatus()).toList())
                .filteredOn(result -> result.getStatus().value() == 200).hasSize(1)
                .allSatisfy(result -> assertThat(result.getResponseCookies().getFirst("SESSION")).isNotNull());
        assertThat(results).filteredOn(result -> result.getStatus().value() != 200).hasSize(1)
                .allSatisfy(result -> {
                    assertThat(result.getStatus().value()).isIn(403, 409);
                    assertThat(result.getResponseCookies().getFirst("SESSION")).isNull();
                });
        problem(post(session, "/auth/logout").exchange(), 401, "AUTH_REQUIRED");
    }

    @Test
    void appliesValidatedLoginIdRateLimitBeforeCredentialLookup() {
        var session = csrf(null);
        problem(post(session, "/auth/login").contentType(MediaType.TEXT_PLAIN).bodyValue("{}").exchange(),
                415, "AUTH_UNSUPPORTED_MEDIA_TYPE");
        problem(post(session, "/auth/login").contentType(MediaType.APPLICATION_JSON).bodyValue(" ".repeat(8193))
                .exchange(), 413, "AUTH_REQUEST_TOO_LARGE");
        problem(post(session, "/auth/login").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"loginId\":123}").exchange(), 400, "AUTH_INVALID_REQUEST");
        for (int count = 0; count < 5; count++) {
            problem(login(session, " NoSuchMember ", PASSWORD), 401, "AUTH_INVALID_CREDENTIALS");
        }
        login(session, "NOSUCHMEMBER", PASSWORD).expectStatus().isEqualTo(429)
                .expectHeader().valueEquals(HttpHeaders.RETRY_AFTER, "60")
                .expectBody().jsonPath("$.code").isEqualTo("AUTH_RATE_LIMITED")
                .jsonPath("$.retryable").isEqualTo(true);
    }

    @Test
    void inventoryScopesEveryPageToTheSessionMemberAndSortsNumericIds() {
        var first = signedInMember("inventoryfirst");
        var second = signedInMember("inventorysecond");
        var starter = starterItem(first.session());

        long definition = db.sql("INSERT INTO item_definitions (code, name) VALUES ('TEST_INVENTORY', 'Iron Sword') RETURNING id")
                .map((row, meta) -> row.get(0, Long.class)).one().block(WAIT);
        db.sql("""
                INSERT INTO item_instances (id, item_definition_id, owner_member_id) OVERRIDING SYSTEM VALUE
                VALUES (9000, :definition, :first), (10000, :definition, :first), (9500, :definition, :second)
                """).bind("definition", definition).bind("first", first.id()).bind("second", second.id())
                .fetch().rowsUpdated().block(WAIT);

        var page = client().get().uri("/me/items?limit=01").cookie("SESSION", first.session().cookie())
                .header("X-Member-Id", Long.toString(second.id())).exchange().expectStatus().isOk()
                .expectBody(InventoryPage.class).returnResult().getResponseBody();
        assertThat(page.memberId()).isEqualTo(Long.toString(first.id()));
        assertThat(page.items()).containsExactly(starter);
        assertThat(page.nextCursor()).isEqualTo(cursor("1|me-items|" + starter.itemId()));

        var next = inventory(first.session(), "/me/items?limit=01&cursor=" + page.nextCursor()).expectStatus().isOk()
                .expectBody(InventoryPage.class).returnResult().getResponseBody();
        assertThat(next.memberId()).isEqualTo(page.memberId());
        assertThat(next.items()).containsExactly(new InventoryItem("9000", "TEST_INVENTORY", "Iron Sword",
                "AVAILABLE", null));
        assertThat(next.nextCursor()).isEqualTo(cursor("1|me-items|9000"));
        inventory(first.session(), "/me/items?cursor=" + next.nextCursor()).expectStatus().isOk().expectBody()
                .jsonPath("$.items.length()").isEqualTo(1).jsonPath("$.items[0].itemId").isEqualTo("10000")
                .jsonPath("$.nextCursor").value(value -> assertThat(value).isNull());
        inventory(second.session(), "/me/items?cursor=" + next.nextCursor()).expectStatus().isOk().expectBody()
                .jsonPath("$.memberId").isEqualTo(Long.toString(second.id()))
                .jsonPath("$.items.length()").isEqualTo(1).jsonPath("$.items[0].itemId").isEqualTo("9500");
    }

    @Test
    void inventoryValidatesPageInputsOnlyAfterAuthentication() {
        problem(client().get().uri("/me/items?limit=broken").header("X-Member-Id", "1").exchange(),
                401, "AUTH_REQUIRED");
        var member = signedInMember("inventoryvalidate");
        var session = member.session();
        inventoryError(session, "/me/items?limit=", "limit", "INVALID_INTEGER");
        inventoryError(session, "/me/items?limit=101", "limit", "OUT_OF_RANGE");
        inventoryError(session, "/me/items?limit=1&limit=2", "limit", "DUPLICATE_PARAMETER");
        inventoryError(session, "/me/items?ownerId=1", "ownerId", "UNKNOWN_PARAMETER");
        inventoryError(session, "/me/items?cursor=", "cursor", "INVALID_CURSOR");
        inventoryError(session, "/me/items?cursor=" + cursor("1|BIDDING|2026-11-20T01:00:00Z|1"),
                "cursor", "INVALID_CURSOR");
        inventoryError(session, "/me/items?cursor=" + cursor("1|me-items|9223372036854775808"),
                "cursor", "INVALID_CURSOR");
        inventoryError(session, "/me/items?cursor=" + cursor("1|me-items|01"), "cursor", "INVALID_CURSOR");
        inventory(session, "/me/items?limit=100&cursor=" + cursor("1|me-items|9223372036854775807"))
                .expectStatus().isOk().expectBody()
                .jsonPath("$.memberId").isEqualTo(Long.toString(member.id()))
                .jsonPath("$.items").isEmpty()
                .jsonPath("$.nextCursor").value(value -> assertThat(value).isNull());
        var clock = sessions.getClock();
        try {
            sessions.setClock(java.time.Clock.fixed(Instant.now().plus(Duration.ofMinutes(31)), ZoneOffset.UTC));
            problem(inventory(session, "/me/items?limit=broken"), 401, "AUTH_REQUIRED");
        } finally {
            sessions.setClock(clock);
        }
    }

    /** 가입 때 받은 검을 실제 HTTP로 조회·등록한 뒤 취소와 정산에서 보관과 소유권을 확인한다. */
    @Test
    void inventoryTracksHoldingAndOwnershipThroughCancellationAndSettlement() {
        var seller = signedInMember("inventoryseller");
        var buyer = signedInMember("inventorybuyer");
        var sellerStarter = starterItem(seller.session());
        var buyerStarter = starterItem(buyer.session());
        assertThat(buyerStarter.itemId()).isNotEqualTo(sellerStarter.itemId());
        long item = Long.parseLong(sellerStarter.itemId());

        String cancelled = register(seller.session(), item);
        assertHolding(seller.session(), item, cancelled);
        post(seller.session(), cancelled + "/cancel").exchange().expectStatus().isOk();
        assertAvailable(seller.session(), item);

        String unsold = register(seller.session(), item);
        setAuctionTime(unsold, true);
        assertHolding(seller.session(), item, unsold);
        assertThat(settlement.settle(auctionId(unsold)).block(WAIT)).isInstanceOf(SettlementResult.Unsold.class);
        assertAvailable(seller.session(), item);

        String sold = register(seller.session(), item);
        setAuctionTime(sold, false);
        assertHolding(seller.session(), item, sold);
        post(buyer.session(), sold + "/bids").contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("requestId", UUID.randomUUID(), "amount", 500))
                .exchange().expectStatus().isCreated();
        setAuctionTime(sold, true);
        assertHolding(seller.session(), item, sold);
        assertThat(settlement.settle(auctionId(sold)).block(WAIT)).isInstanceOf(SettlementResult.Sold.class);
        inventory(seller.session(), "/me/items").expectStatus().isOk()
                .expectBody().jsonPath("$.memberId").isEqualTo(Long.toString(seller.id()))
                .jsonPath("$.items").isEmpty()
                .jsonPath("$.nextCursor").value(value -> assertThat(value).isNull());
        assertAvailable(buyer.session(), item);
        assertThat(inventoryPage(buyer.session()).items()).extracting(InventoryItem::itemId)
                .containsExactlyInAnyOrder(sellerStarter.itemId(), buyerStarter.itemId());
    }

    /** 가입 보너스, 정상적인 0 Gold와 헤더로 조회 대상을 바꿀 수 없는지 실제 세션으로 검증한다. */
    @Test
    void walletReadsOnlySessionMemberAndReturnsAZeroBalance() {
        var first = signedInMember("walletfirst");
        var second = signedInMember("walletsecond");
        assertWallet(wallet(first.session().cookie()).exchange(), Long.toString(first.id()), 1000, 0, 1000);

        // 두 지갑의 잔액을 구분할 수 있도록 테스트에서 둘째 회원의 가입 보너스를 첫째에게 옮긴다.
        assertThat(db.sql("""
                UPDATE wallets
                SET available_gold = available_gold + CASE WHEN member_id = :first THEN 1000 ELSE -1000 END
                WHERE member_id IN (:first, :second)
                """).bind("first", first.id()).bind("second", second.id())
                .fetch().rowsUpdated().block(WAIT)).isEqualTo(2);

        assertWallet(wallet(first.session().cookie()).header("X-Member-Id", Long.toString(second.id())).exchange(),
                Long.toString(first.id()), 2000, 0, 2000);
        assertWallet(wallet(second.session().cookie()).header("X-Member-Id", Long.toString(first.id())).exchange(),
                Long.toString(second.id()), 0, 0, 0);
    }

    /** 익명·만료 요청은 먼저 인증에서 거절하고, 인증된 요청은 미지원 쿼리 이름별로 오류를 반환한다. */
    @Test
    void walletValidatesQueryOnlyAfterAuthentication() {
        String uri = "/me/wallet?memberId=1&memberId=2&ownerId=";
        assertAuthRequired(client().get().uri(uri).header("X-Member-Id", "1").exchange());

        var member = signedInMember("walletvalidation");
        client().get().uri(uri).cookie("SESSION", member.session().cookie()).exchange().expectStatus().isBadRequest()
                .expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
                .expectHeader().doesNotExist(HttpHeaders.RETRY_AFTER)
                .expectBody()
                .jsonPath("$.code").isEqualTo("WALLET_QUERY_INVALID_REQUEST")
                .jsonPath("$.retryable").isEqualTo(false)
                .jsonPath("$.errors.length()").isEqualTo(2)
                .jsonPath("$.errors[?(@.field == 'memberId')].code").isEqualTo("UNKNOWN_PARAMETER")
                .jsonPath("$.errors[?(@.field == 'ownerId')].code").isEqualTo("UNKNOWN_PARAMETER")
                .jsonPath("$.requestId").doesNotHaveJsonPath();

        var clock = sessions.getClock();
        try {
            sessions.setClock(java.time.Clock.fixed(Instant.now().plus(Duration.ofMinutes(31)), ZoneOffset.UTC));
            assertAuthRequired(client().get().uri(uri).cookie("SESSION", member.session().cookie()).exchange());
        } finally {
            sessions.setClock(clock);
        }
    }

    /** 가입 지갑을 테스트 DB에서 제거해 빈 조회가 0 Gold가 아닌 일반 500으로 응답하는지 확인한다. */
    @Test
    void walletTreatsMissingRowAsInternalFailure() {
        var member = signedInMember("walletmissing");
        assertThat(db.sql("""
                WITH removed AS (
                    DELETE FROM wallets WHERE member_id = :memberId RETURNING available_gold, reserved_gold
                )
                UPDATE gold_supply
                SET outstanding_gold = outstanding_gold - removed.available_gold - removed.reserved_gold
                FROM removed WHERE gold_supply.id = 1
                """).bind("memberId", member.id()).fetch().rowsUpdated().block(WAIT)).isEqualTo(1);

        wallet(member.session().cookie()).exchange().expectStatus().isEqualTo(500)
                .expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
                .expectHeader().doesNotExist(HttpHeaders.RETRY_AFTER)
                .expectBody()
                .jsonPath("$.title").isNotEmpty()
                .jsonPath("$.status").isEqualTo(500)
                .jsonPath("$.code").isEqualTo("WALLET_QUERY_FAILED")
                .jsonPath("$.detail").isEqualTo("지갑을 조회할 수 없습니다.")
                .jsonPath("$.retryable").isEqualTo(false)
                .jsonPath("$.errors").doesNotHaveJsonPath()
                .jsonPath("$.requestId").doesNotHaveJsonPath();
    }

    private WebTestClient.RequestHeadersSpec<?> wallet(String cookie) {
        return client().get().uri("/me/wallet").cookie("SESSION", cookie);
    }

    private static void assertWallet(WebTestClient.ResponseSpec response, String memberId,
            int available, int reserved, int total) {
        response.expectStatus().isOk().expectHeader().contentType(MediaType.APPLICATION_JSON)
                .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
                .expectBody().json("""
                        {"memberId":"%s","availableGold":%d,"reservedGold":%d,"totalGold":%d}
                        """.formatted(memberId, available, reserved, total), JsonCompareMode.STRICT);
    }

    private static void assertAuthRequired(WebTestClient.ResponseSpec response) {
        response.expectStatus().isUnauthorized().expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
                .expectBody()
                .jsonPath("$.code").isEqualTo("AUTH_REQUIRED")
                .jsonPath("$.retryable").isEqualTo(false)
                .jsonPath("$.errors").doesNotHaveJsonPath();
    }

    /** 실제 입찰의 Location을 따라가고, 경쟁 입찰과 정산 뒤에도 최초 승인 기록이 유지되는지 검증한다. */
    @Test
    void bidDetailFollowsOriginalAndReplayedLocationThroughSettlement() {
        var seller = signedInMember("biddetailseller");
        var bidder = signedInMember("biddetailfirst");
        var other = signedInMember("biddetailsecond");
        String auction = register(seller.session(), item(seller.id()));
        setAuctionTime(auction, false);

        UUID requestId = UUID.randomUUID();
        var first = placeBid(bidder.session(), auction, requestId, 500).expectBody(BidReceipt.class).returnResult();
        var receipt = Objects.requireNonNull(first.getResponseBody());
        String location = Objects.requireNonNull(first.getResponseHeaders().getFirst(HttpHeaders.LOCATION));
        assertThat(location).isEqualTo(auction + "/bids/" + receipt.bidId());
        assertThat(receipt.requestId()).isEqualTo(requestId);
        assertThat(receipt.amount()).isEqualTo(500);
        assertThat(receipt.acceptedAt()).endsWith("Z");
        assertBidDetail(bidDetail(bidder.session(), location).exchange(), receipt);

        placeBid(bidder.session(), auction, requestId, 500)
                .expectHeader().valueEquals(HttpHeaders.LOCATION, location)
                .expectBody(BidReceipt.class).isEqualTo(receipt);
        assertBidDetail(bidDetail(bidder.session(), location).exchange(), receipt);
        assertSingleListedBid(bidder.session(), bidder.id(), receipt, "LEADING");

        placeBid(other.session(), auction, UUID.randomUUID(), 600);
        assertBidDetail(bidDetail(bidder.session(), location).exchange(), receipt);

        // 실제 타인 입찰, 다른 경매 경로, 없는 입찰을 같은 공개 오류로 응답한다.
        assertBidNotFound(bidDetail(seller.session(), location).exchange());
        assertBidNotFound(bidDetail(other.session(), location)
                .header("X-Member-Id", Long.toString(bidder.id())).exchange());
        String anotherAuction = register(seller.session(), item(seller.id()));
        assertBidNotFound(bidDetail(bidder.session(), anotherAuction + "/bids/" + receipt.bidId()).exchange());
        assertBidNotFound(bidDetail(bidder.session(), auction + "/bids/" + Long.MAX_VALUE).exchange());

        setAuctionTime(auction, true);
        assertThat(settlement.settle(auctionId(auction)).block(WAIT)).isInstanceOf(SettlementResult.Sold.class);
        assertBidDetail(bidDetail(bidder.session(), location).exchange(), receipt);
        assertSingleListedBid(bidder.session(), bidder.id(), receipt, "LOST");
    }

    /** 실제 승인·재입찰·정산을 거치면서 같은 회원의 두 입찰 행을 개별적으로 판정한다. */
    @Test
    void myBidsShowsPerBidStatusAcrossOutbidRebidAndSettlement() {
        var seller = signedInMember("bidoutcomeseller");
        var first = signedInMember("bidoutcomefirst");
        var second = signedInMember("bidoutcomesecond");
        String auction = register(seller.session(), item(seller.id()));
        setAuctionTime(auction, false);

        var firstKey = UUID.randomUUID();
        var original = placeBid(first.session(), auction, firstKey, 500).expectBody(BidReceipt.class).returnResult()
                .getResponseBody();
        assertSingleListedBid(first.session(), first.id(), original, "LEADING");

        var competing = placeBid(second.session(), auction, UUID.randomUUID(), 600)
                .expectBody(BidReceipt.class).returnResult().getResponseBody();
        assertSingleListedBid(first.session(), first.id(), original, "OUTBID");
        assertSingleListedBid(second.session(), second.id(), competing, "LEADING");
        placeBid(first.session(), auction, firstKey, 500).expectBody(BidReceipt.class).isEqualTo(original);

        var rebid = placeBid(first.session(), auction, UUID.randomUUID(), 700)
                .expectBody(BidReceipt.class).returnResult().getResponseBody();
        var page = readBidPage(myBids(first.session(), "/me/bids?limit=1").exchange());
        assertThat(page.items()).containsExactly(listedBid(rebid, "LEADING"));
        assertThat(page.nextCursor()).isNotBlank();
        String previousPage = "/me/bids?limit=1&cursor=" + page.nextCursor();
        assertThat(readBidPage(myBids(first.session(), previousPage).exchange()).items())
                .containsExactly(listedBid(original, "OUTBID"));
        assertSingleListedBid(second.session(), second.id(), competing, "OUTBID");

        // 실제 마지막 승인 시각은 입찰 기간 안에 두고 정산 전 단계부터 읽는다.
        assertThat(db.sql("""
                UPDATE auctions a SET ends_at = b.accepted_at + interval '1 microsecond'
                FROM bids b WHERE a.id = :id AND a.current_bid_id = b.id
                """).bind("id", auctionId(auction)).fetch().rowsUpdated().block(WAIT)).isEqualTo(1L);
        assertThat(readBidPage(myBids(first.session(), "/me/bids").exchange()).items())
                .containsExactly(listedBid(rebid, "PENDING_SETTLEMENT"), listedBid(original, "OUTBID"));
        assertSingleListedBid(second.session(), second.id(), competing, "OUTBID");

        assertThat(settlement.settle(auctionId(auction)).block(WAIT)).isInstanceOf(SettlementResult.Sold.class);
        assertThat(readBidPage(myBids(first.session(), "/me/bids").exchange()).items())
                .containsExactly(listedBid(rebid, "WON"), listedBid(original, "LOST"));
        assertThat(readBidPage(myBids(first.session(), previousPage).exchange()).items())
                .containsExactly(listedBid(original, "LOST"));
        assertSingleListedBid(second.session(), second.id(), competing, "LOST");
    }

    /** 승인 기록과 경매의 최고 입찰 참조가 어긋나면 임의의 결과를 노출하지 않는다. */
    @Test
    void myBidsRejectsMissingHighestBid() {
        var seller = signedInMember("invalidbidseller");
        var bidder = signedInMember("invalidbidowner");
        String location = register(seller.session(), item(seller.id()));
        setAuctionTime(location, false);
        insertBidHistory(auctionId(location), bidder.id(), OffsetDateTime.now().minusSeconds(1));
        assertMyBidsFailed(bidder.session());
    }

    /** 최고 입찰 참조가 남아 있어도 시작 시각이 미래인 마감 경매는 불일치 데이터다. */
    @Test
    void myBidsRejectsAuctionClosedBeforeBiddingStarts() {
        var seller = signedInMember("earlyclosedseller");
        var bidder = signedInMember("earlyclosedbidder");
        var now = databaseNow();
        long auction = insertListedAuction(seller.id(), "CLOSED", now.minusMinutes(1),
                now.plusHours(1), now.plusHours(13));
        setHighestBid(auction, insertBidHistory(auction, bidder.id(), now));
        assertMyBidsFailed(bidder.session());
    }

    private void assertMyBidsFailed(Csrf session) {
        myBids(session, "/me/bids").exchange().expectStatus().isEqualTo(500)
                .expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
                .expectBody().jsonPath("$.code").isEqualTo("BID_LIST_FAILED")
                .jsonPath("$.items").doesNotHaveJsonPath();
    }

    /** 동률과 마이크로초 차이를 넘는 페이지에서도 세션 회원의 입찰만 읽는다. */
    @Test
    void myBidsPagesByTimestampAndNumericIdWithinTheSessionMember() {
        var seller = signedInMember("bidlistseller");
        var owner = signedInMember("bidlistowner");
        var other = signedInMember("bidlistother");
        String location = register(seller.session(), item(seller.id()));
        long auction = auctionId(location);
        setAuctionTime(location, false);
        myBids(owner.session(), "/me/bids").exchange().expectStatus().isOk()
                .expectBody().json("""
                        {"memberId":"%d","items":[],"nextCursor":null}
                        """.formatted(owner.id()), JsonCompareMode.STRICT);

        var time = OffsetDateTime.now().minusSeconds(1).withNano(123_456_000);
        long newer = insertBidHistory(auction, owner.id(), time.plusNanos(1_000));
        long tiedFirst = insertBidHistory(auction, owner.id(), time);
        long otherFirst = insertBidHistory(auction, other.id(), time);
        long tiedSecond = insertBidHistory(auction, owner.id(), time);
        long older = insertBidHistory(auction, owner.id(), time.minusNanos(1_000));
        insertBidHistory(auction, other.id(), time.minusSeconds(1));
        setHighestBid(auction, newer);

        var first = readBidPage(myBids(owner.session(), "/me/bids?limit=02")
                .header("X-Member-Id", Long.toString(other.id())).exchange());
        assertThat(first.memberId()).isEqualTo(Long.toString(owner.id()));
        assertThat(first.items()).extracting(ListedBid::bidId)
                .containsExactly(Long.toString(newer), Long.toString(tiedSecond));
        assertThat(first.items()).extracting(ListedBid::acceptedAt)
                .containsExactly(time.plusNanos(1_000).toInstant().toString(), time.toInstant().toString());
        assertThat(first.nextCursor()).isNotBlank();
        var next = readBidPage(myBids(owner.session(), "/me/bids?limit=2&cursor=" + first.nextCursor()).exchange());
        assertThat(next.memberId()).isEqualTo(Long.toString(owner.id()));
        assertThat(next.items()).extracting(ListedBid::bidId)
                .containsExactly(Long.toString(tiedFirst), Long.toString(older));
        assertThat(next.nextCursor()).isNull();

        var foreign = readBidPage(myBids(other.session(), "/me/bids?limit=1").exchange());
        assertThat(foreign.memberId()).isEqualTo(Long.toString(other.id()));
        assertThat(foreign.items()).extracting(ListedBid::bidId).containsExactly(Long.toString(otherFirst));
        assertThat(foreign.nextCursor()).isNotBlank();
        var afterForeign = readBidPage(myBids(owner.session(), "/me/bids?cursor=" + foreign.nextCursor()).exchange());
        assertThat(afterForeign.memberId()).isEqualTo(Long.toString(owner.id()));
        assertThat(afterForeign.items()).extracting(ListedBid::bidId)
                .containsExactly(Long.toString(tiedFirst), Long.toString(older));
    }

    /** 인증을 먼저 적용한 뒤 기본·최대 페이지 크기와 최종 커서를 확인한다. */
    @Test
    void myBidsEnforcesAuthenticationAndPageLimits() {
        assertAuthRequired(client().get().uri("/me/bids?limit=0").exchange());
        var seller = signedInMember("bidlimitsseller");
        var bidder = signedInMember("bidlimitsbidder");
        String location = register(seller.session(), item(seller.id()));
        long auction = auctionId(location);
        setAuctionTime(location, false);
        db.sql("""
                INSERT INTO bids (auction_id, bidder_id, amount, accepted_at)
                SELECT :auction, :bidder, 500, now() - n * interval '1 second'
                FROM generate_series(1, 101) AS n
                """).bind("auction", auction).bind("bidder", bidder.id()).fetch().rowsUpdated().block(WAIT);
        long latest = Objects.requireNonNull(db.sql("SELECT min(id) AS id FROM bids WHERE auction_id = :auction")
                .bind("auction", auction).map(row -> row.get("id", Long.class)).one().block(WAIT));
        setHighestBid(auction, latest);
        var first = readBidPage(myBids(bidder.session(), "/me/bids").exchange());
        assertThat(first.items()).hasSize(20);
        assertThat(first.nextCursor()).isNotBlank();
        var max = readBidPage(myBids(bidder.session(), "/me/bids?limit=100").exchange());
        assertThat(max.items()).hasSize(100);
        assertThat(max.nextCursor()).isNotBlank();
        var last = readBidPage(myBids(bidder.session(), "/me/bids?limit=100&cursor=" + max.nextCursor()).exchange());
        assertThat(last.items()).hasSize(1);
        assertThat(last.nextCursor()).isNull();

        var clock = sessions.getClock();
        try {
            sessions.setClock(java.time.Clock.fixed(Instant.now().plus(Duration.ofMinutes(31)), ZoneOffset.UTC));
            assertAuthRequired(myBids(bidder.session(), "/me/bids?cursor=invalid").exchange());
        } finally {
            sessions.setClock(clock);
        }
    }

    private long insertBidHistory(long auction, long member, OffsetDateTime acceptedAt) {
        return db.sql("""
                INSERT INTO bids (auction_id, bidder_id, amount, accepted_at)
                VALUES (:auction, :member, 500, :acceptedAt) RETURNING id
                """).bind("auction", auction).bind("member", member).bind("acceptedAt", acceptedAt)
                .map(row -> row.get("id", Long.class)).one().block(WAIT);
    }

    private void setHighestBid(long auction, long bid) {
        assertThat(db.sql("UPDATE auctions SET current_bid_id = :bid WHERE id = :auction")
                .bind("bid", bid).bind("auction", auction).fetch().rowsUpdated().block(WAIT)).isEqualTo(1L);
    }

    /** 실제 정산으로 소유권이 이전돼도 원래 판매자만 판매 목록에서 결과를 확인할 수 있다. */
    @Test
    void myAuctionsKeepsTheSaleWithItsSellerAfterItemTransfer() {
        var seller = signedInMember("auctionlistseller");
        var buyer = signedInMember("auctionlistbuyer");
        long item = item(seller.id());
        String location = register(seller.session(), item);
        setAuctionTime(location, false);
        placeBid(buyer.session(), location, UUID.randomUUID(), 500).expectBody();
        setAuctionTime(location, true);
        myAuctions(seller.session(), "/me/auctions?phase=PENDING_SETTLEMENT").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.items.length()").isEqualTo(1)
                .jsonPath("$.items[0].phase").isEqualTo("PENDING_SETTLEMENT")
                .jsonPath("$.items[0].highestBidGold").isEqualTo(500)
                .jsonPath("$.items[0].finalizedAt").value(value -> assertThat(value).isNull());
        var sold = (SettlementResult.Sold) settlement.settle(auctionId(location)).block(WAIT);

        var utc = "^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(?:\\.\\d{1,6})?Z$";
        myAuctions(seller.session(), "/me/auctions?phase=SOLD").exchange().expectStatus().isOk()
                .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store").expectBody()
                .jsonPath("$.memberId").value(value -> assertThat(value).isEqualTo(Long.toString(seller.id())))
                .jsonPath("$.items.length()").isEqualTo(1)
                .jsonPath("$.items[0]").value(value -> assertThat((Map<?, ?>) value).hasSize(11))
                .jsonPath("$.items[0].auctionId").value(value -> assertThat(value).isEqualTo(Long.toString(auctionId(location))))
                .jsonPath("$.items[0].itemId").value(value -> assertThat(value).isEqualTo(Long.toString(item)))
                .jsonPath("$.items[0].itemName").isEqualTo("Sword")
                .jsonPath("$.items[0].status").isEqualTo("CLOSED")
                .jsonPath("$.items[0].phase").isEqualTo("SOLD")
                .jsonPath("$.items[0].startingBidGold").isEqualTo(500)
                .jsonPath("$.items[0].highestBidGold").isEqualTo(500)
                .jsonPath("$.items[0].listedAt").value(String.class, value -> assertThat(value).matches(utc))
                .jsonPath("$.items[0].startsAt").value(String.class, value -> assertThat(value).matches(utc))
                .jsonPath("$.items[0].endsAt").value(String.class, value -> assertThat(value).matches(utc))
                .jsonPath("$.items[0].finalizedAt").isEqualTo(sold.finalizedAt().toString())
                .jsonPath("$.items[0].bidId").doesNotHaveJsonPath()
                .jsonPath("$.items[0].winnerId").doesNotHaveJsonPath();
        assertAvailable(buyer.session(), item);
        myAuctions(buyer.session(), "/me/auctions").header("X-Member-Id", Long.toString(seller.id()))
                .exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.memberId").value(value -> assertThat(value).isEqualTo(Long.toString(buyer.id())))
                .jsonPath("$.items").isEmpty()
                .jsonPath("$.nextCursor").value(value -> assertThat(value).isNull());
        client().get().uri(location).exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.phase").isEqualTo("SOLD");
    }

    /** 생략된 필터는 전체 단계를 포함하며 지정한 단계는 본인의 해당 경매만 반환한다. */
    @Test
    void myAuctionsIncludesAllPhasesByDefaultAndFiltersEachPhase() {
        var seller = signedInMember("auctionlistphases");
        var buyer = signedInMember("auctionphasebuyer");
        OffsetDateTime now = databaseNow();
        var expected = Map.of(
                "WAITING", insertListedAuction(seller.id(), "OPEN", now, now.plusHours(1), now.plusHours(13)),
                "BIDDING", insertListedAuction(seller.id(), "OPEN", now.minusHours(2), now.minusHours(1), now.plusHours(1)),
                "PENDING_SETTLEMENT", insertListedAuction(seller.id(), "OPEN", now.minusHours(14), now.minusHours(13), now),
                "UNSOLD", insertListedAuction(seller.id(), "CLOSED", now.minusHours(14), now.minusHours(13), now.minusHours(1)),
                "CANCELLED", insertListedAuction(seller.id(), "CANCELLED", now, now.plusHours(1), now.plusHours(13)));
        long sold = insertListedAuction(seller.id(), "CLOSED", now.minusHours(14), now.minusHours(13), now.minusHours(1));
        long bid = insertBidHistory(sold, buyer.id(), now.minusHours(2));
        db.sql("UPDATE auctions SET current_bid_id = :bid WHERE id = :id")
                .bind("bid", bid).bind("id", sold).then().block(WAIT);

        assertThat(auctionPage(myAuctions(seller.session(), "/me/auctions").exchange()).items())
                .extracting(ListedAuction::phase).containsExactlyInAnyOrder(
                        "WAITING", "BIDDING", "PENDING_SETTLEMENT", "SOLD", "UNSOLD", "CANCELLED");
        expected.forEach((phase, id) -> assertThat(auctionPage(myAuctions(seller.session(),
                "/me/auctions?phase=" + phase).exchange()).items()).containsExactly(new ListedAuction(Long.toString(id), phase)));
        assertThat(auctionPage(myAuctions(seller.session(), "/me/auctions?phase=SOLD").exchange()).items())
                .containsExactly(new ListedAuction(Long.toString(sold), "SOLD"));
    }

    /** 동률·마이크로초 경계와 타인 커서에서도 판매자 범위가 유지되는지 실제 SQL로 확인한다. */
    @Test
    void myAuctionsPagesByListedTimeAndNumericIdOnlyWithinTheSessionSeller() {
        var seller = signedInMember("auctionpageowner");
        var other = signedInMember("auctionpageother");
        var listed = databaseNow().withNano(123_456_000);
        long older = insertWaitingAuction(seller.id(), listed.minusNanos(1_000));
        long tiedFirst = insertWaitingAuction(seller.id(), listed);
        long foreignOlder = insertWaitingAuction(other.id(), listed.minusNanos(1_000));
        long foreignNewest = insertWaitingAuction(other.id(), listed.plusNanos(2_000));
        long tiedSecond = insertWaitingAuction(seller.id(), listed);
        long newest = insertWaitingAuction(seller.id(), listed.plusNanos(1_000));

        var first = auctionPage(myAuctions(seller.session(), "/me/auctions?phase=WAITING&limit=2").exchange());
        assertThat(first.memberId()).isEqualTo(Long.toString(seller.id()));
        assertThat(first.items()).extracting(ListedAuction::auctionId)
                .containsExactly(Long.toString(newest), Long.toString(tiedSecond));
        assertThat(first.nextCursor()).isEqualTo(cursor("1|me-auctions|WAITING|" + listed.toInstant() + "|" + tiedSecond));
        var second = auctionPage(myAuctions(seller.session(),
                "/me/auctions?phase=WAITING&limit=1&cursor=" + first.nextCursor()).exchange());
        assertThat(second.memberId()).isEqualTo(first.memberId());
        assertThat(second.items()).extracting(ListedAuction::auctionId).containsExactly(Long.toString(tiedFirst));
        var last = auctionPage(myAuctions(seller.session(),
                "/me/auctions?phase=WAITING&cursor=" + second.nextCursor()).exchange());
        assertThat(last.memberId()).isEqualTo(first.memberId());
        assertThat(last.items()).extracting(ListedAuction::auctionId).containsExactly(Long.toString(older));
        assertThat(last.nextCursor()).isNull();

        var otherFirst = auctionPage(myAuctions(other.session(), "/me/auctions?phase=WAITING&limit=1").exchange());
        assertThat(otherFirst.memberId()).isEqualTo(Long.toString(other.id()));
        assertThat(otherFirst.items()).extracting(ListedAuction::auctionId).containsExactly(Long.toString(foreignNewest));
        assertThat(otherFirst.nextCursor()).isNotBlank();
        var owned = auctionPage(myAuctions(seller.session(), "/me/auctions?phase=WAITING&cursor=" + otherFirst.nextCursor())
                .header("X-Member-Id", Long.toString(other.id())).exchange());
        assertThat(owned.memberId()).isEqualTo(first.memberId());
        assertThat(owned.items()).extracting(ListedAuction::auctionId)
                .containsExactly(Long.toString(newest), Long.toString(tiedSecond), Long.toString(tiedFirst), Long.toString(older))
                .doesNotContain(Long.toString(foreignOlder));
        problem(myAuctions(seller.session(), "/me/auctions?cursor=" + first.nextCursor()).exchange(),
                400, "AUCTION_LIST_INVALID_REQUEST");
        myAuctions(seller.session(), "/me/auctions?phase=BIDDING&cursor=" + first.nextCursor()).exchange()
                .expectStatus().isBadRequest().expectBody().jsonPath("$.errors[0].code").isEqualTo("INVALID_CURSOR");
    }

    /** 인증 실패가 입력 오류보다 우선하며 다른 API의 커서를 받아들이지 않는다. */
    @Test
    void myAuctionsAuthenticatesBeforeValidationAndRejectsForeignCursorFormats() {
        assertAuthRequired(client().get().uri("/me/auctions?phase=ALL").exchange());
        var seller = signedInMember("auctionlistvalidate");
        myAuctions(seller.session(), "/me/auctions?phase=ALL").exchange().expectStatus().isBadRequest()
                .expectBody().jsonPath("$.errors[0].code").isEqualTo("INVALID_PHASE");
        String bidCursor = cursor("1|me-bids|2026-11-01T00:00:00Z|1");
        myAuctions(seller.session(), "/me/auctions?cursor=" + bidCursor).exchange().expectStatus().isBadRequest()
                .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store").expectBody()
                .jsonPath("$.code").isEqualTo("AUCTION_LIST_INVALID_REQUEST")
                .jsonPath("$.errors[0].code").isEqualTo("INVALID_CURSOR");
        myAuctions(seller.session(), "/me/auctions?cursor=" + "A".repeat(129)).exchange().expectStatus().isBadRequest()
                .expectBody().jsonPath("$.errors[0].code").isEqualTo("INVALID_CURSOR");
    }

    /** 실제 로그인 세션을 만료시켜 조회 입력 검증보다 인증 오류가 먼저 반환되는지 확인한다. */
    @Test
    void myAuctionsRejectsExpiredSessionBeforeValidatingTheRequest() {
        var seller = signedInMember("auctionlistexpired");
        myAuctions(seller.session(), "/me/auctions").exchange().expectStatus().isOk();

        var clock = sessions.getClock();
        try {
            sessions.setClock(java.time.Clock.fixed(clock.instant().plus(Duration.ofMinutes(31)), ZoneOffset.UTC));
            assertAuthRequired(myAuctions(seller.session(), "/me/auctions?phase=invalid").exchange()
                    .expectHeader().doesNotExist(HttpHeaders.RETRY_AFTER));
        } finally {
            sessions.setClock(clock);
        }
    }

    private OffsetDateTime databaseNow() {
        return db.sql("SELECT statement_timestamp()").map(row -> row.get(0, OffsetDateTime.class)).one().block(WAIT);
    }

    private long insertWaitingAuction(long seller, OffsetDateTime listed) {
        return insertListedAuction(seller, "OPEN", listed, listed.plusHours(1), listed.plusHours(13));
    }

    /** 요청 처리와 무관한 시각을 직접 설정해 페이지·단계 경계를 재현한다. */
    private long insertListedAuction(long seller, String status, OffsetDateTime listed,
            OffsetDateTime starts, OffsetDateTime ends) {
        return db.sql("""
                        INSERT INTO auctions (seller_id, item_id, starting_bid_gold, status,
                                              listed_at, starts_at, ends_at, finalized_at)
                        VALUES (:seller, :item, 100, :status, :listed, :starts, :ends,
                                CASE WHEN :status = 'OPEN' THEN NULL ELSE statement_timestamp() END)
                        RETURNING id
                        """).bind("seller", seller).bind("item", item(seller)).bind("status", status)
                .bind("listed", listed).bind("starts", starts).bind("ends", ends)
                .map(row -> row.get("id", Long.class)).one().block(WAIT);
    }

    private WebTestClient.RequestHeadersSpec<?> myAuctions(Csrf session, String uri) {
        return client().get().uri(uri).cookie("SESSION", session.cookie());
    }

    private static MyAuctionsPage auctionPage(WebTestClient.ResponseSpec response) {
        return Objects.requireNonNull(response.expectStatus().isOk().expectBody(MyAuctionsPage.class)
                .returnResult().getResponseBody());
    }

    private WebTestClient.RequestHeadersSpec<?> myBids(Csrf session, String uri) {
        return client().get().uri(uri).cookie("SESSION", session.cookie());
    }

    private static MyBidsPage readBidPage(WebTestClient.ResponseSpec response) {
        return Objects.requireNonNull(response.expectStatus().isOk()
                .expectHeader().contentType(MediaType.APPLICATION_JSON)
                .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
                .expectBody(MyBidsPage.class).returnResult().getResponseBody());
    }

    private void assertSingleListedBid(Csrf session, long memberId, BidReceipt receipt, String bidStatus) {
        var page = readBidPage(myBids(session, "/me/bids").exchange());
        assertThat(page.memberId()).isEqualTo(Long.toString(memberId));
        assertThat(page.items()).containsExactly(listedBid(receipt, bidStatus));
        assertThat(page.nextCursor()).isNull();
    }

    private static ListedBid listedBid(BidReceipt receipt, String bidStatus) {
        return new ListedBid(receipt.bidId(), receipt.auctionId(), receipt.amount(), receipt.acceptedAt(), bidStatus);
    }

    /** 인증 우선순위와 두 ID의 검증, 미지원 쿼리 이름의 중복 제거를 실제 HTTP 경로에서 확인한다. */
    @Test
    void bidDetailValidatesInputsOnlyAfterAuthentication() {
        String badIds = "/auctions/0/bids/9223372036854775808?memberId=1";
        assertAuthRequired(client().get().uri(badIds).header("X-Member-Id", "1").exchange());

        var member = signedInMember("biddetailvalidation");
        bidDetail(member.session(), badIds).exchange().expectStatus().isBadRequest()
                .expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
                .expectBody()
                .jsonPath("$.code").isEqualTo("BID_QUERY_INVALID_REQUEST")
                .jsonPath("$.retryable").isEqualTo(false)
                .jsonPath("$.errors.length()").isEqualTo(2)
                .jsonPath("$.errors[0].field").isEqualTo("auctionId")
                .jsonPath("$.errors[0].code").isEqualTo("INVALID_ID")
                .jsonPath("$.errors[1].field").isEqualTo("bidId")
                .jsonPath("$.errors[1].code").isEqualTo("INVALID_ID")
                .jsonPath("$.requestId").doesNotHaveJsonPath();
        bidDetail(member.session(), "/auctions/1/bids/1?memberId=&memberId=2").exchange()
                .expectStatus().isBadRequest().expectBody()
                .jsonPath("$.code").isEqualTo("BID_QUERY_INVALID_REQUEST")
                .jsonPath("$.errors.length()").isEqualTo(1)
                .jsonPath("$.errors[0].field").isEqualTo("memberId")
                .jsonPath("$.errors[0].code").isEqualTo("UNKNOWN_PARAMETER");

        var clock = sessions.getClock();
        try {
            sessions.setClock(java.time.Clock.fixed(Instant.now().plus(Duration.ofMinutes(31)), ZoneOffset.UTC));
            assertAuthRequired(bidDetail(member.session(), badIds).exchange());
        } finally {
            sessions.setClock(clock);
        }
    }

    private WebTestClient.ResponseSpec placeBid(Csrf session, String auction, UUID requestId, long amount) {
        return post(session, auction + "/bids").contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("requestId", requestId, "amount", amount))
                .exchange().expectStatus().isCreated();
    }

    private WebTestClient.RequestHeadersSpec<?> bidDetail(Csrf session, String location) {
        return client().get().uri(location).cookie("SESSION", session.cookie());
    }

    private static void assertBidDetail(WebTestClient.ResponseSpec response, BidReceipt receipt) {
        response.expectStatus().isOk()
                .expectHeader().contentType(MediaType.APPLICATION_JSON)
                .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
                .expectBody().json(bidDetailJson(receipt), JsonCompareMode.STRICT);
    }

    private static String bidDetailJson(BidReceipt receipt) {
        return """
                {"auctionId":"%s","bidId":"%s","amount":%d,"acceptedAt":"%s"}
                """.formatted(receipt.auctionId(), receipt.bidId(), receipt.amount(), receipt.acceptedAt());
    }

    private static void assertBidNotFound(WebTestClient.ResponseSpec response) {
        response.expectStatus().isNotFound().expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
                .expectHeader().doesNotExist(HttpHeaders.RETRY_AFTER)
                .expectBody()
                .jsonPath("$.status").isEqualTo(404)
                .jsonPath("$.code").isEqualTo("BID_NOT_FOUND")
                .jsonPath("$.detail").isEqualTo("입찰을 찾을 수 없습니다.")
                .jsonPath("$.retryable").isEqualTo(false)
                .jsonPath("$.errors").doesNotHaveJsonPath()
                .jsonPath("$.requestId").doesNotHaveJsonPath();
    }

    private SignedInMember signedInMember(String loginId) {
        var anonymous = csrf(null);
        String id = signup(anonymous, loginId);
        return new SignedInMember(Long.parseLong(id), csrf(loginCookie(anonymous, loginId, id)));
    }

    private WebTestClient.ResponseSpec inventory(Csrf session, String uri) {
        return client().get().uri(uri).cookie("SESSION", session.cookie()).exchange();
    }

    private void inventoryError(Csrf session, String uri, String field, String reason) {
        inventory(session, uri).expectStatus().isBadRequest().expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store").expectBody()
                .jsonPath("$.code").isEqualTo("INVENTORY_QUERY_INVALID_REQUEST")
                .jsonPath("$.errors[0].field").isEqualTo(field).jsonPath("$.errors[0].code").isEqualTo(reason);
    }

    private static String cursor(String payload) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(payload.getBytes(StandardCharsets.UTF_8));
    }

    private void setAuctionTime(String location, boolean ended) {
        db.sql("""
                UPDATE auctions SET listed_at = now() - interval '10 minutes',
                  starts_at = now() - interval '5 minutes', ends_at = now() + :offset * interval '1 minute'
                WHERE id = :id
                """).bind("offset", ended ? -1 : 60).bind("id", auctionId(location)).fetch().rowsUpdated().block(WAIT);
    }

    private static long auctionId(String location) {
        return Long.parseLong(location.substring("/auctions/".length()));
    }

    private void assertHolding(Csrf session, long item, String auction) {
        inventory(session, "/me/items").expectStatus().isOk().expectBody()
                .jsonPath("$.items.length()").isEqualTo(1)
                .jsonPath("$.items[0].itemId").isEqualTo(Long.toString(item))
                .jsonPath("$.items[0].status").isEqualTo("AUCTION_HELD")
                .jsonPath("$.items[0].holdingAuctionId").isEqualTo(Long.toString(auctionId(auction)));
    }

    private void assertAvailable(Csrf session, long item) {
        assertThat(inventoryPage(session).items()).filteredOn(row -> row.itemId().equals(Long.toString(item)))
                .singleElement().satisfies(row -> {
                    assertThat(row.status()).isEqualTo("AVAILABLE");
                    assertThat(row.holdingAuctionId()).isNull();
                });
    }

    private InventoryItem starterItem(Csrf session) {
        var page = inventoryPage(session);
        assertThat(page.items()).singleElement().satisfies(row -> {
            assertThat(row.itemCode()).isEqualTo("STARTER_DAWNPATH_SWORD");
            assertThat(row.itemName()).isEqualTo("새벽길 연습검");
            assertThat(row.status()).isEqualTo("AVAILABLE");
            assertThat(row.holdingAuctionId()).isNull();
        });
        assertThat(page.nextCursor()).isNull();
        return page.items().getFirst();
    }

    private InventoryPage inventoryPage(Csrf session) {
        return Objects.requireNonNull(inventory(session, "/me/items").expectStatus().isOk()
                .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
                .expectBody(InventoryPage.class).returnResult().getResponseBody());
    }

    private record SignedInMember(long id, Csrf session) {
    }

    private record InventoryPage(String memberId, java.util.List<InventoryItem> items, String nextCursor) {
    }

    private record InventoryItem(String itemId, String itemCode, String itemName, String status, String holdingAuctionId) {
    }

    private String signup(Csrf session, String loginId) {
        var result = post(session, "/members").contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("loginId", loginId, "password", PASSWORD, "displayName", loginId))
                .exchange().expectStatus().isCreated().expectBody(MemberBody.class).returnResult();
        return Objects.requireNonNull(result.getResponseBody()).memberId();
    }

    private String loginCookie(Csrf session, String loginId, String memberId) {
        var result = login(session, loginId, PASSWORD).expectStatus().isOk()
                .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
                .expectBody().jsonPath("$.memberId").isEqualTo(memberId).returnResult();
        return Objects.requireNonNull(result.getResponseCookies().getFirst("SESSION")).getValue();
    }

    private WebTestClient.ResponseSpec login(Csrf session, String id, String password) {
        return post(session, "/auth/login").contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("loginId", id, "password", password)).exchange();
    }

    private String register(Csrf session, long itemId) {
        return Objects.requireNonNull(post(session, "/auctions").contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("itemId", Long.toString(itemId), "startingBidGold", 500,
                        "durationHours", 12, "requestId", UUID.randomUUID()))
                .exchange().expectStatus().isCreated().expectBody().returnResult()
                .getResponseHeaders().getFirst(HttpHeaders.LOCATION));
    }

    private long item(long memberId) {
        var definition = db.sql("INSERT INTO item_definitions (code, name) VALUES (:code, 'Sword') RETURNING id")
                .bind("code", UUID.randomUUID().toString()).map((row, meta) -> row.get(0, Long.class)).one().block(WAIT);
        return db.sql("""
                INSERT INTO item_instances (item_definition_id, owner_member_id) VALUES (:definition, :owner) RETURNING id
                """).bind("definition", definition).bind("owner", memberId)
                .map((row, meta) -> row.get(0, Long.class)).one().block(WAIT);
    }

    private Csrf csrf(String cookie) {
        var request = client().get().uri("/auth/csrf");
        if (cookie != null) {
            request.cookie("SESSION", cookie);
        }
        var response = request.exchange().expectStatus().isOk().expectBody(CsrfBody.class).returnResult();
        if (cookie == null) {
            cookie = Objects.requireNonNull(response.getResponseCookies().getFirst("SESSION")).getValue();
        }
        var body = Objects.requireNonNull(response.getResponseBody());
        return new Csrf(cookie, body.headerName(), body.token());
    }

    private WebTestClient.RequestBodySpec post(Csrf session, String path) {
        return client().post().uri(path).cookie("SESSION", session.cookie()).header(session.header(), session.token());
    }

    private WebTestClient client() {
        return WebTestClient.bindToServer().baseUrl("http://localhost:" + port).responseTimeout(WAIT).build();
    }

    private static void problem(WebTestClient.ResponseSpec response, int status, String code) {
        response.expectStatus().isEqualTo(status).expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .expectBody().jsonPath("$.code").isEqualTo(code);
    }

    private record Csrf(String cookie, String header, String token) {
    }

    private record CsrfBody(String headerName, String token) {
    }

    private record MemberBody(String memberId) {
    }

    private record BidReceipt(String auctionId, String bidId, UUID requestId, long amount, String acceptedAt) {
    }

    private record MyBidsPage(String memberId, java.util.List<ListedBid> items, String nextCursor) {
    }

    private record ListedBid(String bidId, String auctionId, long amount, String acceptedAt, String bidStatus) {
    }

    private record MyAuctionsPage(String memberId, List<ListedAuction> items, String nextCursor) {
    }

    private record ListedAuction(String auctionId, String phase) {
    }
}
