package com.example.rpgauction.auction;

import static com.example.rpgauction.auction.SettlementAlertPolicy.Kind.CANDIDATE_QUERY_FAILURE;
import static com.example.rpgauction.auction.SettlementAlertPolicy.Kind.LAG_QUERY_FAILURE;
import static com.example.rpgauction.auction.SettlementAlertPolicy.Kind.OVERDUE;
import static com.example.rpgauction.auction.SettlementAlertPolicy.Kind.SETTLEMENT_FAILURE;
import static com.example.rpgauction.auction.SettlementAlertPolicy.Phase.OPENED;
import static com.example.rpgauction.auction.SettlementAlertPolicy.Phase.RECOVERED;
import static com.example.rpgauction.auction.SettlementBatchSummary.QueryStatus.ERROR;
import static com.example.rpgauction.auction.SettlementBatchSummary.QueryStatus.OK;
import static com.example.rpgauction.auction.SettlementBatchSummary.QueryStatus.SKIPPED;
import static com.example.rpgauction.auction.SettlementBatchSummary.QueryStatus.TIMEOUT;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.OptionalLong;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.example.rpgauction.auction.SettlementAlertPolicy.Kind;
import com.example.rpgauction.auction.SettlementAlertPolicy.Phase;
import com.example.rpgauction.auction.SettlementAlertPolicy.Transition;
import com.example.rpgauction.auction.SettlementBatchSummary.QueryStatus;

class SettlementAlertPolicyTest {

    private final SettlementAlertPolicy policy = new SettlementAlertPolicy();

    @Test
    void opensAndRecoversCandidateFailureOnlyOncePerDistinctBatch() {
        var timeout = summary(0, TIMEOUT, SKIPPED, null);
        assertThat(policy.observe(timeout)).isEmpty();
        assertThat(policy.observe(timeout)).isEmpty();
        assertThat(policy.observe(summary(0, ERROR, OK, 0L))).isEmpty();
        var opened = event(summary(0, TIMEOUT, SKIPPED, null), CANDIDATE_QUERY_FAILURE, OPENED);
        assertThat(policy.observe(summary(0, TIMEOUT, SKIPPED, null))).isEmpty();

        var recoveredSample = summary(0, OK, OK, 0L);
        assertThat(policy.observe(recoveredSample)).isEmpty();
        assertThat(policy.observe(recoveredSample)).isEmpty();
        assertThat(event(summary(0, OK, OK, 0L), CANDIDATE_QUERY_FAILURE, RECOVERED).alertId())
                .isEqualTo(opened.alertId());
        assertThat(policy.observe(summary(0, OK, OK, 0L))).isEmpty();
    }

    @Test
    void considersRecentSuccessfulScansAndForgetsPriorFailuresOnRecovery() {
        assertThat(policy.observe(summary(1, OK, OK, 0L))).isEmpty();
        assertThat(policy.observe(summary(0, OK, OK, 0L))).isEmpty();
        assertThat(policy.observe(summary(1, OK, OK, 0L))).isEmpty();
        assertThat(policy.observe(summary(0, TIMEOUT, SKIPPED, null))).isEmpty();
        assertThat(policy.observe(summary(0, OK, OK, 0L))).isEmpty();
        var opened = event(summary(1, OK, OK, 0L), SETTLEMENT_FAILURE, OPENED);

        assertThat(policy.observe(summary(0, OK, OK, 2L))).isEmpty();
        assertThat(policy.observe(summary(0, OK, TIMEOUT, null))).isEmpty();
        assertThat(policy.observe(summary(0, OK, OK, 29_999L))).isEmpty();
        assertThat(event(summary(0, OK, OK, 0L), SETTLEMENT_FAILURE, RECOVERED).alertId())
                .isEqualTo(opened.alertId());
        assertThat(policy.observe(summary(1, OK, OK, 0L))).isEmpty();
    }

    @Test
    void distinguishesLagBoundariesUnknownSamplesAndRecurrence() {
        assertThat(policy.observe(summary(0, OK, OK, 0L))).isEmpty();
        for (int i = 0; i < 3; i++) {
            assertThat(policy.observe(summary(0, OK, OK, 59_999L))).isEmpty();
        }
        assertThat(policy.observe(summary(0, OK, OK, 60_000L))).isEmpty();
        assertThat(policy.observe(summary(0, OK, ERROR, null))).isEmpty();
        assertThat(policy.observe(summary(0, ERROR, OK, 60_000L))).isEmpty();
        assertThat(policy.observe(summary(0, OK, OK, 60_000L))).isEmpty();
        var opened = event(summary(0, OK, OK, 60_001L), OVERDUE, OPENED);
        assertThat(policy.observe(summary(0, OK, OK, 90_000L))).isEmpty();
        assertThat(policy.observe(summary(0, OK, OK, 29_999L))).isEmpty();
        assertThat(policy.observe(summary(0, OK, OK, 30_000L))).isEmpty();
        assertThat(policy.observe(summary(0, OK, OK, 0L))).isEmpty();
        assertThat(policy.observe(summary(0, TIMEOUT, SKIPPED, null))).isEmpty();
        assertThat(policy.observe(summary(0, OK, OK, 29_999L))).isEmpty();
        assertThat(event(summary(0, OK, OK, 0L), OVERDUE, RECOVERED).alertId()).isEqualTo(opened.alertId());

        assertThat(policy.observe(summary(0, OK, OK, 60_000L))).isEmpty();
        assertThat(policy.observe(summary(0, OK, OK, 60_000L))).isEmpty();
        assertThat(event(summary(0, OK, OK, 60_000L), OVERDUE, OPENED).alertId()).isNotEqualTo(opened.alertId());
        assertThat(new SettlementAlertPolicy().observe(summary(0, OK, OK, 0L))).isEmpty();
    }

    @Test
    void skipsUnattemptedAndMalformedLagObservationsWithoutMisreportingRecovery() {
        assertThat(policy.observe(summary(0, OK, TIMEOUT, null))).isEmpty();
        assertThat(policy.observe(summary(0, TIMEOUT, SKIPPED, null))).isEmpty();
        assertThat(policy.observe(summary(0, OK, ERROR, 0L))).isEmpty();
        assertThat(policy.observe(summary(0, OK, ERROR, null))).isEmpty();
        assertThat(policy.observe(summary(0, OK, TIMEOUT, null))).isEmpty();
        var opened = event(summary(0, OK, ERROR, null), LAG_QUERY_FAILURE, OPENED);
        assertThat(policy.observe(summary(0, OK, OK, 1L))).isEmpty();
        assertThat(policy.observe(summary(0, OK, OK, null))).isEmpty();
        assertThat(policy.observe(summary(0, OK, OK, 70_000L))).isEmpty();
        assertThat(event(summary(0, OK, OK, 70_000L), LAG_QUERY_FAILURE, RECOVERED).alertId())
                .isEqualTo(opened.alertId());
    }

    private Transition event(SettlementBatchSummary sample, Kind kind, Phase phase) {
        var events = policy.observe(sample);
        assertThat(events).singleElement().satisfies(event -> {
            assertThat(event.kind()).isEqualTo(kind);
            assertThat(event.phase()).isEqualTo(phase);
            assertThat(event.summary()).isEqualTo(sample);
        });
        return events.getFirst();
    }

    private SettlementBatchSummary summary(int failed, QueryStatus candidate, QueryStatus lag, Long age) {
        return new SettlementBatchSummary(UUID.randomUUID(), failed, 0, 0, 0, failed, 0,
                age == null ? OptionalLong.empty() : OptionalLong.of(age), candidate, lag);
    }
}
