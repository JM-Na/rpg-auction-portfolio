package com.example.rpgauction.auction;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.UUID;

import com.example.rpgauction.auction.SettlementBatchSummary.QueryStatus;

/** 단일 스케줄러가 넘기는 완료 배치를 순서대로 판정하고 상태가 바뀔 때만 전환을 만든다. */
final class SettlementAlertPolicy {

    private static final int RECENT_BATCH_LIMIT = 64;
    private static final int FAILURE_WINDOW = 5;
    private static final int OPEN_AFTER = 3;
    private static final int RECOVER_AFTER = 2;
    private static final long OPEN_LAG_MS = 60_000;
    private static final long RECOVER_LAG_MS = 30_000;

    private final LinkedHashSet<UUID> recentBatches = new LinkedHashSet<>();
    private final ArrayDeque<Boolean> failedBatches = new ArrayDeque<>();
    private final EnumMap<Kind, State> states = new EnumMap<>(Kind.class);

    SettlementAlertPolicy() {
        for (Kind kind : Kind.values()) {
            states.put(kind, new State());
        }
    }

    List<Transition> observe(SettlementBatchSummary summary) {
        if (!recentBatches.add(summary.batchId())) {
            return List.of();
        }
        if (recentBatches.size() > RECENT_BATCH_LIMIT) {
            recentBatches.removeFirst();
        }

        var transitions = new ArrayList<Transition>();
        Instant observedAt = Instant.now();
        boolean candidatesRead = summary.candidateQuery() == QueryStatus.OK;
        boolean lagRead = summary.hasObservedLag();
        boolean lagLow = lagRead && summary.oldestOverdueMs().getAsLong() < RECOVER_LAG_MS;

        if (candidatesRead) {
            if (failedBatches.size() == FAILURE_WINDOW) {
                failedBatches.removeFirst();
            }
            failedBatches.addLast(summary.failed() > 0);
        }
        boolean repeatedAttempts = candidatesRead && summary.failed() > 0
                && failedBatches.stream().filter(Boolean::booleanValue).count() >= OPEN_AFTER;

        update(Kind.CANDIDATE_QUERY_FAILURE, summary.candidateQuery().failed(), candidatesRead, OPEN_AFTER,
                summary, observedAt, transitions);
        // 실패 창은 이미 3건을 확인했으므로 이 종류는 창 조건을 만족하는 배치에서 바로 발생한다.
        update(Kind.SETTLEMENT_FAILURE, repeatedAttempts, candidatesRead && summary.failed() == 0 && lagLow, 1,
                summary, observedAt, transitions);
        update(Kind.OVERDUE, lagRead && summary.oldestOverdueMs().getAsLong() >= OPEN_LAG_MS, lagLow, OPEN_AFTER,
                summary, observedAt, transitions);
        // 후보 시간 초과로 통계를 건너뛴 배치는 실제 통계 실패·회복의 연속 횟수를 끊는다.
        update(Kind.LAG_QUERY_FAILURE, summary.hasConsistentLag() && summary.lagQuery().failed(), lagRead, OPEN_AFTER,
                summary, observedAt, transitions);
        return transitions;
    }

    /** 알림이 열려 있으면 회복만 센다. 관측 불가와 경계 사이의 값은 연속 횟수를 끊는다. */
    private void update(Kind kind, boolean failed, boolean healthy, int openAfter, SettlementBatchSummary summary,
                        Instant observedAt, List<Transition> transitions) {
        State state = states.get(kind);
        if (state.alertId == null) {
            state.streak = failed ? state.streak + 1 : 0;
            if (state.streak == openAfter) {
                state.alertId = UUID.randomUUID();
                state.streak = 0;
                transitions.add(new Transition(kind, Phase.OPENED, state.alertId, observedAt, summary));
            }
        } else {
            state.streak = healthy ? state.streak + 1 : 0;
            if (state.streak == RECOVER_AFTER) {
                transitions.add(new Transition(kind, Phase.RECOVERED, state.alertId, observedAt, summary));
                state.alertId = null;
                state.streak = 0;
                if (kind == Kind.SETTLEMENT_FAILURE) {
                    failedBatches.clear();
                }
            }
        }
    }

    enum Kind {
        CANDIDATE_QUERY_FAILURE, SETTLEMENT_FAILURE, OVERDUE, LAG_QUERY_FAILURE
    }

    enum Phase {
        OPENED, RECOVERED
    }

    record Transition(Kind kind, Phase phase, UUID alertId, Instant observedAt, SettlementBatchSummary summary) {
    }

    private static final class State {
        private UUID alertId;
        private int streak;
    }
}
