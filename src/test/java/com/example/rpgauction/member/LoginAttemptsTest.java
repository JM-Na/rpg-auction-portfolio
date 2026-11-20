package com.example.rpgauction.member;

import static com.example.rpgauction.member.LoginAttempts.Decision.*;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

class LoginAttemptsTest {
    @Test
    void independentlyLimitsAccountsAndSourcesAndReleasesExpiredAttempts() {
        var clock = new AtomicLong();
        var attempts = new LoginAttempts(clock::get);
        for (int index = 0; index < 5; index++) {
            assertThat(attempts.admit("same-account", "other-" + index)).isEqualTo(ALLOWED);
        }
        assertThat(attempts.admit("same-account", "shared-ip")).isEqualTo(LIMITED);

        for (int index = 0; index < 30; index++) {
            assertThat(attempts.admit("login-" + index, "shared-ip")).isEqualTo(ALLOWED);
        }
        assertThat(attempts.admit("extra", "shared-ip")).isEqualTo(LIMITED);
        clock.addAndGet(Duration.ofMinutes(1).toNanos());
        assertThat(attempts.admit("extra", "shared-ip")).isEqualTo(ALLOWED);
        assertThat(attempts.admit("same-account", "shared-ip")).isEqualTo(LIMITED);
        clock.addAndGet(Duration.ofMinutes(4).toNanos());
        assertThat(attempts.admit("same-account", "shared-ip")).isEqualTo(ALLOWED);
    }

    @Test
    void admitsOnlyFiveConcurrentAttemptsForTheSameAccount() {
        var attempts = new LoginAttempts(() -> 0);
        long allowed = IntStream.range(0, 20).parallel()
                .filter(index -> attempts.admit("account", "ip-" + index) == ALLOWED).count();
        assertThat(allowed).isEqualTo(5);
    }

    @Test
    void capsTrackedKeysAndRecoversAfterTheyExpire() {
        var clock = new AtomicLong();
        var attempts = new LoginAttempts(clock::get);
        for (int index = 0; index < 10_000; index++) {
            assertThat(attempts.admit("login-" + index, "ip-" + index)).isEqualTo(ALLOWED);
        }
        assertThat(attempts.admit("extra", "ip-0")).isEqualTo(BUSY);
        assertThat(attempts.admit("login-0", "ip-0")).isEqualTo(ALLOWED);
        clock.addAndGet(Duration.ofMinutes(5).toNanos());
        assertThat(attempts.admit("extra", "ip-0")).isEqualTo(ALLOWED);
    }
}
