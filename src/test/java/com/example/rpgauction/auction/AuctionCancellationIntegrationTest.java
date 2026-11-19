package com.example.rpgauction.auction;

import static com.example.rpgauction.auction.CancellationResult.Code.*;
import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.flyway.autoconfigure.FlywayConnectionDetails;
import org.springframework.boot.r2dbc.autoconfigure.R2dbcConnectionDetails;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.transaction.ReactiveTransactionManager;
import org.springframework.transaction.reactive.TransactionalOperator;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import com.example.rpgauction.auction.CancellationResult.Cancelled;
import com.example.rpgauction.auction.CancellationResult.Failure;
import com.example.rpgauction.auction.RegistrationResult.Registered;
import com.example.rpgauction.bidding.BidResult;
import com.example.rpgauction.bidding.BidService;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
class AuctionCancellationIntegrationTest {

    private static final Duration WAIT = Duration.ofSeconds(10);
    private static final String ITEM_LOCK_QUERY = "SELECT id FROM item_instances WHERE id =%";
    private static final String CANCELLATION_AUCTION_LOCK_QUERY = "SELECT seller_id, item_id, status, finalized_at%";
    private static final String BID_AUCTION_LOCK_QUERY = "SELECT seller_id, starting_bid_gold, status,%";

    @Container
    @ServiceConnection(type = {R2dbcConnectionDetails.class, FlywayConnectionDetails.class})
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17");

    @Autowired
    private AuctionCancellationService service;

    @Autowired
    private AuctionRegistrationService registrations;

    @Autowired
    private BidService bids;

    @Autowired
    private DatabaseClient db;

    @Autowired
    private AuctionCancellationController controller;

    @Autowired
    private CancellationStore store;

    @Autowired
    private ReactiveTransactionManager transactionManager;

    /** DB의 최초 취소 시각이 두 HTTP 응답에서 동일하게 직렬화되는지 확인한다. */
    @Test
    void firstAndRepeatedHttpCancellationReturnTheSameOkBody() {
        Fixture fixture = registeredAuction();
        var client = AuctionCancellationControllerTest.authenticatedClient(controller, fixture.sellerId());
        String path = "/auctions/" + fixture.auctionId() + "/cancel";

        var first = client.post().uri(path).exchange().expectStatus().isOk()
                .expectHeader().contentTypeCompatibleWith(MediaType.APPLICATION_JSON)
                .expectBody()
                .jsonPath("$.auctionId").isEqualTo(Long.toString(fixture.auctionId()))
                .jsonPath("$.status").isEqualTo("CANCELLED")
                .returnResult();
        var cancelled = state(fixture.auctionId());
        var replay = client.post().uri(path).exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.cancelledAt").isEqualTo(cancelled.finalizedAt().toString())
                .returnResult();

        assertThat(replay.getResponseBody()).isEqualTo(first.getResponseBody());
        assertThat(state(fixture.auctionId())).isEqualTo(cancelled);
    }

    /** 실제 아이템 락 대기로 인해 발생한 503 응답과 보관 상태를 확인한다. */
    @Test
    void httpCancellationLockTimeoutIncludesRetryAfter() throws SQLException {
        Fixture fixture = registeredAuction();
        var client = AuctionCancellationControllerTest.authenticatedClient(controller, fixture.sellerId());
        String path = "/auctions/" + fixture.auctionId() + "/cancel";

        try (Connection blocker = lockItem(fixture.itemId())) {
            var response = client.post().uri(path).exchange();
            AuctionCancellationControllerTest.assertProblem(response, 503, AUCTION_CANCEL_LOCK_TIMEOUT)
                    .jsonPath("$.errors").doesNotHaveJsonPath();
            response.expectHeader().valueEquals(HttpHeaders.RETRY_AFTER, "1");
            assertThat(state(fixture.auctionId())).isEqualTo(new AuctionState("OPEN", null));
            blocker.rollback();
        }
        client.post().uri(path).exchange().expectStatus().isOk();
    }

    /** 취소가 시각과 함께 확정되고 Gold나 소유권 이동 없이 아이템을 다시 등록할 수 있는지 확인한다. */
    @Test
    void cancelsDuringGraceAndReleasesItemWithoutMovingOwnershipOrGold() {
        Fixture fixture = registeredAuction();
        Instant before = databaseTime().toInstant();
        var result = (Cancelled) cancel(fixture.sellerId(), fixture.auctionId());

        assertThat(result.auctionId()).isEqualTo(fixture.auctionId());
        assertThat(result.cancelledAt()).isBetween(before, databaseTime().toInstant());
        assertThat(state(fixture.auctionId())).isEqualTo(new AuctionState("CANCELLED", result.cancelledAt()));
        assertThat(db.sql("SELECT owner_member_id FROM item_instances WHERE id = :item")
                .bind("item", fixture.itemId()).map(row -> row.get(0, Long.class)).one().block(WAIT))
                .isEqualTo(fixture.sellerId());
        assertThat(db.sql("SELECT available_gold, reserved_gold FROM wallets WHERE member_id = :seller")
                .bind("seller", fixture.sellerId())
                .map(row -> new Balance(row.get(0, Long.class), row.get(1, Long.class))).one().block(WAIT))
                .isEqualTo(new Balance(1_000, 0));

        Registered replacement = register(fixture.sellerId(), fixture.itemId());
        assertThat(cancel(fixture.sellerId(), fixture.auctionId())).isEqualTo(result);
        assertThat(state(replacement.auctionId())).isEqualTo(new AuctionState("OPEN", null));
    }

    /** 입력·판매자 권한·마감과 유예 종료에 따른 정상 거절이 상태를 바꾸지 않는지 검증한다. */
    @Test
    void rejectsInvalidMissingForeignClosedAndExpiredAuctions() {
        Fixture fixture = registeredAuction();
        long otherMember = memberWithWallet();
        Fixture closed = registeredAuction();
        db.sql("UPDATE auctions SET status = 'CLOSED', finalized_at = clock_timestamp() WHERE id = :id")
                .bind("id", closed.auctionId()).then().block(WAIT);
        scheduleStart(fixture.auctionId(), -1_000);

        assertThat(cancel(fixture.sellerId(), 0)).isEqualTo(new Failure(AUCTION_CANCEL_INVALID_REQUEST));
        assertThat(cancel(fixture.sellerId(), Long.MAX_VALUE)).isEqualTo(new Failure(AUCTION_NOT_FOUND));
        assertThat(cancel(otherMember, fixture.auctionId())).isEqualTo(new Failure(AUCTION_CANCEL_FORBIDDEN));
        var closedState = state(closed.auctionId());
        assertThat(cancel(closed.sellerId(), closed.auctionId())).isEqualTo(new Failure(AUCTION_CANCEL_ALREADY_CLOSED));
        assertThat(cancel(fixture.sellerId(), fixture.auctionId())).isEqualTo(new Failure(AUCTION_CANCEL_WINDOW_EXPIRED));
        assertThat(state(fixture.auctionId())).isEqualTo(new AuctionState("OPEN", null));
        assertThat(state(closed.auctionId())).isEqualTo(closedState);
    }

    /** 유예가 끝난 뒤에도 최초 시각은 같은 판매자에게만 재생되는지 확인한다. */
    @Test
    void replaysCancellationAfterGraceOnlyForTheSeller() {
        Fixture fixture = registeredAuction();
        scheduleStart(fixture.auctionId(), -1_000);
        Instant cancelledAt = db.sql("""
                        UPDATE auctions SET status = 'CANCELLED', finalized_at = starts_at - INTERVAL '1 minute'
                        WHERE id = :id RETURNING finalized_at
                        """).bind("id", fixture.auctionId())
                .map(row -> row.get(0, OffsetDateTime.class).toInstant()).one().block(WAIT);

        assertThat(cancel(fixture.sellerId(), fixture.auctionId())).isEqualTo(
                new Cancelled(fixture.auctionId(), cancelledAt));
        assertThat(cancel(memberWithWallet(), fixture.auctionId())).isEqualTo(new Failure(AUCTION_CANCEL_FORBIDDEN));
    }

    /** 한 취소가 아이템을 기다리는 동안 두 번째 취소가 경매를 기다리도록 순서를 고정한다. */
    @Test
    void concurrentCancellationsCommitOneTimestampAndReplayIt() throws Exception {
        Fixture fixture = registeredAuction();
        try (Connection blocker = lockItem(fixture.itemId())) {
            var requests = Mono.zip(service.cancel(fixture.sellerId(), fixture.auctionId()),
                    service.cancel(fixture.sellerId(), fixture.auctionId())).toFuture();
            try {
                awaitBlocked(ITEM_LOCK_QUERY, backendPid(blocker));
                awaitBlocked(CANCELLATION_AUCTION_LOCK_QUERY, null);
                blocker.commit();
                var results = requests.get(WAIT.toMillis(), TimeUnit.MILLISECONDS);
                assertThat(results.getT1()).isInstanceOf(Cancelled.class).isEqualTo(results.getT2());
                assertThat(state(fixture.auctionId())).isEqualTo(
                        new AuctionState("CANCELLED", ((Cancelled) results.getT1()).cancelledAt()));
            } finally {
                requests.cancel(true);
            }
        }
    }

    /** 실제 아이템 락 대기를 관찰한 뒤 DB 기준으로 유예가 끝날 때까지 락을 보유한다. */
    @Test
    void graceExpiresWhileCancellationWaitsForItemLock() throws Exception {
        Fixture fixture = registeredAuction();
        try (Connection blocker = lockItem(fixture.itemId())) {
            OffsetDateTime startsAt = scheduleStart(fixture.auctionId(), 1_350);
            var request = service.cancel(fixture.sellerId(), fixture.auctionId()).toFuture();
            try {
                awaitBlocked(ITEM_LOCK_QUERY, backendPid(blocker));
                assertThat(databaseTime().toInstant()).isBefore(startsAt.toInstant());
                // DB 시각에 맞춰 기다려 앱과 DB의 시스템 시계 차이에 의존하지 않는다.
                db.sql("SELECT pg_sleep_until(:startsAt)").bind("startsAt", startsAt).then().block(WAIT);
                blocker.commit();
                assertThat(request.get(WAIT.toMillis(), TimeUnit.MILLISECONDS))
                        .isEqualTo(new Failure(AUCTION_CANCEL_WINDOW_EXPIRED));
            } finally {
                request.cancel(true);
            }
        }
        assertThat(state(fixture.auctionId())).isEqualTo(new AuctionState("OPEN", null));
    }

    /** 판정 시각이 starts_at과 일치하는 순간에는 취소 행 갱신이 일어나지 않는지 확인한다. */
    @Test
    void exactStartTimeDoesNotCancelAuction() {
        Fixture fixture = registeredAuction();
        OffsetDateTime startsAt = scheduleStart(fixture.auctionId(), 300_000);
        db.sql("CREATE SCHEMA cancellation_boundary_test").then().block(WAIT);
        try {
            db.sql("""
                    CREATE FUNCTION cancellation_boundary_test.clock_timestamp()
                    RETURNS timestamptz LANGUAGE SQL STABLE AS $$
                        SELECT current_setting('cancellation.boundary_time')::timestamptz
                    $$
                    """).then().block(WAIT);
            // 테스트 트랜잭션에서만 시계를 고정하고, 실제 저장소 SQL과 락 순서를 사용한다.
            Boolean updated = db.sql("""
                            SELECT set_config('search_path', 'cancellation_boundary_test,pg_catalog,public', true),
                                   set_config('cancellation.boundary_time', :startsAt, true)
                            """).bind("startsAt", startsAt.toString()).then()
                    .then(store.lockAuction(fixture.auctionId()))
                    .then(store.lockItem(fixture.itemId()))
                    .then(store.cancelBeforeStartsAt(fixture.auctionId()).hasElement())
                    .as(TransactionalOperator.create(transactionManager)::transactional)
                    .block(WAIT);
            assertThat(updated).isFalse();
            assertThat(state(fixture.auctionId())).isEqualTo(new AuctionState("OPEN", null));
        } finally {
            db.sql("DROP FUNCTION IF EXISTS cancellation_boundary_test.clock_timestamp()").then().block(WAIT);
            db.sql("DROP SCHEMA cancellation_boundary_test").then().block(WAIT);
        }
    }

    /** 취소가 경매 락을 먼저 잡으면 대기하던 입찰이 확정된 CANCELLED를 읽는지 확인한다. */
    @Test
    void waitingBidReadsTheCommittedCancellation() throws Exception {
        Fixture fixture = registeredAuction();
        long bidder = memberWithWallet();
        try (Connection blocker = lockItem(fixture.itemId())) {
            var cancellation = service.cancel(fixture.sellerId(), fixture.auctionId()).toFuture();
            try {
                awaitBlocked(ITEM_LOCK_QUERY, backendPid(blocker));
                var bid = bids.placeBid(bidder, fixture.auctionId(), UUID.randomUUID(), 500).toFuture();
                try {
                    awaitBlocked(BID_AUCTION_LOCK_QUERY, null);
                    blocker.commit();
                    assertThat(cancellation.get(WAIT.toMillis(), TimeUnit.MILLISECONDS)).isInstanceOf(Cancelled.class);
                    assertThat(bid.get(WAIT.toMillis(), TimeUnit.MILLISECONDS))
                            .isEqualTo(new BidResult.Failure(BidResult.Code.BID_AUCTION_CANCELLED));
                } finally {
                    bid.cancel(true);
                }
            } finally {
                cancellation.cancel(true);
            }
        }
    }

    /** 실제 순환 대기에서 취소가 한 번만 시도되고 롤백 뒤 같은 경매 ID를 다시 처리하는지 확인한다. */
    @Test
    void realDeadlockReturns503WithoutServerRetry() throws Exception {
        Fixture fixture = registeredAuction();
        var client = cancellationClient(fixture.sellerId());
        try (var probe = new CommitProbe(fixture.auctionId(), """
                PERFORM set_config('deadlock_timeout', '400ms', true);
                PERFORM pg_advisory_xact_lock(NEW.id);
                """); Connection competitor = openTransaction()) {
            holdAdvisoryLock(competitor, fixture.auctionId());
            int competitorPid = backendPid(competitor);
            var response = Mono.fromCallable(() -> postCancellation(client, fixture.auctionId()))
                    .subscribeOn(Schedulers.boundedElastic()).toFuture();
            try {
                String xid = awaitAdvisoryWait(competitorPid);
                // 취소 쪽은 경매 행을 잠근 채 advisory lock을 기다린다. 경쟁 연결이 경매 행을 요청해 교착을 완성한다.
                lockRow(competitor, "SELECT id FROM auctions WHERE id = ? FOR NO KEY UPDATE", fixture.auctionId());
                competitor.rollback();

                assertRetryableFailure(response.get(WAIT.toMillis(), TimeUnit.MILLISECONDS), AUCTION_CANCEL_DEADLOCK);
                String transactionState = db.sql("SELECT pg_xact_status(CAST(:xid AS xid8))")
                        .bind("xid", xid).map(row -> row.get(0, String.class)).one().block(WAIT);
                assertThat(transactionState).isEqualTo("aborted");
                assertThat(probe.attempts()).isEqualTo(1);
                assertThat(state(fixture.auctionId())).isEqualTo(new AuctionState("OPEN", null));

                postCancellation(client, fixture.auctionId()).expectStatus().isOk();
                assertThat(probe.attempts()).isEqualTo(2);
                assertThat(state(fixture.auctionId()).status()).isEqualTo("CANCELLED");
            } finally {
                response.cancel(true);
            }
        }
    }

    /** 커밋을 지연하면 약 5초에 응답하고 취소 변경이 롤백되는지 검증한다. */
    @Test
    void fiveSecondDeadlineIncludesCommitAndRollsBackCancellation() throws SQLException {
        Fixture fixture = registeredAuction();
        var client = cancellationClient(fixture.sellerId());
        try (var probe = new CommitProbe(fixture.auctionId(), "PERFORM pg_sleep(8);")) {
            long startedNanos = System.nanoTime();
            var response = postCancellation(client, fixture.auctionId());
            long elapsedMillis = Duration.ofNanos(System.nanoTime() - startedNanos).toMillis();

            assertRetryableFailure(response, AUCTION_CANCEL_PROCESSING_TIMEOUT);
            assertThat(elapsedMillis).isBetween(4_800L, 6_750L);
            assertThat(probe.attempts()).isEqualTo(1);
            assertThat(state(fixture.auctionId())).isEqualTo(new AuctionState("OPEN", null));

            // 첫 커밋만 지연하는 트리거를 둔 채 같은 경매에 재요청해 락 해제와 재처리를 확인한다.
            postCancellation(client, fixture.auctionId()).expectStatus().isOk();
            assertThat(probe.attempts()).isEqualTo(2);
            assertThat(state(fixture.auctionId()).status()).isEqualTo("CANCELLED");
        }
    }

    /** 앱의 5초 제한과 별도로 HTTP 테스트 클라이언트가 기다릴 수 있는 시간을 설정한다. */
    private WebTestClient cancellationClient(long sellerId) {
        return AuctionCancellationControllerTest.authenticatedClient(controller, sellerId)
                .mutate().responseTimeout(WAIT).build();
    }

    /** 본문 없이 같은 경매 ID에 취소를 요청한다. */
    private WebTestClient.ResponseSpec postCancellation(WebTestClient client, long auctionId) {
        return client.post().uri("/auctions/{auctionId}/cancel", auctionId).exchange();
    }

    /** 503 Problem Details와 Retry-After가 확정 계약을 따르는지 확인한다. */
    private void assertRetryableFailure(WebTestClient.ResponseSpec response, CancellationResult.Code code) {
        response.expectHeader().valueEquals(HttpHeaders.RETRY_AFTER, "1");
        AuctionCancellationControllerTest.assertProblem(response, 503, code)
                .jsonPath("$.errors").doesNotHaveJsonPath();
    }

    /** 취소 세션이 먼저 교착을 감지할 수 있도록 경쟁 연결의 감지를 늦춘다. */
    private void holdAdvisoryLock(Connection competitor, long auctionId) throws SQLException {
        try (var configure = competitor.createStatement();
                var lock = competitor.prepareStatement("SELECT pg_advisory_xact_lock(?)")) {
            configure.execute("SET LOCAL deadlock_timeout = '10s'");
            lock.setLong(1, auctionId);
            lock.setQueryTimeout(3);
            lock.execute();
        }
    }

    /** 실제 advisory lock 대기를 관찰하고 롤백을 확인할 취소 트랜잭션의 ID를 반환한다. */
    private String awaitAdvisoryWait(int competitorPid) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofMillis(1_300).toNanos();
        do {
            String xid = db.sql("""
                    SELECT backend_xid::text FROM pg_stat_activity
                    WHERE wait_event = 'advisory' AND :competitor = ANY(pg_blocking_pids(pid))
                    """).bind("competitor", competitorPid)
                    .map(row -> row.get(0, String.class)).one().block(WAIT);
            if (xid != null) {
                return xid;
            }
            Thread.sleep(10);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("Did not observe cancellation waiting for the competing advisory lock");
    }

    /** 지정한 경매의 최초 취소 커밋에만 교착 또는 지연을 주입한다. */
    private final class CommitProbe implements AutoCloseable {

        /** 테스트 트리거, 함수, 시도 횟수용 시퀀스를 함께 설치한다. */
        CommitProbe(long auctionId, String firstAttemptSql) throws SQLException {
            try (var connection = openTransaction(); var ddl = connection.createStatement()) {
                ddl.setQueryTimeout((int) WAIT.toSeconds());
                ddl.execute("CREATE SEQUENCE test_cancellation_attempts");
                ddl.execute("""
                        CREATE FUNCTION test_cancellation_commit() RETURNS trigger LANGUAGE plpgsql AS $$
                        BEGIN
                            IF nextval('test_cancellation_attempts') = 1 THEN
                                %s
                            END IF;
                            RETURN NEW;
                        END
                        $$
                        """.formatted(firstAttemptSql));
                ddl.execute("""
                        CREATE CONSTRAINT TRIGGER test_cancellation_commit AFTER UPDATE ON auctions
                        DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
                        WHEN (NEW.id = %d AND OLD.status = 'OPEN' AND NEW.status = 'CANCELLED')
                        EXECUTE FUNCTION test_cancellation_commit()
                        """.formatted(auctionId));
                connection.commit();
            }
        }

        /** 시퀀스는 롤백된 시도도 세므로 자동 재시도 여부를 검증할 수 있다. */
        long attempts() {
            return db.sql("SELECT CASE WHEN is_called THEN last_value ELSE 0 END FROM test_cancellation_attempts")
                    .map(row -> row.get(0, Long.class)).one().block(WAIT);
        }

        /** 설치했던 테스트 전용 DB 객체를 정리한다. */
        @Override
        public void close() throws SQLException {
            try (var connection = openTransaction(); var ddl = connection.createStatement()) {
                ddl.setQueryTimeout((int) WAIT.toSeconds());
                ddl.execute("DROP TRIGGER test_cancellation_commit ON auctions");
                ddl.execute("DROP FUNCTION test_cancellation_commit()");
                ddl.execute("DROP SEQUENCE test_cancellation_attempts");
                connection.commit();
            }
        }
    }

    /** 실제 서비스를 호출하고 제한 시간 안에 결과를 얻는다. */
    private CancellationResult cancel(long sellerId, long auctionId) {
        return service.cancel(sellerId, auctionId).block(WAIT);
    }

    /** 취소 결과 검증에 사용할 경매 상태와 확정 시각을 읽는다. */
    private AuctionState state(long auctionId) {
        return db.sql("SELECT status, finalized_at FROM auctions WHERE id = :id")
                .bind("id", auctionId)
                .map(row -> {
                    var finalizedAt = row.get("finalized_at", OffsetDateTime.class);
                    return new AuctionState(row.get("status", String.class),
                            finalizedAt == null ? null : finalizedAt.toInstant());
                }).one().block(WAIT);
    }

    /** 테스트 서비스 연결과 별개인 JDBC 트랜잭션에서 해당 아이템 락을 보유한다. */
    private Connection lockItem(long itemId) throws SQLException {
        Connection connection = openTransaction();
        try {
            lockRow(connection, "SELECT id FROM item_instances WHERE id = ? FOR NO KEY UPDATE", itemId);
            return connection;
        } catch (SQLException | RuntimeException | Error failure) {
            try {
                connection.close();
            } catch (SQLException closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
    }

    /** 서비스의 R2DBC 트랜잭션과 독립된 JDBC 트랜잭션을 연다. */
    private Connection openTransaction() throws SQLException {
        Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        connection.setAutoCommit(false);
        return connection;
    }

    /** 지정한 행 락을 획득할 때까지 제한된 시간 동안 기다린다. */
    private void lockRow(Connection connection, String sql, long id) throws SQLException {
        try (var statement = connection.prepareStatement(sql)) {
            statement.setLong(1, id);
            statement.setQueryTimeout(3);
            try (var result = statement.executeQuery()) {
                assertThat(result.next()).isTrue();
            }
        }
    }

    /** 관찰 쿼리에서 독립 JDBC 연결을 식별할 PostgreSQL 프로세스 ID를 읽는다. */
    private int backendPid(Connection connection) throws SQLException {
        try (var statement = connection.createStatement()) {
            statement.setQueryTimeout(3);
            try (var result = statement.executeQuery("SELECT pg_backend_pid()")) {
                assertThat(result.next()).isTrue();
                return result.getInt(1);
            }
        }
    }

    /** 관찰 연결에서 SQL 종류와 실제 차단 프로세스를 확인한다. */
    private void awaitBlocked(String queryPrefix, Integer blockerPid) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofMillis(1_300).toNanos();
        do {
            var query = db.sql("""
                    SELECT EXISTS (
                        SELECT 1 FROM pg_stat_activity
                        WHERE wait_event_type = 'Lock' AND query LIKE :prefix
                            AND cardinality(pg_blocking_pids(pid)) > 0
                            AND (:blocker IS NULL OR :blocker = ANY(pg_blocking_pids(pid)))
                    )
                    """).bind("prefix", queryPrefix);
            query = blockerPid == null ? query.bindNull("blocker", Integer.class) : query.bind("blocker", blockerPid);
            if (Boolean.TRUE.equals(query.map(row -> row.get(0, Boolean.class)).one().block(WAIT))) {
                return;
            }
            Thread.sleep(10);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("Did not observe a blocking PostgreSQL lock for query " + queryPrefix);
    }

    /** DB 시각을 기준으로 입찰 시작 시각을 옮기고 5분 유예 및 12시간 입찰 기간을 유지한다. */
    private OffsetDateTime scheduleStart(long auctionId, long offsetMillis) {
        return db.sql("""
                        WITH schedule AS MATERIALIZED (
                            SELECT clock_timestamp() + :offset * INTERVAL '1 millisecond' AS start_time
                        )
                        UPDATE auctions
                        SET listed_at = schedule.start_time - INTERVAL '5 minutes', starts_at = schedule.start_time,
                            ends_at = schedule.start_time + INTERVAL '12 hours'
                        FROM schedule WHERE id = :auctionId RETURNING starts_at
                        """).bind("offset", offsetMillis).bind("auctionId", auctionId)
                .map(row -> row.get(0, OffsetDateTime.class)).one().block(WAIT);
    }

    /** 테스트 판매자와 아이템을 생성하고 실제 등록 서비스로 유예 중인 경매를 연다. */
    private Fixture registeredAuction() {
        long seller = memberWithWallet();
        long item = db.sql("""
                        WITH definition AS (
                            INSERT INTO item_definitions (code, name) VALUES (:code, 'Sword') RETURNING id
                        )
                        INSERT INTO item_instances (item_definition_id, owner_member_id)
                        SELECT id, :seller FROM definition RETURNING id
                        """).bind("code", UUID.randomUUID().toString()).bind("seller", seller)
                .map(row -> row.get(0, Long.class)).one().block(WAIT);
        return new Fixture(seller, item, register(seller, item).auctionId());
    }

    /** 지정한 아이템에 새 등록 요청을 보낸다. */
    private Registered register(long sellerId, long itemId) {
        return (Registered) registrations.register(sellerId, itemId, 500, 12, UUID.randomUUID()).block(WAIT);
    }

    /** 1,000 Gold를 가진 회원을 생성하고 전체 공급량도 함께 늘린다. */
    private long memberWithWallet() {
        return db.sql("""
                        WITH member AS (
                            INSERT INTO members (display_name, created_at) VALUES ('member', CURRENT_TIMESTAMP) RETURNING id
                        ), funding AS (
                            UPDATE gold_supply SET outstanding_gold = outstanding_gold + 1000 WHERE id = 1 RETURNING id
                        )
                        INSERT INTO wallets (member_id, available_gold, reserved_gold)
                        SELECT member.id, 1000, 0 FROM member CROSS JOIN funding RETURNING member_id
                        """).map(row -> row.get(0, Long.class)).one().block(WAIT);
    }

    /** 경계 테스트의 비교 기준으로 실제 PostgreSQL 시각을 읽는다. */
    private OffsetDateTime databaseTime() {
        return db.sql("SELECT clock_timestamp()").map(row -> row.get(0, OffsetDateTime.class)).one().block(WAIT);
    }

    private record Fixture(long sellerId, long itemId, long auctionId) {
    }

    private record AuctionState(String status, Instant finalizedAt) {
    }

    private record Balance(long availableGold, long reservedGold) {
    }
}
