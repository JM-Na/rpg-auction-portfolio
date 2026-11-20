package com.example.rpgauction.member;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.password.PasswordEncoder;

class SignupPasswordHasherTest {

    @Test
    void limitsWorkersAndQueueAndDoesNotRunExpiredJobs() throws Exception {
        var encoder = mock(PasswordEncoder.class);
        var started = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        when(encoder.encode(anyString())).thenAnswer(call -> {
            started.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            return "hash";
        });
        var hasher = new SignupPasswordHasher(encoder);
        try {
            var first = hasher.hash("first").toFuture();
            var second = hasher.hash("second").toFuture();
            assertThat(started.await(3, TimeUnit.SECONDS)).isTrue();

            var queued = new ArrayList<CompletableFuture<String>>();
            for (int count = 0; count < 4; count++) {
                queued.add(hasher.hash("queued-" + count).toFuture());
            }
            assertThatThrownBy(() -> hasher.hash("overflow").block(Duration.ofSeconds(3)))
                    .isInstanceOf(SignupPasswordHasher.Busy.class);
            for (var job : queued) {
                assertThatThrownBy(() -> job.get(3, TimeUnit.SECONDS))
                        .isInstanceOf(ExecutionException.class).hasCauseInstanceOf(SignupPasswordHasher.Busy.class);
            }

            release.countDown();
            assertThat(first.get(3, TimeUnit.SECONDS)).isEqualTo("hash");
            assertThat(second.get(3, TimeUnit.SECONDS)).isEqualTo("hash");
            verify(encoder, times(2)).encode(anyString());
        } finally {
            release.countDown();
            hasher.shutdown();
        }
    }
}
