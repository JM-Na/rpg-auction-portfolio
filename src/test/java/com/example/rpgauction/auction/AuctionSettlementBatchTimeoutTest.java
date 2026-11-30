package com.example.rpgauction.auction;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.OffsetDateTime;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import com.example.rpgauction.auction.SettlementBatchStore.Candidate;

class AuctionSettlementBatchTimeoutTest {

    private static final OffsetDateTime CUTOFF = OffsetDateTime.parse("2026-11-24T00:00:00Z");

    private final SettlementBatchStore store = mock(SettlementBatchStore.class);
    private final AuctionSettlementService settlement = mock(AuctionSettlementService.class);
    private final AuctionSettlementBatch batch = new AuctionSettlementBatch(store, settlement, mock(SettlementAlertMonitor.class));

    /** 가상 시간 테스트에서는 DB 트랜잭션 없이 조회 흐름 자체를 실행한다. */
    @BeforeEach
    void passThroughReadTransaction() {
        when(store.readWithCleanupTimeout(anyLong(), any())).thenAnswer(call -> call.getArgument(1));
    }

    /** 첫 DB 시각을 읽지 못했으면 조회나 쓰기를 진행하지 않고, 다음 배치에서 시각부터 새로 읽는다. */
    @Test
    void readsDatabaseTimeAgainAfterClockTimeout() {
        when(store.databaseTime()).thenReturn(Mono.never()).thenReturn(Mono.just(CUTOFF));
        when(store.findDue(CUTOFF, null, 20)).thenReturn(Flux.empty());
        when(store.oldestOverdueMillis()).thenReturn(Mono.just(0L));

        verifyCandidateDeadline();
        verify(store).readWithCleanupTimeout(anyLong(), any());
        verify(store).databaseTime();
        verifyNoInteractions(settlement);
        verifyNoMoreInteractions(store);

        StepVerifier.create(batch.runBatch()).verifyComplete();
        verify(store, times(2)).databaseTime();
        verify(store).findDue(CUTOFF, null, 20);
        verify(store).oldestOverdueMillis();
    }

    /** 먼저 읽은 시각은 유지하되, 시각 조회와 합산해 5초를 넘긴 미완료 페이지는 처리하지 않는다. */
    @Test
    void discardsPartialPageAndKeepsCutoffWithinSharedDeadline() {
        var partial = new Candidate(1, CUTOFF.minusSeconds(1));
        when(store.databaseTime()).thenReturn(Mono.defer(() -> Mono.delay(Duration.ofSeconds(3)).thenReturn(CUTOFF)));
        when(store.findDue(CUTOFF, null, 20)).thenReturn(Flux.just(partial).concatWith(Flux.never()))
                .thenReturn(Flux.empty());
        when(store.oldestOverdueMillis()).thenReturn(Mono.just(0L));

        verifyCandidateDeadline();
        verify(store).readWithCleanupTimeout(anyLong(), any());
        verifyNoInteractions(settlement);
        verify(store).databaseTime();
        verify(store).findDue(CUTOFF, null, 20);
        verifyNoMoreInteractions(store);

        StepVerifier.create(batch.runBatch()).verifyComplete();
        verify(store).databaseTime();
        verify(store, times(2)).findDue(CUTOFF, null, 20);
        verify(store).oldestOverdueMillis();
    }

    /** 실제로 기다리지 않고 5초 경계 전후의 배치 완료 신호를 확인한다. */
    private void verifyCandidateDeadline() {
        StepVerifier.withVirtualTime(batch::runBatch)
                .expectSubscription()
                .expectNoEvent(Duration.ofMillis(4_999))
                .thenAwait(Duration.ofMillis(1))
                .expectComplete()
                .verify(Duration.ofSeconds(2));
    }
}
