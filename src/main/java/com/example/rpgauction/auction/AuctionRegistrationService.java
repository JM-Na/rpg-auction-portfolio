package com.example.rpgauction.auction;

import static com.example.rpgauction.db.PostgresTimeouts.cleanupTimeoutMillis;
import static com.example.rpgauction.db.PostgresTimeouts.hasSqlState;
import static com.example.rpgauction.db.PostgresTimeouts.isProcessingTimeout;

import java.time.Duration;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.ReactiveTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.reactive.TransactionalOperator;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import reactor.core.publisher.Mono;

import com.example.rpgauction.auction.RegistrationResult.Code;
import com.example.rpgauction.auction.RegistrationResult.Failure;
import com.example.rpgauction.auction.RegistrationResult.Registered;

/**
 * 같은 아이템의 등록은 아이템 행 락으로 직렬화하고, 판매자별 요청 키의 유일성은 DB 제약으로 보장한다.
 * 성공한 요청은 생성된 경매 행으로 재생하며, 등록 조건에 따른 거절은 결과 값으로 반환한다.
 */
@Service
public class AuctionRegistrationService {

    static final long MAX_STARTING_BID = 1_000_000_000L;
    private static final Duration PROCESSING_TIMEOUT = Duration.ofSeconds(5);

    private final RegistrationStore store;
    private final TransactionalOperator transaction;

    /** 등록 처리에 필요한 저장소와 READ COMMITTED 트랜잭션 경계를 준비한다. */
    AuctionRegistrationService(RegistrationStore store, ReactiveTransactionManager transactionManager) {
        this.store = store;
        var definition = new DefaultTransactionDefinition();
        // 같은 트랜잭션에서도 아이템 락을 얻은 뒤 실행하는 별도 조회는 그 전에 커밋된 결과를 볼 수 있다.
        definition.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.transaction = TransactionalOperator.create(transactionManager, definition);
    }

    /**
     * 호출자가 인증된 판매자 ID를 전달하면 이 서비스가 등록 한 건의 트랜잭션을 연다.
     * 전체 제한을 연결 대기부터 적용할 수 있도록 외부 트랜잭션 없이 호출한다.
     */
    public Mono<RegistrationResult> register(long sellerId, long itemId, long startingBidGold,
            int durationHours, UUID requestId) {
        if (itemId <= 0 || startingBidGold < 1 || startingBidGold > MAX_STARTING_BID
                || !isSupportedDuration(durationHours) || requestId == null) {
            return failure(Code.AUCTION_INVALID_REQUEST);
        }
        var command = new Command(sellerId, itemId, startingBidGold, durationHours, requestId);
        return Mono.defer(() -> {
            // deadline은 요청 구독 시점에 정하는 마감 지점이다. 시스템 시각 보정의 영향을 받지 않는 경과 시간으로 계산한다.
            long deadline = System.nanoTime() + PROCESSING_TIMEOUT.toNanos();
            // 타임아웃은 트랜잭션 바깥에 있어 연결 획득과 커밋까지 포함한다.
            // DB 오류도 경계 밖에서 응답 결과로 바꿔 롤백 경로를 거치게 한다. 데드락 재시도는 클라이언트가 맡는다.
            return Mono.defer(() -> registerOnce(command, deadline))
                    .as(transaction::transactional)
                    .timeout(PROCESSING_TIMEOUT, failure(Code.AUCTION_REGISTRATION_PROCESSING_TIMEOUT))
                    .onErrorResume(error -> isProcessingTimeout(error, deadline),
                            error -> failure(Code.AUCTION_REGISTRATION_PROCESSING_TIMEOUT))
                    .onErrorResume(error -> hasSqlState(error, "55P03"),
                            error -> failure(Code.AUCTION_REGISTRATION_LOCK_TIMEOUT))
                    .onErrorResume(error -> hasSqlState(error, "40P01"),
                            error -> failure(Code.AUCTION_REGISTRATION_DEADLOCK));
        });
    }

    /** 허용된 등록 기간인 12시간과 24시간을 판별한다. */
    static boolean isSupportedDuration(int hours) {
        return hours == 12 || hours == 24;
    }

    /** 한 트랜잭션에서 기존 성공 결과를 찾고, 그 키로 확정된 성공 기록이 없으면 새 등록으로 진행한다. */
    private Mono<RegistrationResult> registerOnce(Command command, long deadline) {
        // 연결을 얻기까지 사용한 시간을 제외한 나머지를 PostgreSQL의 트랜잭션 제한에도 전달한다.
        long remainingNanos = deadline - System.nanoTime();
        if (remainingNanos <= 0) {
            return failure(Code.AUCTION_REGISTRATION_PROCESSING_TIMEOUT);
        }
        return store.setTimeouts(cleanupTimeoutMillis(remainingNanos))
                // 성공 재생은 현재 아이템 소유권과 경매 상태에 관계없이 먼저 처리한다.
                .then(findResult(command))
                .switchIfEmpty(Mono.defer(() -> registerNew(command)));
    }

    /** 판매자 지갑을 확인하고 아이템을 잠근 뒤 멱등성 결과를 다시 확인한다. */
    private Mono<RegistrationResult> registerNew(Command command) {
        return store.walletExists(command.sellerId())
                .flatMap(exists -> {
                    if (!exists) {
                        return Mono.error(new IllegalStateException("Missing wallet for seller " + command.sellerId()));
                    }
                    return store.lockItemAndReadOwner(command.itemId());
                })
                // ownerId는 락으로 보호되는 현재 소유자다. 락 대기 중 확정된 동일 키를 거절 판정보다 먼저 확인한다.
                .flatMap(ownerId -> findResult(command)
                        .switchIfEmpty(Mono.defer(() -> registerOwnedItem(command, ownerId))))
                .switchIfEmpty(failure(Code.AUCTION_ITEM_NOT_FOUND));
    }

    /** 현재 소유권과 보관 상태를 확인하고 경매를 삽입하거나 경쟁 요청의 결과를 판정한다. */
    private Mono<RegistrationResult> registerOwnedItem(Command command, long ownerId) {
        if (ownerId != command.sellerId()) {
            return failure(Code.AUCTION_ITEM_NOT_FOUND);
        }
        return store.hasOpenAuction(command.itemId()).flatMap(alreadyListed -> {
            if (alreadyListed) {
                return failure(Code.AUCTION_ITEM_ALREADY_LISTED);
            }
            return store.insert(command.sellerId(), command.itemId(), command.startingBidGold(),
                            command.durationHours(), command.requestId())
                    .cast(RegistrationResult.class)
                    // 다른 아이템을 써도 판매자·요청 키는 충돌할 수 있다. INSERT가 빈 결과를 반환하면
                    // 별도 SELECT로 승자의 커밋을 읽어 같은 요청을 재생하거나 다른 요청을 거절한다.
                    .switchIfEmpty(Mono.defer(() -> findResult(command)
                            .switchIfEmpty(Mono.error(new IllegalStateException(
                                    "Conflicting registration was not found for request " + command.requestId())))));
        });
    }

    /** 판매자·요청 키로 저장된 경매를 찾고 재생 또는 내용 충돌을 판정한다. */
    private Mono<RegistrationResult> findResult(Command command) {
        return store.findRegistration(command.sellerId(), command.requestId())
                .map(registered -> replay(command, registered));
    }

    /** 저장한 아이템·시작가·입찰 기간을 새 요청과 비교한다. */
    private RegistrationResult replay(Command command, Registered registered) {
        // 저장된 입찰 기간은 입찰 시작부터 마감까지의 차이다. 등록 직후 5분의 유예는 이 비교에서 제외된다.
        Duration duration = Duration.between(registered.startsAt(), registered.endsAt());
        if (registered.itemId() == command.itemId() && registered.startingBidGold() == command.startingBidGold()
                && duration.equals(Duration.ofHours(command.durationHours()))) {
            return registered;
        }
        return new Failure(Code.AUCTION_REQUEST_CONFLICT);
    }

    /** 검증 거절이나 일시적 실패를 사유 코드로 반환한다. */
    private static Mono<RegistrationResult> failure(Code code) {
        return Mono.just(new Failure(code));
    }

    /** 등록 트랜잭션 경계를 넘겨 전달할 검증된 요청 값을 담는다. */
    private record Command(long sellerId, long itemId, long startingBidGold, int durationHours, UUID requestId) {
    }
}
