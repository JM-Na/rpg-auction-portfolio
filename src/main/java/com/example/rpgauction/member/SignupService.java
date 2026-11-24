package com.example.rpgauction.member;

import static com.example.rpgauction.db.PostgresTimeouts.hasSqlState;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;

import io.r2dbc.postgresql.api.PostgresqlException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.ReactiveTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.reactive.TransactionalOperator;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import reactor.core.publisher.Mono;

/**
 * 검증된 가입 입력의 비밀번호를 먼저 해싱하고, 회원·자격 증명·보너스·지갑·아이템을 한 트랜잭션에 저장한다.
 * HTTP 응답에 필요한 회원 정보는 커밋이 완료된 뒤 컨트롤러로 넘긴다.
 */
@Service
class SignupService {

    private static final Duration TIME_LIMIT = Duration.ofSeconds(5);
    private final SignupStore store;
    private final SignupPasswordHasher hasher;
    private final TransactionalOperator transaction;

    SignupService(SignupStore store, SignupPasswordHasher hasher, ReactiveTransactionManager manager) {
        this.store = store;
        this.hasher = hasher;
        var definition = new DefaultTransactionDefinition();
        definition.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.transaction = TransactionalOperator.create(manager, definition);
    }

    /** 가입 전체 시한에는 해싱 대기·실행, DB 연결 획득, 쓰기와 커밋 시간이 포함된다. */
    Mono<SignupStore.Member> register(String loginId, String password, String displayName) {
        return Mono.defer(() -> {
            long deadline = System.nanoTime() + TIME_LIMIT.toNanos();
            var phase = new AtomicReference<>(Phase.PREPARING);
            // 트랜잭션 Flux가 완료돼야 single()이 결과를 내보내므로 커밋 실패가 201로 응답되는 일을 막는다.
            return hasher.hash(password)
                    .flatMap(hash -> transaction.execute(status -> Mono.defer(() ->
                            write(loginId, hash, displayName, deadline, phase))).single())
                    .onErrorMap(SignupPasswordHasher.Busy.class, error -> new Rejected(SignupProblem.MEMBER_SIGNUP_BUSY))
                    // 트랜잭션에서 전파된 오류를 계약 코드로 바꾸고 서버 내부에서는 재시도하지 않는다.
                    .onErrorMap(SignupService::isDuplicateLogin, error -> new Rejected(SignupProblem.MEMBER_LOGIN_ID_TAKEN))
                    .onErrorMap(SignupService::isTemporary,
                            error -> new Rejected(phase.get() == Phase.COMMITTING
                                    ? SignupProblem.MEMBER_SIGNUP_OUTCOME_UNKNOWN
                                    : SignupProblem.MEMBER_SIGNUP_TEMPORARILY_UNAVAILABLE))
                    .timeout(TIME_LIMIT, Mono.defer(() -> {
                        // 쓰기 전에 시한이 끝났을 때만 재시도를 안내한다. 진행 중인 트랜잭션은 완료 여부를 확인할 수 없다.
                        boolean noWritesStarted = phase.getAndSet(Phase.TIMED_OUT) == Phase.PREPARING;
                        return Mono.error(new Rejected(noWritesStarted
                                ? SignupProblem.MEMBER_SIGNUP_TEMPORARILY_UNAVAILABLE
                                : SignupProblem.MEMBER_SIGNUP_OUTCOME_UNKNOWN));
                    }));
        });
    }

    /** 남은 시간으로 DB 제한을 걸고, 회원 → 자격 증명 → 보유량 → 지갑 → 아이템 순서로 쓴다. */
    private Mono<SignupStore.Member> write(String loginId, String hash, String displayName, long deadline,
            AtomicReference<Phase> phase) {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0 || !phase.compareAndSet(Phase.PREPARING, Phase.WRITING)) {
            return Mono.error(new Rejected(SignupProblem.MEMBER_SIGNUP_TEMPORARILY_UNAVAILABLE));
        }
        return store.setTimeouts(Math.max(1, Duration.ofNanos(remaining).toMillis()))
                .then(Mono.defer(() -> store.createMember(displayName)))
                .flatMap(member -> store.saveCredentials(member.id(), loginId, hash)
                        .then(Mono.defer(store::issueBonus))
                        .flatMap(bonus -> store.createWallet(member.id(), bonus))
                        .then(Mono.defer(() -> store.grantStarterItem(member.id())))
                        .thenReturn(member))
                .flatMap(member -> {
                    // 응답 타이머가 먼저 확정됐다면 커밋 경계로 진입하지 않는다.
                    if (deadline - System.nanoTime() <= 0
                            || !phase.compareAndSet(Phase.WRITING, Phase.COMMITTING)) {
                        return Mono.error(new Rejected(SignupProblem.MEMBER_SIGNUP_TEMPORARILY_UNAVAILABLE));
                    }
                    return Mono.just(member);
                });
    }

    /** 다른 유일 제약 위반이 가입 ID 중복으로 응답되지 않도록 SQLSTATE와 제약 이름을 함께 확인한다. */
    private static boolean isDuplicateLogin(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof PostgresqlException postgres
                    && "23505".equals(postgres.getErrorDetails().getCode())
                    && postgres.getErrorDetails().getConstraintName()
                            .filter("member_credentials_login_id_key"::equals).isPresent()) {
                return true;
            }
        }
        return false;
    }

    private static boolean isTemporary(Throwable error) {
        return error instanceof TransientDataAccessException
                || error instanceof CannotCreateTransactionException
                || hasSqlState(error, "55P03") || hasSqlState(error, "40P01")
                || hasSqlState(error, "25P04") || hasSqlState(error, "08006");
    }

    /** 응답 시한과 트랜잭션이 경합할 때 쓰기·커밋 진입 여부를 판단한다. */
    private enum Phase { PREPARING, WRITING, COMMITTING, TIMED_OUT }

    static final class Rejected extends RuntimeException {
        private final SignupProblem problem;

        Rejected(SignupProblem problem) {
            this.problem = problem;
        }

        SignupProblem problem() {
            return problem;
        }
    }
}
