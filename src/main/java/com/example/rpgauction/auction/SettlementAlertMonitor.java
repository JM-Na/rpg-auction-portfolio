package com.example.rpgauction.auction;

import java.net.URI;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.regex.Pattern;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 완료된 배치를 기록하고 채널을 켠 환경에서만 전송을 예약한다. */
@Component
@Slf4j
class SettlementAlertMonitor implements AutoCloseable {

    private static final Pattern FULL_SHA = Pattern.compile("[a-f0-9]{40}");

    private final SettlementAlertPolicy policy = new SettlementAlertPolicy();
    private final String environment;
    private final String releaseSha;
    private final DiscordSettlementWebhook webhook;

    @Autowired
    SettlementAlertMonitor(@Value("${auction.settlement.alerts.webhook.enabled:false}") boolean webhookEnabled,
                           @Value("${auction.settlement.alerts.webhook.url:}") String webhookUrl,
                           @Value("${auction.settlement.alerts.environment:local}") String environment,
                           @Value("${auction.settlement.alerts.release.directory:}") String releaseDirectory) {
        this(environment, releaseShaFrom(releaseDirectory), configureWebhook(webhookEnabled, webhookUrl));
    }

    /** JAR 마운트와 같은 릴리스 경로에서 전체 SHA만 사용해 호스트 경로를 알림으로 보내지 않는다. */
    private static String releaseShaFrom(String directory) {
        try {
            Path name = Path.of(directory.replace('\\', '/')).getFileName();
            if (name != null && FULL_SHA.matcher(name.toString()).matches()) {
                return name.toString();
            }
        } catch (InvalidPathException ignored) {
            // 설정 경로 원문은 로그나 메시지에 남기지 않는다.
        }
        return "unknown";
    }

    SettlementAlertMonitor(String environment, String releaseSha, DiscordSettlementWebhook webhook) {
        this.environment = environment;
        this.releaseSha = releaseSha;
        this.webhook = webhook;
    }

    void record(SettlementBatchSummary summary) {
        try {
            if (!summary.hasConsistentLag()) {
                log.warn("Auction settlement lag observation invalid batchId={} lagQuery={}",
                        summary.batchId(), summary.lagQuery());
            }
            for (var alert : policy.observe(summary)) {
                log.info("Auction settlement alert phase={} kind={} alertId={} observedAt={} environment={} releaseSha={} "
                                + "batchId={} failed={} oldestOverdueMs={} candidateQuery={} lagQuery={}",
                        alert.phase(), alert.kind(), alert.alertId(), alert.observedAt(), environment, releaseSha,
                        summary.batchId(), summary.failed(), summary.loggedLag(), summary.candidateQuery(), summary.lagQuery());
                if (webhook != null) {
                    webhook.enqueue(alert, environment, releaseSha);
                }
            }
        } catch (RuntimeException error) {
            // 알림 판정·전송 등록 오류가 완료된 배치의 종료 신호에 영향을 주지 않게 한다.
            log.warn("Auction settlement alert observation failed batchId={} errorType={}",
                    summary.batchId(), error.getClass().getSimpleName());
        }
    }

    private static DiscordSettlementWebhook configureWebhook(boolean enabled, String url) {
        if (enabled) {
            try {
                URI uri = URI.create(url);
                if ("https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null
                        && uri.getUserInfo() == null && uri.getFragment() == null) {
                    return new DiscordSettlementWebhook(uri);
                }
            } catch (IllegalArgumentException ignored) {
                // URL에는 토큰이 포함될 수 있어 설정 원문과 파싱 오류는 기록하지 않는다.
            }
            log.warn("Auction settlement webhook configuration invalid; alert transitions are logged locally");
        }
        return null;
    }

    @Override
    @PreDestroy
    public void close() {
        if (webhook != null) {
            webhook.close();
        }
    }
}
