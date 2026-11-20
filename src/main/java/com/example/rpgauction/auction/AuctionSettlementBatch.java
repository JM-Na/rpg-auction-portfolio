package com.example.rpgauction.auction;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import com.example.rpgauction.auction.SettlementBatchStore.Candidate;
import com.example.rpgauction.auction.SettlementResult.Failed;
import com.example.rpgauction.auction.SettlementResult.Skipped;
import com.example.rpgauction.auction.SettlementResult.Sold;
import com.example.rpgauction.auction.SettlementResult.Unsold;

/**
 * 한 배치에서 후보를 읽고 각 후보의 정산을 순차로 시도한다.
 * 스케줄러는 이전 배치가 끝난 뒤 다음 배치를 시작한다. 같은 순회에서는 DB 기준 시각을 유지하고
 * 마지막으로 처리한 후보 다음부터 조회한다.
 */
@Component
@Slf4j
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
class AuctionSettlementBatch {

    private static final int PAGE_SIZE = 20;

    private final SettlementBatchStore store;
    private final AuctionSettlementService settlement;

    // 이 기준 시각보다 늦게 마감되는 경매는 현재 순회의 후보에서 제외한다.
    private OffsetDateTime cutoff;
    private Candidate cursor;

    /** 후보를 모두 시도하고 운영 요약을 기록하면 한 배치가 끝난다. */
    Mono<Void> runBatch() {
        return Mono.defer(() -> {
            UUID batchId = UUID.randomUUID();
            long started = System.nanoTime();
            var counts = new BatchCounts();
            return scan(batchId)
                    .flatMap(candidates -> {
                        counts.fetched = candidates.size();
                        return Flux.fromIterable(candidates)
                                .concatMap(candidate -> attempt(batchId, candidate, counts))
                                .then(Mono.fromRunnable(() -> {
                                    if (candidates.size() < PAGE_SIZE) {
                                        // 현재 기준 시각으로 더 읽을 후보가 없으면 다음 배치에서 새 순회를 시작한다.
                                        cutoff = null;
                                        cursor = null;
                                    }
                                }));
                    })
                    .then(Mono.defer(() -> readLag(batchId)))
                    .doOnNext(lag -> log.info("Auction settlement batch batchId={} fetched={} sold={} unsold={} "
                                    + "skipped={} failed={} elapsedMs={} oldestOverdueMs={}",
                            batchId, counts.fetched, counts.sold, counts.unsold, counts.skipped, counts.failed,
                            elapsedMillis(started), lag))
                    .then();
        });
    }

    /** 후보 조회가 실패하면 기존 순회 시각과 조회 위치를 다음 배치에서 재사용한다. */
    private Mono<List<Candidate>> scan(UUID batchId) {
        Mono<OffsetDateTime> scanCutoff = cutoff == null ? store.databaseTime().doOnNext(time -> cutoff = time)
                : Mono.just(cutoff);
        return scanCutoff.flatMap(time -> store.findDue(time, cursor, PAGE_SIZE).collectList())
                .onErrorResume(error -> {
                    log.error("Auction settlement candidate query failed batchId={} cutoff={} cursor={}",
                            batchId, cutoff, cursor, error);
                    return Mono.empty();
                });
    }

    /** 지연 조회에 실패해도 이미 처리한 배치 결과를 운영 로그에 남긴다. */
    private Mono<String> readLag(UUID batchId) {
        return store.oldestOverdueMillis().map(Object::toString).onErrorResume(error -> {
            log.error("Auction settlement batch lag query failed batchId={}", batchId, error);
            return Mono.just("unavailable");
        });
    }

    /** 트랜잭션 결과를 기록하고, 실패한 후보도 지나가야 뒤 후보가 처리된다. */
    private Mono<Void> attempt(UUID batchId, Candidate candidate, BatchCounts counts) {
        return Mono.defer(() -> {
            long started = System.nanoTime();
            return settlement.settle(candidate.id())
                    .doOnNext(result -> {
                        switch (result) {
                            case Sold ignored -> counts.sold++;
                            case Unsold ignored -> counts.unsold++;
                            case Skipped ignored -> counts.skipped++;
                            case Failed failure -> {
                                counts.failed++;
                                log.warn("Auction settlement attempt failed batchId={} auctionId={} endsAt={} "
                                                + "reason={} sqlState={} elapsedMs={}", batchId, candidate.id(),
                                        candidate.endsAt(), failure.reason(), failure.sqlState(), elapsedMillis(started));
                            }
                        }
                    })
                    .then()
                    .onErrorResume(error -> {
                        counts.failed++;
                        String stage = error instanceof SettlementInvariantViolation violation
                                ? violation.stage() : "settlement";
                        log.error("Auction settlement attempt failed batchId={} auctionId={} endsAt={} "
                                        + "stage={} elapsedMs={}", batchId, candidate.id(), candidate.endsAt(),
                                stage, elapsedMillis(started), error);
                        return Mono.empty();
                    })
                    .doOnSuccess(ignored -> cursor = candidate);
        });
    }

    /** 시스템 시각 변경에 영향받지 않는 배치 또는 개별 시도의 경과 시간이다. */
    private long elapsedMillis(long started) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
    }

    /** 순차로 처리하는 한 배치의 결과 집계다. */
    private static class BatchCounts {
        private int fetched;
        private int sold;
        private int unsold;
        private int skipped;
        private int failed;
    }
}
