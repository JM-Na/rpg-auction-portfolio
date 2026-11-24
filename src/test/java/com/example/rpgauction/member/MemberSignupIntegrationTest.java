package com.example.rpgauction.member;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.flyway.autoconfigure.FlywayConnectionDetails;
import org.springframework.boot.r2dbc.autoconfigure.R2dbcConnectionDetails;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.server.session.InMemoryWebSessionStore;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import reactor.core.publisher.Mono;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "signup.csrf.max-sessions=4")
@Testcontainers
class MemberSignupIntegrationTest {

    private static final long GOLD_LIMIT = 1_000_000_000_000_000L;
    private static final Duration WAIT = Duration.ofSeconds(10);
    private static final String PASSWORD = " spaces matter  ";
    private static final String BODY = """
            {"loginId":"  Knight_01  ","password":" spaces matter  ","displayName":"  가을기사  "}
            """;

    @Container
    @ServiceConnection(type = {R2dbcConnectionDetails.class, FlywayConnectionDetails.class})
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17");

    @LocalServerPort private int port;
    @Autowired private DatabaseClient db;
    @Autowired private InMemoryWebSessionStore sessionStore;

    private WebTestClient client;

    @BeforeEach
    void setUp() {
        client = WebTestClient.bindToServer().baseUrl("http://localhost:" + port).responseTimeout(WAIT).build();
        sessionStore.getSessions().keySet().forEach(id -> sessionStore.removeSession(id).block(WAIT));
        execute("TRUNCATE TABLE members RESTART IDENTITY CASCADE");
        execute("UPDATE gold_supply SET outstanding_gold = 0 WHERE id = 1");
    }

    @Test
    void createsMemberCredentialsWalletAndStarterItemAndReturnsOnlyPublicFields() {
        var session = csrf();
        post(session, MediaType.APPLICATION_JSON, BODY).expectStatus().isCreated()
                .expectHeader().valueEquals(HttpHeaders.LOCATION, "/members/1")
                .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
                .expectBody()
                .jsonPath("$.memberId").value(value -> assertThat(value).isEqualTo("1"))
                .jsonPath("$.displayName").isEqualTo("가을기사")
                .jsonPath("$.createdAt").value(String.class, value -> assertThat(Instant.parse(value)).isBefore(Instant.now()))
                .jsonPath("$.password").doesNotHaveJsonPath()
                .jsonPath("$.passwordHash").doesNotHaveJsonPath()
                .jsonPath("$.loginId").doesNotHaveJsonPath()
                .jsonPath("$.availableGold").doesNotHaveJsonPath()
                .jsonPath("$.itemId").doesNotHaveJsonPath();
        assertThat(count("members")).isEqualTo(1);
        assertThat(count("member_credentials")).isEqualTo(1);
        assertThat(gold("SELECT available_gold FROM wallets")).isEqualTo(1_000);
        assertThat(gold("SELECT reserved_gold FROM wallets")).isZero();
        assertThat(gold("SELECT outstanding_gold FROM gold_supply")).isEqualTo(1_000);
        assertStarterItemGrantedOnce();
        String hash = db.sql("SELECT password_hash FROM member_credentials WHERE login_id = 'knight_01'")
                .map((row, metadata) -> row.get("password_hash", String.class)).one().block(WAIT);
        assertThat(hash).startsWith("$argon2id$").isNotEqualTo(PASSWORD);
        assertThat(new Argon2PasswordEncoder(16, 32, 1, 19 * 1024, 2).matches(PASSWORD, hash)).isTrue();

        problem(post(session, MediaType.APPLICATION_JSON, BODY), 409, "MEMBER_LOGIN_ID_TAKEN")
                .jsonPath("$.memberId").doesNotHaveJsonPath().jsonPath("$.retryable").isEqualTo(false);
        assertThat(gold("SELECT outstanding_gold FROM gold_supply")).isEqualTo(1_000);
        assertStarterItemGrantedOnce();
    }

    @Test
    void concurrentCaseVariantsCommitOneWalletBonusAndStarterItem() throws Exception {
        var first = csrf();
        var second = csrf();
        var a = CompletableFuture.supplyAsync(() -> status(first, BODY));
        var b = CompletableFuture.supplyAsync(() -> status(second, BODY.replace("Knight_01", "KNIGHT_01")));
        assertThat(new int[] {a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS)})
                .containsExactlyInAnyOrder(201, 409);
        assertThat(count("members")).isEqualTo(1);
        assertThat(count("member_credentials")).isEqualTo(1);
        assertThat(count("wallets")).isEqualTo(1);
        assertThat(gold("SELECT outstanding_gold FROM gold_supply")).isEqualTo(1_000);
        assertStarterItemGrantedOnce();
    }

    @Test
    void insufficientGoldCapacityCreatesZeroBalanceWalletAndGrantsStarterItem() {
        execute("UPDATE gold_supply SET outstanding_gold = " + (GOLD_LIMIT - 999) + " WHERE id = 1");
        post(csrf(), MediaType.APPLICATION_JSON, BODY).expectStatus().isCreated();

        assertThat(count("members")).isEqualTo(1);
        assertThat(gold("SELECT available_gold FROM wallets")).isZero();
        assertThat(gold("SELECT reserved_gold FROM wallets")).isZero();
        assertThat(gold("SELECT outstanding_gold FROM gold_supply")).isEqualTo(GOLD_LIMIT - 999);
        assertStarterItemGrantedOnce();
    }

    @Test
    void walletFailureRollsBackMemberCredentialsAndBonus() {
        execute("ALTER TABLE wallets ADD CONSTRAINT reject_new_wallet CHECK (available_gold < 0) NOT VALID");
        try {
            assertSignupWriteFailureRolledBack();
        } finally {
            execute("ALTER TABLE wallets DROP CONSTRAINT reject_new_wallet");
        }
        post(csrf(), MediaType.APPLICATION_JSON, BODY).expectStatus().isCreated();
    }

    /** 지갑과 Gold를 쓴 뒤 아이템 쓰기가 실패해도 같은 로그인 ID로 다시 가입할 수 있다. */
    @Test
    void starterItemInsertFailureRollsBackSignupAndAllowsRetry() {
        execute("ALTER TABLE item_instances ADD CONSTRAINT reject_new_item CHECK (false) NOT VALID");
        try {
            assertSignupWriteFailureRolledBack();
        } finally {
            execute("ALTER TABLE item_instances DROP CONSTRAINT reject_new_item");
        }
        post(csrf(), MediaType.APPLICATION_JSON, BODY).expectStatus().isCreated();
        assertThat(gold("SELECT outstanding_gold FROM gold_supply")).isEqualTo(1_000);
        assertStarterItemGrantedOnce();
    }

    /** INSERT SELECT가 0건을 쓰면 아이템을 지급하지 못한 가입으로 처리한다. */
    @Test
    void missingStarterItemDefinitionRollsBackSignup() {
        execute("DELETE FROM item_definitions WHERE code = 'STARTER_DAWNPATH_SWORD'");
        try {
            assertSignupWriteFailureRolledBack();
        } finally {
            execute("""
                    INSERT INTO item_definitions (code, name)
                    VALUES ('STARTER_DAWNPATH_SWORD', '새벽길 연습검')
                    """);
        }
    }

    @Test
    void lockTimeoutRollsBackAndAllowsRetry() {
        var session = csrf();
        var factory = Objects.requireNonNull(db.getConnectionFactory());
        var connection = Mono.from(factory.create()).block(WAIT);
        try {
            Mono.from(connection.beginTransaction()).block(WAIT);
            Mono.from(connection.createStatement(
                    "SELECT id FROM gold_supply WHERE id = 1 FOR UPDATE").execute())
                    .flatMap(result -> Mono.from(result.map((row, metadata) -> row.get(0))))
                    .block(WAIT);
            var blocked = post(session, MediaType.APPLICATION_JSON, BODY)
                    .expectHeader().valueEquals(HttpHeaders.RETRY_AFTER, "1");
            problem(blocked, 503, "MEMBER_SIGNUP_TEMPORARILY_UNAVAILABLE")
                    .jsonPath("$.retryable").isEqualTo(true);
            assertThat(count("members")).isZero();
            assertThat(count("member_credentials")).isZero();
        } finally {
            Mono.from(connection.rollbackTransaction()).block(WAIT);
            Mono.from(connection.close()).block(WAIT);
        }
        post(session, MediaType.APPLICATION_JSON, BODY).expectStatus().isCreated();
    }

    @Test
    void timeoutDuringCommitReturnsAnUnknownOutcomeWithoutRetrying() {
        execute("""
                CREATE FUNCTION delay_signup_commit() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    PERFORM pg_sleep(8);
                    RETURN NEW;
                END
                $$
                """);
        execute("""
                CREATE CONSTRAINT TRIGGER delay_signup_commit
                AFTER INSERT ON wallets DEFERRABLE INITIALLY DEFERRED
                FOR EACH ROW EXECUTE FUNCTION delay_signup_commit()
                """);
        try {
            var response = post(csrf(), MediaType.APPLICATION_JSON, BODY)
                    .expectHeader().doesNotExist(HttpHeaders.RETRY_AFTER);
            problem(response, 503, "MEMBER_SIGNUP_OUTCOME_UNKNOWN").jsonPath("$.retryable").isEqualTo(false);
        } finally {
            execute("DROP TRIGGER delay_signup_commit ON wallets");
            execute("DROP FUNCTION delay_signup_commit()");
        }
        assertThat(count("members")).isZero();
        assertThat(count("wallets")).isZero();
        assertThat(count("item_instances")).isZero();
        assertThat(gold("SELECT outstanding_gold FROM gold_supply")).isZero();
    }

    @Test
    void csrfRunsBeforeMediaAndBodyValidationAndRejectsAnotherSessionToken() {
        client.head().uri("/auth/csrf").exchange().expectStatus().isEqualTo(405);
        var noSession = client.post().uri("/members").contentType(MediaType.APPLICATION_JSON)
                .bodyValue(BODY).exchange().expectHeader().doesNotExist(HttpHeaders.SET_COOKIE);
        problem(noSession, 403, "AUTH_CSRF_INVALID");
        assertThat(sessionStore.getSessions()).isEmpty();
        var session = csrf();
        var other = csrf();
        problem(post(new Csrf(session.cookie(), session.header(), other.token()), MediaType.TEXT_PLAIN, "{"),
                403, "AUTH_CSRF_INVALID");
        problem(post(new Csrf(session.cookie(), session.header(), null), MediaType.APPLICATION_JSON, BODY),
                403, "AUTH_CSRF_INVALID");
        problem(post(session, MediaType.TEXT_PLAIN, "{"), 415, "MEMBER_UNSUPPORTED_MEDIA_TYPE");
        problem(post(session, MediaType.APPLICATION_JSON, " ".repeat(8 * 1024) + BODY),
                413, "MEMBER_REQUEST_TOO_LARGE");
        assertThat(count("members")).isZero();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "{\"loginId\":\"A!\",\"password\":\" spaces matter  \",\"displayName\":\"기사\"}|INVALID_FORMAT",
            "{\"loginId\":\"A\",\"password\":\" spaces matter  \",\"displayName\":\"기사\"}|OUT_OF_RANGE",
            "{\"loginId\":null,\"password\":\" spaces matter  \",\"displayName\":\"기사\"}|REQUIRED",
            "{\"loginId\":42,\"password\":\" spaces matter  \",\"displayName\":\"기사\"}|INVALID_STRING",
            "{\"loginId\":\"Knight_01\",\"loginId\":\"Knight_02\"}|MALFORMED_JSON",
            "{} {}|MALFORMED_JSON"
    })
    void returnsStableInputErrors(String body, String reason) {
        problem(post(csrf(), MediaType.APPLICATION_JSON, body), 400, "MEMBER_INVALID_REQUEST")
                .jsonPath("$.errors[0].code").isEqualTo(reason);
        assertThat(count("members")).isZero();
    }

    @Test
    void existingSessionWorksWhenAnonymousSessionStoreIsFull() {
        var existing = csrf();
        for (int count = 1; count < 4; count++) {
            csrf();
        }
        assertThat(sessionStore.getMaxSessions()).isEqualTo(4);
        assertThat(sessionStore.getSessions()).hasSize(4);
        var overflow = client.get().uri("/auth/csrf").exchange()
                .expectHeader().valueEquals(HttpHeaders.RETRY_AFTER, "5");
        problem(overflow, 503, "AUTH_CSRF_SESSION_CAPACITY").jsonPath("$.retryable").isEqualTo(true);

        client.get().uri("/auth/csrf").cookie("SESSION", existing.cookie()).exchange().expectStatus().isOk();
        post(existing, MediaType.APPLICATION_JSON, BODY).expectStatus().isCreated();
    }

    @Test
    void publicAuctionReadsRemainAvailableAndWritesRequireAuthentication() {
        client.get().uri("/auctions").exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.items").isArray();
        client.get().uri("/auctions/999").exchange().expectStatus().isNotFound().expectBody()
                .jsonPath("$.code").isEqualTo("AUCTION_NOT_FOUND");
        problem(client.post().uri("/auctions").contentType(MediaType.APPLICATION_JSON).bodyValue("{}").exchange(),
                401, "AUTH_REQUIRED");
        problem(client.post().uri("/auctions/1/bids").contentType(MediaType.APPLICATION_JSON).bodyValue("{}").exchange(),
                401, "AUTH_REQUIRED");
        problem(client.post().uri("/auctions/1/cancel").exchange(), 401, "AUTH_REQUIRED");
    }

    private Csrf csrf() {
        var response = client.get().uri("/auth/csrf").exchange().expectStatus().isOk()
                .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
                .expectBody(CsrfBody.class).returnResult();
        var cookie = Objects.requireNonNull(response.getResponseCookies().getFirst("SESSION"));
        var body = Objects.requireNonNull(response.getResponseBody());
        assertThat(cookie.isHttpOnly()).isTrue();
        assertThat(cookie.getSameSite()).isEqualTo("Lax");
        return new Csrf(cookie.getValue(), body.headerName(), body.token());
    }

    private WebTestClient.ResponseSpec post(Csrf session, MediaType type, String body) {
        var request = client.post().uri("/members").cookie("SESSION", session.cookie()).contentType(type);
        if (session.token() != null) {
            request.header(session.header(), session.token());
        }
        return request.bodyValue(body).exchange();
    }

    private int status(Csrf session, String body) {
        return post(session, MediaType.APPLICATION_JSON, body).expectBody().returnResult().getStatus().value();
    }

    private static WebTestClient.BodyContentSpec problem(WebTestClient.ResponseSpec response, int status, String code) {
        return response.expectStatus().isEqualTo(status).expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
                .expectBody().jsonPath("$.code").isEqualTo(code);
    }

    private void assertSignupWriteFailureRolledBack() {
        problem(post(csrf(), MediaType.APPLICATION_JSON, BODY), 500, "MEMBER_SIGNUP_FAILED");
        assertThat(count("members")).isZero();
        assertThat(count("member_credentials")).isZero();
        assertThat(count("wallets")).isZero();
        assertThat(count("item_instances")).isZero();
        assertThat(gold("SELECT outstanding_gold FROM gold_supply")).isZero();
    }

    private void assertStarterItemGrantedOnce() {
        assertThat(count("item_instances")).isEqualTo(1);
        assertThat(gold("""
                SELECT count(*) FROM item_instances i
                JOIN item_definitions d ON d.id = i.item_definition_id
                JOIN member_credentials c ON c.member_id = i.owner_member_id
                WHERE d.code = 'STARTER_DAWNPATH_SWORD' AND c.login_id = 'knight_01'
                """)).isEqualTo(1);
    }

    private void execute(String sql) {
        db.sql(sql).fetch().rowsUpdated().block(WAIT);
    }

    private long count(String table) {
        return gold("SELECT count(*) FROM " + table);
    }

    private long gold(String sql) {
        return db.sql(sql).map((row, metadata) -> row.get(0, Long.class)).one().block(WAIT);
    }

    private record Csrf(String cookie, String header, String token) {
    }

    private record CsrfBody(String headerName, String token) {
    }
}
