package com.example.rpgauction.auction;

import static com.example.rpgauction.auction.SettlementAlertPolicy.Kind.OVERDUE;
import static com.example.rpgauction.auction.SettlementAlertPolicy.Phase.OPENED;
import static com.example.rpgauction.auction.SettlementAlertPolicy.Phase.RECOVERED;
import static com.example.rpgauction.auction.SettlementBatchSummary.QueryStatus.OK;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

import com.example.rpgauction.auction.SettlementAlertPolicy.Phase;
import com.example.rpgauction.auction.SettlementAlertPolicy.Transition;

@ExtendWith(OutputCaptureExtension.class)
class DiscordSettlementWebhookTest {

    @Test
    void retriesRateLimitOnceAndUsesTheConfirmedOpeningForRecovery() throws Exception {
        var alertId = UUID.randomUUID();
        try (var receiver = new MockSettlementWebhook(count -> count == 1
                ? new MockSettlementWebhook.Reply(429, "0.2", null) : new MockSettlementWebhook.Reply(200));
                var webhook = new DiscordSettlementWebhook(receiver.uri())) {
            webhook.enqueue(event(OPENED, alertId), "isolated", "release-test");
            var first = receiver.next();
            var retry = receiver.next();
            assertThat(first.method()).isEqualTo("POST");
            assertThat(first.query()).isEqualTo("wait=true");
            assertThat(first.body()).contains("OPENED · OVERDUE", "isolated", "release-test", "staging logs --since 15m app",
                    "\"allowed_mentions\":{\"parse\":[]}").doesNotContain("probe-token");
            assertThat(retry.body()).isEqualTo(first.body());
            assertThat(Duration.ofNanos(retry.receivedAt() - first.receivedAt())).isGreaterThanOrEqualTo(Duration.ofMillis(200));

            webhook.enqueue(event(RECOVERED, alertId), "isolated", "release-test");
            var recovered = receiver.next();
            assertThat(recovered.body()).contains("RECOVERED · OVERDUE");
            assertThat(recovered.alertId()).isEqualTo(first.alertId());
            assertThat(receiver.unexpected()).isNull();
        }
    }

    @Test
    void reportsTimeoutWithoutRepeatingAnUnconfirmedDelivery(CapturedOutput output) throws Exception {
        var reply = new CountDownLatch(1);
        var alertId = UUID.randomUUID();
        try (var receiver = new MockSettlementWebhook(ignored -> new MockSettlementWebhook.Reply(200, null, reply));
                var webhook = new DiscordSettlementWebhook(receiver.uri())) {
            webhook.enqueue(event(OPENED, alertId), "isolated", "release-test");
            receiver.next();
            webhook.enqueue(event(RECOVERED, alertId), "isolated", "release-test");
            awaitLog(output, "Auction settlement webhook failed alertId=" + alertId + " phase=OPENED errorType=");
            assertThat(output.getAll()).doesNotContain("probe-token");
            assertThat(receiver.unexpected()).isNull();
        } finally {
            reply.countDown();
        }
    }

    @Test
    void leavesAReceivedPostWithoutResponseAsOneAttempt(CapturedOutput output) throws Exception {
        var alertId = UUID.randomUUID();
        try (var receiver = new MockSettlementWebhook(ignored -> MockSettlementWebhook.Reply.disconnect());
                var webhook = new DiscordSettlementWebhook(receiver.uri())) {
            webhook.enqueue(event(OPENED, alertId), "isolated", "release-test");
            assertThat(receiver.next().alertId()).isEqualTo(alertId.toString());
            awaitLog(output, "Auction settlement webhook failed alertId=" + alertId + " phase=OPENED errorType=");
            assertThat(receiver.unexpected()).isNull();
            assertThat(output.getAll()).doesNotContain("probe-token");
        }
    }

    @Test
    void rejectsQueueOverflowWhileAnExistingRequestIsPending(CapturedOutput output) throws Exception {
        var reply = new CountDownLatch(1);
        try (var receiver = new MockSettlementWebhook(ignored -> new MockSettlementWebhook.Reply(200, null, reply));
                var webhook = new DiscordSettlementWebhook(receiver.uri())) {
            webhook.enqueue(event(OPENED, UUID.randomUUID()), "isolated", "release-test");
            receiver.next();
            for (int i = 0; i < 32; i++) {
                webhook.enqueue(event(OPENED, UUID.randomUUID()), "isolated", "release-test");
            }
            assertThat(output.getAll()).doesNotContain("reason=queue_unavailable");
            var excess = UUID.randomUUID();
            webhook.enqueue(event(OPENED, excess), "isolated", "release-test");
            assertThat(output.getAll()).contains("alertId=" + excess + " phase=OPENED reason=queue_unavailable");
        } finally {
            reply.countDown();
        }
    }

    @Test
    void springUsesStagingEnvironmentVariablesAndDisablesDeliveryByDefault(CapturedOutput output) {
        try (var defaults = new AnnotationConfigApplicationContext(SettlementAlertMonitor.class)) {
            var monitor = defaults.getBean(SettlementAlertMonitor.class);
            assertThat(ReflectionTestUtils.getField(monitor, "webhook")).isNull();
            for (int i = 0; i < 3; i++) {
                monitor.record(event(OPENED, UUID.randomUUID()).summary());
            }
            assertThat(output.getAll()).contains("phase=OPENED kind=OVERDUE", "environment=local");
        }
        String previous = "a".repeat(40);
        String next = "b".repeat(40);
        for (String sha : List.of(previous, next, previous)) {
            try (var staging = new AnnotationConfigApplicationContext()) {
                staging.getEnvironment().getPropertySources().addFirst(new SystemEnvironmentPropertySource("fixture", Map.of(
                        "AUCTION_SETTLEMENT_ALERTS_WEBHOOK_ENABLED", "true",
                        "AUCTION_SETTLEMENT_ALERTS_WEBHOOK_URL", "https://example.invalid/api/webhooks/probe-token",
                        "AUCTION_SETTLEMENT_ALERTS_ENVIRONMENT", "staging",
                        "AUCTION_SETTLEMENT_ALERTS_RELEASE_DIRECTORY", "/fixture/releases/" + sha,
                        "AUCTION_SETTLEMENT_ALERTS_RELEASE_SHA", previous)));
                staging.register(SettlementAlertMonitor.class);
                staging.refresh();
                var monitor = staging.getBean(SettlementAlertMonitor.class);
                assertThat(ReflectionTestUtils.getField(monitor, "webhook")).isInstanceOf(DiscordSettlementWebhook.class);
                assertThat(ReflectionTestUtils.getField(monitor, "environment")).isEqualTo("staging");
                assertThat(ReflectionTestUtils.getField(monitor, "releaseSha")).isEqualTo(sha);
            }
        }
    }

    private Transition event(Phase phase, UUID alertId) {
        var summary = new SettlementBatchSummary(UUID.randomUUID(), 0, 0, 0, 0, 0, 0,
                OptionalLong.of(phase == OPENED ? 60_000 : 0), OK, OK);
        return new Transition(OVERDUE, phase, alertId, Instant.now(), summary);
    }

    private void awaitLog(CapturedOutput output, String message) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(6).toNanos();
        while (System.nanoTime() < deadline) {
            if (output.getAll().contains(message)) {
                return;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("Expected webhook diagnostic was not logged");
    }
}
