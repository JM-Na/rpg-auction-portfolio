package com.example.rpgauction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;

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
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17");

    @Autowired
    private DatabaseClient databaseClient;

    @Test
    void executesQueryAgainstPostgres() {
        StepVerifier.create(databaseClient.sql("SELECT 1 AS result")
                        .map(row -> row.get("result", Integer.class))
                        .one())
                .expectNext(1)
                .expectComplete()
                .verify(Duration.ofSeconds(10));
    }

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
