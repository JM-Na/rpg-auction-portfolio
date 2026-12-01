package com.example.rpgauction.auction;

import static com.example.rpgauction.auction.RegistrationResult.Code.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.flyway.autoconfigure.FlywayConnectionDetails;
import org.springframework.boot.r2dbc.autoconfigure.R2dbcConnectionDetails;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import com.example.rpgauction.auction.RegistrationResult.Failure;
import com.example.rpgauction.auction.RegistrationResult.Registered;
import com.example.rpgauction.bidding.BidResult;
import com.example.rpgauction.bidding.BidService;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
class AuctionRegistrationIntegrationTest {

    private static final Duration WAIT = Duration.ofSeconds(10);

    @Container
    @ServiceConnection(type = {R2dbcConnectionDetails.class, FlywayConnectionDetails.class})
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17");

    @Autowired
    private AuctionRegistrationService service;

    @Autowired
    private DatabaseClient db;

    @Autowired
    private AuctionRegistrationController controller;

    @Autowired
    private AuctionSettlementService settlement;

    @Autowired
    private BidService bids;

    /** 같은 종류라도 개별 등록값을 복사하고 정산·재등록·원래 요청 재생 뒤에도 그 값을 보존한다. */
    @Test
    void snapshotsAreIndependentOfItemChangesAfterSaleAndReplay() {
        long seller = sellerWithWallet();
        long buyer = sellerWithWallet();
        long item = itemOwnedBy(seller);
        long sibling = number(db.sql("""
                INSERT INTO item_instances (item_definition_id, owner_member_id, enhancement_level)
                SELECT item_definition_id, :seller, 15 FROM item_instances WHERE id = :item RETURNING id
                """).bind("seller", seller).bind("item", item));
        db.sql("UPDATE item_instances SET enhancement_level = 4 WHERE id = :item").bind("item", item).then().block(WAIT);
        db.sql("""
                INSERT INTO item_instance_options (item_id, option_code, value)
                VALUES (:item, 'ATTACK_POWER', 10), (:item, 'CRITICAL_RATE', 250), (:sibling, 'ATTACK_POWER', 10000)
                """).bind("item", item).bind("sibling", sibling).then().block(WAIT);

        UUID key = UUID.randomUUID();
        var original = (Registered) register(seller, item, 500, 12, key);
        var other = (Registered) register(seller, sibling, 500, 12, UUID.randomUUID());
        assertThat(snapshot(original.auctionId())).containsExactly("4:ATTACK_POWER:10", "4:CRITICAL_RATE:250");
        assertThat(snapshot(other.auctionId())).containsExactly("15:ATTACK_POWER:10000");

        db.sql("""
                UPDATE auctions SET listed_at = statement_timestamp() - interval '10 minutes',
                                    starts_at = statement_timestamp() - interval '5 minutes'
                WHERE id = :auction
                """).bind("auction", original.auctionId()).then().block(WAIT);
        assertThat(bids.placeBid(buyer, original.auctionId(), UUID.randomUUID(), 500).block(WAIT))
                .isInstanceOf(BidResult.Accepted.class);
        // 등록 재생의 기간 대조가 유효하도록 마감 뒤에도 원래 입찰 기간을 맞춘다.
        db.sql("""
                UPDATE auctions SET listed_at = statement_timestamp() - interval '12 hours 6 minutes',
                                    starts_at = statement_timestamp() - interval '12 hours 1 minute',
                                    ends_at = statement_timestamp() - interval '1 minute'
                WHERE id = :auction
                """).bind("auction", original.auctionId()).then().block(WAIT);
        assertThat(settlement.settle(original.auctionId()).block(WAIT)).isInstanceOf(SettlementResult.Sold.class);
        db.sql("""
                UPDATE auctions SET listed_at = :listed, starts_at = :starts, ends_at = :ends WHERE id = :auction
                """).bind("listed", original.listedAt().atOffset(ZoneOffset.UTC))
                .bind("starts", original.startsAt().atOffset(ZoneOffset.UTC))
                .bind("ends", original.endsAt().atOffset(ZoneOffset.UTC))
                .bind("auction", original.auctionId()).then().block(WAIT);

        db.sql("UPDATE item_instances SET enhancement_level = 8 WHERE id = :item").bind("item", item).then().block(WAIT);
        db.sql("DELETE FROM item_instance_options WHERE item_id = :item AND option_code = 'CRITICAL_RATE'")
                .bind("item", item).then().block(WAIT);
        db.sql("UPDATE item_instance_options SET value = 23 WHERE item_id = :item")
                .bind("item", item).then().block(WAIT);
        var relisted = (Registered) register(buyer, item, 650, 12, UUID.randomUUID());

        assertThat(register(seller, item, 500, 12, key)).isEqualTo(original);
        assertThat(snapshot(original.auctionId())).containsExactly("4:ATTACK_POWER:10", "4:CRITICAL_RATE:250");
        assertThat(snapshot(relisted.auctionId())).containsExactly("8:ATTACK_POWER:23");
        assertThat(countForItem(item)).isEqualTo(2);
    }

    /** 복사 INSERT만 거절되면 경매 행과 멱등 키를 함께 롤백해 같은 요청을 다시 받을 수 있다. */
    @Test
    void snapshotInsertFailureRollsBackTheAuctionAndAllowsRetry() {
        long seller = sellerWithWallet();
        long item = itemOwnedBy(seller);
        UUID key = UUID.randomUUID();
        db.sql("INSERT INTO item_instance_options VALUES (:item, 'ATTACK_POWER', 9979)")
                .bind("item", item).then().block(WAIT);
        db.sql("ALTER TABLE auction_item_options ADD CONSTRAINT test_snapshot_rejected CHECK (value <> 9979)")
                .then().block(WAIT);
        try {
            assertThatThrownBy(() -> register(seller, item, 500, 12, key)).hasMessageContaining("test_snapshot_rejected");
            assertThat(countForKey(seller, key)).isZero();
            assertThat(countForItem(item)).isZero();
        } finally {
            db.sql("ALTER TABLE auction_item_options DROP CONSTRAINT test_snapshot_rejected").then().block(WAIT);
        }
        var retried = (Registered) register(seller, item, 500, 12, key);
        assertThat(snapshot(retried.auctionId())).containsExactly("0:ATTACK_POWER:9979");
    }

    private List<String> snapshot(long auction) {
        return db.sql("""
                SELECT a.item_enhancement_level || ':' || o.option_code || ':' || o.value
                FROM auctions a JOIN auction_item_options o ON o.auction_id = a.id
                WHERE a.id = :auction ORDER BY o.option_code
                """).bind("auction", auction).map(row -> row.get(0, String.class)).all().collectList().block(WAIT);
    }

    /** 실제 DB에서 경매를 마감한 뒤에도 기존 201을 재생하고 변경된 요청은 충돌로 처리하는지 확인한다. */
    @Test
    void httpReplayAfterClosingReturnsTheSameCreatedResponseAndRejectsChangedContent() {
        long seller = sellerWithWallet();
        long item = itemOwnedBy(seller);
        UUID key = UUID.randomUUID();
        var client = AuctionRegistrationControllerTest.authenticatedClient(controller, seller);
        var body = Map.of("itemId", Long.toString(item), "startingBidGold", 500, "durationHours", 24, "requestId", key);

        var first = client.post().uri("/auctions").contentType(MediaType.APPLICATION_JSON).bodyValue(body)
                .exchange().expectStatus().isCreated().expectBody().returnResult();
        long auction = number(db.sql("SELECT id FROM auctions WHERE seller_id = :seller AND registration_request_id = :key")
                .bind("seller", seller).bind("key", key));
        String location = "/auctions/" + auction;
        assertThat(first.getResponseHeaders().getFirst(HttpHeaders.LOCATION)).isEqualTo(location);
        closeAuction(auction);

        var replay = client.post().uri("/auctions").contentType(MediaType.APPLICATION_JSON).bodyValue(body)
                .exchange().expectStatus().isCreated().expectHeader().valueEquals(HttpHeaders.LOCATION, location)
                .expectBody().returnResult();
        assertThat(replay.getResponseBody()).isEqualTo(first.getResponseBody());

        var changed = Map.of("itemId", Long.toString(item), "startingBidGold", 501, "durationHours", 24, "requestId", key);
        client.post().uri("/auctions").contentType(MediaType.APPLICATION_JSON).bodyValue(changed)
                .exchange().expectStatus().isEqualTo(409).expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .expectBody().jsonPath("$.code").isEqualTo(AUCTION_REQUEST_CONFLICT.name())
                .jsonPath("$.requestId").isEqualTo(key.toString());
        assertThat(countForKey(seller, key)).isEqualTo(1);
        assertThat(countForItem(item)).isEqualTo(1);
    }

    /** 12시간과 24시간 등록의 DB 시각, 5분 유예, 소유권·지갑 잔액을 검증한다. */
    @ParameterizedTest
    @ValueSource(ints = {12, 24})
    void commitsAnOpenAuctionAndKeepsOwnershipAndGold(int hours) {
        long seller = sellerWithWallet();
        long item = itemOwnedBy(seller);
        UUID key = UUID.randomUUID();
        Instant before = databaseTime();
        var result = (Registered) register(seller, item, 500, hours, key);

        assertThat(result.listedAt()).isBetween(before, databaseTime());
        assertThat(result.startsAt()).isEqualTo(result.listedAt().plus(Duration.ofMinutes(5)));
        assertThat(result.endsAt()).isEqualTo(result.startsAt().plus(Duration.ofHours(hours)));
        assertThat(result.itemId()).isEqualTo(item);
        assertThat(result.requestId()).isEqualTo(key);
        assertThat(result.startingBidGold()).isEqualTo(500);
        assertThat(number(db.sql("""
                SELECT count(*) FROM auctions WHERE id = :id AND seller_id = :seller AND item_id = :item
                    AND registration_request_id = :key AND status = 'OPEN'
                    AND finalized_at IS NULL AND current_bid_id IS NULL AND starting_bid_gold = 500
                    AND starts_at = listed_at + INTERVAL '5 minutes'
                    AND ends_at = starts_at + make_interval(hours => :hours)
                """).bind("id", result.auctionId()).bind("seller", seller).bind("item", item)
                .bind("key", key).bind("hours", hours))).isEqualTo(1);
        assertThat(number(db.sql("SELECT owner_member_id FROM item_instances WHERE id = :id")
                .bind("id", item))).isEqualTo(seller);
        assertThat(number(db.sql("""
                SELECT count(*) FROM wallets WHERE member_id = :seller AND available_gold = 1000 AND reserved_gold = 0
                """).bind("seller", seller))).isEqualTo(1);
    }

    /** 잘못된 입력과 사용 불가 아이템이 등록 행이나 요청 키를 남기지 않는지 확인한다. */
    @Test
    void rejectsInvalidInputsAndMissingOrForeignItemsWithoutStoringTheKey() {
        long seller = sellerWithWallet();
        long item = itemOwnedBy(sellerWithWallet());
        UUID key = UUID.randomUUID();

        assertThat(register(seller, item, 0, 12, key)).isEqualTo(new Failure(AUCTION_INVALID_REQUEST));
        assertThat(register(seller, item, 1_000_000_001, 12, key)).isEqualTo(new Failure(AUCTION_INVALID_REQUEST));
        assertThat(register(seller, item, 500, 6, key)).isEqualTo(new Failure(AUCTION_INVALID_REQUEST));
        assertThat(register(seller, item, 500, 12, null)).isEqualTo(new Failure(AUCTION_INVALID_REQUEST));
        assertThat(register(seller, Long.MAX_VALUE, 500, 12, key)).isEqualTo(new Failure(AUCTION_ITEM_NOT_FOUND));
        assertThat(register(seller, item, 500, 12, key)).isEqualTo(new Failure(AUCTION_ITEM_NOT_FOUND));
        assertThat(countForKey(seller, key)).isZero();
        assertThat(countForItem(item)).isZero();
    }

    /** 기한이 지난 OPEN 경매가 보관을 유지하고 마감한 뒤 동일 요청의 등록을 허용하는지 확인한다. */
    @Test
    void expiredOpenAuctionStillBlocksRegistrationAndRejectionDoesNotConsumeKey() {
        long seller = sellerWithWallet();
        long item = itemOwnedBy(seller);
        long legacyAuction = number(db.sql("""
                INSERT INTO auctions (seller_id, item_id, starting_bid_gold, status, listed_at, starts_at, ends_at)
                VALUES (:seller, :item, 500, 'OPEN', CURRENT_TIMESTAMP - INTERVAL '13 hours 5 minutes',
                        CURRENT_TIMESTAMP - INTERVAL '13 hours', CURRENT_TIMESTAMP - INTERVAL '1 hour')
                RETURNING id
                """).bind("seller", seller).bind("item", item));
        UUID key = UUID.randomUUID();

        assertThat(register(seller, item, 500, 12, key)).isEqualTo(new Failure(AUCTION_ITEM_ALREADY_LISTED));
        assertThat(countForKey(seller, key)).isZero();
        assertThat(countForItem(item)).isEqualTo(1);

        closeAuction(legacyAuction);
        assertThat(register(seller, item, 500, 12, key)).isInstanceOf(Registered.class);
        assertThat(countForKey(seller, key)).isEqualTo(1);
    }

    /** 상태와 소유자 변경 후에도 원래 결과를 재생하며 아이템·시작가·기간 변경은 거절하는지 확인한다. */
    @Test
    void replaysOriginalRegistrationAfterStatusAndOwnerChangeAndRejectsChangedFields() {
        long seller = sellerWithWallet();
        long otherSeller = sellerWithWallet();
        long item = itemOwnedBy(seller);
        long secondItem = itemOwnedBy(seller);
        UUID key = UUID.randomUUID();
        var original = (Registered) register(seller, item, 500, 12, key);
        closeAuction(original.auctionId());
        db.sql("UPDATE item_instances SET owner_member_id = :owner WHERE id = :item")
                .bind("owner", otherSeller).bind("item", item).then().block(WAIT);

        assertThat(register(seller, item, 500, 12, key)).isEqualTo(original);
        assertThat(register(seller, item, 501, 12, key)).isEqualTo(new Failure(AUCTION_REQUEST_CONFLICT));
        assertThat(register(seller, item, 500, 24, key)).isEqualTo(new Failure(AUCTION_REQUEST_CONFLICT));
        assertThat(register(seller, secondItem, 500, 12, key)).isEqualTo(new Failure(AUCTION_REQUEST_CONFLICT));
        assertThat(countForKey(seller, key)).isEqualTo(1);
        assertThat(countForItem(secondItem)).isZero();
        assertThat(register(otherSeller, item, 500, 12, key)).isInstanceOf(Registered.class);
    }

    /** 같은 아이템의 실제 락 경합에서 한 건만 생성되고, 두 번째 응답은 요청 키에 따라 달라지는지 검증한다. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void concurrentRequestsForOneItemReplayOrRejectButCreateOneAuction(boolean sameKey) throws Exception {
        long seller = sellerWithWallet();
        long item = itemOwnedBy(seller);
        UUID key = UUID.randomUUID();
        UUID otherKey = sameKey ? key : UUID.randomUUID();

        // 세 번째 연결이 먼저 아이템을 잠근다. 실제로 두 요청이 대기하는 것을 본 뒤 락을 풀어 경합을 재현한다.
        try (var blocker = openTransaction()) {
            lockItem(blocker, item);
            var submissions = Mono.zip(service.register(seller, item, 500, 12, key),
                    service.register(seller, item, 500, 12, otherKey)).toFuture();
            try {
                awaitBlockedQueries("SELECT owner_member_id FROM item_instances%", 2);
                blocker.commit();
                var results = submissions.get(WAIT.toMillis(), TimeUnit.MILLISECONDS);
                if (sameKey) {
                    assertThat(results.getT1()).isInstanceOf(Registered.class).isEqualTo(results.getT2());
                } else {
                    assertThat(results.toList()).contains(new Failure(AUCTION_ITEM_ALREADY_LISTED));
                    assertThat(results.toList()).filteredOn(Registered.class::isInstance).hasSize(1);
                }
                assertThat(countForItem(item)).isEqualTo(1);
            } finally {
                submissions.cancel(true);
            }
        }
    }

    /** 서로 다른 아이템으로 들어온 같은 판매자·요청 키가 DB 유일 제약에서 경합하는지 검증한다. */
    @Test
    void concurrentSameKeyAcrossDifferentItemsUsesTheSellerUniqueConstraint() throws Exception {
        long seller = sellerWithWallet();
        long firstItem = itemOwnedBy(seller);
        long secondItem = itemOwnedBy(seller);
        UUID key = UUID.randomUUID();

        // winner는 같은 키를 먼저 삽입하는 JDBC 트랜잭션이다.
        // 두 요청은 서로 다른 아이템을 사용하므로 뒤의 INSERT는 아이템 락이 아니라 판매자별 유일 키에서 대기한다.
        try (var winner = openTransaction();
                var insert = winner.prepareStatement("""
                        INSERT INTO auctions (seller_id, item_id, registration_request_id, starting_bid_gold, status,
                                              listed_at, starts_at, ends_at)
                        VALUES (?, ?, ?, 500, 'OPEN', CURRENT_TIMESTAMP,
                                CURRENT_TIMESTAMP + INTERVAL '5 minutes',
                                CURRENT_TIMESTAMP + INTERVAL '12 hours 5 minutes')
                        """)) {
            insert.setLong(1, seller);
            insert.setLong(2, firstItem);
            insert.setObject(3, key);
            assertThat(insert.executeUpdate()).isEqualTo(1);

            var submission = service.register(seller, secondItem, 500, 12, key).toFuture();
            try {
                awaitBlockedQueries("WITH registration_time AS MATERIALIZED%", 1);
                winner.commit();
                assertThat(submission.get(WAIT.toMillis(), TimeUnit.MILLISECONDS))
                        .isEqualTo(new Failure(AUCTION_REQUEST_CONFLICT));
            } finally {
                submission.cancel(true);
            }
        }
        assertThat(countForKey(seller, key)).isEqualTo(1);
        assertThat(countForItem(firstItem)).isEqualTo(1);
        assertThat(countForItem(secondItem)).isZero();
    }

    /** 아이템 락 대기 초과 뒤에도 확정 기록 없이 같은 요청을 다시 처리할 수 있는지 확인한다. */
    @Test
    void lockTimeoutLeavesNothingAndSameRequestCanSucceedAfterRollback() throws SQLException {
        long seller = sellerWithWallet();
        long item = itemOwnedBy(seller);
        UUID key = UUID.randomUUID();

        try (var blocker = openTransaction()) {
            lockItem(blocker, item);
            assertThat(register(seller, item, 500, 12, key)).isEqualTo(new Failure(AUCTION_REGISTRATION_LOCK_TIMEOUT));
            assertThat(countForKey(seller, key)).isZero();
            assertThat(countForItem(item)).isZero();
            blocker.rollback();
        }
        assertThat(register(seller, item, 500, 12, key)).isInstanceOf(Registered.class);
    }

    /** 실제 데드락에서 503과 한 번의 시도, 롤백 후 동일 요청의 성공을 확인한다. */
    @Test
    void realDeadlockReturns503AfterOneAttemptAndSameRequestCanSucceedLater() throws Exception {
        long seller = sellerWithWallet();
        long item = itemOwnedBy(seller);
        UUID key = UUID.randomUUID();
        var client = registrationClient(seller);

        try (var probe = new RegistrationCommitProbe(key, """
                PERFORM set_config('deadlock_timeout', '400ms', true);
                PERFORM pg_advisory_xact_lock(NEW.item_id);
                """); var competitor = openTransaction()) {
            int competitorPid = holdAdvisoryLock(competitor, item);
            var response = Mono.fromCallable(() -> postRegistration(client, item, key))
                    .subscribeOn(Schedulers.boundedElastic()).toFuture();
            try {
                // xid는 등록 트랜잭션의 ID다. 데드락 응답을 받은 뒤 DB가 이 트랜잭션을 롤백했는지 확인하는 데 쓴다.
                String xid = awaitAdvisoryWait(competitorPid);
                // 등록은 아이템 락을 보유한 채 advisory lock을 기다린다. 경쟁 트랜잭션에서 같은 아이템을 요청해 순환 대기를 만든다.
                lockItem(competitor, item);
                competitor.rollback();

                assertRetryableFailure(response.get(WAIT.toMillis(), TimeUnit.MILLISECONDS),
                        AUCTION_REGISTRATION_DEADLOCK, key);
                var state = db.sql("SELECT pg_xact_status(CAST(:xid AS xid8))")
                        .bind("xid", xid).map(row -> row.get(0, String.class)).one().block(WAIT);
                assertThat(state).isEqualTo("aborted");
                assertThat(probe.attempts()).isEqualTo(1);
                assertThat(countForKey(seller, key)).isZero();
                assertThat(countForItem(item)).isZero();

                postRegistration(client, item, key).expectStatus().isCreated();
                assertThat(probe.attempts()).isEqualTo(2);
                assertThat(countForKey(seller, key)).isEqualTo(1);
            } finally {
                response.cancel(true);
            }
        }
    }

    /** 지연된 커밋까지 전체 5초 한도가 적용되고 서버가 경매 행을 남기지 않는지 검증한다. */
    @Test
    void fiveSecondDeadlineIncludesCommitAndRollsBackTheRegistration() throws SQLException {
        long seller = sellerWithWallet();
        long item = itemOwnedBy(seller);
        UUID key = UUID.randomUUID();
        var client = registrationClient(seller);

        try (var probe = new RegistrationCommitProbe(key, "PERFORM pg_sleep(8);")) {
            // HTTP 요청부터 응답까지 잰다. 커밋 지연도 요청 전체 제한에 포함되는지 확인한다.
            long started = System.nanoTime();
            var response = postRegistration(client, item, key);
            long elapsedMillis = Duration.ofNanos(System.nanoTime() - started).toMillis();

            assertRetryableFailure(response, AUCTION_REGISTRATION_PROCESSING_TIMEOUT, key);
            assertThat(elapsedMillis).isBetween(4_800L, 6_750L);
            assertThat(probe.attempts()).isEqualTo(1);
            assertThat(countForKey(seller, key)).isZero();
            assertThat(countForItem(item)).isZero();

            // 트리거가 첫 시도만 지연시킨 상태로 같은 요청을 보내 락 해제와 재처리를 확인한다.
            postRegistration(client, item, key).expectStatus().isCreated();
            assertThat(probe.attempts()).isEqualTo(2);
            assertThat(countForKey(seller, key)).isEqualTo(1);
            assertThat(countForItem(item)).isEqualTo(1);
        }
    }

    /** Flyway V2 적용과 마감 상태에도 유지되는 판매자별 요청 키 유일성을 검사한다. */
    @Test
    void appliesV2AndRejectsDuplicateSellerKeyEvenOnClosedAuctions() {
        assertThat(number(db.sql("SELECT count(*) FROM flyway_schema_history WHERE version = '2' AND success")))
                .isEqualTo(1);
        long seller = sellerWithWallet();
        long item = itemOwnedBy(seller);
        long secondItem = itemOwnedBy(seller);
        UUID key = UUID.randomUUID();
        var original = (Registered) register(seller, item, 500, 12, key);
        closeAuction(original.auctionId());

        assertThatThrownBy(() -> db.sql("""
                INSERT INTO auctions (seller_id, item_id, registration_request_id, starting_bid_gold, status,
                                      listed_at, starts_at, ends_at)
                VALUES (:seller, :item, :key, 500, 'OPEN', CURRENT_TIMESTAMP,
                        CURRENT_TIMESTAMP + INTERVAL '5 minutes', CURRENT_TIMESTAMP + INTERVAL '12 hours 5 minutes')
                """).bind("seller", seller).bind("item", secondItem).bind("key", key).then().block(WAIT))
                .isInstanceOf(DuplicateKeyException.class).hasMessageContaining("auctions_seller_registration_request_key");
        assertThat(countForKey(seller, key)).isEqualTo(1);
    }

    /** 동기 테스트에서 등록 서비스가 반환한 결과를 제한 시간 안에 얻는다. */
    private RegistrationResult register(long seller, long item, long amount, int hours, UUID key) {
        return service.register(seller, item, amount, hours, key).block(WAIT);
    }

    /** 서버 principal과 DB 지연 검증에 필요한 응답 대기 시간을 설정한다. */
    private WebTestClient registrationClient(long seller) {
        return AuctionRegistrationControllerTest.authenticatedClient(controller, seller)
                .mutate().responseTimeout(WAIT).build();
    }

    /** 동일한 등록 본문으로 HTTP 요청을 보내 재시도와 최초 요청을 비교할 수 있게 한다. */
    private WebTestClient.ResponseSpec postRegistration(WebTestClient client, long item, UUID key) {
        return client.post().uri("/auctions").contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("itemId", Long.toString(item), "startingBidGold", 500,
                        "durationHours", 12, "requestId", key))
                .exchange();
    }

    /** 등록의 일시적 실패 코드, 503 헤더와 Problem Details 본문을 검증한다. */
    private void assertRetryableFailure(WebTestClient.ResponseSpec response, RegistrationResult.Code code, UUID key) {
        response.expectStatus().isEqualTo(503)
                .expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .expectHeader().valueEquals(HttpHeaders.RETRY_AFTER, "1")
                .expectBody()
                .jsonPath("$.status").isEqualTo(503)
                .jsonPath("$.code").isEqualTo(code.name())
                .jsonPath("$.requestId").isEqualTo(key.toString())
                .jsonPath("$.retryable").isEqualTo(true)
                .jsonPath("$.errors").doesNotHaveJsonPath();
    }

    /** 경쟁 JDBC 연결에서 트랜잭션 수준의 advisory lock을 쥐고 세션 PID를 반환한다. */
    private int holdAdvisoryLock(Connection connection, long item) throws SQLException {
        try (var settings = connection.createStatement();
                var hold = connection.prepareStatement("SELECT pg_backend_pid(), pg_advisory_xact_lock(?)")) {
            // 경쟁 연결의 감지를 늦춰 등록 쪽 PostgreSQL 세션이 먼저 데드락을 감지하도록 한다.
            settings.execute("SET LOCAL deadlock_timeout = '10s'");
            hold.setLong(1, item);
            hold.setQueryTimeout(3);
            try (var row = hold.executeQuery()) {
                assertThat(row.next()).isTrue();
                return row.getInt(1);
            }
        }
    }

    /** 경쟁 세션에 차단된 등록 백엔드에서 유효한 XID도 관찰될 때까지 기다린다. */
    private String awaitAdvisoryWait(int competitorPid) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
        AdvisoryWait lastWait = null;
        do {
            // 활동 상태에서 읽은 XID와 현재 락 대기가 같은 시점의 값이라는 보장은 없다.
            AdvisoryWait wait = db.sql("""
                    SELECT pid, state, backend_xid::text AS xid FROM pg_stat_activity
                    WHERE wait_event_type = 'Lock' AND wait_event = 'advisory'
                      AND :competitor = ANY(pg_blocking_pids(pid))
                    """).bind("competitor", competitorPid)
                    .map(row -> new AdvisoryWait(row.get("pid", Integer.class), row.get("state", String.class),
                            row.get("xid", String.class)))
                    .one().block(WAIT);
            if (wait != null) {
                if (wait.xid() != null) {
                    return wait.xid();
                }
                lastWait = wait;
            }
            Thread.sleep(15);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("Registration advisory wait with a valid XID was not observed; blockerPid="
                + competitorPid + ", lastWait=" + lastWait);
    }

    /** XID가 아직 보이지 않는 대기도 R2DBC에서 객체로 전달하고 진단에 남긴다. */
    private record AdvisoryWait(int blockedPid, String backendState, String xid) {
    }

    /** 지정한 요청 키의 첫 커밋에만 데드락이나 지연을 주입하는 테스트 장치다. */
    private final class RegistrationCommitProbe implements AutoCloseable {
        /** 주어진 요청 키의 첫 커밋에서만 지정한 SQL이 실행되도록 테스트 트리거를 설치한다. */
        RegistrationCommitProbe(UUID key, String firstAttempt) throws SQLException {
            try (var connection = openTransaction(); var ddl = connection.createStatement()) {
                ddl.setQueryTimeout((int) WAIT.toSeconds());
                ddl.execute("CREATE SEQUENCE test_registration_attempts");
                ddl.execute("""
                        CREATE FUNCTION test_registration_commit() RETURNS trigger LANGUAGE plpgsql AS $$
                        BEGIN
                            IF nextval('test_registration_attempts') = 1 THEN
                                %s
                            END IF;
                            RETURN NEW;
                        END
                        $$
                        """.formatted(firstAttempt));
                ddl.execute("""
                        CREATE CONSTRAINT TRIGGER test_registration_commit AFTER INSERT ON auctions
                        DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
                        WHEN (NEW.registration_request_id = '%s'::uuid)
                        EXECUTE FUNCTION test_registration_commit()
                        """.formatted(key));
                connection.commit();
            }
        }

        /** 롤백된 시도를 포함해 테스트 트리거가 실행된 횟수를 읽는다. */
        long attempts() {
            // 시퀀스 값은 롤백 후에도 남으므로 첫 시도와 재요청의 실행 횟수를 구분할 수 있다.
            return number(db.sql("SELECT CASE WHEN is_called THEN last_value ELSE 0 END FROM test_registration_attempts"));
        }

        /** 테스트에서 설치한 트리거, 함수와 시퀀스를 정리한다. */
        @Override
        public void close() throws SQLException {
            try (var connection = openTransaction(); var ddl = connection.createStatement()) {
                ddl.setQueryTimeout((int) WAIT.toSeconds());
                ddl.execute("DROP TRIGGER test_registration_commit ON auctions");
                ddl.execute("DROP FUNCTION test_registration_commit()");
                ddl.execute("DROP SEQUENCE test_registration_attempts");
                connection.commit();
            }
        }
    }

    /** 서비스 연결과 독립된 JDBC 트랜잭션을 연다. */
    private Connection openTransaction() throws SQLException {
        var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        connection.setAutoCommit(false);
        return connection;
    }

    /** 테스트 트랜잭션이 지정 아이템 행을 잠그게 한다. */
    private void lockItem(Connection connection, long item) throws SQLException {
        try (var statement = connection.prepareStatement("SELECT id FROM item_instances WHERE id = ? FOR NO KEY UPDATE")) {
            statement.setLong(1, item);
            statement.setQueryTimeout(3);
            try (var rows = statement.executeQuery()) {
                assertThat(rows.next()).isTrue();
            }
        }
    }

    /** PostgreSQL이 보고한 행 또는 유일 키의 락 대기가 관찰될 때까지 기다린다. */
    private void awaitBlockedQueries(String queryPrefix, int expected) throws InterruptedException {
        // queryPrefix로 등록 단계의 SQL을 고르고, pg_blocking_pids로 락을 기다리는 백엔드만 센다.
        long deadline = System.nanoTime() + Duration.ofMillis(1500).toNanos();
        do {
            long count = number(db.sql("""
                    SELECT count(*) FROM pg_stat_activity
                    WHERE wait_event_type = 'Lock' AND query LIKE :queryPrefix
                        AND cardinality(pg_blocking_pids(pid)) > 0
                    """).bind("queryPrefix", queryPrefix));
            if (count == expected) {
                return;
            }
            Thread.sleep(15);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("Expected " + expected + " blocked PostgreSQL queries matching " + queryPrefix);
    }

    /** 초기 공급량과 일치하는 1,000 Gold 지갑이 설정된 판매자를 만든다. */
    private long sellerWithWallet() {
        return number(db.sql("""
                WITH member AS (
                    INSERT INTO members (display_name, created_at) VALUES ('seller', CURRENT_TIMESTAMP) RETURNING id
                ), funding AS (
                    UPDATE gold_supply SET outstanding_gold = outstanding_gold + 1000 WHERE id = 1 RETURNING id
                )
                INSERT INTO wallets (member_id, available_gold, reserved_gold)
                SELECT member.id, 1000, 0 FROM member CROSS JOIN funding RETURNING member_id
                """));
    }

    /** 지정 판매자가 소유하는 테스트 아이템 한 건을 만든다. */
    private long itemOwnedBy(long seller) {
        return number(db.sql("""
                WITH definition AS (
                    INSERT INTO item_definitions (code, name) VALUES (:code, 'Sword') RETURNING id
                )
                INSERT INTO item_instances (item_definition_id, owner_member_id)
                SELECT id, :seller FROM definition RETURNING id
                """).bind("code", UUID.randomUUID().toString()).bind("seller", seller));
    }

    /** 등록 시각을 둘러싼 비교 기준으로 PostgreSQL의 현재 시각을 읽는다. */
    private Instant databaseTime() {
        return db.sql("SELECT clock_timestamp()").map(row -> row.get(0, OffsetDateTime.class).toInstant())
                .one().block(WAIT);
    }

    /** 입찰 없는 테스트 경매를 마감 상태로 바꿔 마감 이후 시나리오를 준비한다. */
    private void closeAuction(long auction) {
        db.sql("UPDATE auctions SET status = 'CLOSED', finalized_at = clock_timestamp() WHERE id = :id")
                .bind("id", auction).then().block(WAIT);
    }

    /** 판매자별 등록 요청 키로 저장된 경매 수를 읽는다. */
    private long countForKey(long seller, UUID key) {
        return number(db.sql("SELECT count(*) FROM auctions WHERE seller_id = :seller AND registration_request_id = :key")
                .bind("seller", seller).bind("key", key));
    }

    /** 아이템에 연결된 모든 경매 수를 읽는다. */
    private long countForItem(long item) {
        return number(db.sql("SELECT count(*) FROM auctions WHERE item_id = :item").bind("item", item));
    }

    /** SQL 결과의 첫 열을 하나의 long 값으로 읽는다. */
    private long number(DatabaseClient.GenericExecuteSpec query) {
        return query.map(row -> row.get(0, Long.class)).one().block(WAIT);
    }
}
