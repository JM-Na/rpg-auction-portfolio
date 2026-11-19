package com.example.rpgauction.auction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.flyway.autoconfigure.FlywayConnectionDetails;
import org.springframework.boot.r2dbc.autoconfigure.R2dbcConnectionDetails;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.transaction.ReactiveTransactionManager;
import org.springframework.transaction.reactive.TransactionalOperator;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import reactor.core.publisher.Mono;

import com.example.rpgauction.auction.RegistrationResult.Registered;
import com.example.rpgauction.auction.SettlementResult.Failed;
import com.example.rpgauction.auction.SettlementResult.FailureReason;
import com.example.rpgauction.auction.SettlementResult.SkipReason;
import com.example.rpgauction.auction.SettlementResult.Skipped;
import com.example.rpgauction.auction.SettlementResult.Sold;
import com.example.rpgauction.auction.SettlementResult.Unsold;
import com.example.rpgauction.bidding.BidResult;
import com.example.rpgauction.bidding.BidResult.Accepted;
import com.example.rpgauction.bidding.BidService;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
class AuctionSettlementIntegrationTest {

    private static final Duration WAIT = Duration.ofSeconds(10);

    @Container
    @ServiceConnection(type = {R2dbcConnectionDetails.class, FlywayConnectionDetails.class})
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17");

    @Autowired
    private AuctionSettlementService service;

    @Autowired
    private AuctionRegistrationService registrations;

    @Autowired
    private AuctionCancellationService cancellations;

    @Autowired
    private BidService bids;

    @Autowired
    private SettlementStore store;

    @Autowired
    private ReactiveTransactionManager transactionManager;

    @Autowired
    private DatabaseClient db;

    /** 낙찰 대금만 정산하고 남은 예약·최고 입찰 이력·전체 Gold가 유지되는지 확인한다. */
    @Test
    void settlesWinningBidAndAllowsWinnerToRelist() {
        Sale sale = auctionWithBid();
        Fixture other = listedAuction();
        moveEndsAt(other.auctionId(), 60);
        assertThat(bids.placeBid(sale.winnerId(), other.auctionId(), UUID.randomUUID(), 400).block(WAIT))
                .isInstanceOf(Accepted.class);
        long outstanding = outstandingGold();
        long balanceTotal = totalWalletGold();
        moveEndsAt(sale.auctionId(), -1);

        var sold = (Sold) service.settle(sale.auctionId()).block(WAIT);

        assertThat(sold.winnerId()).isEqualTo(sale.winnerId());
        assertThat(sold.amount()).isEqualTo(500);
        assertThat(auctionState(sale.auctionId())).isEqualTo(new AuctionState("CLOSED", sale.bidId(), sold.finalizedAt()));
        assertThat(balance(sale.sellerId())).isEqualTo(new Balance(1_500, 0));
        assertThat(balance(sale.winnerId())).isEqualTo(new Balance(100, 400));
        assertThat(ownerOf(sale.itemId())).isEqualTo(sale.winnerId());
        assertThat(number(db.sql("SELECT count(*) FROM bids WHERE id = :id").bind("id", sale.bidId()))).isEqualTo(1);
        assertThat(outstandingGold()).isEqualTo(outstanding);
        assertThat(totalWalletGold()).isEqualTo(balanceTotal);
        assertThat(register(sale.winnerId(), sale.itemId()).auctionId()).isNotEqualTo(sale.auctionId());
    }

    /** 유찰은 소유권과 Gold를 유지한 채 보관을 해제해야 한다. */
    @Test
    void closesUnsoldAuctionAndAllowsSellerToRelist() {
        Fixture fixture = listedAuction();
        moveEndsAt(fixture.auctionId(), -1);

        var unsold = (Unsold) service.settle(fixture.auctionId()).block(WAIT);

        assertThat(auctionState(fixture.auctionId())).isEqualTo(new AuctionState("CLOSED", null, unsold.finalizedAt()));
        assertThat(balance(fixture.sellerId())).isEqualTo(new Balance(1_000, 0));
        assertThat(ownerOf(fixture.itemId())).isEqualTo(fixture.sellerId());
        assertThat(register(fixture.sellerId(), fixture.itemId()).auctionId()).isNotEqualTo(fixture.auctionId());
    }

    /** 마감 전과 취소된 경매는 기존 상태와 확정 시각을 보존한다. */
    @Test
    void skipsUpcomingCancelledAndMissingAuctions() {
        Fixture future = listedAuction();
        Fixture cancelled = listedAuction();
        cancellations.cancel(cancelled.sellerId(), cancelled.auctionId()).block(WAIT);
        var cancelledState = auctionState(cancelled.auctionId());

        assertThat(service.settle(future.auctionId()).block(WAIT)).isEqualTo(new Skipped(SkipReason.NOT_DUE));
        assertThat(service.settle(cancelled.auctionId()).block(WAIT)).isEqualTo(new Skipped(SkipReason.CANCELLED));
        assertThat(service.settle(Long.MAX_VALUE).block(WAIT)).isEqualTo(new Skipped(SkipReason.NOT_FOUND));
        assertThat(auctionState(future.auctionId())).isEqualTo(new AuctionState("OPEN", null, null));
        assertThat(auctionState(cancelled.auctionId())).isEqualTo(cancelledState);
    }

    /** 실제 마감 조회를 고정된 DB 시각에서 실행해 1µs 전과 정확한 경계를 구분한다. */
    @Test
    void becomesDueAtTheExactEndTime() {
        Fixture fixture = listedAuction();
        db.sql("CREATE SCHEMA settlement_boundary_test").then().block(WAIT);
        try {
            db.sql("""
                    CREATE FUNCTION settlement_boundary_test.clock_timestamp()
                    RETURNS timestamptz LANGUAGE SQL STABLE AS $$
                        SELECT current_setting('settlement.boundary_time')::timestamptz
                    $$
                    """).then().block(WAIT);
            var tx = TransactionalOperator.create(transactionManager);
            assertThat(dueAt(fixture.auctionId(), fixture.endsAt().minusNanos(1_000), tx)).isFalse();
            assertThat(dueAt(fixture.auctionId(), fixture.endsAt(), tx)).isTrue();
        } finally {
            db.sql("DROP FUNCTION IF EXISTS settlement_boundary_test.clock_timestamp()").then().block(WAIT);
            db.sql("DROP SCHEMA settlement_boundary_test").then().block(WAIT);
        }
    }

    /** 실제 락 대기를 관찰한 동시 마감 두 건 중 하나만 Gold와 아이템을 이전한다. */
    @Test
    void concurrentAndRepeatedSettlementOnlyApplyTheSaleOnce() throws Exception {
        Sale sale = auctionWithBid();
        moveEndsAt(sale.auctionId(), -1);
        try (var blocker = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                var hold = blocker.prepareStatement("SELECT id FROM item_instances WHERE id = ? FOR NO KEY UPDATE")) {
            blocker.setAutoCommit(false);
            hold.setLong(1, sale.itemId());
            hold.setQueryTimeout(3);
            try (var rows = hold.executeQuery()) {
                assertThat(rows.next()).isTrue();
            }
            var requests = Mono.zip(service.settle(sale.auctionId()), service.settle(sale.auctionId())).toFuture();
            try {
                awaitBlocked("SELECT owner_member_id FROM item_instances%");
                awaitBlocked("SELECT seller_id, item_id, status, ends_at, current_bid_id%");
                blocker.commit();
                var outcomes = requests.get(WAIT.toMillis(), TimeUnit.MILLISECONDS).toList();
                assertThat(outcomes).contains(new Skipped(SkipReason.ALREADY_CLOSED));
                assertThat(outcomes).filteredOn(Sold.class::isInstance).hasSize(1);
            } finally {
                requests.cancel(true);
            }
        }
        var committed = auctionState(sale.auctionId());
        assertThat(service.settle(sale.auctionId()).block(WAIT)).isEqualTo(new Skipped(SkipReason.ALREADY_CLOSED));
        assertThat(auctionState(sale.auctionId())).isEqualTo(committed);
        assertThat(balance(sale.sellerId())).isEqualTo(new Balance(1_500, 0));
        assertThat(balance(sale.winnerId())).isEqualTo(new Balance(500, 0));
        assertThat(ownerOf(sale.itemId())).isEqualTo(sale.winnerId());
    }

    /** 최종 상태 갱신을 실패시켰을 때 앞선 모든 정산 변경이 롤백되는지 확인한다. */
    @Test
    void rollsBackGoldAndItemWhenClosingFailsAndAllowsAnotherAttempt() {
        Sale sale = auctionWithBid();
        moveEndsAt(sale.auctionId(), -1);
        long outstanding = outstandingGold();
        db.sql("""
                ALTER TABLE auctions ADD CONSTRAINT fail_test_settlement
                CHECK (id <> %d OR status <> 'CLOSED')
                """.formatted(sale.auctionId())).then().block(WAIT);
        try {
            assertThatThrownBy(() -> service.settle(sale.auctionId()).block(WAIT))
                    .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("fail_test_settlement");
            assertThat(auctionState(sale.auctionId())).isEqualTo(new AuctionState("OPEN", sale.bidId(), null));
            assertThat(balance(sale.sellerId())).isEqualTo(new Balance(1_000, 0));
            assertThat(balance(sale.winnerId())).isEqualTo(new Balance(500, 500));
            assertThat(ownerOf(sale.itemId())).isEqualTo(sale.sellerId());
            assertThat(outstandingGold()).isEqualTo(outstanding);
        } finally {
            db.sql("ALTER TABLE auctions DROP CONSTRAINT fail_test_settlement").then().block(WAIT);
        }
        assertThat(service.settle(sale.auctionId()).block(WAIT)).isInstanceOf(Sold.class);
        assertThat(balance(sale.sellerId())).isEqualTo(new Balance(1_500, 0));
    }

    /** 커밋 중에도 전체 처리 제한이 적용되고 낙찰 변경이 모두 롤백되는지 확인한다. */
    @Test
    void fiveSecondDeadlineIncludesCommitAndRollsBackEntireSale() throws Exception {
        Sale sale = auctionWithBid();
        moveEndsAt(sale.auctionId(), -1);
        try (var probe = new CommitProbe("auctions", "UPDATE",
                "NEW.id = %d AND OLD.status = 'OPEN' AND NEW.status = 'CLOSED'".formatted(sale.auctionId()),
                "IF nextval('test_settlement_commit_attempts') = 1 THEN PERFORM pg_sleep(8); END IF;")) {
            long started = System.nanoTime();
            assertThat(service.settle(sale.auctionId()).block(WAIT))
                    .isInstanceOfSatisfying(Failed.class, failed -> assertThat(failed.reason())
                            .isEqualTo(FailureReason.PROCESSING_TIMEOUT));
            assertThat(Duration.ofNanos(System.nanoTime() - started).toMillis()).isBetween(4_800L, 6_750L);
            assertThat(number(db.sql("SELECT last_value FROM test_settlement_commit_attempts"))).isEqualTo(1);
            assertThat(auctionState(sale.auctionId())).isEqualTo(new AuctionState("OPEN", sale.bidId(), null));
            assertThat(balance(sale.sellerId())).isEqualTo(new Balance(1_000, 0));
            assertThat(balance(sale.winnerId())).isEqualTo(new Balance(500, 500));
            assertThat(ownerOf(sale.itemId())).isEqualTo(sale.sellerId());

            assertThat(service.settle(sale.auctionId()).block(WAIT)).isInstanceOf(Sold.class);
            assertThat(number(db.sql("SELECT last_value FROM test_settlement_commit_attempts"))).isEqualTo(2);
            assertThat(balance(sale.sellerId())).isEqualTo(new Balance(1_500, 0));
            assertThat(balance(sale.winnerId())).isEqualTo(new Balance(500, 0));
            assertThat(ownerOf(sale.itemId())).isEqualTo(sale.winnerId());
        }
    }

    /** 마감이 경매 락을 먼저 잡으면 대기하던 입찰이 커밋된 마감을 보고 거절된다. */
    @Test
    void waitingBidIsRejectedWhenSettlementLocksAuctionFirst() throws Exception {
        Fixture fixture = listedAuction();
        long bidder = memberWithWallet();
        UUID requestId = UUID.randomUUID();
        moveEndsAt(fixture.auctionId(), -1);
        try (var blocker = openTransaction()) {
            lock(blocker, "SELECT id FROM item_instances WHERE id = ? FOR NO KEY UPDATE", fixture.itemId());
            var closing = service.settle(fixture.auctionId()).toFuture();
            try {
                awaitBlocked("SELECT owner_member_id FROM item_instances%");
                var bidding = bids.placeBid(bidder, fixture.auctionId(), requestId, 500).toFuture();
                try {
                    awaitBlocked("SELECT seller_id, starting_bid_gold, status, starts_at, ends_at, current_bid_id%");
                    blocker.commit();
                    assertThat(closing.get(WAIT.toMillis(), TimeUnit.MILLISECONDS)).isInstanceOf(Unsold.class);
                    assertThat(bidding.get(WAIT.toMillis(), TimeUnit.MILLISECONDS))
                            .isEqualTo(new BidResult.Failure(BidResult.Code.BID_AUCTION_ENDED));
                    assertRejectedBid(fixture, bidder, requestId);
                } finally {
                    bidding.cancel(true);
                }
            } finally {
                closing.cancel(true);
            }
        }
    }

    /** 기한 전에 판정된 입찰의 커밋을 기다린 마감은 그 입찰을 낙찰로 정산한다. */
    @Test
    void settlementUsesWinningBidThatWasDecidedBeforeEndAndCommittedAfterEnd() throws Exception {
        Fixture fixture = listedAuction();
        long bidder = memberWithWallet();
        UUID requestId = UUID.randomUUID();
        try (var probe = new CommitProbe("bid_requests", "INSERT", "NEW.request_id = '%s'::uuid".formatted(requestId),
                "PERFORM pg_advisory_xact_lock(NEW.auction_id);"); var blocker = openTransaction()) {
            lock(blocker, "SELECT pg_advisory_xact_lock(?)", fixture.auctionId());
            Instant endsAt = scheduleEnd(fixture.auctionId(), Duration.ofMillis(1_250));
            var bidding = bids.placeBid(bidder, fixture.auctionId(), requestId, 500).toFuture();
            try {
                awaitBlocked("COMMIT%");
                awaitEnd(endsAt);
                var closing = service.settle(fixture.auctionId()).toFuture();
                try {
                    awaitBlocked("SELECT seller_id, item_id, status, ends_at, current_bid_id%");
                    blocker.commit();
                    var accepted = (Accepted) bidding.get(WAIT.toMillis(), TimeUnit.MILLISECONDS);
                    var sold = (Sold) closing.get(WAIT.toMillis(), TimeUnit.MILLISECONDS);
                    assertThat(accepted.acceptedAt()).isBefore(endsAt);
                    assertThat(sold.finalizedAt()).isAfterOrEqualTo(endsAt);
                    assertThat(sold.winnerId()).isEqualTo(bidder);
                    assertThat(sold.amount()).isEqualTo(500);
                    assertThat(auctionState(fixture.auctionId()))
                            .isEqualTo(new AuctionState("CLOSED", accepted.bidId(), sold.finalizedAt()));
                    assertThat(balance(fixture.sellerId())).isEqualTo(new Balance(1_500, 0));
                    assertThat(balance(bidder)).isEqualTo(new Balance(500, 0));
                    assertThat(ownerOf(fixture.itemId())).isEqualTo(bidder);
                } finally {
                    closing.cancel(true);
                }
            } finally {
                bidding.cancel(true);
            }
        }
    }

    /** 입찰이 경매를 먼저 잠가도 지갑 락 대기 중 기한이 지나면 거절되고 유찰로 마감된다. */
    @Test
    void bidWaitingForItsWalletPastEndIsRejectedBeforeSettlement() throws Exception {
        Fixture fixture = listedAuction();
        long bidder = memberWithWallet();
        UUID requestId = UUID.randomUUID();
        try (var blocker = openTransaction()) {
            lock(blocker, "SELECT member_id FROM wallets WHERE member_id = ? FOR NO KEY UPDATE", bidder);
            Instant endsAt = scheduleEnd(fixture.auctionId(), Duration.ofMillis(1_250));
            var bidding = bids.placeBid(bidder, fixture.auctionId(), requestId, 500).toFuture();
            try {
                awaitBlocked("SELECT available_gold FROM wallets%");
                awaitEnd(endsAt);
                var closing = service.settle(fixture.auctionId()).toFuture();
                try {
                    awaitBlocked("SELECT seller_id, item_id, status, ends_at, current_bid_id%");
                    blocker.commit();
                    assertThat(bidding.get(WAIT.toMillis(), TimeUnit.MILLISECONDS))
                            .isEqualTo(new BidResult.Failure(BidResult.Code.BID_AUCTION_ENDED));
                    assertThat(closing.get(WAIT.toMillis(), TimeUnit.MILLISECONDS)).isInstanceOf(Unsold.class);
                    assertRejectedBid(fixture, bidder, requestId);
                } finally {
                    closing.cancel(true);
                }
            } finally {
                bidding.cancel(true);
            }
        }
    }

    /** 기한 초과의 멱등성 결과를 커밋하되 입찰 이력과 Gold 및 소유권은 바꾸지 않는지 확인한다. */
    private void assertRejectedBid(Fixture fixture, long bidder, UUID requestId) {
        assertThat(auctionState(fixture.auctionId()).status()).isEqualTo("CLOSED");
        assertThat(number(db.sql("SELECT count(*) FROM bids WHERE auction_id = :id")
                .bind("id", fixture.auctionId()))).isZero();
        assertThat(number(db.sql("""
                        SELECT count(*) FROM bid_requests WHERE auction_id = :id AND member_id = :bidder
                            AND request_id = :requestId AND outcome = 'BID_AUCTION_ENDED' AND bid_id IS NULL
                        """).bind("id", fixture.auctionId()).bind("bidder", bidder).bind("requestId", requestId))).isEqualTo(1);
        assertThat(balance(fixture.sellerId())).isEqualTo(new Balance(1_000, 0));
        assertThat(balance(bidder)).isEqualTo(new Balance(1_000, 0));
        assertThat(ownerOf(fixture.itemId())).isEqualTo(fixture.sellerId());
    }

    /** 마감 경계를 애플리케이션 시계 대신 PostgreSQL에서 기다린다. */
    private void awaitEnd(Instant endsAt) {
        db.sql("SELECT pg_sleep_until(:endsAt)").bind("endsAt", OffsetDateTime.ofInstant(endsAt, ZoneOffset.UTC))
                .then().block(WAIT);
    }

    /** 서비스와 별개로 락을 보유하기 위한 JDBC 트랜잭션을 연다. */
    private Connection openTransaction() throws SQLException {
        var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        connection.setAutoCommit(false);
        return connection;
    }

    /** 행 락이나 advisory lock을 제한 시간 안에 획득한다. */
    private void lock(Connection connection, String sql, long key) throws SQLException {
        try (var statement = connection.prepareStatement(sql)) {
            statement.setQueryTimeout(3);
            statement.setLong(1, key);
            try (var rows = statement.executeQuery()) {
                assertThat(rows.next()).isTrue();
            }
        }
    }

    /** 지정한 행의 지연 제약 트리거가 실제 커밋 시점에 테스트 동작을 실행한다. */
    private final class CommitProbe implements AutoCloseable {

        private final String table;

        /** 트리거와 롤백에도 수치를 보존하는 시퀀스를 한 트랜잭션에서 설치한다. */
        CommitProbe(String table, String operation, String predicate, String body) throws SQLException {
            this.table = table;
            runDdl("CREATE SEQUENCE test_settlement_commit_attempts", """
                    CREATE FUNCTION test_settlement_commit() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        %s
                        RETURN NEW;
                    END
                    $$
                    """.formatted(body), """
                    CREATE CONSTRAINT TRIGGER test_settlement_commit AFTER %s ON %s
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (%s)
                    EXECUTE FUNCTION test_settlement_commit()
                    """.formatted(operation, table, predicate));
        }

        /** 다음 테스트에 영향을 주지 않도록 주입한 PostgreSQL 객체를 정리한다. */
        @Override
        public void close() throws SQLException {
            runDdl("DROP TRIGGER test_settlement_commit ON " + table, "DROP FUNCTION test_settlement_commit()",
                    "DROP SEQUENCE test_settlement_commit_attempts");
        }

        /** 테스트 DDL은 전체를 적용하거나 전체를 롤백한다. */
        private void runDdl(String... commands) throws SQLException {
            try (var connection = openTransaction(); var statement = connection.createStatement()) {
                statement.setQueryTimeout((int) WAIT.toSeconds());
                for (String command : commands) {
                    statement.execute(command);
                }
                connection.commit();
            }
        }
    }

    /** 트랜잭션 로컬 시계만 고정하고 생산 코드의 마감 시각 비교를 실행한다. */
    private Boolean dueAt(long auctionId, Instant clock, TransactionalOperator tx) {
        return db.sql("""
                        SELECT set_config('search_path', 'settlement_boundary_test,pg_catalog,public', true),
                               set_config('settlement.boundary_time', :clock, true)
                        """).bind("clock", clock.toString()).then()
                .then(store.lockAuction(auctionId))
                .flatMap(auction -> store.isDue(auction.endsAt()))
                .as(tx::transactional).block(WAIT);
    }

    /** PostgreSQL이 보고한 실제 차단 관계를 확인한 뒤 다음 단계로 진행한다. */
    private void awaitBlocked(String queryPrefix) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofMillis(1_300).toNanos();
        do {
            Boolean waiting = db.sql("""
                            SELECT EXISTS (
                                SELECT 1 FROM pg_stat_activity
                                WHERE wait_event_type = 'Lock' AND query ILIKE :queryPrefix
                                  AND cardinality(pg_blocking_pids(pid)) > 0
                            )
                            """).bind("queryPrefix", queryPrefix)
                    .map(row -> row.get(0, Boolean.class)).one().block(WAIT);
            if (Boolean.TRUE.equals(waiting)) {
                return;
            }
            Thread.sleep(10);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("Did not observe a PostgreSQL lock wait for " + queryPrefix);
    }

    /** 실제 입찰 서비스를 통해 최고가와 예약 Gold를 만든다. */
    private Sale auctionWithBid() {
        Fixture fixture = listedAuction();
        long winner = memberWithWallet();
        moveEndsAt(fixture.auctionId(), 60);
        var bid = (Accepted) bids.placeBid(winner, fixture.auctionId(), UUID.randomUUID(), 500).block(WAIT);
        return new Sale(fixture.sellerId(), winner, fixture.itemId(), fixture.auctionId(), bid.bidId());
    }

    /** PostgreSQL 시각으로 기한을 옮기되 5분 유예와 12시간 입찰 기간은 보존한다. */
    private void moveEndsAt(long auctionId, long secondsFromNow) {
        scheduleEnd(auctionId, Duration.ofSeconds(secondsFromNow));
    }

    /** PostgreSQL에서 실제 경계 시각을 지정하고 반환한다. */
    private Instant scheduleEnd(long auctionId, Duration offset) {
        return db.sql("""
                        WITH schedule AS MATERIALIZED (
                            SELECT clock_timestamp() + :offset * INTERVAL '1 millisecond' AS end_time
                        )
                        UPDATE auctions SET ends_at = schedule.end_time,
                            starts_at = schedule.end_time - INTERVAL '12 hours',
                            listed_at = schedule.end_time - INTERVAL '12 hours 5 minutes'
                        FROM schedule WHERE id = :id RETURNING ends_at
                        """).bind("offset", offset.toMillis()).bind("id", auctionId)
                .map(row -> row.get(0, OffsetDateTime.class).toInstant()).one().block(WAIT);
    }

    /** 판매자와 아이템을 준비하고 실제 등록 서비스로 경매를 연다. */
    private Fixture listedAuction() {
        long seller = memberWithWallet();
        long item = number(db.sql("""
                        WITH definition AS (
                            INSERT INTO item_definitions (code, name) VALUES (:code, 'Sword') RETURNING id
                        )
                        INSERT INTO item_instances (item_definition_id, owner_member_id)
                        SELECT id, :seller FROM definition RETURNING id
                        """).bind("code", UUID.randomUUID().toString()).bind("seller", seller));
        Registered registered = register(seller, item);
        return new Fixture(seller, item, registered.auctionId(), registered.endsAt());
    }

    /** 지정한 소유자의 아이템에 등록 요청을 보낸다. */
    private Registered register(long sellerId, long itemId) {
        return (Registered) registrations.register(sellerId, itemId, 400, 12, UUID.randomUUID()).block(WAIT);
    }

    /** 시스템 공급량을 일치시키면서 1,000 Gold를 가진 테스트 회원을 만든다. */
    private long memberWithWallet() {
        return number(db.sql("""
                WITH member AS (
                    INSERT INTO members (display_name, created_at) VALUES ('member', CURRENT_TIMESTAMP) RETURNING id
                ), funding AS (
                    UPDATE gold_supply SET outstanding_gold = outstanding_gold + 1000 WHERE id = 1 RETURNING id
                )
                INSERT INTO wallets (member_id, available_gold, reserved_gold)
                SELECT member.id, 1000, 0 FROM member CROSS JOIN funding RETURNING member_id
                """));
    }

    /** 정산의 커밋 또는 롤백을 판정할 때 필요한 경매 행 값을 읽는다. */
    private AuctionState auctionState(long auctionId) {
        return db.sql("SELECT status, current_bid_id, finalized_at FROM auctions WHERE id = :id").bind("id", auctionId)
                .map(row -> {
                    var finalizedAt = row.get("finalized_at", OffsetDateTime.class);
                    return new AuctionState(row.get("status", String.class), row.get("current_bid_id", Long.class),
                            finalizedAt == null ? null : finalizedAt.toInstant());
                }).one().block(WAIT);
    }

    /** 회원의 가용 잔액과 예약 잔액을 함께 읽는다. */
    private Balance balance(long memberId) {
        return db.sql("SELECT available_gold, reserved_gold FROM wallets WHERE member_id = :id").bind("id", memberId)
                .map(row -> new Balance(row.get(0, Long.class), row.get(1, Long.class))).one().block(WAIT);
    }

    /** 실제 아이템 소유자 회원 ID를 읽는다. */
    private long ownerOf(long itemId) {
        return number(db.sql("SELECT owner_member_id FROM item_instances WHERE id = :id").bind("id", itemId));
    }

    /** 저장소가 추적하는 시스템 전체 보유 Gold를 읽는다. */
    private long outstandingGold() {
        return number(db.sql("SELECT outstanding_gold FROM gold_supply WHERE id = 1"));
    }

    /** 모든 지갑의 가용·예약 Gold 합계를 읽는다. */
    private long totalWalletGold() {
        return number(db.sql("SELECT COALESCE(SUM(available_gold + reserved_gold), 0)::bigint FROM wallets"));
    }

    /** 쿼리의 단일 숫자 결과를 제한 시간 안에 얻는다. */
    private long number(DatabaseClient.GenericExecuteSpec query) {
        return query.map(row -> row.get(0, Long.class)).one().block(WAIT);
    }

    private record Fixture(long sellerId, long itemId, long auctionId, Instant endsAt) {
    }

    private record Sale(long sellerId, long winnerId, long itemId, long auctionId, long bidId) {
    }

    private record AuctionState(String status, Long currentBidId, Instant finalizedAt) {
    }

    private record Balance(long available, long reserved) {
    }
}
