package com.example.rpgauction.auction;

import java.util.concurrent.TimeUnit;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/** 애플리케이션에서 경매 마감 배치를 활성화한다. */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "auction.settlement.scheduling.enabled", matchIfMissing = true, havingValue = "true")
class AuctionSettlementScheduler {

    private final AuctionSettlementBatch batch;

    /** 스케줄러에 개별 배치를 연결한다. */
    AuctionSettlementScheduler(AuctionSettlementBatch batch) {
        this.batch = batch;
    }

    /** 스케줄러 스레드에서 배치 종료를 기다려 종료 기준 5초 간격을 보장한다. */
    @Scheduled(fixedDelay = 5, timeUnit = TimeUnit.SECONDS)
    void settleDueAuctions() {
        batch.runBatch().block();
    }
}
