package com.example.rpgauction.bidding;

import static com.example.rpgauction.bidding.BidResult.Code.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.flyway.autoconfigure.FlywayConnectionDetails;
import org.springframework.boot.r2dbc.autoconfigure.R2dbcConnectionDetails;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.util.function.Tuple2;

import com.example.rpgauction.bidding.BidResult.Accepted;
import com.example.rpgauction.bidding.BidResult.Failure;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
class BidServiceIntegrationTest {

    private static final Duration WAIT = Duration.ofSeconds(10);

    @Container
    @ServiceConnection(type = {R2dbcConnectionDetails.class, FlywayConnectionDetails.class})
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17");

    @Autowired
    private BidService service;

    @Autowired
    private DatabaseClient db;

    @Autowired
    private BidController controller;

    /** 같은 입찰 HTTP 요청이 기존 201과 Location을 재생하고 입찰 한 건만 저장하는지 확인한다. */
    @Test
    void httpSuccessAndReplayReturnTheSameCommittedBid() {
        long auction = auction(member(0));
        long bidder = member(700);
        UUID request = UUID.randomUUID();
        var client = BidControllerTest.authenticatedClient(controller, bidder);
        String path = "/auctions/" + auction + "/bids";
        var body = Map.of("requestId", request, "amount", 500);

        var first = client.post().uri(path).contentType(MediaType.APPLICATION_JSON).bodyValue(body)
                .exchange().expectStatus().isCreated().expectBody().returnResult();
        assertThat(first.getResponseHeaders().getFirst(HttpHeaders.LOCATION))
                .isEqualTo(path + "/" + currentBid(auction));
        var replay = client.post().uri(path).contentType(MediaType.APPLICATION_JSON).bodyValue(body)
                .exchange().expectStatus().isCreated()
                .expectHeader().valueEquals(HttpHeaders.LOCATION, path + "/" + currentBid(auction))
                .expectBody().returnResult();

        assertThat(replay.getResponseBody()).isEqualTo(first.getResponseBody());
        assertThat(bidCount(auction)).isEqualTo(1);
        assertThat(requestCount(request)).isEqualTo(1);
        assertThat(wallet(bidder)).isEqualTo(new Wallet(200, 500));
    }

    /** 시작가와 같은 첫 입찰을 허용하고 최고 입찰 교체 시 이전 예약을 해제하는지 검증한다. */
    @Test
    void acceptsStartingPriceAndReleasesThePreviousHighestBid() {
        long auction = auction(member(0));
        long first = member(700);
        long second = member(700);
        UUID firstRequest = UUID.randomUUID();
        UUID secondRequest = UUID.randomUUID();

        var firstBid = (Accepted) bid(first, auction, firstRequest, 400);
        assertThat(wallet(first)).isEqualTo(new Wallet(300, 400));
        var secondBid = (Accepted) bid(second, auction, secondRequest, 500);

        assertThat(secondBid.bidId()).isEqualTo(currentBid(auction));
        assertThat(secondBid.auctionId()).isEqualTo(auction);
        assertThat(secondBid.requestId()).isEqualTo(secondRequest);
        assertThat(secondBid.amount()).isEqualTo(500);
        assertThat(secondBid.bidId()).isNotEqualTo(firstBid.bidId());
        assertThat(wallet(first)).isEqualTo(new Wallet(700, 0));
        assertThat(wallet(second)).isEqualTo(new Wallet(200, 500));
        assertThat(bidCount(auction)).isEqualTo(2);
        assertThat(outcome(firstRequest)).isEqualTo("ACCEPTED");
        assertThat(outcome(secondRequest)).isEqualTo("ACCEPTED");
    }

    /** 동시 중복 요청을 한 입찰로 확정하고 이후 금액이 바뀐 요청을 거절하는지 확인한다. */
    @Test
    void concurrentDuplicateRequestsShareOneAcceptedResultAndDifferentAmountConflicts() {
        long auction = auction(member(0));
        long bidder = member(700);
        UUID request = UUID.randomUUID();
        var duplicate = Mono.zip(service.placeBid(bidder, auction, request, 500),
                service.placeBid(bidder, auction, request, 500)).block(WAIT);

        assertThat(duplicate.getT1()).isInstanceOf(Accepted.class).isEqualTo(duplicate.getT2());
        assertThat(bid(bidder, auction, request, 600)).isEqualTo(new Failure(BID_REQUEST_CONFLICT));
        assertThat(bid(bidder, auction, request, 500)).isEqualTo(duplicate.getT1());
        assertThat(wallet(bidder)).isEqualTo(new Wallet(200, 500));
        assertThat(bidCount(auction)).isEqualTo(1);
        assertThat(requestCount(request)).isEqualTo(1);
    }

    /** 정상 거절이 커밋되고 잔액이 늘어난 뒤에도 같은 키로 재생되는지 확인한다. */
    @Test
    void commitsInsufficientGoldRejectionAndReplaysItAfterBalanceChanges() {
        long auction = auction(member(0));
        long bidder = member(400);
        UUID request = UUID.randomUUID();

        var rejection = new Failure(BID_INSUFFICIENT_GOLD);
        assertThat(bid(bidder, auction, request, 500)).isEqualTo(rejection);
        assertThat(outcome(request)).isEqualTo(BID_INSUFFICIENT_GOLD.name());
        assertThat(bidCount(auction)).isZero();
        assertThat(wallet(bidder)).isEqualTo(new Wallet(400, 0));

        db.sql("""
                WITH credited AS (
                    UPDATE wallets SET available_gold = available_gold + 200
                    WHERE member_id = :bidder RETURNING member_id
                )
                UPDATE gold_supply SET outstanding_gold = outstanding_gold + 200
                WHERE id = 1 AND EXISTS (SELECT 1 FROM credited)
                """).bind("bidder", bidder).then().block(WAIT);
        assertThat(bid(bidder, auction, request, 500)).isEqualTo(rejection);
        assertThat(bid(bidder, auction, UUID.randomUUID(), 500)).isInstanceOf(Accepted.class);
        assertThat(wallet(bidder)).isEqualTo(new Wallet(100, 500));
        assertThat(requestCount(request)).isEqualTo(1);
    }

    /** 가격 조건과 판매자·최고 입찰자의 입찰 제한을 검증한다. */
    @Test
    void rejectsPriceAndBidderRuleViolationsAndRecordsEachResult() {
        long seller = member(700);
        long auction = auction(seller);
        long highest = member(700);
        long challenger = member(700);

        assertRejected(seller, auction, 400, BID_SELLER_NOT_ALLOWED);
        assertRejected(highest, auction, 399, BID_BELOW_STARTING_PRICE);
        assertThat(bid(highest, auction, UUID.randomUUID(), 400)).isInstanceOf(Accepted.class);
        assertRejected(highest, auction, 500, BID_ALREADY_HIGHEST);
        assertRejected(challenger, auction, 400, BID_NOT_ABOVE_CURRENT_PRICE);
        assertThat(bidCount(auction)).isEqualTo(1);
        assertThat(wallet(highest)).isEqualTo(new Wallet(300, 400));
        assertThat(wallet(seller)).isEqualTo(new Wallet(700, 0));
        assertThat(wallet(challenger)).isEqualTo(new Wallet(700, 0));
    }

    /** 입력 검증과 대상 경매 조회에서 실패하면 요청 기록이 생기지 않는지 검사한다. */
    @Test
    void invalidInputAndMissingAuctionDoNotCreateIdempotencyRecords() {
        long auction = auction(member(0));
        long bidder = member(700);
        UUID invalid = UUID.randomUUID();
        UUID missing = UUID.randomUUID();

        assertThat(bid(bidder, auction, invalid, 0)).isEqualTo(new Failure(BID_INVALID_REQUEST));
        assertThat(bid(bidder, Long.MAX_VALUE, missing, 500)).isEqualTo(new Failure(BID_AUCTION_NOT_FOUND));
        assertThat(requestCount(invalid)).isZero();
        assertThat(requestCount(missing)).isZero();
    }

    /** 입찰 시작 전이나 마감 뒤에 신규 입찰을 거절하고 기존 성공은 재생하는지 확인한다. */
    @Test
    void rejectsBidsOutsideTheDatabaseTimeWindowButReplaysAnEarlierSuccess() {
        long auction = auction(member(0));
        long bidder = member(700);
        long challenger = member(700);
        UUID request = UUID.randomUUID();
        BidResult accepted = bid(bidder, auction, request, 400);
        assertThat(accepted).isInstanceOf(Accepted.class);

        db.sql("""
                UPDATE auctions SET listed_at = CURRENT_TIMESTAMP - INTERVAL '20 minutes',
                    starts_at = CURRENT_TIMESTAMP - INTERVAL '15 minutes',
                    ends_at = CURRENT_TIMESTAMP - INTERVAL '1 minute'
                WHERE id = :auction
                """).bind("auction", auction).then().block(WAIT);
        assertRejected(challenger, auction, 500, BID_AUCTION_ENDED);
        assertThat(bid(bidder, auction, request, 400)).isEqualTo(accepted);

        long upcoming = auction(member(0));
        db.sql("""
                UPDATE auctions SET listed_at = CURRENT_TIMESTAMP, starts_at = CURRENT_TIMESTAMP + INTERVAL '5 minutes'
                WHERE id = :auction
                """).bind("auction", upcoming).then().block(WAIT);
        assertRejected(challenger, upcoming, 500, BID_AUCTION_NOT_STARTED);
        assertThat(wallet(challenger)).isEqualTo(new Wallet(700, 0));
    }

    /** 동시에 서로 다른 경매에 입찰해도 한 지갑의 가용 Gold를 초과 지출할 수 없는지 확인한다. */
    @Test
    void concurrentBidsInDifferentAuctionsCannotOverspendOneWallet() {
        long seller = member(0);
        long first = auction(seller);
        long second = auction(seller);
        long bidder = member(700);

        var results = Mono.zip(service.placeBid(bidder, first, UUID.randomUUID(), 500),
                service.placeBid(bidder, second, UUID.randomUUID(), 400)).block(WAIT);
        boolean firstWon = results.getT1() instanceof Accepted;
        BidResult accepted = firstWon ? results.getT1() : results.getT2();
        BidResult rejected = firstWon ? results.getT2() : results.getT1();

        assertThat(accepted).isInstanceOf(Accepted.class);
        assertThat(rejected).isEqualTo(new Failure(BID_INSUFFICIENT_GOLD));
        long reserved = ((Accepted) accepted).amount();
        assertThat(wallet(bidder)).isEqualTo(new Wallet(700 - reserved, reserved));
        assertThat(bidCount(first) + bidCount(second)).isEqualTo(1);
    }

    /** 락 대기 초과가 503으로 응답되고 락 해제 뒤 동일 요청을 처리하는지 확인한다. */
    @Test
    void lockTimeoutDoesNotRecordRejectionAndAllowsTheSameRequestAfterUnlock() throws SQLException {
        long auction = auction(member(0));
        long bidder = member(700);
        UUID request = UUID.randomUUID();

        try (var connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                var statement = connection.prepareStatement("SELECT id FROM auctions WHERE id = ? FOR NO KEY UPDATE")) {
            connection.setAutoCommit(false);
            try {
                statement.setLong(1, auction);
                try (var locked = statement.executeQuery()) {
                    assertThat(locked.next()).isTrue();
                    assertRetryableFailure(httpBid(bidder, auction, request).block(WAIT), BID_LOCK_TIMEOUT, request);
                    assertNoBidWasCommitted(bidder, auction, request);
                }
            } finally {
                connection.rollback();
            }
        }

        assertThat(bid(bidder, auction, request, 500)).isInstanceOf(Accepted.class);
    }

    /** 멱등성 결과의 기록 실패가 지갑·입찰·최고 입찰 갱신을 함께 롤백하는지 확인한다. */
    @Test
    void rollsBackWalletsBidAndHighestPointerWhenResultInsertFails() {
        long auction = auction(member(0));
        long highest = member(700);
        long challenger = member(700);
        var previous = (Accepted) bid(highest, auction, UUID.randomUUID(), 400);
        UUID request = UUID.randomUUID();

        // 이 DDL에는 바인딩을 사용할 수 없어 테스트에서 생성한 UUID 리터럴만 삽입한다.
        db.sql("ALTER TABLE bid_requests ADD CONSTRAINT reject_test_request CHECK (request_id <> '"
                + request + "'::uuid)").then().block(WAIT);
        try {
            assertThatThrownBy(() -> bid(challenger, auction, request, 500))
                    .isInstanceOf(DataIntegrityViolationException.class)
                    .hasMessageContaining("reject_test_request");
            assertThat(requestCount(request)).isZero();
            assertThat(bidCount(auction)).isEqualTo(1);
            assertThat(currentBid(auction)).isEqualTo(previous.bidId());
            assertThat(wallet(highest)).isEqualTo(new Wallet(300, 400));
            assertThat(wallet(challenger)).isEqualTo(new Wallet(700, 0));
        } finally {
            db.sql("ALTER TABLE bid_requests DROP CONSTRAINT reject_test_request").then().block(WAIT);
        }
        assertThat(bid(challenger, auction, request, 500)).isInstanceOf(Accepted.class);
    }

    /** 실제 데드락 뒤 다른 트랜잭션에서 재시도하고 성공은 한 번만 반영되는지 검증한다. */
    @Test
    void retriesARealDeadlockInANewTransactionAndCommitsOnce() throws Exception {
        long auction = auction(member(0));
        long bidder = member(700);
        UUID request = UUID.randomUUID();
        try (var probe = new DeadlockProbe(auction, request, 1, false)) {
            var result = probe.run(service.placeBid(bidder, auction, request, 500)).getT2();

            assertThat(result).isInstanceOf(Accepted.class);
            assertThat(probe.attempts()).isEqualTo(2);
            probe.assertAbortedTransactions(1);
            var committedXid = db.sql("SELECT xmin::text AS xid FROM bid_requests WHERE request_id = :id")
                    .bind("id", request).map(row -> row.get("xid", String.class)).one().block(WAIT);
            assertThat(committedXid).isNotNull().isNotIn(probe.abortedXids);
            assertThat(bidCount(auction)).isEqualTo(1);
            assertThat(requestCount(request)).isEqualTo(1);
            assertThat(wallet(bidder)).isEqualTo(new Wallet(200, 500));
        }
    }

    /** 데드락이 계속되면 최초 시도를 포함해 총 세 번에서 종료하고 503을 반환하는지 확인한다. */
    @Test
    void exhaustsExactlyTwoRetriesAfterRealDeadlocks() throws Exception {
        long auction = auction(member(0));
        long bidder = member(700);
        UUID request = UUID.randomUUID();
        try (var probe = new DeadlockProbe(auction, request, 3, false)) {
            var response = probe.run(httpBid(bidder, auction, request)).getT2();

            assertRetryableFailure(response, BID_RETRY_EXHAUSTED, request);
            assertThat(probe.attempts()).isEqualTo(3);
            probe.assertAbortedTransactions(3);
            assertNoBidWasCommitted(bidder, auction, request);
        }
        assertThat(bid(bidder, auction, request, 500)).isInstanceOf(Accepted.class);
    }

    /** 데드락 재시도와 마지막 커밋에 누적 5초 제한이 적용되는지 검증한다. */
    @Test
    void fiveSecondDeadlineIncludesBothDeadlockRetriesAndCancelsTheLastAttempt() throws Exception {
        long auction = auction(member(0));
        long bidder = member(700);
        UUID request = UUID.randomUUID();
        try (var probe = new DeadlockProbe(auction, request, 2, true)) {
            var result = probe.run(httpBid(bidder, auction, request));

            assertRetryableFailure(result.getT2(), BID_PROCESSING_TIMEOUT, request);
            assertThat(result.getT1()).isBetween(4_800L, 6_750L);
            assertThat(probe.attempts()).isEqualTo(3);
            probe.assertAbortedTransactions(2);
            assertNoBidWasCommitted(bidder, auction, request);
            // 트리거를 유지한 채 두 번째 요청을 보내 첫 트랜잭션의 락 해제와 재처리를 확인한다.
            assertThat(bid(bidder, auction, request, 500)).isInstanceOf(Accepted.class);
            assertThat(probe.attempts()).isEqualTo(4);
        }
        assertThat(bidCount(auction)).isEqualTo(1);
        assertThat(requestCount(request)).isEqualTo(1);
        assertThat(wallet(bidder)).isEqualTo(new Wallet(200, 500));
    }

    /** 시한 전에 전달된 08006은 전체 처리 초과로 응답하지 않는다. */
    @Test
    void connectionFailureBeforeDeadlineIsNotReportedAsTimeout() {
        long auction = auction(member(0));
        long bidder = member(700);
        UUID request = UUID.randomUUID();
        // 실제 연결을 끊지 않고 같은 SQLSTATE를 보내 시한 전의 오류 분류를 검증한다.
        db.sql("""
                CREATE FUNCTION fail_bid_connection() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    RAISE EXCEPTION USING ERRCODE = '08006', MESSAGE = 'test connection failure';
                END
                $$
                """).then().block(WAIT);
        try {
            db.sql("""
                    CREATE TRIGGER fail_bid_connection BEFORE INSERT ON bid_requests FOR EACH ROW
                    WHEN (NEW.request_id = '%s'::uuid)
                    EXECUTE FUNCTION fail_bid_connection()
                    """.formatted(request)).then().block(WAIT);
            httpBid(bidder, auction, request).block(WAIT)
                    .expectStatus().isEqualTo(500).expectHeader().doesNotExist(HttpHeaders.RETRY_AFTER);
            assertNoBidWasCommitted(bidder, auction, request);
        } finally {
            db.sql("DROP TRIGGER IF EXISTS fail_bid_connection ON bid_requests").then().block(WAIT);
            db.sql("DROP FUNCTION fail_bid_connection()").then().block(WAIT);
        }
    }

    /** JDBC 경쟁 트랜잭션과 동시에 실행할 수 있도록 HTTP 입찰을 별도로 구독한다. */
    private Mono<WebTestClient.ResponseSpec> httpBid(long bidder, long auction, UUID request) {
        var client = BidControllerTest.authenticatedClient(controller, bidder)
                .mutate().responseTimeout(WAIT).build();
        return Mono.fromCallable(() -> client.post().uri("/auctions/{auction}/bids", auction)
                        .contentType(MediaType.APPLICATION_JSON).bodyValue(Map.of("requestId", request, "amount", 500))
                        .exchange())
                .subscribeOn(Schedulers.boundedElastic());
    }

    /** 입찰의 일시적 실패를 503, 오류 코드, Retry-After로 확인한다. */
    private void assertRetryableFailure(WebTestClient.ResponseSpec response, BidResult.Code code, UUID request) {
        response.expectStatus().isEqualTo(503)
                .expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .expectHeader().valueEquals(HttpHeaders.RETRY_AFTER, "1")
                .expectBody()
                .jsonPath("$.status").isEqualTo(503)
                .jsonPath("$.code").isEqualTo(code.name())
                .jsonPath("$.requestId").isEqualTo(request.toString())
                .jsonPath("$.retryable").isEqualTo(true);
    }

    /** 실패 후 입찰, 최고 입찰 참조, 요청 결과와 지갑에 부분 변경이 없는지 확인한다. */
    private void assertNoBidWasCommitted(long bidder, long auction, UUID request) {
        assertThat(bidCount(auction)).isZero();
        assertThat(requestCount(request)).isZero();
        assertThat(wallet(bidder)).isEqualTo(new Wallet(700, 0));
        assertThat(number(db.sql("SELECT count(current_bid_id) FROM auctions WHERE id = :id")
                .bind("id", auction))).isZero();
    }

    private final class DeadlockProbe implements AutoCloseable {
        private final long auction;
        private final int deadlocks;
        private final List<String> abortedXids = new ArrayList<>();

        /** 지정한 요청 키에 교착과 선택적인 커밋 지연을 재현하는 테스트 장치를 설치한다. */
        DeadlockProbe(long auction, UUID request, int deadlocks, boolean slowRetries) {
            this.auction = auction;
            this.deadlocks = deadlocks;
            db.sql("CREATE SEQUENCE bid_attempt_probe").then().block(WAIT);
            db.sql("""
                    CREATE FUNCTION probe_bid_attempt() RETURNS trigger LANGUAGE plpgsql AS $$
                    DECLARE attempt bigint := nextval('bid_attempt_probe');
                    BEGIN
                        IF attempt <= %d THEN
                            PERFORM pg_sleep(%s);
                            PERFORM set_config('deadlock_timeout', '400ms', true);
                            PERFORM pg_advisory_xact_lock(NEW.auction_id);
                        ELSIF %b AND attempt = 3 THEN
                            PERFORM pg_sleep(8);
                        END IF;
                        RETURN NEW;
                    END
                    $$
                    """.formatted(deadlocks, slowRetries ? "1" : "0", slowRetries)).then().block(WAIT);
            // slowRetries가 설정된 전체 제한 테스트는 커밋 단계까지 지연을 전달한다.
            String trigger = slowRetries
                    ? """
                      CREATE CONSTRAINT TRIGGER bid_attempt_probe AFTER INSERT ON bid_requests
                      DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
                      """
                    : "CREATE TRIGGER bid_attempt_probe BEFORE INSERT ON bid_requests FOR EACH ROW\n";
            db.sql(trigger + """
                    WHEN (NEW.request_id = '%s'::uuid)
                    EXECUTE FUNCTION probe_bid_attempt()
                    """.formatted(request)).then().block(WAIT);
        }

        /** advisory lock을 잡은 독립 JDBC 연결과 함께 요청을 실행하고 경과 시간을 반환한다. */
        <T> Tuple2<Long, T> run(Mono<T> submission) throws Exception {
            try (var competitor = DriverManager.getConnection(
                    POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {
                int pid;
                // 입찰 재시도 사이에 경쟁 트랜잭션을 롤백해도 세션 수준 advisory lock은 유지된다.
                try (var hold = competitor.prepareStatement("SELECT pg_backend_pid(), pg_advisory_lock(?)")) {
                    hold.setLong(1, auction);
                    hold.setQueryTimeout(3);
                    try (var row = hold.executeQuery()) {
                        assertThat(row.next()).isTrue();
                        pid = row.getInt(1);
                    }
                }
                var result = submission.elapsed().toFuture();
                try {
                    competitor.setAutoCommit(false);
                    for (int attempt = 0; attempt < deadlocks; attempt++) {
                        forceDeadlock(competitor, pid, result);
                    }
                    return result.get(WAIT.toMillis(), TimeUnit.MILLISECONDS);
                } finally {
                    result.cancel(true);
                }
            }
        }

        /** 입찰이 advisory lock을 기다리는 것을 관찰한 뒤 경쟁 연결이 경매 행을 요청해 순환을 만든다. */
        private void forceDeadlock(Connection competitor, int pid, CompletableFuture<?> result) throws Exception {
            try (var configure = competitor.createStatement();
                    var lock = competitor.prepareStatement("SELECT id FROM auctions WHERE id = ? FOR NO KEY UPDATE")) {
                // 경쟁 연결의 감지를 늦춰 입찰 세션이 먼저 데드락을 감지하도록 한다.
                configure.execute("SET LOCAL deadlock_timeout = '10s'");
                String xid = awaitBlockedAttempt(pid, result);
                lock.setLong(1, auction);
                lock.setQueryTimeout(3);
                try (var row = lock.executeQuery()) {
                    assertThat(row.next()).isTrue();
                }
                abortedXids.add(xid);
            } finally {
                competitor.rollback();
            }
        }

        /** 이미 본 시도를 제외하고 advisory lock 대기 중인 입찰 트랜잭션의 ID를 찾는다. */
        private String awaitBlockedAttempt(int pid, CompletableFuture<?> result) throws InterruptedException {
            long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
            while (!result.isDone() && System.nanoTime() < deadline) {
                String xid = db.sql("""
                        SELECT backend_xid::text AS xid FROM pg_stat_activity
                        WHERE wait_event = 'advisory' AND :pid = ANY(pg_blocking_pids(pid))
                        """).bind("pid", pid).map(row -> row.get("xid", String.class)).one().block(WAIT);
                if (xid != null && !abortedXids.contains(xid)) {
                    return xid;
                }
                Thread.sleep(15);
            }
            throw new AssertionError("No bid transaction waiting for the competing advisory lock");
        }

        /** 관찰한 각 시도가 별도 DB 트랜잭션이었으며 롤백됐는지 검사한다. */
        void assertAbortedTransactions(int count) {
            assertThat(abortedXids).hasSize(count).doesNotHaveDuplicates();
            for (String xid : abortedXids) {
                var status = db.sql("SELECT pg_xact_status(CAST(:xid AS xid8)) AS state").bind("xid", xid)
                        .map(row -> row.get("state", String.class)).one().block(WAIT);
                assertThat(status).isEqualTo("aborted");
            }
        }

        /** 롤백 여부와 상관없이 테스트 트리거에 도달한 총 시도를 읽는다. */
        long attempts() {
            return number(db.sql("SELECT last_value FROM bid_attempt_probe"));
        }

        /** 경합 테스트에 사용한 트리거, 함수와 시퀀스를 정리한다. */
        @Override
        public void close() {
            db.sql("DROP TRIGGER bid_attempt_probe ON bid_requests").then().block(WAIT);
            db.sql("DROP FUNCTION probe_bid_attempt()").then().block(WAIT);
            db.sql("DROP SEQUENCE bid_attempt_probe").then().block(WAIT);
        }
    }

    /** 입찰 서비스의 결과를 제한 시간 내에 얻는다. */
    private BidResult bid(long member, long auction, UUID request, long amount) {
        return service.placeBid(member, auction, request, amount).block(WAIT);
    }

    /** 사유 코드가 응답과 DB의 멱등성 결과에 동일하게 반영됐는지 확인한다. */
    private void assertRejected(long member, long auction, long amount, BidResult.Code code) {
        UUID request = UUID.randomUUID();
        assertThat(bid(member, auction, request, amount)).isEqualTo(new Failure(code));
        assertThat(outcome(request)).isEqualTo(code.name());
    }

    /** 지정 Gold를 가진 회원과 지갑을 만들고 전체 공급량을 맞춘다. */
    private long member(long gold) {
        return number(db.sql("""
                WITH member AS (
                    INSERT INTO members (display_name, created_at) VALUES ('test', CURRENT_TIMESTAMP) RETURNING id
                ), wallet AS (
                    INSERT INTO wallets (member_id, available_gold, reserved_gold)
                    SELECT id, :gold, 0 FROM member RETURNING member_id
                ), supply AS (
                    UPDATE gold_supply SET outstanding_gold = outstanding_gold + :gold WHERE id = 1 RETURNING id
                )
                SELECT wallet.member_id FROM wallet CROSS JOIN supply
                """).bind("gold", gold));
    }

    /** 판매자 소유 아이템에 이미 입찰이 시작된 OPEN 경매를 만든다. */
    private long auction(long seller) {
        return number(db.sql("""
                WITH definition AS (
                    INSERT INTO item_definitions (code, name) VALUES (:code, 'Sword') RETURNING id
                ), item AS (
                    INSERT INTO item_instances (item_definition_id, owner_member_id)
                    SELECT id, :seller FROM definition RETURNING id
                )
                INSERT INTO auctions (seller_id, item_id, starting_bid_gold, status, listed_at, starts_at, ends_at)
                SELECT :seller, id, 400, 'OPEN', CURRENT_TIMESTAMP - INTERVAL '10 minutes',
                       CURRENT_TIMESTAMP - INTERVAL '5 minutes', CURRENT_TIMESTAMP + INTERVAL '1 hour'
                FROM item RETURNING id
                """).bind("code", UUID.randomUUID().toString()).bind("seller", seller));
    }

    /** 테스트 판정에 필요한 가용 Gold와 예약 Gold를 읽는다. */
    private Wallet wallet(long member) {
        return db.sql("SELECT available_gold, reserved_gold FROM wallets WHERE member_id = :member")
                .bind("member", member)
                .map(row -> new Wallet(row.get("available_gold", Long.class), row.get("reserved_gold", Long.class)))
                .one().block(WAIT);
    }

    /** 요청 UUID로 기록한 멱등성 결과의 코드를 읽는다. */
    private String outcome(UUID request) {
        return db.sql("SELECT outcome FROM bid_requests WHERE request_id = :request").bind("request", request)
                .map(row -> row.get("outcome", String.class)).one().block(WAIT);
    }

    /** 지정 요청 UUID로 남은 입찰 요청 기록 수를 읽는다. */
    private long requestCount(UUID request) {
        return number(db.sql("SELECT count(*) FROM bid_requests WHERE request_id = :request").bind("request", request));
    }

    /** 경매에 속하는 전체 입찰 수를 읽는다. */
    private long bidCount(long auction) {
        return number(db.sql("SELECT count(*) FROM bids WHERE auction_id = :auction").bind("auction", auction));
    }

    /** 경매가 가리키는 최고 입찰 ID를 읽는다. */
    private long currentBid(long auction) {
        return number(db.sql("SELECT current_bid_id FROM auctions WHERE id = :auction").bind("auction", auction));
    }

    /** SQL 결과의 첫 열을 하나의 long 값으로 읽는다. */
    private long number(DatabaseClient.GenericExecuteSpec query) {
        return query.map(row -> row.get(0, Long.class)).one().block(WAIT);
    }

    /** 검증에 사용하는 지갑 잔액 스냅샷이다. */
    private record Wallet(long available, long reserved) {
    }
}
