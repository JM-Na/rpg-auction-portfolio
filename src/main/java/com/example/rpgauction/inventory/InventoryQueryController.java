package com.example.rpgauction.inventory;

import static com.example.rpgauction.web.AuctionHttp.authenticatedMemberId;
import static com.example.rpgauction.web.AuctionHttp.fieldError;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

import com.example.rpgauction.web.AuctionHttp;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** 서버 Principal 확인 → 페이지 검증 → 본인 소유 조회 → 보관 상태와 다음 커서 반환 순서로 처리한다. */
@RestController
class InventoryQueryController {
    private static final Logger log = LoggerFactory.getLogger(InventoryQueryController.class);
    private static final Set<String> PARAMETERS = Set.of("limit", "cursor");
    private static final String CURSOR_PREFIX = "1|me-items|";
    private static final Pattern DIGITS = Pattern.compile("[0-9]+");
    private static final Pattern CURSOR_ID = Pattern.compile("[1-9][0-9]{0,18}");
    private static final Duration QUERY_TIMEOUT = Duration.ofSeconds(5);
    private static final int DEFAULT_LIMIT = 20;
    private static final int MAX_LIMIT = 100;

    private final InventoryQueryStore store;

    InventoryQueryController(InventoryQueryStore store) {
        this.store = store;
    }

    @GetMapping("/me/items")
    Mono<ResponseEntity<?>> list(@RequestParam MultiValueMap<String, String> params, ServerWebExchange exchange) {
        return authenticatedMemberId(exchange)
                .flatMap(memberId -> query(memberId, params))
                .defaultIfEmpty(problem(HttpStatus.UNAUTHORIZED, "AUTH_REQUIRED", "로그인이 필요합니다.", List.of()));
    }

    private Mono<ResponseEntity<?>> query(long memberId, MultiValueMap<String, String> params) {
        for (var entry : params.entrySet()) {
            if (!PARAMETERS.contains(entry.getKey())) {
                return invalid(entry.getKey(), "UNKNOWN_PARAMETER");
            }
            if (entry.getValue().size() != 1) {
                return invalid(entry.getKey(), "DUPLICATE_PARAMETER");
            }
        }

        int limit = DEFAULT_LIMIT;
        if (params.containsKey("limit")) {
            String rawLimit = params.getFirst("limit");
            if (rawLimit == null || !DIGITS.matcher(rawLimit).matches()) {
                return invalid("limit", "INVALID_INTEGER");
            }
            try {
                limit = Integer.parseInt(rawLimit);
            } catch (NumberFormatException error) {
                return invalid("limit", "OUT_OF_RANGE");
            }
            if (limit < 1 || limit > MAX_LIMIT) {
                return invalid("limit", "OUT_OF_RANGE");
            }
        }

        Long after = decodeCursor(params.getFirst("cursor"));
        if (params.containsKey("cursor") && after == null) {
            return invalid("cursor", "INVALID_CURSOR");
        }
        int pageSize = limit;
        // 쿼리 준비부터 마지막 행 수신까지 같은 시한과 오류 응답 계약을 적용한다.
        return Flux.defer(() -> store.findOwned(memberId, after, pageSize + 1)).collectList()
                .<ResponseEntity<?>>map(rows -> ResponseEntity.ok().cacheControl(CacheControl.noStore())
                        .body(page(memberId, rows, pageSize)))
                .timeout(QUERY_TIMEOUT)
                .onErrorResume(TimeoutException.class, error -> Mono.just(problem(HttpStatus.SERVICE_UNAVAILABLE,
                        "INVENTORY_QUERY_PROCESSING_TIMEOUT", "인벤토리 조회 시간이 초과되었습니다.", List.of())))
                .onErrorResume(error -> {
                    log.error("인벤토리 조회에 실패했습니다.", error);
                    return Mono.just(problem(HttpStatus.INTERNAL_SERVER_ERROR, "INVENTORY_QUERY_FAILED",
                            "인벤토리를 조회할 수 없습니다.", List.of()));
                });
    }

    /** 초과 조회한 행은 반환하지 않고, 실제 마지막 응답 행의 숫자 ID를 다음 조회 위치로 사용한다. */
    private static Page page(long memberId, List<InventoryQueryStore.Item> rows, int size) {
        var visible = rows.subList(0, Math.min(rows.size(), size));
        String next = rows.size() > size ? encodeCursor(visible.getLast().id()) : null;
        return new Page(Long.toString(memberId), visible.stream().map(InventoryQueryController::item).toList(), next);
    }

    private static Item item(InventoryQueryStore.Item row) {
        String auctionId = row.holdingAuctionId() == null ? null : row.holdingAuctionId().toString();
        return new Item(Long.toString(row.id()), row.code(), row.name(),
                auctionId == null ? "AVAILABLE" : "AUCTION_HELD", auctionId);
    }

    private static String encodeCursor(long itemId) {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString((CURSOR_PREFIX + itemId).getBytes(StandardCharsets.UTF_8));
    }

    /** API 구분자와 정규 인코딩을 검증한다. 복원된 ID는 소유자 필터에 영향을 주지 않는다. */
    private static Long decodeCursor(String input) {
        if (input == null || input.length() > 64) {
            return null;
        }
        try {
            String decoded = new String(Base64.getUrlDecoder().decode(input), StandardCharsets.UTF_8);
            if (!decoded.startsWith(CURSOR_PREFIX)) {
                return null;
            }
            String rawId = decoded.substring(CURSOR_PREFIX.length());
            if (!CURSOR_ID.matcher(rawId).matches()) {
                return null;
            }
            long id = Long.parseLong(rawId);
            return encodeCursor(id).equals(input) ? id : null;
        } catch (IllegalArgumentException error) {
            return null;
        }
    }

    private static Mono<ResponseEntity<?>> invalid(String field, String code) {
        return Mono.just(problem(HttpStatus.BAD_REQUEST, "INVENTORY_QUERY_INVALID_REQUEST",
                "인벤토리 조회 조건을 확인해 주세요.", List.of(fieldError(field, code))));
    }

    private static ResponseEntity<?> problem(HttpStatus status, String code, String detail,
            List<Map<String, String>> errors) {
        var response = AuctionHttp.problem(status, code, detail, null, errors);
        return ResponseEntity.status(status).headers(response.getHeaders()).cacheControl(CacheControl.noStore())
                .body(response.getBody());
    }

    private record Item(String itemId, String itemCode, String itemName, String status, String holdingAuctionId) {
    }

    private record Page(String memberId, List<Item> items, String nextCursor) {
    }
}
