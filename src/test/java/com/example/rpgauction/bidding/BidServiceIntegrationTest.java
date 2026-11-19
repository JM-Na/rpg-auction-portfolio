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

    @Test
    void rollsBackWalletsBidAndHighestPointerWhenResultInsertFails() {
        long auction = auction(member(0));
        long highest = member(700);
        long challenger = member(700);
        var previous = (Accepted) bid(highest, auction, UUID.randomUUID(), 400);
        UUID request = UUID.randomUUID();

        // PostgreSQL DDL cannot bind a parameter here. The literal is a generated UUID.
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
            // Keep the deferred trigger installed. A new request skips the delay and takes the row locks back.
            assertThat(bid(bidder, auction, request, 500)).isInstanceOf(Accepted.class);
            assertThat(probe.attempts()).isEqualTo(4);
        }
        assertThat(bidCount(auction)).isEqualTo(1);
        assertThat(requestCount(request)).isEqualTo(1);
        assertThat(wallet(bidder)).isEqualTo(new Wallet(200, 500));
    }

    private Mono<WebTestClient.ResponseSpec> httpBid(long bidder, long auction, UUID request) {
        var client = BidControllerTest.authenticatedClient(controller, bidder)
                .mutate().responseTimeout(WAIT).build();
        return Mono.fromCallable(() -> client.post().uri("/auctions/{auction}/bids", auction)
                        .contentType(MediaType.APPLICATION_JSON).bodyValue(Map.of("requestId", request, "amount", 500))
                        .exchange())
                .subscribeOn(Schedulers.boundedElastic());
    }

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

        <T> Tuple2<Long, T> run(Mono<T> submission) throws Exception {
            try (var competitor = DriverManager.getConnection(
                    POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {
                int pid;
                // The session lock is retained when the competing transaction rolls back between attempts.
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

        private void forceDeadlock(Connection competitor, int pid, CompletableFuture<?> result) throws Exception {
            try (var configure = competitor.createStatement();
                    var lock = competitor.prepareStatement("SELECT id FROM auctions WHERE id = ? FOR NO KEY UPDATE")) {
                // Make the submitting backend detect the cycle first and become the victim.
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

        void assertAbortedTransactions(int count) {
            assertThat(abortedXids).hasSize(count).doesNotHaveDuplicates();
            for (String xid : abortedXids) {
                var status = db.sql("SELECT pg_xact_status(CAST(:xid AS xid8)) AS state").bind("xid", xid)
                        .map(row -> row.get("state", String.class)).one().block(WAIT);
                assertThat(status).isEqualTo("aborted");
            }
        }

        long attempts() {
            return number(db.sql("SELECT last_value FROM bid_attempt_probe"));
        }

        @Override
        public void close() {
            db.sql("DROP TRIGGER bid_attempt_probe ON bid_requests").then().block(WAIT);
            db.sql("DROP FUNCTION probe_bid_attempt()").then().block(WAIT);
            db.sql("DROP SEQUENCE bid_attempt_probe").then().block(WAIT);
        }
    }

    private BidResult bid(long member, long auction, UUID request, long amount) {
        return service.placeBid(member, auction, request, amount).block(WAIT);
    }

    private void assertRejected(long member, long auction, long amount, BidResult.Code code) {
        UUID request = UUID.randomUUID();
        assertThat(bid(member, auction, request, amount)).isEqualTo(new Failure(code));
        assertThat(outcome(request)).isEqualTo(code.name());
    }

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

    private Wallet wallet(long member) {
        return db.sql("SELECT available_gold, reserved_gold FROM wallets WHERE member_id = :member")
                .bind("member", member)
                .map(row -> new Wallet(row.get("available_gold", Long.class), row.get("reserved_gold", Long.class)))
                .one().block(WAIT);
    }

    private String outcome(UUID request) {
        return db.sql("SELECT outcome FROM bid_requests WHERE request_id = :request").bind("request", request)
                .map(row -> row.get("outcome", String.class)).one().block(WAIT);
    }

    private long requestCount(UUID request) {
        return number(db.sql("SELECT count(*) FROM bid_requests WHERE request_id = :request").bind("request", request));
    }

    private long bidCount(long auction) {
        return number(db.sql("SELECT count(*) FROM bids WHERE auction_id = :auction").bind("auction", auction));
    }

    private long currentBid(long auction) {
        return number(db.sql("SELECT current_bid_id FROM auctions WHERE id = :auction").bind("auction", auction));
    }

    private long number(DatabaseClient.GenericExecuteSpec query) {
        return query.map(row -> row.get(0, Long.class)).one().block(WAIT);
    }

    private record Wallet(long available, long reserved) {
    }
}
