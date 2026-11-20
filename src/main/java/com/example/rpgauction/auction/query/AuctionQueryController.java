package com.example.rpgauction.auction.query;

import static com.example.rpgauction.web.AuctionHttp.fieldError;
import static com.example.rpgauction.web.AuctionHttp.positiveId;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeoutException;

import com.example.rpgauction.auction.query.AuctionQueryStore.Auction;
import com.example.rpgauction.auction.query.AuctionQueryStore.Phase;
import com.example.rpgauction.auction.query.AuctionQueryStore.Position;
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
import reactor.core.publisher.Mono;

@RestController
@RequiredArgsConstructor
class AuctionQueryController {

    private static final Logger log = LoggerFactory.getLogger(AuctionQueryController.class);
    private static final Set<String> PARAMETERS = Set.of("phase", "limit", "cursor");
    private static final Duration QUERY_TIMEOUT = Duration.ofSeconds(5);
    private static final int DEFAULT_LIMIT = 20;
    private static final int MAX_LIMIT = 100;

    // PostgreSQL의 유한한 시각 범위만 커서에 허용한다.
    private static final Instant MIN_TIMESTAMP = Instant.parse("-004713-11-24T00:00:00Z");
    private static final Instant END_TIMESTAMP = Instant.parse("+294277-01-01T00:00:00Z");

    private final AuctionQueryStore store;

    @GetMapping("/auctions")
    Mono<ResponseEntity<?>> list(@RequestParam MultiValueMap<String, String> params) {
        for (var param : params.entrySet()) {
            if (!PARAMETERS.contains(param.getKey())) {
                return invalid(param.getKey(), "UNKNOWN_PARAMETER");
            }
            if (param.getValue().size() != 1) {
                return invalid(param.getKey(), "DUPLICATE_PARAMETER");
            }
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

        String rawCursor = params.getFirst("cursor");
        Position position = rawCursor == null ? null : decode(rawCursor, phase);
        if (params.containsKey("cursor") && position == null) {
            return invalid("cursor", "INVALID_CURSOR");
        }
        int pageSize = limit;
        return store.list(phase, pageSize + 1, position).collectList()
                .<ResponseEntity<?>>map(rows -> success(page(rows, phase, pageSize)))
                .timeout(QUERY_TIMEOUT)
                .onErrorResume(this::queryError);
    }

    @GetMapping("/auctions/{auctionId}")
    Mono<ResponseEntity<?>> detail(@PathVariable("auctionId") String rawId) {
        Long id = positiveId(rawId);
        if (id == null) {
            return invalid("auctionId", "INVALID_ID");
        }
        return store.find(id)
                .<ResponseEntity<?>>map(auction -> {
                    var body = summary(auction);
                    body.put("listedAt", auction.listedAt().toString());
                    body.put("finalizedAt", auction.finalizedAt() == null ? null : auction.finalizedAt().toString());
                    return success(body);
                })
                .defaultIfEmpty(withoutCache(AuctionHttp.problem(HttpStatus.NOT_FOUND, "AUCTION_NOT_FOUND",
                        "경매를 찾을 수 없습니다.", null, List.of())))
                .timeout(QUERY_TIMEOUT)
                .onErrorResume(this::queryError);
    }

    private static Page page(List<Auction> rows, Phase phase, int limit) {
        var visible = rows.subList(0, Math.min(rows.size(), limit));
        String nextCursor = null;
        if (rows.size() > limit) {
            var last = visible.getLast();
            nextCursor = encode(phase, new Position(last.endsAt(), last.id()));
        }
        return new Page(visible.stream().map(AuctionQueryController::summary).toList(), nextCursor);
    }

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

    private static String encode(Phase phase, Position position) {
        String payload = "1|" + phase.name() + "|" + position.endsAt() + "|" + position.id();
        return Base64.getUrlEncoder().withoutPadding().encodeToString(payload.getBytes(StandardCharsets.UTF_8));
    }

    private static Position decode(String cursor, Phase phase) {
        if (cursor.length() > 160) {
            return null;
        }
        try {
            String payload = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            String[] parts = payload.split("\\|", -1);
            if (parts.length != 4 || !parts[0].equals("1") || !parts[1].equals(phase.name())) {
                return null;
            }
            Instant endsAt = Instant.parse(parts[2]);
            Long id = positiveId(parts[3]);
            if (id == null || endsAt.isBefore(MIN_TIMESTAMP) || !endsAt.isBefore(END_TIMESTAMP)
                    || endsAt.getNano() % 1000 != 0) {
                return null;
            }
            var position = new Position(endsAt, id);
            return encode(phase, position).equals(cursor) ? position : null;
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
