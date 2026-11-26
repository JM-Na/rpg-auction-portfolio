package com.example.rpgauction.auction.query;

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

import com.example.rpgauction.auction.query.AuctionQueryStore.Auction;
import com.example.rpgauction.auction.query.AuctionQueryStore.OwnedPosition;
import com.example.rpgauction.auction.query.AuctionQueryStore.Phase;
import com.example.rpgauction.web.AuctionHttp;
import lombok.RequiredArgsConstructor;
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

/** 인증된 판매자의 경매만 조회하고 등록순 페이지와 다음 위치를 반환한다. */
@RestController
@RequiredArgsConstructor
class MyAuctionsQueryController {
    private static final Logger log = LoggerFactory.getLogger(MyAuctionsQueryController.class);
    private static final Set<String> PARAMETERS = Set.of("phase", "limit", "cursor");
    private static final String CURSOR_PREFIX = "1|me-auctions|";
    private static final Pattern CURSOR_FORMAT = Pattern.compile("[A-Za-z0-9_-]{1,128}");
    private static final Pattern DIGITS = Pattern.compile("[0-9]+");
    private static final Duration QUERY_TIMEOUT = Duration.ofSeconds(5);
    private static final int DEFAULT_LIMIT = 20;
    private static final int MAX_LIMIT = 100;

    // DB에 바인딩할 수 있는 유한 시각만 커서 위치로 허용한다.
    private static final Instant MIN_TIMESTAMP = Instant.parse("-004713-11-24T00:00:00Z");
    private static final Instant END_TIMESTAMP = Instant.parse("+294277-01-01T00:00:00Z");

    private final AuctionQueryStore store;

    /** 입력에서 회원을 받지 않고 서버 세션의 식별자로 조회한다. */
    @GetMapping("/me/auctions")
    Mono<ResponseEntity<?>> list(@RequestParam MultiValueMap<String, String> params, ServerWebExchange exchange) {
        return authenticatedMemberId(exchange)
                .flatMap(sellerId -> query(sellerId, params))
                .defaultIfEmpty(problem(HttpStatus.UNAUTHORIZED, "AUTH_REQUIRED", "로그인이 필요합니다.", List.of()));
    }

    /** 선택 필터와 페이지 입력을 검증한 뒤 DB 연결 대기와 전체 행 수신을 5초로 제한한다. */
    private Mono<ResponseEntity<?>> query(long sellerId, MultiValueMap<String, String> params) {
        for (var param : params.entrySet()) {
            if (!PARAMETERS.contains(param.getKey())) {
                return invalid(param.getKey(), "UNKNOWN_PARAMETER");
            }
            if (param.getValue().size() != 1) {
                return invalid(param.getKey(), "DUPLICATE_PARAMETER");
            }
        }
        Phase phase;
        try {
            phase = params.containsKey("phase") ? Phase.valueOf(params.getFirst("phase")) : null;
        } catch (IllegalArgumentException | NullPointerException exception) {
            return invalid("phase", "INVALID_PHASE");
        }
        int limit = DEFAULT_LIMIT;
        if (params.containsKey("limit")) {
            String value = params.getFirst("limit");
            if (value == null || !DIGITS.matcher(value).matches()) {
                return invalid("limit", "INVALID_INTEGER");
            }
            try {
                limit = Integer.parseInt(value);
            } catch (NumberFormatException exception) {
                return invalid("limit", "OUT_OF_RANGE");
            }
            if (limit < 1 || limit > MAX_LIMIT) {
                return invalid("limit", "OUT_OF_RANGE");
            }
        }

        OwnedPosition after = decode(params.getFirst("cursor"), phase);
        if (params.containsKey("cursor") && after == null) {
            return invalid("cursor", "INVALID_CURSOR");
        }
        int pageSize = limit;
        return Flux.defer(() -> store.listOwned(sellerId, phase, pageSize + 1, after)).collectList()
                .timeout(QUERY_TIMEOUT)
                .<ResponseEntity<?>>map(rows -> ResponseEntity.ok().cacheControl(CacheControl.noStore())
                        .body(page(sellerId, rows, phase, pageSize)))
                .onErrorResume(TimeoutException.class, error -> Mono.just(problem(HttpStatus.SERVICE_UNAVAILABLE,
                        "AUCTION_LIST_PROCESSING_TIMEOUT", "판매 경매 조회 시간이 초과되었습니다.", List.of())))
                .onErrorResume(error -> {
                    log.error("Seller auction list lookup failed sellerId={}", sellerId, error);
                    return Mono.just(problem(HttpStatus.INTERNAL_SERVER_ERROR, "AUCTION_LIST_FAILED",
                            "판매 경매를 조회할 수 없습니다.", List.of()));
                });
    }

    /** 추가 행이 있으면 실제로 반환한 마지막 경매를 다음 커서에 담는다. */
    private static Page page(long sellerId, List<Auction> rows, Phase phase, int limit) {
        var visible = rows.subList(0, Math.min(rows.size(), limit));
        String next = null;
        if (rows.size() > limit) {
            var last = visible.getLast();
            next = encode(phase, new OwnedPosition(last.listedAt(), last.id()));
        }
        return new Page(Long.toString(sellerId), visible.stream().map(AuctionQueryController::detailFields).toList(), next);
    }

    /** 필터의 생략은 커서 안에서만 ALL로 표현한다. */
    private static String phaseKey(Phase phase) {
        return phase == null ? "ALL" : phase.name();
    }

    /** 조회 위치와 필터를 패딩 없는 Base64URL로 직렬화한다. */
    private static String encode(Phase phase, OwnedPosition position) {
        String payload = CURSOR_PREFIX + phaseKey(phase) + "|" + position.listedAt() + "|" + position.id();
        return Base64.getUrlEncoder().withoutPadding().encodeToString(payload.getBytes(StandardCharsets.UTF_8));
    }

    /** 조회 위치를 사용하기 전에 필터와 정규 형태 및 시각 정밀도를 검증한다. */
    private static OwnedPosition decode(String cursor, Phase phase) {
        if (cursor == null || cursor.length() > 128 || !CURSOR_FORMAT.matcher(cursor).matches()) {
            return null;
        }
        try {
            String payload = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            String prefix = CURSOR_PREFIX + phaseKey(phase) + "|";
            if (!payload.startsWith(prefix)) {
                return null;
            }
            String[] fields = payload.substring(prefix.length()).split("\\|", -1);
            if (fields.length != 2) {
                return null;
            }
            Instant listedAt = Instant.parse(fields[0]);
            Long id = positiveId(fields[1]);
            if (id == null || listedAt.isBefore(MIN_TIMESTAMP) || !listedAt.isBefore(END_TIMESTAMP)
                    || listedAt.getNano() % 1000 != 0) {
                return null;
            }
            var position = new OwnedPosition(listedAt, id);
            return encode(phase, position).equals(cursor) ? position : null;
        } catch (IllegalArgumentException | DateTimeException exception) {
            return null;
        }
    }

    /** 잘못된 파라미터와 필드 오류를 함께 전달한다. */
    private static Mono<ResponseEntity<?>> invalid(String field, String code) {
        return Mono.just(problem(HttpStatus.BAD_REQUEST, "AUCTION_LIST_INVALID_REQUEST",
                "판매 경매 조회 조건을 확인해 주세요.", List.of(fieldError(field, code))));
    }

    /** 공통 오류 응답에 인증 조회의 캐시 정책을 적용한다. */
    private static ResponseEntity<?> problem(HttpStatus status, String code, String detail,
            List<Map<String, String>> errors) {
        var response = AuctionHttp.problem(status, code, detail, null, errors);
        return ResponseEntity.status(status).headers(response.getHeaders()).cacheControl(CacheControl.noStore())
                .body(response.getBody());
    }

    private record Page(String memberId, List<Map<String, Object>> items, String nextCursor) {
    }
}
