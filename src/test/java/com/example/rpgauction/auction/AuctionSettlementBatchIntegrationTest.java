package com.example.rpgauction.auction;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import io.r2dbc.pool.ConnectionPool;
import io.r2dbc.spi.ConnectionFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.flyway.autoconfigure.FlywayConnectionDetails;
import org.springframework.boot.r2dbc.autoconfigure.R2dbcConnectionDetails;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.transaction.ReactiveTransactionManager;
import org.springframework.transaction.reactive.TransactionalOperator;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import reactor.core.publisher.Mono;

// 타임아웃 후 연결이 반환되거나 폐기되지 않으면 후속 배치가 유일한 풀 슬롯을 얻지 못한다.
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.r2dbc.pool.initial-size=1", "spring.r2dbc.pool.max-size=1"
})
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class AuctionSettlementBatchIntegrationTest {

    private static final Duration WAIT = Duration.ofSeconds(15);

    @Container
    @ServiceConnection(type = {R2dbcConnectionDetails.class, FlywayConnectionDetails.class})
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17");

    @Autowired
    private DatabaseClient db;

    @Autowired
    private ConnectionFactory connectionFactory;

    @Autowired
    private SettlementBatchStore store;

    @Autowired
    private AuctionSettlementService settlement;

    @Autowired
    private ReactiveTransactionManager transactionManager;

    private AuctionSettlementBatch batch;
    private OffsetDateTime due;

    /** 각 테스트가 비어 있는 후보 목록과 독립된 순회 위치에서 시작한다. */
    @BeforeEach
    void startNewScan() {
        assertThat(connectionFactory).isInstanceOfSatisfying(ConnectionPool.class,
                pool -> assertThat(pool.getMetrics().orElseThrow().getMaxAllocatedSize()).isEqualTo(1));
        execute("UPDATE auctions SET current_bid_id = NULL WHERE current_bid_id IS NOT NULL");
        execute("DELETE FROM bids");
        execute("DELETE FROM auctions");
        batch = new AuctionSettlementBatch(store, settlement);
        due = store.databaseTime().block(WAIT).minusMinutes(1);
    }

    /** 실패한 선두 후보 뒤의 페이지를 비우고, 실패를 다음 전체 순회에서만 다시 처리한다. */
    @Test
    void repeatedlyFailedAuctionDoesNotBlockLaterPages(CapturedOutput output) {
        List<Long> tied = insertAuctions(22, due);
        long failing = insertAuctions(1, due.minusSeconds(1)).getFirst();
        long originalOwner = sellerOf(failing);
        long unexpectedOwner = sellerOf(tied.getFirst());
        setOwner(failing, unexpectedOwner);

        batch.runBatch().block(WAIT);
        assertThat(openIds()).containsExactlyElementsOf(List.of(tied.get(19), tied.get(20), tied.get(21), failing));
        assertThat(output.getAll()).contains("fetched=20 sold=0 unsold=19 skipped=0 failed=1", "stage=item_ownership",
                "Unexpected owner for auction item").containsPattern("oldestOverdueMs=[1-9][0-9]*");

        // 첫 페이지 이후 등록된 늦은 기한은 다음 전체 순회에서만 포함된다.
        long later = insertAuctions(1, store.databaseTime().block(WAIT)).getFirst();
        batch.runBatch().block(WAIT);
        assertThat(openIds()).containsExactly(failing, later);
        assertThat(output.getAll()).contains("fetched=3 sold=0 unsold=3 skipped=0 failed=0");
        assertThat(failureAttempts(output, failing)).isEqualTo(1);

        batch.runBatch().block(WAIT);
        assertThat(openIds()).containsExactly(failing);
        assertThat(failureAttempts(output, failing)).isEqualTo(2);

        setOwner(failing, originalOwner);
        batch.runBatch().block(WAIT);
        assertThat(openIds()).isEmpty();
        assertThat(output.getAll()).contains("fetched=1 sold=0 unsold=1 skipped=0 failed=0")
                .contains("oldestOverdueMs=0");
    }

    /** 후보 조회 자체가 실패한 경우에는 기준 시각과 마지막 시도 위치를 보존한다. */
    @Test
    void resumesAtSamePositionAndCutoffAfterCandidateQueryError(CapturedOutput output) {
        List<Long> tied = insertAuctions(21, due);
        batch.runBatch().block(WAIT);
        assertThat(openIds()).containsExactly(tied.getLast());

        execute("ALTER TABLE auctions RENAME COLUMN id TO fixture_id");
        try {
            batch.runBatch().block(WAIT);
            assertThat(output.getAll()).contains("Auction settlement candidate query failed");
        } finally {
            execute("ALTER TABLE auctions RENAME COLUMN fixture_id TO id");
        }

        long beforeCursor = insertAuctions(1, due.minusSeconds(1)).getFirst();
        long afterCutoff = insertAuctions(1, store.databaseTime().block(WAIT)).getFirst();
        batch.runBatch().block(WAIT);
        assertThat(openIds()).containsExactly(beforeCursor, afterCutoff);

        batch.runBatch().block(WAIT);
        assertThat(openIds()).isEmpty();
    }

    /** 앱 재시작처럼 새 배치 인스턴스를 만들면 이전 조회 위치 앞에 남은 후보도 다시 발견한다. */
    @Test
    void freshBatchInstanceFindsOverdueAuctionsLeftByPreviousScan() {
        List<Long> tied = insertAuctions(21, due);
        long failed = tied.getFirst();
        long seller = sellerOf(failed);
        long future = insertAuctions(1, due.plusHours(1)).getFirst();
        setOwner(failed, sellerOf(future));

        batch.runBatch().block(WAIT);
        assertThat(openIds()).containsExactly(failed, tied.getLast(), future);

        setOwner(failed, seller);
        var restartedBatch = new AuctionSettlementBatch(store, settlement);
        restartedBatch.runBatch().block(WAIT);

        assertThat(openIds()).containsExactly(future);
    }

    /** 실제 락 대기 초과를 WARN에 남기고 같은 배치에서 다음 후보로 이동한다. */
    @Test
    void logsLockTimeoutAndContinuesWithNextCandidate(CapturedOutput output) throws Exception {
        List<Long> auctions = insertAuctions(2, due);
        long blocked = auctions.getFirst();
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                var lock = connection.prepareStatement("SELECT id FROM auctions WHERE id = ? FOR NO KEY UPDATE")) {
            connection.setAutoCommit(false);
            lock.setQueryTimeout(3);
            lock.setLong(1, blocked);
            try (var rows = lock.executeQuery()) {
                assertThat(rows.next()).isTrue();
            }
            batch.runBatch().block(WAIT);
            assertThat(openIds()).containsExactly(blocked);
            assertThat(output.getAll()).contains("WARN", "auctionId=" + blocked + " endsAt=",
                    "reason=LOCK_TIMEOUT sqlState=55P03", "fetched=2 sold=0 unsold=1 skipped=0 failed=1");
            connection.rollback();
        }
        batch.runBatch().block(WAIT);
        assertThat(openIds()).isEmpty();
    }

    /** 두 PostgreSQL 연결의 순환 대기에서 정산이 롤백되고 다음 후보는 마감되는지 확인한다. */
    @Test
    void realDeadlockRollsBackAndContinuesWithoutAnImmediateRetry(CapturedOutput output) throws Exception {
        List<Long> auctions = insertAuctions(2, due);
        long deadlocked = auctions.getFirst();
        try (var competitor = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {
            competitor.setAutoCommit(false);
            int competitorPid;
            try (var statement = competitor.createStatement()) {
                statement.setQueryTimeout(4);
                // 정산 세션이 먼저 데드락을 감지하도록 경쟁 세션의 감지 시점을 늦춘다.
                statement.execute("SET LOCAL deadlock_timeout = '10s'");
                try (var rows = statement.executeQuery("SELECT pg_backend_pid()")) {
                    assertThat(rows.next()).isTrue();
                    competitorPid = rows.getInt(1);
                }
            }
            lockRow(competitor, "SELECT id FROM item_instances WHERE id = (SELECT item_id FROM auctions WHERE id = ?) FOR NO KEY UPDATE", deadlocked);
            var runningBatch = batch.runBatch().toFuture();
            try {
                String xid = awaitSettlementItemWait(competitorPid);
                lockRow(competitor, "SELECT id FROM auctions WHERE id = ? FOR NO KEY UPDATE", deadlocked);
                competitor.rollback();
                runningBatch.get(WAIT.toMillis(), TimeUnit.MILLISECONDS);

                String transactionState = db.sql("SELECT pg_xact_status(CAST(:xid AS xid8))")
                        .bind("xid", xid).map(row -> row.get(0, String.class)).one().block(WAIT);
                assertThat(transactionState).isEqualTo("aborted");
                assertThat(openIds()).containsExactly(deadlocked);
                assertThat(failureAttempts(output, deadlocked)).isEqualTo(1);
                assertThat(output.getAll()).contains("reason=DEADLOCK sqlState=40P01",
                        "fetched=2 sold=0 unsold=1 skipped=0 failed=1");
            } finally {
                runningBatch.cancel(true);
            }
        }
        batch.runBatch().block(WAIT);
        assertThat(openIds()).isEmpty();
    }

    /** 실제 후보 조회가 타임아웃되면 락 대기가 해제되고 스케줄러가 같은 페이지에서 재개한다. */
    @Test
    void schedulerResumesAtSamePositionFiveSecondsAfterCandidateTimeout(CapturedOutput output) throws Exception {
        var tied = insertAuctions(21, due);
        var started = new AtomicInteger();
        var firstEnded = new CompletableFuture<Long>();
        var secondStarted = new CompletableFuture<Long>();
        var secondEnded = new CompletableFuture<Void>();
        var observedBatch = new AuctionSettlementBatch(store, settlement) {
            /** 첫 호출로 커서를 준비하고, 이후 두 번의 스케줄 실행 시각을 기록한다. */
            @Override
            Mono<Void> runBatch() {
                Mono<Void> work = super.runBatch();
                return Mono.defer(() -> switch (started.incrementAndGet()) {
                    case 2 -> work.doOnSuccess(ignored -> firstEnded.complete(System.nanoTime()));
                    case 3 -> {
                        secondStarted.complete(System.nanoTime());
                        yield work.doOnSuccess(ignored -> secondEnded.complete(null));
                    }
                    default -> work;
                });
            }
        };

        observedBatch.runBatch().block(WAIT);
        assertThat(openIds()).containsExactly(tied.getLast());
        long beforeCursor = insertAuctions(1, due.minusSeconds(1)).getFirst();
        long afterCutoff = insertAuctions(1, store.databaseTime().block(WAIT)).getFirst();

        try (var schedulingContext = new AnnotationConfigApplicationContext();
                var blocker = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {
            lockAuctionReads(blocker);
            schedulingContext.registerBean(AuctionSettlementBatch.class, () -> observedBatch);
            schedulingContext.register(AuctionSettlementScheduler.class);
            schedulingContext.refresh();

            int waitingPid = awaitBlockedRead("SELECT id, ends_at FROM auctions%");
            long ended = firstEnded.get(WAIT.toMillis(), TimeUnit.MILLISECONDS);
            try {
                assertThat(output.getAll()).contains("candidate query timed out", "timeoutMs=5000",
                        "fetched=0 sold=0 unsold=0 skipped=0 failed=0")
                        .contains("oldestOverdueMs=unavailable candidateQuery=TIMEOUT lagQuery=SKIPPED");
                awaitReadReleased(waitingPid);
            } finally {
                blocker.rollback();
            }

            long next = secondStarted.get(WAIT.toMillis(), TimeUnit.MILLISECONDS);
            assertThat(Duration.ofNanos(next - ended).toMillis()).isBetween(5_000L, 7_000L);
            secondEnded.get(WAIT.toMillis(), TimeUnit.MILLISECONDS);
            assertThat(openIds()).containsExactly(beforeCursor, afterCutoff);
        }
    }

    /** 통계 SELECT가 타임아웃되어도 커밋된 낙찰과 집계가 유지되고 다음 배치에서 통계를 다시 읽는다. */
    @Test
    void lagTimeoutPreservesCommittedSaleAndNextBatchReportsZero(CapturedOutput output) throws Exception {
        long auctionId = insertAuctions(1, due).getFirst();
        long winnerId = addWinningBid(auctionId);
        var lagReached = new CompletableFuture<Void>();
        var startLag = new CompletableFuture<Void>();
        var observedStore = new SettlementBatchStore(db, transactionManager) {
            /** 낙찰 커밋이 끝난 뒤에만 테스트가 통계 SELECT 앞에 경쟁 락을 걸 수 있게 한다. */
            @Override
            Mono<Long> oldestOverdueMillis() {
                return Mono.defer(() -> {
                    lagReached.complete(null);
                    return Mono.fromFuture(startLag).then(super.oldestOverdueMillis());
                });
            }
        };
        var observedBatch = new AuctionSettlementBatch(observedStore, settlement);

        try (var blocker = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {
            var runningBatch = observedBatch.runBatch().toFuture();
            try {
                lagReached.get(WAIT.toMillis(), TimeUnit.MILLISECONDS);
                lockAuctionReads(blocker);
                startLag.complete(null);
                int waitingPid = awaitBlockedRead("WITH observed AS MATERIALIZED%");
                runningBatch.get(WAIT.toMillis(), TimeUnit.MILLISECONDS);
                assertThat(output.getAll()).contains("batch lag query timed out", "timeoutMs=2000",
                        "fetched=1 sold=1 unsold=0 skipped=0 failed=0",
                        "oldestOverdueMs=unavailable candidateQuery=OK lagQuery=TIMEOUT");
                awaitReadReleased(waitingPid);
            } finally {
                runningBatch.cancel(true);
            }
        }

        SaleState committed = saleState(auctionId);
        assertThat(committed.status()).isEqualTo("CLOSED");
        assertThat(committed.owner()).isEqualTo(winnerId);
        assertThat(committed.sellerAvailable()).isEqualTo(1_250);
        assertThat(committed.winnerReserved()).isZero();
        assertThat(committed.finalizedAt()).isNotNull();

        observedBatch.runBatch().block(WAIT);
        assertThat(saleState(auctionId)).isEqualTo(committed);
        assertThat(output.getAll()).contains("fetched=0 sold=0 unsold=0 skipped=0 failed=0",
                "oldestOverdueMs=0 candidateQuery=OK lagQuery=OK");
    }

    /** 정산 후보의 마감 전, 정확한 마감 시각, 밀리초 미만 및 일반 지연을 구분한다. */
    @Test
    void reportsPositiveLagAsSoonAsAnOpenAuctionIsDue() {
        OffsetDateTime endsAt = due.withNano(0);
        insertAuctions(1, endsAt);

        var transaction = TransactionalOperator.create(transactionManager);
        List<Long> lags = transaction.execute(status -> {
            // 같은 테스트 연결에서만 DB 시각을 고정한다. 롤백하면 스키마와 설정도 제거된다.
            status.setRollbackOnly();
            return db.sql("CREATE SCHEMA settlement_lag_test").then()
                    .then(db.sql("""
                            CREATE FUNCTION settlement_lag_test.clock_timestamp() RETURNS timestamptz
                            LANGUAGE sql STABLE AS $$
                                SELECT current_setting('settlement_lag_test.observed_at')::timestamptz
                            $$
                            """).then())
                    .then(db.sql("SET LOCAL search_path = settlement_lag_test, pg_catalog, public").then())
                    .thenMany(readLagAt(endsAt.minusNanos(1_000))
                            .concatWith(readLagAt(endsAt))
                            .concatWith(readLagAt(endsAt.plusNanos(500_000)))
                            .concatWith(readLagAt(endsAt.plusNanos(2_500_000))));
        }).collectList().block(WAIT);

        assertThat(lags).containsExactly(0L, 1L, 1L, 2L);
    }

    /** 현재 트랜잭션의 테스트 시각을 갱신하고 실제 지연 조회를 실행한다. */
    private Mono<Long> readLagAt(OffsetDateTime expectedDatabaseTime) {
        return db.sql("SELECT set_config('settlement_lag_test.observed_at', :time, true)")
                .bind("time", expectedDatabaseTime.toString())
                .then()
                .then(store.oldestOverdueMillis());
    }

    /** 테이블의 배타 락으로 일반 SELECT도 대기하게 한다. 테스트가 롤백할 때까지 락을 유지한다. */
    private void lockAuctionReads(Connection blocker) throws SQLException {
        blocker.setAutoCommit(false);
        try (var statement = blocker.createStatement()) {
            statement.setQueryTimeout(4);
            statement.execute("LOCK TABLE auctions IN ACCESS EXCLUSIVE MODE");
        }
    }

    /** 별도 연결에서 지정한 SELECT가 PostgreSQL 락을 실제로 기다리는지 확인한다. */
    private int awaitBlockedRead(String queryPattern) throws SQLException, InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(2).toNanos();
        try (var observer = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                var statement = observer.prepareStatement("""
                        SELECT pid FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND query LIKE ? LIMIT 1
                        """)) {
            statement.setQueryTimeout(2);
            statement.setString(1, queryPattern);
            do {
                try (var rows = statement.executeQuery()) {
                    if (rows.next()) {
                        return rows.getInt(1);
                    }
                }
                Thread.sleep(10);
            } while (System.nanoTime() < deadline);
        }
        throw new AssertionError("Did not observe the PostgreSQL read waiting for the table lock");
    }

    /** 경쟁 락이 유지된 동안에도 시간이 초과된 쿼리의 연결이 정리되는지 확인한다. */
    private void awaitReadReleased(int pid) throws SQLException, InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(2).toNanos();
        try (var observer = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                var statement = observer.prepareStatement("SELECT 1 FROM pg_stat_activity WHERE pid = ? AND state <> 'idle'")) {
            statement.setQueryTimeout(2);
            statement.setInt(1, pid);
            do {
                try (var rows = statement.executeQuery()) {
                    if (!rows.next()) {
                        return;
                    }
                }
                Thread.sleep(10);
            } while (System.nanoTime() < deadline);
        }
        throw new AssertionError("Timed-out PostgreSQL read was still active while the table lock was held");
    }

    /** 교착의 첫 번째 간선과 실제 정산 트랜잭션 ID를 독립 연결에서 확인한다. */
    private String awaitSettlementItemWait(int competitorPid) throws SQLException, InterruptedException {
        long deadline = System.nanoTime() + Duration.ofMillis(1_300).toNanos();
        try (var observer = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                var statement = observer.prepareStatement("""
                        SELECT backend_xid::text FROM pg_stat_activity
                        WHERE wait_event_type = 'Lock' AND query LIKE 'SELECT owner_member_id FROM item_instances%'
                          AND ? = ANY(pg_blocking_pids(pid))
                        """)) {
            statement.setQueryTimeout(2);
            statement.setInt(1, competitorPid);
            do {
                try (var rows = statement.executeQuery()) {
                    if (rows.next()) {
                        return rows.getString(1);
                    }
                }
                Thread.sleep(10);
            } while (System.nanoTime() < deadline);
        }
        throw new AssertionError("Did not observe the settlement transaction waiting on the competing item lock");
    }

    /** 경쟁 트랜잭션의 행 락 획득을 제한 시간 안에 완료한다. */
    private void lockRow(Connection connection, String sql, long id) throws SQLException {
        try (var statement = connection.prepareStatement(sql)) {
            statement.setQueryTimeout(4);
            statement.setLong(1, id);
            try (var rows = statement.executeQuery()) {
                assertThat(rows.next()).isTrue();
            }
        }
    }

    /** 일괄 삽입으로 예정 마감 시각이 같은 유찰 후보를 준비한다. 유찰에는 지갑이 필요 없다. */
    private List<Long> insertAuctions(int count, OffsetDateTime endsAt) {
        return db.sql("""
                        WITH seller AS (
                            INSERT INTO members (display_name, created_at)
                            VALUES ('seller', clock_timestamp()) RETURNING id
                        ), definition AS (
                            INSERT INTO item_definitions (code, name)
                            VALUES (gen_random_uuid()::text, 'Sword') RETURNING id
                        ), items AS (
                            INSERT INTO item_instances (item_definition_id, owner_member_id)
                            SELECT definition.id, seller.id FROM definition CROSS JOIN seller
                            CROSS JOIN generate_series(1, :count) RETURNING id, owner_member_id
                        ), schedule AS (
                            SELECT CAST(:endsAt AS timestamptz) AS at
                        ), inserted AS (
                            INSERT INTO auctions (seller_id, item_id, starting_bid_gold, status,
                                                  listed_at, starts_at, ends_at, registration_request_id)
                            SELECT owner_member_id, id, 1, 'OPEN', at - INTERVAL '12 hours 5 minutes',
                                   at - INTERVAL '12 hours', at, gen_random_uuid()
                            FROM items CROSS JOIN schedule RETURNING id
                        )
                        SELECT id FROM inserted ORDER BY id
                        """).bind("count", count).bind("endsAt", endsAt)
                .map(row -> row.get(0, Long.class)).all().collectList().block(WAIT);
    }

    /** 읽기 전용 쿼리로 아직 마감되지 않은 경매를 id 순서로 확인한다. */
    private List<Long> openIds() {
        return db.sql("SELECT id FROM auctions WHERE status = 'OPEN' ORDER BY id")
                .map(row -> row.get(0, Long.class)).all().collectList().block(WAIT);
    }

    /** 테스트 데이터가 처음 가리킨 판매자를 읽는다. */
    private long sellerOf(long auctionId) {
        return db.sql("SELECT seller_id FROM auctions WHERE id = :id").bind("id", auctionId)
                .map(row -> row.get(0, Long.class)).one().block(WAIT);
    }

    /** 후보에 최고 입찰을 추가하고 예약 Gold와 시스템 공급량을 함께 준비한다. */
    private long addWinningBid(long auctionId) {
        return db.sql("""
                        WITH winner AS (
                            INSERT INTO members (display_name, created_at)
                            VALUES ('winner', clock_timestamp()) RETURNING id
                        ), funding AS (
                            UPDATE gold_supply SET outstanding_gold = outstanding_gold + 2000 WHERE id = 1
                        ), budgets AS (
                            INSERT INTO wallets (member_id, available_gold, reserved_gold)
                            SELECT seller_id, 1000, 0 FROM auctions WHERE id = :auctionId
                            UNION ALL
                            SELECT id, 750, 250 FROM winner
                        ), bid AS (
                            INSERT INTO bids (auction_id, bidder_id, amount, accepted_at)
                            SELECT auctions.id, winner.id, 250, auctions.starts_at
                            FROM auctions CROSS JOIN winner WHERE auctions.id = :auctionId
                            RETURNING id, bidder_id, auction_id
                        )
                        UPDATE auctions SET current_bid_id = bid.id FROM bid WHERE auctions.id = bid.auction_id
                        RETURNING bid.bidder_id
                        """).bind("auctionId", auctionId)
                .map(row -> row.get(0, Long.class)).one().block(WAIT);
    }

    /** 지연 통계 실패 전후에 같은 낙찰 상태가 유지되는지 비교한다. */
    private SaleState saleState(long auctionId) {
        return db.sql("""
                        SELECT a.status, a.finalized_at, i.owner_member_id, seller.available_gold, winner.reserved_gold
                        FROM auctions a JOIN item_instances i ON i.id = a.item_id
                        JOIN bids b ON b.id = a.current_bid_id
                        JOIN wallets seller ON seller.member_id = a.seller_id
                        JOIN wallets winner ON winner.member_id = b.bidder_id
                        WHERE a.id = :auctionId
                        """).bind("auctionId", auctionId)
                .map(row -> new SaleState(row.get(0, String.class), row.get(1, OffsetDateTime.class),
                        row.get(2, Long.class), row.get(3, Long.class), row.get(4, Long.class)))
                .one().block(WAIT);
    }

    private record SaleState(String status, OffsetDateTime finalizedAt, long owner, long sellerAvailable,
                             long winnerReserved) {
    }

    /** 아이템 소유권을 바꿔 정산 불변식 위반을 만들거나 복구한다. */
    private void setOwner(long auctionId, long ownerId) {
        db.sql("""
                        UPDATE item_instances SET owner_member_id = :ownerId
                        WHERE id = (SELECT item_id FROM auctions WHERE id = :auctionId)
                        """).bind("ownerId", ownerId).bind("auctionId", auctionId).then().block(WAIT);
    }

    /** 해당 후보의 개별 실패 로그가 배치마다 몇 번 기록됐는지 센다. */
    private long failureAttempts(CapturedOutput output, long auctionId) {
        return output.getAll().lines()
                .filter(line -> line.contains("attempt failed") && line.contains("auctionId=" + auctionId + " "))
                .count();
    }

    /** 테스트 데이터 정리나 일시적인 스키마 변경이 끝날 때까지 기다린다. */
    private void execute(String statement) {
        db.sql(statement).then().block(WAIT);
    }
}
