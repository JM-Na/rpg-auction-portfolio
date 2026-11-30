package com.example.rpgauction.auction;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.time.Duration;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.util.UriComponentsBuilder;
import reactor.netty.http.client.HttpClient;

import com.example.rpgauction.auction.SettlementAlertPolicy.Kind;
import com.example.rpgauction.auction.SettlementAlertPolicy.Phase;
import com.example.rpgauction.auction.SettlementAlertPolicy.Transition;

/** 알림 HTTP 요청은 배치 스레드와 분리된 작업자가 등록 순서대로 처리한다. */
@Slf4j
final class DiscordSettlementWebhook implements AutoCloseable {

    private static final int QUEUE_SIZE = 32;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(3);
    private static final Duration RETRY_WINDOW = Duration.ofSeconds(30);

    private final URI endpoint;
    // 수신 결과가 불명확한 POST의 재전송을 막고, 429는 아래 정책에서만 처리한다.
    private final WebClient client = WebClient.builder()
            .clientConnector(new ReactorClientHttpConnector(HttpClient.create().disableRetry(true)))
            .build();
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(QUEUE_SIZE), Thread.ofVirtual().name("settlement-webhook").factory());
    // 단일 작업자만 읽고 쓴다. 종류별 마지막으로 수신 확인된 발생을 회복과 연결한다.
    private final EnumMap<Kind, UUID> delivered = new EnumMap<>(Kind.class);

    DiscordSettlementWebhook(URI uri) {
        endpoint = UriComponentsBuilder.fromUri(uri).replaceQueryParam("wait", "true").build(true).toUri();
    }

    /** 대기열 등록은 즉시 성공하거나 로그를 남긴다. 호출한 배치에서 HTTP 요청을 수행하지 않는다. */
    void enqueue(Transition alert, String environment, String releaseSha) {
        long queuedAt = System.nanoTime();
        try {
            worker.execute(() -> deliver(alert, environment, releaseSha, queuedAt));
        } catch (RejectedExecutionException error) {
            log.warn("Auction settlement webhook not queued alertId={} phase={} reason=queue_unavailable",
                    alert.alertId(), alert.phase());
        }
    }

    private void deliver(Transition alert, String environment, String releaseSha, long queuedAt) {
        if (alert.phase() == Phase.OPENED) {
            delivered.remove(alert.kind());
        } else if (!delivered.remove(alert.kind(), alert.alertId())) {
            return;
        }

        try {
            Map<String, Object> payload = payload(alert, environment, releaseSha);
            Response response = post(payload);
            if (response.status() == 429) {
                // 수신기가 요청을 제한한 경우만 재시도하고, 큐에서 대기한 시간도 30초에 포함한다.
                Duration delay = retryDelay(response.retryAfter());
                if (fitsRetryWindow(queuedAt, delay)) {
                    Thread.sleep(delay);
                    if (fitsRetryWindow(queuedAt, Duration.ZERO)) {
                        response = post(payload);
                    }
                }
            }

            if (response.accepted()) {
                if (alert.phase() == Phase.OPENED) {
                    delivered.put(alert.kind(), alert.alertId());
                }
            } else {
                log.warn("Auction settlement webhook failed alertId={} phase={} status={}",
                        alert.alertId(), alert.phase(), response.status());
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException error) {
            // HTTP 예외 메시지·스택에는 Webhook 토큰이나 응답 본문이 포함될 수 있다.
            log.warn("Auction settlement webhook failed alertId={} phase={} errorType={}",
                    alert.alertId(), alert.phase(), error.getClass().getSimpleName());
        }
    }

    /** 서버 확인을 받기까지의 전체 요청에 시한을 적용하고 응답 본문을 폐기한다. */
    private Response post(Map<String, Object> payload) {
        return client.post().uri(endpoint).contentType(MediaType.APPLICATION_JSON).bodyValue(payload)
                .exchangeToMono(response -> response.releaseBody().thenReturn(new Response(response.statusCode().value(),
                        response.headers().asHttpHeaders().getFirst(HttpHeaders.RETRY_AFTER))))
                .timeout(REQUEST_TIMEOUT).block();
    }

    private Duration retryDelay(String header) {
        if (header == null) {
            return null;
        }
        try {
            var seconds = new BigDecimal(header);
            if (seconds.signum() >= 0 && seconds.compareTo(BigDecimal.valueOf(RETRY_WINDOW.toSeconds())) <= 0) {
                return Duration.ofNanos(seconds.movePointRight(9).setScale(0, RoundingMode.CEILING).longValueExact());
            }
        } catch (NumberFormatException | ArithmeticException ignored) {
            // 이해할 수 없는 Retry-After는 시한을 계산할 수 없어 재시도하지 않는다.
        }
        return null;
    }

    private boolean fitsRetryWindow(long queuedAt, Duration delay) {
        return delay != null && System.nanoTime() - queuedAt + delay.plus(REQUEST_TIMEOUT).toNanos()
                <= RETRY_WINDOW.toNanos();
    }

    private Map<String, Object> payload(Transition alert, String environment, String releaseSha) {
        var summary = alert.summary();
        String content = "정산 운영 알림 " + alert.phase() + " · " + alert.kind()
                + "\n환경 " + environment + " · 릴리스 " + releaseSha
                + "\n알림 ID " + alert.alertId() + " · 시각 " + alert.observedAt()
                + "\n배치 ID " + summary.batchId() + " · 개별 실패 " + summary.failed()
                + " · 미정산 지연(ms) " + summary.loggedLag()
                + "\n후보 조회 " + summary.candidateQuery() + " · 지연 통계 " + summary.lagQuery()
                + "\n운영 로그  staging logs --since 15m app";
        return Map.of("content", content, "allowed_mentions", Map.of("parse", List.of()));
    }

    @Override
    public void close() {
        worker.shutdownNow();
    }

    private record Response(int status, String retryAfter) {
        boolean accepted() {
            return status >= 200 && status < 300;
        }
    }
}
