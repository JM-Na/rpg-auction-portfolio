package com.example.rpgauction.member;

import java.time.Duration;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import jakarta.annotation.PreDestroy;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 가입 비밀번호를 DB 트랜잭션을 열기 전에 Argon2id로 해싱한다.
 * 메모리와 CPU 사용량을 제한하기 위해 이벤트 루프와 분리된 워커 2개와 대기 슬롯 4개를 사용한다.
 */
@Component
class SignupPasswordHasher {

    private static final Duration MAX_WAIT = Duration.ofSeconds(1);
    private final PasswordEncoder encoder;
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(2, 2, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(4), Thread.ofPlatform().daemon().name("signup-argon2-", 1).factory());

    SignupPasswordHasher() {
        this(new Argon2PasswordEncoder(16, 32, 1, 19 * 1024, 2));
    }

    SignupPasswordHasher(PasswordEncoder encoder) {
        this.encoder = encoder;
    }

    /** 새 작업은 대기열에 들어간 뒤 1초 안에 시작해야 한다. 결과를 기다리는 시간은 가입 서비스의 전체 시한에 포함된다. */
    Mono<String> hash(String password) {
        return execute(() -> encoder.encode(password));
    }

    /** 로그인 검증과 가입 해싱에 같은 CPU·메모리 한도를 적용한다. */
    Mono<Boolean> matches(String password, String hash) {
        return execute(() -> encoder.matches(password, hash));
    }

    private <T> Mono<T> execute(Supplier<T> operation) {
        return Mono.create(sink -> {
            long deadline = System.nanoTime() + MAX_WAIT.toNanos();
            Runnable job = () -> {
                // 대기 타이머가 실행되기 직전에 워커가 작업을 가져가도 만료된 해싱은 시작하지 않는다.
                if (deadline - System.nanoTime() <= 0) {
                    sink.error(new Busy());
                    return;
                }
                try {
                    sink.success(operation.get());
                } catch (RuntimeException error) {
                    sink.error(error);
                }
            };
            try {
                workers.execute(job);
            } catch (RejectedExecutionException error) {
                sink.error(new Busy());
                return;
            }
            var timer = Schedulers.parallel().schedule(() -> {
                if (workers.remove(job)) {
                    sink.error(new Busy());
                }
            }, Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            // 요청이 취소되면 대기 중인 작업을 제거한다. 이미 해싱을 시작했다면 실제 종료까지 워커 슬롯을 점유한다.
            sink.onDispose(() -> {
                timer.dispose();
                workers.remove(job);
            });
        });
    }

    @PreDestroy
    void shutdown() {
        workers.shutdown();
    }

    static final class Busy extends RuntimeException {
    }
}
