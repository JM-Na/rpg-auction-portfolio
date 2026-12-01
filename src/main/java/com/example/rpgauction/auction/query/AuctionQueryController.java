package com.example.rpgauction.auction.query;

import static com.example.rpgauction.web.AuctionHttp.fieldError;
import static com.example.rpgauction.web.AuctionHttp.positiveId;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeoutException;

import com.example.rpgauction.auction.query.AuctionQueryStore.Auction;
import com.example.rpgauction.auction.query.AuctionQueryStore.Phase;
import com.example.rpgauction.auction.query.AuctionQueryStore.Position;
import com.example.rpgauction.auction.query.AuctionQueryStore.PublicListing;
import com.example.rpgauction.web.AuctionHttp;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

/** 익명 경매 GET의 입력을 검증하고, PostgreSQL 조회 결과에서 공개 필드와 다음 페이지 위치를 구성한다. */
@RestController
@RequiredArgsConstructor
class AuctionQueryController {

    private static final Logger log = LoggerFactory.getLogger(AuctionQueryController.class);
    private static final Set<String> PARAMETERS = Set.of("q", "phase", "limit", "cursor",
            "minEnhancement", "maxEnhancement", "hasOptions", "option");
    private static final Base64.Encoder CURSOR_ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Duration QUERY_TIMEOUT = Duration.ofSeconds(5);
    private static final int DEFAULT_LIMIT = 20;
    private static final int MAX_LIMIT = 100;

    // PostgreSQL의 유한한 시각 범위만 커서에 허용한다.
    private static final Instant MIN_TIMESTAMP = Instant.parse("-004713-11-24T00:00:00Z");
    private static final Instant END_TIMESTAMP = Instant.parse("+294277-01-01T00:00:00Z");

    private final AuctionQueryStore store;

    /** 이름 검색어·진행 단계·페이지 조건을 검증한 뒤 스토어에 전달한다. */
    @GetMapping("/auctions")
    Mono<ResponseEntity<?>> list(@RequestParam MultiValueMap<String, String> params) {
        for (var param : params.entrySet()) {
            if (!PARAMETERS.contains(param.getKey())) {
                return invalid(param.getKey(), "UNKNOWN_PARAMETER");
            }
            if (!param.getKey().equals("option") && param.getValue().size() != 1) {
                return invalid(param.getKey(), "DUPLICATE_PARAMETER");
            }
        }

        String rawName = params.getFirst("q");
        String name = params.containsKey("q") ? normalizeName(rawName == null ? "" : rawName) : null;
        if (name != null && (name.isEmpty() || name.indexOf('\0') >= 0)) {
            return invalid("q", "INVALID_QUERY");
        }

        String rawPhase = params.getFirst("phase");
        Phase phase;
        try {
            phase = params.containsKey("phase") ? Phase.valueOf(rawPhase == null ? "" : rawPhase) : Phase.BIDDING;
        } catch (IllegalArgumentException exception) {
            return invalid("phase", "INVALID_PHASE");
        }

        int limit = DEFAULT_LIMIT;
        String rawLimit = params.getFirst("limit");
        if (params.containsKey("limit")) {
            if (rawLimit == null || !rawLimit.matches("[0-9]+")) {
                return invalid("limit", "INVALID_INTEGER");
            }
            var parsed = new BigInteger(rawLimit);
            if (parsed.signum() <= 0 || parsed.compareTo(BigInteger.valueOf(MAX_LIMIT)) > 0) {
                return invalid("limit", "OUT_OF_RANGE");
            }
            limit = parsed.intValue();
        }

        AuctionItemSpecFilter spec;
        try {
            spec = AuctionItemSpecFilter.from(params);
        } catch (AuctionItemSpecFilter.InvalidFilter error) {
            return invalid(error.field, error.code);
        }
        String rawCursor = params.getFirst("cursor");
        String prefix = cursorPrefix(phase, name, spec);
        Position position = rawCursor == null ? null : decode(rawCursor, prefix);
        if (params.containsKey("cursor") && position == null) {
            return invalid("cursor", "INVALID_CURSOR");
        }
        int pageSize = limit;
        // 한 건을 더 읽어 추가 페이지가 있는지 확인한다. 응답에는 요청한 크기만큼만 담는다.
        return Flux.defer(() -> store.list(phase, name, spec, pageSize + 1, position)).collectList()
                .<ResponseEntity<?>>map(rows -> success(page(rows, prefix, pageSize)))
                .timeout(QUERY_TIMEOUT)
                .onErrorResume(this::queryError);
    }

    /** 등록 응답의 Location을 조회하면 목록과 공통인 공개 필드에 등록 시각과 정산·취소 완료 시각을 더해 반환한다. */
    @GetMapping("/auctions/{auctionId}")
    Mono<ResponseEntity<?>> detail(@PathVariable("auctionId") String rawId) {
        Long id = positiveId(rawId);
        if (id == null) {
            return invalid("auctionId", "INVALID_ID");
        }
        return Mono.defer(() -> store.find(id))
                .<ResponseEntity<?>>map(detail -> {
                    var fields = detailFields(detail.auction());
                    fields.put("itemSpec", detail.itemSpec());
                    return success(fields);
                })
                .defaultIfEmpty(withoutCache(AuctionHttp.problem(HttpStatus.NOT_FOUND, "AUCTION_NOT_FOUND",
                        "경매를 찾을 수 없습니다.", null, List.of())))
                .timeout(QUERY_TIMEOUT)
                .onErrorResume(this::queryError);
    }

    private static Page page(List<PublicListing> rows, String prefix, int limit) {
        var visible = rows.subList(0, Math.min(rows.size(), limit));
        String nextCursor = null;
        if (rows.size() > limit) {
            // 다음 페이지는 초과 조회한 행이 아니라 실제로 반환한 마지막 행의 다음 위치부터 읽는다.
            var last = visible.getLast().auction();
            nextCursor = encode(prefix, new Position(last.endsAt(), last.id()));
        }
        var items = visible.stream().map(listing -> {
            var fields = summary(listing.auction());
            fields.put("itemSpec", listing.itemSpec());
            return fields;
        }).toList();
        return new Page(items, nextCursor);
    }

    /** 공개 필드를 명시적으로 선택한다. BIGINT 식별자는 클라이언트 정밀도 손실을 막기 위해 문자열로 보낸다. */
    private static Map<String, Object> summary(Auction auction) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("auctionId", Long.toString(auction.id()));
        fields.put("itemId", Long.toString(auction.itemId()));
        fields.put("itemName", auction.itemName());
        fields.put("status", auction.status());
        fields.put("phase", auction.phase().name());
        fields.put("startingBidGold", auction.startingBidGold());
        fields.put("highestBidGold", auction.highestBidGold());
        fields.put("startsAt", auction.startsAt().toString());
        fields.put("endsAt", auction.endsAt().toString());
        return fields;
    }

    /** 공개 상세와 판매자 목록은 같은 필드와 직렬화 형식을 사용한다. */
    static Map<String, Object> detailFields(Auction auction) {
        var fields = summary(auction);
        fields.put("listedAt", auction.listedAt().toString());
        fields.put("finalizedAt", auction.finalizedAt() == null ? null : auction.finalizedAt().toString());
        return fields;
    }

    /** 앞뒤 공백을 제거하고, DB 이름 검색과 동일하게 영문 A–Z만 소문자로 바꾼다. */
    private static String normalizeName(String rawName) {
        var name = new StringBuilder(rawName.strip());
        for (int index = 0; index < name.length(); index++) {
            char letter = name.charAt(index);
            if (letter >= 'A' && letter <= 'Z') {
                name.setCharAt(index, Character.toLowerCase(letter));
            }
        }
        return name.toString();
    }

    /** 이름·단계로 만든 v1·v2 형식을 유지하고, 새 필터가 있으면 전체 조건을 해시해 v3을 발급한다. */
    private static String cursorPrefix(Phase phase, String name, AuctionItemSpecFilter spec) {
        if (spec.isActive()) {
            // 정규 배열의 순서와 null 자리를 고정해 같은 필터는 언제나 같은 v3 커서를 사용한다.
            var options = spec.options().stream().map(option -> List.of(option.code(), option.minimum())).toList();
            var conditions = Arrays.asList(phase.name(), name, spec.minEnhancement(), spec.maxEnhancement(),
                    spec.hasOptions(), options);
            return "3|" + sha256(JSON.writeValueAsString(conditions)) + "|";
        }
        if (name == null) {
            return "1|" + phase.name() + "|";
        }
        return "2|" + phase.name() + "|" + sha256(name) + "|";
    }

    private static String sha256(String value) {
        try {
            return CURSOR_ENCODER.encodeToString(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    /** 조회 조건과 정렬에 쓰는 마감 시각·숫자 ID로 커서를 만든다. */
    private static String encode(String prefix, Position position) {
        String payload = prefix + position.endsAt() + "|" + position.id();
        return CURSOR_ENCODER.encodeToString(payload.getBytes(StandardCharsets.UTF_8));
    }

    /** 현재 필터에 속한 정규 형식의 커서만 허용하고 PostgreSQL 정렬에 쓸 정밀도를 검사한다. */
    private static Position decode(String cursor, String prefix) {
        if (cursor.length() > 160) {
            return null;
        }
        try {
            String payload = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            if (!payload.startsWith(prefix)) {
                return null;
            }
            String[] positionFields = payload.substring(prefix.length()).split("\\|", -1);
            if (positionFields.length != 2) {
                return null;
            }
            Instant endsAt = Instant.parse(positionFields[0]);
            Long id = positiveId(positionFields[1]);
            if (id == null || endsAt.isBefore(MIN_TIMESTAMP) || !endsAt.isBefore(END_TIMESTAMP)
                    || endsAt.getNano() % 1000 != 0) {
                return null;
            }
            var position = new Position(endsAt, id);
            return encode(prefix, position).equals(cursor) ? position : null;
        } catch (IllegalArgumentException | DateTimeException exception) {
            return null;
        }
    }

    private static ResponseEntity<?> success(Object body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    private static ResponseEntity<?> withoutCache(ResponseEntity<?> response) {
        return ResponseEntity.status(response.getStatusCode()).headers(response.getHeaders())
                .cacheControl(CacheControl.noStore()).body(response.getBody());
    }

    private static Mono<ResponseEntity<?>> invalid(String field, String code) {
        return Mono.just(withoutCache(AuctionHttp.problem(HttpStatus.BAD_REQUEST, "AUCTION_QUERY_INVALID_REQUEST",
                "경매 조회 입력을 확인해 주세요.", null, List.of(fieldError(field, code)))));
    }

    /** 조회 시한 초과는 재시도 가능한 응답으로, 그 밖의 오류는 일반 서버 오류로 전달한다. */
    private Mono<ResponseEntity<?>> queryError(Throwable error) {
        if (error instanceof TimeoutException) {
            return Mono.just(withoutCache(AuctionHttp.problem(HttpStatus.SERVICE_UNAVAILABLE,
                    "AUCTION_QUERY_PROCESSING_TIMEOUT", "경매 조회 처리 제한 시간을 초과했습니다.", null, List.of())));
        }
        log.error("경매 조회에 실패했습니다.", error);
        return Mono.just(withoutCache(AuctionHttp.problem(HttpStatus.INTERNAL_SERVER_ERROR,
                "AUCTION_QUERY_FAILED", "경매를 조회할 수 없습니다.", null, List.of())));
    }

    private record Page(List<Map<String, Object>> items, String nextCursor) {
    }
}
