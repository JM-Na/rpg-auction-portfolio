package com.example.rpgauction.auction;

import static com.example.rpgauction.db.PostgresTimeouts.cleanupTimeoutMillis;
import static com.example.rpgauction.db.PostgresTimeouts.hasSqlState;
import static com.example.rpgauction.db.PostgresTimeouts.isProcessingTimeout;

import java.time.Duration;
import java.util.List;

import org.springframework.stereotype.Service;
import org.springframework.transaction.ReactiveTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.reactive.TransactionalOperator;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import com.example.rpgauction.auction.SettlementResult.Failed;
import com.example.rpgauction.auction.SettlementResult.FailureReason;
import com.example.rpgauction.auction.SettlementResult.SkipReason;
import com.example.rpgauction.auction.SettlementResult.Skipped;
import com.example.rpgauction.auction.SettlementResult.Sold;
import com.example.rpgauction.auction.SettlementResult.Unsold;
import com.example.rpgauction.auction.SettlementStore.HighestBid;
import com.example.rpgauction.auction.SettlementStore.LockedAuction;

/** 경매 한 건의 낙찰 또는 유찰을 원자적으로 확정한다. */
@Service
public class AuctionSettlementService {

    private static final Duration PROCESSING_TIMEOUT = Duration.ofSeconds(5);
    private static final String LOCK_TIMEOUT = "55P03";
    private static final String DEADLOCK = "40P01";
    private static final String TRANSACTION_TIMEOUT = "25P04";
    private static final String CONNECTION_FAILURE = "08006";

    private final SettlementStore store;
    private final TransactionalOperator transaction;

    /** 뒤따른 동시 마감이 앞선 커밋을 확인할 수 있도록 READ COMMITTED를 사용한다. */
    AuctionSettlementService(SettlementStore store, ReactiveTransactionManager transactionManager) {
        this.store = store;
        var definition = new DefaultTransactionDefinition();
        definition.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.transaction = TransactionalOperator.create(transactionManager, definition);
    }

    /** 경매 한 건을 한 번 처리한다. 호출자는 배치 전체를 외부 트랜잭션으로 감싸지 않는다. */
    public Mono<SettlementResult> settle(long auctionId) {
        return Mono.defer(() -> {
            long deadline = System.nanoTime() + PROCESSING_TIMEOUT.toNanos();
            var timedOut = new Failed(FailureReason.PROCESSING_TIMEOUT, null);
            // 트랜잭션 바깥에서 전체 시간을 제한하고, 실패 결과는 롤백 경로를 지난 뒤 반환한다.
            return Mono.defer(() -> settleOnce(auctionId, deadline))
                    .as(transaction::transactional)
                    .timeout(PROCESSING_TIMEOUT, Mono.just(timedOut))
                    .onErrorResume(error -> isProcessingTimeout(error, deadline),
                            error -> Mono.just(new Failed(FailureReason.PROCESSING_TIMEOUT,
                                    hasSqlState(error, TRANSACTION_TIMEOUT) ? TRANSACTION_TIMEOUT : CONNECTION_FAILURE)))
                    .onErrorResume(error -> hasSqlState(error, LOCK_TIMEOUT),
                            error -> Mono.just(new Failed(FailureReason.LOCK_TIMEOUT, LOCK_TIMEOUT)))
                    .onErrorResume(error -> hasSqlState(error, DEADLOCK),
                            error -> Mono.just(new Failed(FailureReason.DEADLOCK, DEADLOCK)));
        });
    }

    /** 남은 시간을 DB에 적용한 뒤 현재 경매 상태를 확인한다. */
    private Mono<SettlementResult> settleOnce(long auctionId, long deadline) {
        long remainingNanos = deadline - System.nanoTime();
        if (remainingNanos <= 0) {
            return Mono.just(new Failed(FailureReason.PROCESSING_TIMEOUT, null));
        }
        return store.setTimeouts(cleanupTimeoutMillis(remainingNanos))
                .then(store.lockAuction(auctionId))
                .flatMap(auction -> settleLockedAuction(auctionId, auction))
                .switchIfEmpty(Mono.just(new Skipped(SkipReason.NOT_FOUND)));
    }

    /** 마감 완료와 취소 상태는 그대로 두고, 열린 경매는 락을 얻은 뒤 기한을 다시 확인한다. */
    private Mono<SettlementResult> settleLockedAuction(long auctionId, LockedAuction auction) {
        return switch (auction.status()) {
            case "CLOSED" -> Mono.just(new Skipped(SkipReason.ALREADY_CLOSED));
            case "CANCELLED" -> Mono.just(new Skipped(SkipReason.CANCELLED));
            case "OPEN" -> store.isDue(auction.endsAt()).flatMap(due -> {
                if (!due) {
                    return Mono.just(new Skipped(SkipReason.NOT_DUE));
                }
                if (auction.currentBidId() == null) {
                    return lockOwnedItem(auction).then(store.closeAuction(auctionId))
                            .map(finalizedAt -> new Unsold(auctionId, finalizedAt));
                }
                return store.highestBid(auctionId, auction.currentBidId())
                        .flatMap(highest -> settleSale(auctionId, auction, highest));
            });
            default -> Mono.error(new SettlementInvariantViolation("auction_status", "Unexpected auction status: " + auction.status()));
        };
    }

    /** 지갑 순서와 아이템 소유권을 확인한 뒤 낙찰 관련 변경을 연결한다. */
    private Mono<SettlementResult> settleSale(long auctionId, LockedAuction auction, HighestBid highest) {
        long sellerId = auction.sellerId();
        long winnerId = highest.bidderId();
        if (winnerId == sellerId) {
            return Mono.error(new SettlementInvariantViolation("highest_bid", "Seller is the highest bidder for auction " + auctionId));
        }
        // 두 경매의 판매자와 낙찰자가 뒤바뀌어도 지갑 획득 순서는 동일하다.
        var memberIds = List.of(Math.min(sellerId, winnerId), Math.max(sellerId, winnerId));
        return Flux.fromIterable(memberIds).concatMap(store::lockWallet).then()
                .then(lockOwnedItem(auction))
                .then(store.debitReservation(winnerId, highest.amount()))
                .then(store.creditSeller(sellerId, highest.amount()))
                .then(store.transferItem(auction.itemId(), sellerId, winnerId))
                .then(store.closeAuction(auctionId))
                .map(finalizedAt -> new Sold(auctionId, winnerId, highest.amount(), finalizedAt));
    }

    /** 보관 아이템의 소유자가 판매자와 일치하는지 락을 얻어 검증한다. */
    private Mono<Void> lockOwnedItem(LockedAuction auction) {
        return store.lockItemAndReadOwner(auction.itemId()).flatMap(ownerId -> ownerId == auction.sellerId()
                ? Mono.empty()
                : Mono.error(new SettlementInvariantViolation("item_ownership", "Unexpected owner for auction item " + auction.itemId())));
    }
}
