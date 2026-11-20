package com.example.rpgauction.member;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.function.LongSupplier;

import org.springframework.stereotype.Component;

/** 로그인 ID와 IP의 독립적인 이동 구간을 한 번에 검사하고 허용된 시도만 기록한다. */
@Component
class LoginAttempts {
    private static final int MAX_KEYS = 10_000;
    private final Window accounts = new Window(5, Duration.ofMinutes(5));
    private final Window sources = new Window(30, Duration.ofMinutes(1));
    private final LongSupplier clock;

    LoginAttempts() {
        this(System::nanoTime);
    }

    LoginAttempts(LongSupplier clock) {
        this.clock = clock;
    }

    synchronized Decision admit(String loginId, String source) {
        long now = clock.getAsLong();
        accounts.expire(now);
        sources.expire(now);
        if (accounts.limited(loginId, now) || sources.limited(source, now)) {
            return Decision.LIMITED;
        }
        if (accounts.fullFor(loginId) || sources.fullFor(source)) {
            return Decision.BUSY;
        }
        accounts.record(loginId, now);
        sources.record(source, now);
        return Decision.ALLOWED;
    }

    private static final class Window {
        private final int limit;
        private final long duration;
        private final LinkedHashMap<String, ArrayDeque<Long>> attempts = new LinkedHashMap<>();

        Window(int limit, Duration duration) {
            this.limit = limit;
            this.duration = duration.toNanos();
        }

        void expire(long now) {
            // 마지막 허용 시도 순서로 키를 보관하므로 만료되지 않은 첫 키에서 정리를 멈춘다.
            var iterator = attempts.values().iterator();
            while (iterator.hasNext()) {
                if (now - iterator.next().getLast() < duration) {
                    break;
                }
                iterator.remove();
            }
        }

        boolean limited(String key, long now) {
            var entries = attempts.get(key);
            if (entries == null) {
                return false;
            }
            while (!entries.isEmpty() && now - entries.getFirst() >= duration) {
                entries.removeFirst();
            }
            return entries.size() >= limit;
        }

        boolean fullFor(String key) {
            return attempts.size() >= MAX_KEYS && !attempts.containsKey(key);
        }

        void record(String key, long now) {
            var entries = attempts.remove(key);
            if (entries == null) {
                entries = new ArrayDeque<>();
            }
            entries.addLast(now);
            attempts.put(key, entries);
        }
    }

    enum Decision { ALLOWED, LIMITED, BUSY }
}
