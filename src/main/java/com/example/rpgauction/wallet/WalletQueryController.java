package com.example.rpgauction.wallet;

import static com.example.rpgauction.web.AuctionHttp.authenticatedMemberId;
import static com.example.rpgauction.web.AuctionHttp.fieldError;

import java.time.Duration;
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
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/** 세션에서 회원을 식별한 뒤 조회 조건을 검사하고 회원 ID와 본인 지갑 잔액을 반환한다. */
@RestController
class WalletQueryController {
    private static final Logger log = LoggerFactory.getLogger(WalletQueryController.class);
    private static final Duration QUERY_TIMEOUT = Duration.ofSeconds(5);

    private final WalletQueryStore store;

    WalletQueryController(WalletQueryStore store) {
        this.store = store;
    }

    @GetMapping("/me/wallet")
    Mono<ResponseEntity<?>> balance(ServerWebExchange exchange) {
        return authenticatedMemberId(exchange)
                .flatMap(memberId -> query(memberId, exchange))
                .defaultIfEmpty(problem(HttpStatus.UNAUTHORIZED, "AUTH_REQUIRED", "로그인이 필요합니다.", List.of()));
    }

    private Mono<ResponseEntity<?>> query(long memberId, ServerWebExchange exchange) {
        // 지원하는 쿼리 파라미터가 없으므로 값이나 반복 횟수와 관계없이 이름마다 한 번 보고한다.
        var parameters = exchange.getRequest().getQueryParams();
        if (!parameters.isEmpty()) {
            var errors = parameters.keySet().stream().map(name -> fieldError(name, "UNKNOWN_PARAMETER")).toList();
            return Mono.just(problem(HttpStatus.BAD_REQUEST, "WALLET_QUERY_INVALID_REQUEST",
                    "지갑 조회 조건을 확인해 주세요.", errors));
        }

        // 쿼리 검증 뒤 시작하는 타이머가 DB 연결 대기부터 조회 결과 수신까지 포함한다.
        return Mono.defer(() -> store.findOwned(memberId))
                .timeout(QUERY_TIMEOUT)
                .<ResponseEntity<?>>map(balance -> ResponseEntity.ok().cacheControl(CacheControl.noStore())
                        .body(new Wallet(Long.toString(memberId), balance.availableGold(), balance.reservedGold(),
                                balance.availableGold() + balance.reservedGold())))
                .switchIfEmpty(Mono.fromSupplier(() -> {
                    log.error("Wallet row missing for authenticated member memberId={}", memberId);
                    return queryFailed();
                }))
                .onErrorResume(TimeoutException.class, error -> Mono.just(problem(HttpStatus.SERVICE_UNAVAILABLE,
                        "WALLET_QUERY_PROCESSING_TIMEOUT", "지갑 조회 시간이 초과되었습니다.", List.of())))
                .onErrorResume(error -> {
                    log.error("Wallet lookup failed for member memberId={}", memberId, error);
                    return Mono.just(queryFailed());
                });
    }

    /** 지갑 행 누락과 조회 실패는 같은 공개 응답을 사용한다. */
    private static ResponseEntity<?> queryFailed() {
        return problem(HttpStatus.INTERNAL_SERVER_ERROR, "WALLET_QUERY_FAILED", "지갑을 조회할 수 없습니다.", List.of());
    }

    private static ResponseEntity<?> problem(HttpStatus status, String code, String detail,
            List<Map<String, String>> errors) {
        var response = AuctionHttp.problem(status, code, detail, null, errors);
        return ResponseEntity.status(status).headers(response.getHeaders()).cacheControl(CacheControl.noStore())
                .body(response.getBody());
    }

    private record Wallet(String memberId, long availableGold, long reservedGold, long totalGold) {
    }
}
