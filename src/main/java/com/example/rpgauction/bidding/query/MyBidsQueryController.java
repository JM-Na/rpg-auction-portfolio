package com.example.rpgauction.bidding.query;

import static com.example.rpgauction.web.AuctionHttp.authenticatedMemberId;
import static com.example.rpgauction.web.AuctionHttp.fieldError;
import static com.example.rpgauction.web.AuctionHttp.positiveId;

import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

import com.example.rpgauction.bidding.query.MyBidsQueryStore.Bid;
import com.example.rpgauction.bidding.query.MyBidsQueryStore.BidStatus;
import com.example.rpgauction.bidding.query.MyBidsQueryStore.Position;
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

/** 세션 회원 확인 → 페이지 조건 검증 → 본인 입찰 조회 → 응답과 다음 커서 구성 순서로 처리한다. */
@RestController
class MyBidsQueryController {
    private static final Logger log = LoggerFactory.getLogger(MyBidsQueryController.class);
    private static final Set<String> PARAMETERS = Set.of("limit", "cursor");
    private static final String CURSOR_PREFIX = "1|me-bids|";
    private static final Pattern DIGITS = Pattern.compile("[0-9]+");
    private static final Duration QUERY_TIMEOUT = Duration.ofSeconds(5);
    private static final int DEFAULT_LIMIT = 20;
    private static final int MAX_LIMIT = 100;
    // 유한 PostgreSQL 시각의 양 끝을 검사해 커서 시각을 쿼리에 바인딩할 수 있게 한다.
    private static final Instant MIN_TIMESTAMP = Instant.parse("-004713-11-24T00:00:00Z");
    private static final Instant END_TIMESTAMP = Instant.parse("+294277-01-01T00:00:00Z");

    private final MyBidsQueryStore store;

    MyBidsQueryController(MyBidsQueryStore store) {
        this.store = store;
    }

    @GetMapping("/me/bids")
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
        Position after = decodeCursor(params.getFirst("cursor"));
        if (params.containsKey("cursor") && after == null) {
            return invalid("cursor", "INVALID_CURSOR");
        }

        int pageSize = limit;
        // 한 건을 더 읽어 다음 페이지를 판정한다. 전체 행 수신까지 5초 시한에 포함한다.
        return Flux.defer(() -> store.findOwned(memberId, after, pageSize + 1)).collectList()
                .timeout(QUERY_TIMEOUT)
                .<ResponseEntity<?>>map(rows -> ResponseEntity.ok().cacheControl(CacheControl.noStore())
                        .body(page(memberId, rows, pageSize)))
                .onErrorResume(TimeoutException.class, error -> Mono.just(problem(HttpStatus.SERVICE_UNAVAILABLE,
                        "BID_LIST_PROCESSING_TIMEOUT", "입찰 내역 조회 시간이 초과되었습니다.", List.of())))
                .onErrorResume(error -> {
                    log.error("Bid list lookup failed memberId={}", memberId, error);
                    return Mono.just(problem(HttpStatus.INTERNAL_SERVER_ERROR, "BID_LIST_FAILED",
                            "입찰 내역을 조회할 수 없습니다.", List.of()));
                });
    }

    /** 다음 커서는 응답에 담긴 마지막 입찰의 시각과 숫자 ID를 사용한다. */
    private static Page page(long memberId, List<Bid> rows, int size) {
        var visible = rows.subList(0, Math.min(rows.size(), size));
        String next = rows.size() > size
                ? encodeCursor(new Position(visible.getLast().acceptedAt(), visible.getLast().id())) : null;
        return new Page(Long.toString(memberId), visible.stream().map(bid -> new Item(Long.toString(bid.id()),
                Long.toString(bid.auctionId()), bid.amount(), bid.acceptedAt(), bid.bidStatus())).toList(), next);
    }

    private static String encodeCursor(Position position) {
        String payload = CURSOR_PREFIX + position.acceptedAt() + "|" + position.bidId();
        return Base64.getUrlEncoder().withoutPadding().encodeToString(payload.getBytes(StandardCharsets.UTF_8));
    }

    /** 마이크로초 정밀도와 정규 인코딩을 검증한 위치만 PostgreSQL 조회에 전달한다. */
    private static Position decodeCursor(String input) {
        if (input == null || input.length() > 128) {
            return null;
        }
        try {
            String decoded = new String(Base64.getUrlDecoder().decode(input), StandardCharsets.UTF_8);
            if (!decoded.startsWith(CURSOR_PREFIX)) {
                return null;
            }
            String[] fields = decoded.substring(CURSOR_PREFIX.length()).split("\\|", -1);
            if (fields.length != 2) {
                return null;
            }
            Instant acceptedAt = Instant.parse(fields[0]);
            Long bidId = positiveId(fields[1]);
            if (bidId == null || acceptedAt.isBefore(MIN_TIMESTAMP) || !acceptedAt.isBefore(END_TIMESTAMP)
                    || acceptedAt.getNano() % 1000 != 0) {
                return null;
            }
            var position = new Position(acceptedAt, bidId);
            return encodeCursor(position).equals(input) ? position : null;
        } catch (IllegalArgumentException | DateTimeException error) {
            return null;
        }
    }

    private static Mono<ResponseEntity<?>> invalid(String field, String code) {
        return Mono.just(problem(HttpStatus.BAD_REQUEST, "BID_LIST_INVALID_REQUEST",
                "입찰 내역 조회 조건을 확인해 주세요.", List.of(fieldError(field, code))));
    }

    private static ResponseEntity<?> problem(HttpStatus status, String code, String detail,
            List<Map<String, String>> errors) {
        var response = AuctionHttp.problem(status, code, detail, null, errors);
        return ResponseEntity.status(status).headers(response.getHeaders()).cacheControl(CacheControl.noStore())
                .body(response.getBody());
    }

    private record Item(String bidId, String auctionId, long amount, Instant acceptedAt, BidStatus bidStatus) {
    }

    private record Page(String memberId, List<Item> items, String nextCursor) {
    }
}
