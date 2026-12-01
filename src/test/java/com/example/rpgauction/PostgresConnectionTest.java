package com.example.rpgauction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;

import org.flywaydb.core.Flyway;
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
import reactor.test.StepVerifier;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class PostgresConnectionTest {

    private static final String INSERT_OPEN_AUCTION = """
            INSERT INTO auctions (seller_id, item_id, starting_bid_gold,
                                  status, listed_at, starts_at, ends_at)
            SELECT owner_member_id, id, 100, 'OPEN', CURRENT_TIMESTAMP,
                   CURRENT_TIMESTAMP + INTERVAL '5 minutes', CURRENT_TIMESTAMP + INTERVAL '1 hour'
            FROM item_instances
            """;

    @Container
    @ServiceConnection(type = {R2dbcConnectionDetails.class, FlywayConnectionDetails.class})
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17")
            .withEnv("POSTGRES_HOST_AUTH_METHOD", "scram-sha-256");

    @Autowired
    private DatabaseClient databaseClient;

    /** R2DBC에서 실제 PostgreSQL로 쿼리를 보내 결과를 확인한다. */
    @Test
    void executesQueryAgainstPostgres() {
        StepVerifier.create(databaseClient.sql("SELECT 1 AS result")
                        .map(row -> row.get("result", Integer.class))
                        .one())
                .expectNext(1)
                .expectComplete()
                .verify(Duration.ofSeconds(10));
    }

    /** Flyway가 R2DBC 연결과 같은 DB에 V1을 적용하고 초기 공급량을 생성했는지 확인한다. */
    @Test
    void appliesV1ToTheDatabaseUsedByR2dbc() {
        StepVerifier.create(databaseClient.sql("""
                        SELECT g.outstanding_gold
                        FROM gold_supply g
                        JOIN flyway_schema_history h ON h.version = '1' AND h.success
                        WHERE g.id = 1
                        """)
                        .map(row -> row.get("outstanding_gold", Long.class))
                        .one())
                .expectNext(0L)
                .expectComplete()
                .verify(Duration.ofSeconds(10));
    }

    /** 새 DB에서 V7 실행 이력과 R2DBC가 읽는 아이템 정의를 함께 확인한다. */
    @Test
    void appliesV7StarterItemDefinitionToNewDatabase() {
        StepVerifier.create(databaseClient.sql("""
                        SELECT d.name
                        FROM item_definitions d
                        JOIN flyway_schema_history h ON h.version = '7' AND h.success
                        WHERE d.code = 'STARTER_DAWNPATH_SWORD'
                        """).map(row -> row.get("name", String.class)).one())
                .expectNext("새벽길 연습검")
                .expectComplete()
                .verify(Duration.ofSeconds(10));
    }

    /** V6 시점에 이미 아이템을 가진 회원을 준비하고 V7 적용과 재실행 뒤 인벤토리를 확인한다. */
    @Test
    void upgradesV6WithoutGrantingItemsToExistingMembers() throws SQLException {
        String schema = "starter_upgrade";
        var configuration = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .schemas(schema);
        assertThat(configuration.target("6").load().migrate().migrationsExecuted).isEqualTo(6);

        try (var connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                var statement = connection.createStatement()) {
            connection.setSchema(schema);
            assertThat(statement.executeUpdate("""
                    WITH legacy_member AS (
                        INSERT INTO members (display_name, created_at) VALUES ('legacy', now()) RETURNING id
                    ), legacy_definition AS (
                        INSERT INTO item_definitions (code, name) VALUES ('legacy_sword', 'Legacy Sword') RETURNING id
                    )
                    INSERT INTO item_instances (item_definition_id, owner_member_id)
                    SELECT d.id, m.id FROM legacy_definition d CROSS JOIN legacy_member m
                    """)).isEqualTo(1);

            var v7 = configuration.target("7").load();
            assertThat(v7.migrate().migrationsExecuted).isEqualTo(1);
            assertThat(v7.migrate().migrationsExecuted).isZero();

            try (var definition = statement.executeQuery("""
                    SELECT name FROM item_definitions WHERE code = 'STARTER_DAWNPATH_SWORD'
                    """)) {
                assertThat(definition.next()).isTrue();
                assertThat(definition.getString(1)).isEqualTo("새벽길 연습검");
                assertThat(definition.next()).isFalse();
            }
            try (var inventory = statement.executeQuery("""
                    SELECT d.code FROM item_instances i JOIN item_definitions d ON d.id = i.item_definition_id
                    JOIN members m ON m.id = i.owner_member_id WHERE m.display_name = 'legacy'
                    """)) {
                assertThat(inventory.next()).isTrue();
                assertThat(inventory.getString(1)).isEqualTo("legacy_sword");
                assertThat(inventory.next()).isFalse();
            }
        }
    }

    /** 실제 V7 스키마에 기록된 거래를 보존하면서 V8의 강화·옵션 기본 상태를 읽는다. */
    @Test
    void upgradesV7WithoutChangingTradeData() throws SQLException {
        String schema = "item_spec_upgrade";
        var configuration = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .schemas(schema);
        assertThat(configuration.target("7").load().migrate().migrationsExecuted).isEqualTo(7);

        try (var connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                var statement = connection.createStatement()) {
            connection.setSchema(schema);
            insertLegacyTrades(statement);
            String baseline = legacyTradeState(statement);
            String historySql = """
                    SELECT jsonb_agg(to_jsonb(h) ORDER BY installed_rank)::text
                    FROM flyway_schema_history h WHERE version IN ('1', '2', '3', '4', '5', '6', '7')
                    """;
            String previousHistory = readText(statement, historySql);

            var v8 = configuration.target("8").load();
            assertThat(v8.migrate().migrationsExecuted).isEqualTo(1);
            assertThat(v8.migrate().migrationsExecuted).isZero();
            assertThat(readText(statement, historySql)).isEqualTo(previousHistory);
            assertThat(legacyTradeState(statement)).isEqualTo(baseline);

            try (var defaults = statement.executeQuery("""
                    SELECT (SELECT count(*) FROM item_instances WHERE enhancement_level = 0) AS base_items,
                           (SELECT count(*) FROM auctions WHERE item_enhancement_level = 0) AS base_auctions,
                           (SELECT count(*) FROM item_instance_options) AS item_options,
                           (SELECT count(*) FROM auction_item_options) AS auction_options
                    """)) {
                assertThat(defaults.next()).isTrue();
                assertThat(defaults.getLong("base_items")).isEqualTo(4);
                assertThat(defaults.getLong("base_auctions")).isEqualTo(4);
                assertThat(defaults.getLong("item_options")).isZero();
                assertThat(defaults.getLong("auction_options")).isZero();
            }
            assertThat(readText(statement, """
                    SELECT string_agg(code || ':' || display_name || ':' || unit, ',' ORDER BY code)
                    FROM item_option_definitions
                    """)).isEqualTo("ATTACK_POWER:공격력:POINTS,CRITICAL_RATE:치명타 확률:BASIS_POINTS");
        }
    }

    /** 빈 V7 스키마에 낙찰 이력, 예약 Gold가 있는 OPEN, 유찰과 취소를 준비한다. */
    private void insertLegacyTrades(Statement statement) throws SQLException {
        statement.executeUpdate("""
                INSERT INTO members (display_name, created_at) VALUES ('migration-seller', now()), ('migration-buyer', now())
                """);
        statement.executeUpdate("""
                INSERT INTO wallets (member_id, available_gold, reserved_gold)
                SELECT id, CASE WHEN display_name = 'migration-seller' THEN 1500 ELSE 300 END,
                           CASE WHEN display_name = 'migration-buyer' THEN 200 ELSE 0 END
                FROM members
                """);
        statement.executeUpdate("UPDATE gold_supply SET outstanding_gold = 2000 WHERE id = 1");
        assertThat(statement.executeUpdate("""
                INSERT INTO item_instances (item_definition_id, owner_member_id)
                SELECT d.id, m.id
                FROM (VALUES (1, 'migration-seller'), (2, 'migration-buyer'),
                             (3, 'migration-seller'), (4, 'migration-seller')) fixture(position, owner_name)
                JOIN members m ON m.display_name = fixture.owner_name
                CROSS JOIN item_definitions d WHERE d.code = 'STARTER_DAWNPATH_SWORD'
                ORDER BY fixture.position
                """)).isEqualTo(4);
        assertThat(statement.executeUpdate("""
                INSERT INTO auctions (seller_id, item_id, starting_bid_gold, status,
                                      listed_at, starts_at, ends_at, finalized_at, registration_request_id)
                SELECT seller.id, item.id, fixture.price, fixture.status, decision.starts_at - interval '5 minutes',
                       decision.starts_at, decision.starts_at + interval '12 hours',
                       CASE WHEN fixture.status <> 'OPEN' THEN now() END, gen_random_uuid()
                FROM (VALUES (1, 200, 'OPEN', -60), (2, 500, 'CLOSED', -780),
                             (3, 100, 'CLOSED', -780), (4, 100, 'CANCELLED', 1)) fixture(item_id, price, status, start_minute)
                JOIN item_instances item ON item.id = fixture.item_id
                CROSS JOIN LATERAL (SELECT now() + fixture.start_minute * interval '1 minute' AS starts_at) decision
                CROSS JOIN members seller WHERE seller.display_name = 'migration-seller'
                """)).isEqualTo(4);
        assertThat(statement.executeUpdate("""
                INSERT INTO bids (auction_id, bidder_id, amount, accepted_at)
                SELECT a.id, buyer.id, a.starting_bid_gold, a.starts_at + interval '1 minute'
                FROM auctions a CROSS JOIN members buyer
                WHERE buyer.display_name = 'migration-buyer' AND a.item_id IN (1, 2)
                """)).isEqualTo(2);
        statement.executeUpdate("UPDATE auctions a SET current_bid_id = b.id FROM bids b WHERE b.auction_id = a.id");
        statement.executeUpdate("""
                INSERT INTO bid_requests (member_id, auction_id, request_id, requested_amount, outcome, bid_id)
                SELECT bidder_id, auction_id, gen_random_uuid(), amount, 'ACCEPTED', id FROM bids
                """);
    }

    /** 새 컬럼을 제외한 기존 행의 값과 연관 관계를 한 스냅샷으로 비교한다. */
    private String legacyTradeState(Statement statement) throws SQLException {
        return readText(statement, """
                SELECT jsonb_build_object(
                    'members', (SELECT jsonb_agg(to_jsonb(m) ORDER BY id) FROM members m),
                    'definitions', (SELECT jsonb_agg(to_jsonb(d) ORDER BY id) FROM item_definitions d),
                    'wallets', (SELECT jsonb_agg(to_jsonb(w) ORDER BY member_id) FROM wallets w),
                    'supply', (SELECT outstanding_gold FROM gold_supply WHERE id = 1),
                    'items', (SELECT jsonb_agg(to_jsonb(i) - 'enhancement_level' ORDER BY id) FROM item_instances i),
                    'auctions', (SELECT jsonb_agg(to_jsonb(a) - 'item_enhancement_level' ORDER BY id) FROM auctions a),
                    'bids', (SELECT jsonb_agg(to_jsonb(b) ORDER BY id) FROM bids b),
                    'requests', (SELECT jsonb_agg(to_jsonb(r) ORDER BY member_id, auction_id, request_id) FROM bid_requests r)
                )::text
                """);
    }

    private String readText(Statement statement, String sql) throws SQLException {
        try (var result = statement.executeQuery(sql)) {
            assertThat(result.next()).isTrue();
            return result.getString(1);
        }
    }

    /** 강화·옵션 경계와 두 옵션 테이블의 참조·중복 제약을 실제 PostgreSQL에서 확인한다. */
    @Test
    void enforcesEnhancementAndOptionConstraints() throws SQLException {
        try (var connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                var statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            try {
                insertOpenAuctionFixture(statement);
                for (String update : new String[] {
                        "UPDATE item_instances SET enhancement_level = ",
                        "UPDATE auctions SET item_enhancement_level = " }) {
                    assertThat(statement.executeUpdate(update + "0")).isEqualTo(1);
                    assertThat(statement.executeUpdate(update + "15")).isEqualTo(1);
                    assertSqlState(statement, update + "-1", "23514");
                    assertSqlState(statement, update + "16", "23514");
                }

                for (String insert : new String[] {
                        "INSERT INTO item_instance_options SELECT id, '%s', %d FROM item_instances",
                        "INSERT INTO auction_item_options SELECT id, '%s', %d FROM auctions" }) {
                    assertSqlState(statement, insert.formatted("ATTACK_POWER", 0), "23514");
                    assertSqlState(statement, insert.formatted("CRITICAL_RATE", 10001), "23514");
                    assertSqlState(statement, insert.formatted("UNKNOWN", 1), "23503");
                    assertThat(statement.executeUpdate(insert.formatted("ATTACK_POWER", 1))).isEqualTo(1);
                    assertThat(statement.executeUpdate(insert.formatted("CRITICAL_RATE", 10000))).isEqualTo(1);
                    assertSqlState(statement, insert.formatted("ATTACK_POWER", 2), "23505");
                }
                assertSqlState(statement, "INSERT INTO item_instance_options VALUES (0, 'ATTACK_POWER', 1)", "23503");
                assertSqlState(statement, "INSERT INTO auction_item_options VALUES (0, 'ATTACK_POWER', 1)", "23503");
            } finally {
                connection.rollback();
            }
        }
    }

    /** 중복 OPEN 경매, finalized_at 없는 CLOSED 경매, 다른 회원의 입찰을 참조하는 요청이 거절되는지 확인한다. */
    @Test
    void rejectsDuplicateOpenAuctionsAndInvalidBidReferences() throws SQLException {
        try (var connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                var statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            try {
                insertOpenAuctionFixture(statement);
                assertSqlState(statement, INSERT_OPEN_AUCTION, "23505");
                assertSqlState(statement, "UPDATE auctions SET status = 'CLOSED'", "23514");

                assertThat(statement.executeUpdate("""
                        INSERT INTO bids (auction_id, bidder_id, amount, accepted_at)
                        SELECT a.id, m.id, 100, CURRENT_TIMESTAMP
                        FROM auctions a CROSS JOIN members m WHERE m.display_name = 'bidder'
                        """)).isEqualTo(1);
                assertSqlState(statement, """
                        INSERT INTO bid_requests (member_id, auction_id, request_id, requested_amount, outcome, bid_id)
                        SELECT a.seller_id, a.id, gen_random_uuid(), b.amount, 'ACCEPTED', b.id
                        FROM auctions a JOIN bids b ON b.auction_id = a.id
                        """, "23503");
            } finally {
                connection.rollback();
            }
        }
    }

    /** 동일한 회원·경매·요청 조합은 중복을 거부하고, 회원이 다르면 같은 요청 UUID를 허용하는지 확인한다. */
    @Test
    void rejectsDuplicateBidRequestForTheSameMemberAndAuction() throws SQLException {
        try (var connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                var statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            try {
                insertOpenAuctionFixture(statement);
                String insertRequest = """
                        INSERT INTO bid_requests (member_id, auction_id, request_id, requested_amount, outcome)
                        SELECT m.id, a.id, '9de44773-960f-4dc9-86ea-ed75d35d7efc'::uuid, 100, 'INSUFFICIENT_GOLD'
                        FROM auctions a CROSS JOIN members m WHERE m.display_name = '%s'
                        """;
                String bidderRequest = insertRequest.formatted("bidder");
                assertThat(statement.executeUpdate(bidderRequest)).isEqualTo(1);
                assertSqlState(statement, bidderRequest, "23505");
                assertThat(statement.executeUpdate(insertRequest.formatted("seller"))).isEqualTo(1);
            } finally {
                connection.rollback();
            }
        }
    }

    /** 제약 조건 테스트에 사용할 판매자, 입찰자, 아이템, OPEN 경매를 준비한다. */
    private void insertOpenAuctionFixture(Statement statement) throws SQLException {
        statement.executeUpdate("""
                INSERT INTO members (display_name, created_at)
                VALUES ('seller', CURRENT_TIMESTAMP), ('bidder', CURRENT_TIMESTAMP)
                """);
        statement.executeUpdate("""
                INSERT INTO item_definitions (code, name) VALUES ('sword', 'Sword')
                """);
        statement.executeUpdate("""
                INSERT INTO item_instances (item_definition_id, owner_member_id)
                SELECT d.id, m.id FROM item_definitions d CROSS JOIN members m
                WHERE d.code = 'sword' AND m.display_name = 'seller'
                """);
        assertThat(statement.executeUpdate(INSERT_OPEN_AUCTION)).isEqualTo(1);
    }

    /** 실패한 SQL을 savepoint까지 되돌려 SQLSTATE 확인 후에도 같은 테스트 트랜잭션을 계속 사용한다. */
    private void assertSqlState(Statement statement, String sql, String expected) throws SQLException {
        var connection = statement.getConnection();
        var savepoint = connection.setSavepoint();
        try {
            assertThatThrownBy(() -> statement.executeUpdate(sql))
                    .isInstanceOfSatisfying(SQLException.class,
                            error -> assertThat(error.getSQLState()).isEqualTo(expected));
        } finally {
            connection.rollback(savepoint);
            connection.releaseSavepoint(savepoint);
        }
    }
}
