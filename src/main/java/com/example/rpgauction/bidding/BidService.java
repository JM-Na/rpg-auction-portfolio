package com.example.rpgauction.bidding;

import static com.example.rpgauction.db.PostgresTimeouts.cleanupTimeoutMillis;
import static com.example.rpgauction.db.PostgresTimeouts.hasSqlState;
import static com.example.rpgauction.db.PostgresTimeouts.isProcessingTimeout;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.springframework.stereotype.Service;
import org.springframework.transaction.ReactiveTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.reactive.TransactionalOperator;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;

import com.example.rpgauction.bidding.BidResult.Accepted;
import com.example.rpgauction.bidding.BidResult.Code;
import com.example.rpgauction.bidding.BidResult.Failure;
import com.example.rpgauction.bidding.BidStore.Auction;
import com.example.rpgauction.bidding.BidStore.HighestBid;
import com.example.rpgauction.bidding.BidStore.StoredRequest;

/** 경매와 지갑을 잠근 뒤 입찰의 Gold 및 멱등성 결과를 한 트랜잭션으로 확정한다. */
@Service
public class BidService {

    static final long MAX_BID = 1_000_000_000L;
    private static final String ACCEPTED = "ACCEPTED";
    private static final String DEADLOCK = "40P01";
    private static final String LOCK_TIMEOUT = "55P03";
    private static final Duration PROCESSING_TIMEOUT = Duration.ofSeconds(5);

    private final BidStore store;
    private final TransactionalOperator transaction;

    /** 입찰 시도마다 READ COMMITTED를 사용하는 트랜잭션 경계를 준비한다. */
    BidService(BidStore store, ReactiveTransactionManager transactionManager) {
        this.store = store;
        var definition = new DefaultTransactionDefinition();
        definition.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.transaction = TransactionalOperator.create(transactionManager, definition);
    }

    /**
     * 인증된 회원의 입찰을 실행하고, 확정 결과나 일시적 실패를 호출자에게 반환한다.
     * 각 시도가 새 트랜잭션을 시작할 수 있도록 외부 트랜잭션 없이 호출한다.
     */
    public Mono<BidResult> placeBid(long memberId, long auctionId, UUID requestId, long amount) {
        if (requestId == null || auctionId <= 0 || amount < 1 || amount > MAX_BID) {
            return Mono.just(new Failure(Code.BID_INVALID_REQUEST));
        }

        var command = new Command(memberId, auctionId, requestId, amount);
        return Mono.defer(() -> {
            // deadline은 연결을 얻기 전 한 번 정하는 요청 전체 마감 지점이다.
            long deadline = System.nanoTime() + PROCESSING_TIMEOUT.toNanos();
            var timedOut = new Failure(Code.BID_PROCESSING_TIMEOUT);
            // 각 시도만 트랜잭션에 포함된다. 경계 밖의 데드락 재시도는 롤백 이후에 같은 입력을 다시 처리한다.
            // 전체 타이머는 연결 대기와 커밋뿐 아니라 백오프와 모든 재시도를 포함한다.
            return Mono.defer(() -> deadline - System.nanoTime() <= 0
                            ? Mono.<BidResult>just(timedOut)
                            : Mono.defer(() -> processOnce(command, deadline)).as(transaction::transactional))
                    .retryWhen(deadlockRetry())
                    .timeout(PROCESSING_TIMEOUT, Mono.just(timedOut))
                    .onErrorResume(error -> isProcessingTimeout(error, deadline),
                            error -> Mono.just(timedOut))
                    .onErrorResume(error -> hasSqlState(error, DEADLOCK),
                            error -> Mono.just(new Failure(Code.BID_RETRY_EXHAUSTED)))
                    .onErrorResume(error -> hasSqlState(error, LOCK_TIMEOUT),
                            error -> Mono.just(new Failure(Code.BID_LOCK_TIMEOUT)));
        });
    }

    /** 남은 시간 안에서 경매를 잠그고 기존 요청을 재생하거나 새로운 입찰을 한 번 처리한다. */
    private Mono<BidResult> processOnce(Command command, long deadline) {
        // remainingNanos는 지금까지 사용한 연결 대기·백오프 등을 빼고 이번 시도가 쓸 수 있는 시간이다.
        long remainingNanos = deadline - System.nanoTime();
        if (remainingNanos <= 0) {
            return Mono.just(new Failure(Code.BID_PROCESSING_TIMEOUT));
        }
        return store.setTimeouts(cleanupTimeoutMillis(remainingNanos))
                .then(store.lockAuction(command.auctionId()))
                // 락을 기다리는 동안 앞선 요청이 커밋했다면, 락을 얻은 뒤 실행하는 별도 쿼리에서 그 결과를 읽는다.
                // 기존 결과를 우선 재생하므로 재요청 시점의 가격이나 경매 상태를 다시 판정하지 않는다.
                .flatMap(auction -> store.findRequest(command.memberId(), command.auctionId(), command.requestId())
                        .map(stored -> replay(command, stored))
                        .switchIfEmpty(Mono.defer(() -> processNew(command, auction))))
                .switchIfEmpty(Mono.just(new Failure(Code.BID_AUCTION_NOT_FOUND)));
    }

    /** 금액이 일치하면 저장된 결과를 재생하고, 차이가 있으면 요청 키 충돌을 반환한다. */
    private BidResult replay(Command command, StoredRequest stored) {
        if (stored.amount() != command.amount()) {
            return new Failure(Code.BID_REQUEST_CONFLICT);
        }
        if (ACCEPTED.equals(stored.outcome())) {
            return accepted(command, stored.bidId(), stored.acceptedAt());
        }
        return new Failure(Code.valueOf(stored.outcome()));
    }

    /** 판매자와 경매 상태를 확인하고 현재 최고 입찰을 읽어 신규 입찰을 판정한다. */
    private Mono<BidResult> processNew(Command command, Auction auction) {
        if (command.memberId() == auction.sellerId()) {
            return reject(command, Code.BID_SELLER_NOT_ALLOWED);
        }
        if ("CANCELLED".equals(auction.status())) {
            return reject(command, Code.BID_AUCTION_CANCELLED);
        }
        if ("CLOSED".equals(auction.status())) {
            return reject(command, Code.BID_AUCTION_ENDED);
        }

        // currentBidId가 null이면 Optional.empty()를 발행해, 최고 입찰이 없는 경우에도 flatMap에서 첫 입찰을 판정한다.
        Mono<Optional<HighestBid>> highestBid = auction.currentBidId() == null
                ? Mono.just(Optional.empty())
                : store.findHighestBid(auction.currentBidId()).map(Optional::of);
        return highestBid.flatMap(highest -> evaluatePrice(command, auction, highest.orElse(null)));
    }

    /** 시작가, 현재 최고가, 최고 입찰자 제한을 검사한 뒤 변경에 필요한 지갑을 잠근다. */
    private Mono<BidResult> evaluatePrice(Command command, Auction auction, HighestBid highest) {
        if (highest == null && command.amount() < auction.startingPrice()) {
            return reject(command, Code.BID_BELOW_STARTING_PRICE);
        }
        if (highest != null && command.memberId() == highest.memberId()) {
            return reject(command, Code.BID_ALREADY_HIGHEST);
        }
        if (highest != null && command.amount() <= highest.amount()) {
            return reject(command, Code.BID_NOT_ABOVE_CURRENT_PRICE);
        }
        // decisionAt은 필요한 지갑 락을 모두 얻은 뒤 읽는다. 락 대기 중 마감되면 이 시각으로 거절한다.
        return lockWallets(command.memberId(), highest)
                .flatMap(wallets -> store.databaseTime()
                        .flatMap(decisionAt -> evaluateFunds(command, auction, highest,
                                wallets.get(command.memberId()), decisionAt)));
    }

    /** 신규 입찰자와 직전 최고 입찰자의 지갑을 회원 ID 순서로 잠그고 가용 Gold를 모은다. */
    private Mono<Map<Long, Long>> lockWallets(long bidderId, HighestBid highest) {
        List<Long> members = highest == null
                ? List.of(bidderId)
                : List.of(Math.min(bidderId, highest.memberId()), Math.max(bidderId, highest.memberId()));
        // concatMap으로 실제 락 획득 순서를 직렬화한다. 결과 맵의 키는 회원 ID, 값은 가용 Gold다.
        return Flux.fromIterable(members)
                .concatMap(id -> store.lockWallet(id).map(balance -> Map.entry(id, balance)))
                .collectMap(Map.Entry::getKey, Map.Entry::getValue);
    }

    /** DB 시각과 가용 Gold를 확인하고, 예약·입찰 이력·최고 입찰·멱등성 결과를 함께 갱신한다. */
    private Mono<BidResult> evaluateFunds(Command command, Auction auction, HighestBid highest,
            long availableGold, OffsetDateTime decisionAt) {
        if (decisionAt.isBefore(auction.startsAt())) {
            return reject(command, Code.BID_AUCTION_NOT_STARTED);
        }
        if (!decisionAt.isBefore(auction.endsAt())) {
            return reject(command, Code.BID_AUCTION_ENDED);
        }
        if (availableGold < command.amount()) {
            return reject(command, Code.BID_INSUFFICIENT_GOLD);
        }

        // 양의 변경량은 신규 입찰자의 Gold를 예약한다. 음의 변경량은 직전 최고 입찰자의 예약을 해제한다.
        Mono<Void> reservation = store.changeReservation(command.memberId(), command.amount());
        if (highest != null) {
            reservation = reservation.then(store.changeReservation(highest.memberId(), -highest.amount()));
        }
        // 뒤쪽 SQL에서 실패해도 앞선 예약 변경까지 같은 트랜잭션에서 롤백된다.
        return reservation
                .then(store.insertBid(command.memberId(), command.auctionId(), command.amount(), decisionAt))
                .flatMap(bidId -> store.setCurrentBid(command.auctionId(), bidId)
                        .then(store.insertResult(command.memberId(), command.auctionId(), command.requestId(),
                                command.amount(), ACCEPTED, bidId))
                        .thenReturn(accepted(command, bidId, decisionAt)));
    }

    /** DB의 승인 시각을 UTC 기준으로 바꿔 성공 결과를 구성한다. */
    private BidResult accepted(Command command, long bidId, OffsetDateTime acceptedAt) {
        return new Accepted(bidId, command.auctionId(), command.requestId(), command.amount(), acceptedAt.toInstant());
    }

    /** 정상 거절의 사유를 기록하고 해당 트랜잭션이 커밋될 수 있게 결과 값으로 반환한다. */
    private Mono<BidResult> reject(Command command, Code code) {
        return store.insertResult(command.memberId(), command.auctionId(), command.requestId(),
                        command.amount(), code.name(), null)
                .thenReturn(new Failure(code));
    }

    /** 데드락만 최초 시도 뒤 최대 두 번 재시도하며 백오프에 무작위 편차를 적용한다. */
    private static Retry deadlockRetry() {
        return Retry.from(signals -> signals.concatMap(signal -> {
            if (!hasSqlState(signal.failure(), DEADLOCK) || signal.totalRetries() >= 2) {
                return Mono.error(signal.failure());
            }
            long baseNanos = Duration.ofMillis(signal.totalRetries() == 0 ? 50 : 100).toNanos();
            // jitter는 백오프 기준값에서 허용하는 최대 편차인 25%다.
            long jitter = baseNanos / 4;
            long delay = baseNanos + ThreadLocalRandom.current().nextLong(-jitter, jitter + 1);
            return Mono.delay(Duration.ofNanos(delay));
        }));
    }

    /** 재시도 때도 유지해야 하는 입찰 입력을 한곳에 담는다. */
    private record Command(long memberId, long auctionId, UUID requestId, long amount) {
    }
}
