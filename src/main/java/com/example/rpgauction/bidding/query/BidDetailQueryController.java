package com.example.rpgauction.bidding.query;

import static com.example.rpgauction.web.AuctionHttp.authenticatedMemberId;
import static com.example.rpgauction.web.AuctionHttp.fieldError;
import static com.example.rpgauction.web.AuctionHttp.positiveId;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeoutException;

import com.example.rpgauction.web.AuctionHttp;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/** 인증 세션에서 입찰자를 식별하고, 입찰 성공 응답의 Location에서 본인 기록을 반환한다. */
@RestController
class BidDetailQueryController {
    private static final Logger log = LoggerFactory.getLogger(BidDetailQueryController.class);
    private static final Duration QUERY_TIMEOUT = Duration.ofSeconds(5);

    private final BidDetailQueryStore store;

    BidDetailQueryController(BidDetailQueryStore store) {
        this.store = store;
    }

    @GetMapping("/auctions/{auctionId}/bids/{bidId}")
    Mono<ResponseEntity<?>> detail(@PathVariable("auctionId") String rawAuctionId, @PathVariable("bidId") String rawBidId,
            ServerWebExchange exchange) {
        return authenticatedMemberId(exchange)
                .flatMap(memberId -> query(memberId, rawAuctionId, rawBidId, exchange))
                .defaultIfEmpty(problem(HttpStatus.UNAUTHORIZED, "AUTH_REQUIRED", "로그인이 필요합니다.", List.of()));
    }

    private Mono<ResponseEntity<?>> query(long memberId, String rawAuctionId, String rawBidId, ServerWebExchange exchange) {
        Long auctionId = positiveId(rawAuctionId);
        Long bidId = positiveId(rawBidId);
        List<Map<String, String>> errors = new ArrayList<>();
        // 경로 ID 두 개를 먼저 검증한 뒤 유효한 경로에서만 쿼리 이름을 검사한다.
        if (auctionId == null) {
            errors.add(fieldError("auctionId", "INVALID_ID"));
        }
        if (bidId == null) {
            errors.add(fieldError("bidId", "INVALID_ID"));
        }
        if (!errors.isEmpty()) {
            return invalid(errors);
        }
        var parameters = exchange.getRequest().getQueryParams();
        if (!parameters.isEmpty()) {
            return invalid(parameters.keySet().stream().map(name -> fieldError(name, "UNKNOWN_PARAMETER")).toList());
        }

        // 검증 뒤부터 연결 대기와 조회에 시한을 적용한다. 소유권·경매 불일치와 행 누락은 같은 404로 응답한다.
        return Mono.defer(() -> store.findOwned(memberId, auctionId, bidId))
                .timeout(QUERY_TIMEOUT)
                .<ResponseEntity<?>>map(bid -> ResponseEntity.ok().cacheControl(CacheControl.noStore())
                        .body(new BidDetail(Long.toString(auctionId), Long.toString(bidId), bid.amount(), bid.acceptedAt())))
                .defaultIfEmpty(problem(HttpStatus.NOT_FOUND, "BID_NOT_FOUND", "입찰을 찾을 수 없습니다.", List.of()))
                .onErrorResume(TimeoutException.class, error -> Mono.just(problem(HttpStatus.SERVICE_UNAVAILABLE,
                        "BID_QUERY_PROCESSING_TIMEOUT", "입찰 조회 시간이 초과되었습니다.", List.of())))
                .onErrorResume(error -> {
                    log.error("Bid detail lookup failed memberId={} auctionId={} bidId={}", memberId, auctionId, bidId, error);
                    return Mono.just(problem(HttpStatus.INTERNAL_SERVER_ERROR, "BID_QUERY_FAILED",
                            "입찰을 조회할 수 없습니다.", List.of()));
                });
    }

    private static Mono<ResponseEntity<?>> invalid(List<Map<String, String>> errors) {
        return Mono.just(problem(HttpStatus.BAD_REQUEST, "BID_QUERY_INVALID_REQUEST", "입찰 조회 조건을 확인해 주세요.", errors));
    }

    private static ResponseEntity<?> problem(HttpStatus status, String code, String detail,
            List<Map<String, String>> errors) {
        var response = AuctionHttp.problem(status, code, detail, null, errors);
        return ResponseEntity.status(status).headers(response.getHeaders()).cacheControl(CacheControl.noStore())
                .body(response.getBody());
    }

    /** 경로 ID는 BIGINT 정밀도를 보존하도록 정규 십진 문자열로 반환한다. */
    private record BidDetail(String auctionId, String bidId, long amount, Instant acceptedAt) {
    }
}
