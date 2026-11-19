package com.example.rpgauction.bidding;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import io.r2dbc.spi.R2dbcException;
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

@Service
public class BidService {

    static final long MAX_BID = 1_000_000_000L;
    private static final String ACCEPTED = "ACCEPTED";
    private static final String DEADLOCK = "40P01";
    private static final String LOCK_TIMEOUT = "55P03";
    private static final String TRANSACTION_TIMEOUT = "25P04";
    private static final Duration PROCESSING_TIMEOUT = Duration.ofSeconds(5);

    private final BidStore store;
    private final TransactionalOperator transaction;

    BidService(BidStore store, ReactiveTransactionManager transactionManager) {
        this.store = store;
        var definition = new DefaultTransactionDefinition();
        definition.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.transaction = TransactionalOperator.create(transactionManager, definition);
    }

    // The caller supplies the authenticated member ID and invokes this outside a transaction.
    public Mono<BidResult> placeBid(long memberId, long auctionId, UUID requestId, long amount) {
        if (requestId == null || auctionId <= 0 || amount < 1 || amount > MAX_BID) {
            return Mono.just(new Failure(Code.BID_INVALID_REQUEST));
        }

        var command = new Command(memberId, auctionId, requestId, amount);
        return Mono.defer(() -> {
            long deadline = System.nanoTime() + PROCESSING_TIMEOUT.toNanos();
            var timedOut = new Failure(Code.BID_PROCESSING_TIMEOUT);
            return Mono.defer(() -> deadline - System.nanoTime() <= 0
                            ? Mono.<BidResult>just(timedOut)
                            : Mono.defer(() -> processOnce(command, deadline)).as(transaction::transactional))
                    .retryWhen(deadlockRetry())
                    .timeout(PROCESSING_TIMEOUT, Mono.just(timedOut))
                    .onErrorResume(error -> hasSqlState(error, TRANSACTION_TIMEOUT),
                            error -> Mono.just(timedOut))
                    .onErrorResume(error -> hasSqlState(error, DEADLOCK),
                            error -> Mono.just(new Failure(Code.BID_RETRY_EXHAUSTED)))
                    .onErrorResume(error -> hasSqlState(error, LOCK_TIMEOUT),
                            error -> Mono.just(new Failure(Code.BID_LOCK_TIMEOUT)));
        });
    }

    private Mono<BidResult> processOnce(Command command, long deadline) {
        long remainingNanos = deadline - System.nanoTime();
        if (remainingNanos <= 0) {
            return Mono.just(new Failure(Code.BID_PROCESSING_TIMEOUT));
        }
        return store.setTimeouts(Math.max(1, Duration.ofNanos(remainingNanos).toMillis()))
                .then(store.lockAuction(command.auctionId()))
                .flatMap(auction -> store.findRequest(command.memberId(), command.auctionId(), command.requestId())
                        .map(stored -> replay(command, stored))
                        .switchIfEmpty(Mono.defer(() -> processNew(command, auction))))
                .switchIfEmpty(Mono.just(new Failure(Code.BID_AUCTION_NOT_FOUND)));
    }

    private BidResult replay(Command command, StoredRequest stored) {
        if (stored.amount() != command.amount()) {
            return new Failure(Code.BID_REQUEST_CONFLICT);
        }
        if (ACCEPTED.equals(stored.outcome())) {
            return accepted(command, stored.bidId(), stored.acceptedAt());
        }
        return new Failure(Code.valueOf(stored.outcome()));
    }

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

        Mono<Optional<HighestBid>> highestBid = auction.currentBidId() == null
                ? Mono.just(Optional.empty())
                : store.findHighestBid(auction.currentBidId()).map(Optional::of);
        return highestBid.flatMap(highest -> evaluatePrice(command, auction, highest.orElse(null)));
    }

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
        return lockWallets(command.memberId(), highest)
                .flatMap(wallets -> store.databaseTime()
                        .flatMap(decisionAt -> evaluateFunds(command, auction, highest,
                                wallets.get(command.memberId()), decisionAt)));
    }

    private Mono<Map<Long, Long>> lockWallets(long bidderId, HighestBid highest) {
        List<Long> members = highest == null
                ? List.of(bidderId)
                : List.of(Math.min(bidderId, highest.memberId()), Math.max(bidderId, highest.memberId()));
        return Flux.fromIterable(members)
                .concatMap(id -> store.lockWallet(id).map(balance -> Map.entry(id, balance)))
                .collectMap(Map.Entry::getKey, Map.Entry::getValue);
    }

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

        Mono<Void> reservation = store.changeReservation(command.memberId(), command.amount());
        if (highest != null) {
            reservation = reservation.then(store.changeReservation(highest.memberId(), -highest.amount()));
        }
        return reservation
                .then(store.insertBid(command.memberId(), command.auctionId(), command.amount(), decisionAt))
                .flatMap(bidId -> store.setCurrentBid(command.auctionId(), bidId)
                        .then(store.insertResult(command.memberId(), command.auctionId(), command.requestId(),
                                command.amount(), ACCEPTED, bidId))
                        .thenReturn(accepted(command, bidId, decisionAt)));
    }

    private BidResult accepted(Command command, long bidId, OffsetDateTime acceptedAt) {
        return new Accepted(bidId, command.auctionId(), command.requestId(), command.amount(), acceptedAt.toInstant());
    }

    private Mono<BidResult> reject(Command command, Code code) {
        return store.insertResult(command.memberId(), command.auctionId(), command.requestId(),
                        command.amount(), code.name(), null)
                .thenReturn(new Failure(code));
    }

    private static Retry deadlockRetry() {
        return Retry.from(signals -> signals.concatMap(signal -> {
            if (!hasSqlState(signal.failure(), DEADLOCK) || signal.totalRetries() >= 2) {
                return Mono.error(signal.failure());
            }
            long baseNanos = Duration.ofMillis(signal.totalRetries() == 0 ? 50 : 100).toNanos();
            long jitter = baseNanos / 4;
            long delay = baseNanos + ThreadLocalRandom.current().nextLong(-jitter, jitter + 1);
            return Mono.delay(Duration.ofNanos(delay));
        }));
    }

    private static boolean hasSqlState(Throwable error, String sqlState) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof R2dbcException r2dbc && sqlState.equals(r2dbc.getSqlState())) {
                return true;
            }
        }
        return false;
    }

    private record Command(long memberId, long auctionId, UUID requestId, long amount) {
    }
}
