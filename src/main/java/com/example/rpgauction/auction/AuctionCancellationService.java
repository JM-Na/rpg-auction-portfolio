package com.example.rpgauction.auction;

import static com.example.rpgauction.db.PostgresTimeouts.cleanupTimeoutMillis;
import static com.example.rpgauction.db.PostgresTimeouts.hasSqlState;
import static com.example.rpgauction.db.PostgresTimeouts.isProcessingTimeout;

import java.time.Duration;

import org.springframework.stereotype.Service;
import org.springframework.transaction.ReactiveTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.reactive.TransactionalOperator;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import reactor.core.publisher.Mono;

import com.example.rpgauction.auction.CancellationResult.Cancelled;
import com.example.rpgauction.auction.CancellationResult.Code;
import com.example.rpgauction.auction.CancellationResult.Failure;
import com.example.rpgauction.auction.CancellationStore.LockedAuction;

/** 경매 등록 취소를 한 트랜잭션으로 처리하고 기존 취소 결과를 재생한다. */
@Service
public class AuctionCancellationService {

    private static final Duration PROCESSING_TIMEOUT = Duration.ofSeconds(5);

    private final CancellationStore store;
    private final TransactionalOperator transaction;

    /** 동시 요청이 먼저 커밋된 경매 상태를 읽을 수 있도록 READ COMMITTED를 사용한다. */
    AuctionCancellationService(CancellationStore store, ReactiveTransactionManager transactionManager) {
        this.store = store;
        var definition = new DefaultTransactionDefinition();
        definition.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.transaction = TransactionalOperator.create(transactionManager, definition);
    }

    /** 인증된 회원의 취소를 시작한다. 요청 전체 제한을 적용하려면 외부 트랜잭션 없이 호출한다. */
    public Mono<CancellationResult> cancel(long memberId, long auctionId) {
        if (auctionId <= 0) {
            return failure(Code.AUCTION_CANCEL_INVALID_REQUEST);
        }
        return Mono.defer(() -> {
            // 경과 시간으로 정한 시한을 사용하고 연결 대기와 커밋을 전체 제한에 포함한다.
            long deadline = System.nanoTime() + PROCESSING_TIMEOUT.toNanos();
            return Mono.defer(() -> cancelOnce(memberId, auctionId, deadline))
                    .as(transaction::transactional)
                    .timeout(PROCESSING_TIMEOUT, failure(Code.AUCTION_CANCEL_PROCESSING_TIMEOUT))
                    // DB 오류는 트랜잭션이 롤백 경로를 거친 뒤 결과로 변환한다.
                    .onErrorResume(error -> isProcessingTimeout(error, deadline),
                            error -> failure(Code.AUCTION_CANCEL_PROCESSING_TIMEOUT))
                    .onErrorResume(error -> hasSqlState(error, "55P03"),
                            error -> failure(Code.AUCTION_CANCEL_LOCK_TIMEOUT))
                    .onErrorResume(error -> hasSqlState(error, "40P01"),
                            error -> failure(Code.AUCTION_CANCEL_DEADLOCK));
        });
    }

    /** 남은 시간 안에서 경매를 잠그고 취소 가능 여부를 판정한다. */
    private Mono<CancellationResult> cancelOnce(long memberId, long auctionId, long deadline) {
        long remainingNanos = deadline - System.nanoTime();
        if (remainingNanos <= 0) {
            return failure(Code.AUCTION_CANCEL_PROCESSING_TIMEOUT);
        }
        return store.setTimeouts(cleanupTimeoutMillis(remainingNanos))
                .then(store.lockAuction(auctionId))
                .flatMap(auction -> cancelLockedAuction(memberId, auctionId, auction))
                .switchIfEmpty(failure(Code.AUCTION_NOT_FOUND));
    }

    /** 판매자를 먼저 확인하고 최초 취소와 기존 결과 재생을 구분한다. */
    private Mono<CancellationResult> cancelLockedAuction(long memberId, long auctionId, LockedAuction auction) {
        if (memberId != auction.sellerId()) {
            return failure(Code.AUCTION_CANCEL_FORBIDDEN);
        }
        return switch (auction.status()) {
            // 재생은 원래 경매 행만 사용한다. 그 아이템이 재등록된 경우에도 새 경매와 경합하지 않는다.
            case "CANCELLED" -> Mono.just(new Cancelled(auctionId, auction.finalizedAt()));
            case "CLOSED" -> failure(Code.AUCTION_CANCEL_ALREADY_CLOSED);
            case "OPEN" -> store.lockItem(auction.itemId())
                    .then(store.cancelBeforeStartsAt(auctionId))
                    .<CancellationResult>map(cancelledAt -> new Cancelled(auctionId, cancelledAt))
                    .switchIfEmpty(failure(Code.AUCTION_CANCEL_WINDOW_EXPIRED));
            default -> Mono.error(new IllegalStateException("Unexpected auction status: " + auction.status()));
        };
    }

    /** 정상 거절 또는 일시적 실패를 사유 코드로 반환한다. */
    private static Mono<CancellationResult> failure(Code code) {
        return Mono.just(new Failure(code));
    }
}
