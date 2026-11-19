package com.example.rpgauction.bidding;

import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.ServerWebInputException;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;

import com.example.rpgauction.bidding.BidResult.Accepted;
import com.example.rpgauction.bidding.BidResult.Code;
import com.example.rpgauction.bidding.BidResult.Failure;

@RestController
class BidController {

    private final BidService service;

    BidController(BidService service) {
        this.service = service;
    }

    @PostMapping(path = "/auctions/{auctionId}/bids", consumes = MediaType.APPLICATION_JSON_VALUE)
    Mono<ResponseEntity<?>> placeBid(@PathVariable("auctionId") String auctionId,
            @RequestBody(required = false) Mono<JsonNode> body, ServerWebExchange exchange) {
        // Authentication supplies a principal whose name is the internal member ID.
        return exchange.getPrincipal()
                .flatMap(principal -> Mono.justOrEmpty(positiveId(principal.getName())))
                .flatMap(memberId -> body
                        .map(json -> validate(auctionId, json))
                        .defaultIfEmpty(Input.malformed())
                        .onErrorReturn(ServerWebInputException.class, Input.malformed())
                        .flatMap(input -> submit(memberId, input)))
                .switchIfEmpty(Mono.fromSupplier(() -> ResponseEntity.status(HttpStatus.UNAUTHORIZED).build()));
    }

    private Mono<ResponseEntity<?>> submit(long memberId, Input input) {
        if (!input.errors().isEmpty()) {
            return Mono.just(problem(Code.BID_INVALID_REQUEST, input.requestId(), input.errors()));
        }
        return service.placeBid(memberId, input.auctionId(), input.requestId(), input.amount())
                .map(result -> switch (result) {
                    case Accepted bid -> ResponseEntity.created(URI.create(
                                    "/auctions/" + bid.auctionId() + "/bids/" + bid.bidId()))
                            .body(new BidResponse(Long.toString(bid.bidId()), Long.toString(bid.auctionId()),
                                    bid.requestId(), bid.amount(), bid.acceptedAt()));
                    case Failure failure -> problem(failure.code(), input.requestId(), List.of());
                });
    }

    private static Input validate(String rawAuctionId, JsonNode json) {
        if (!json.isObject()) {
            return Input.malformed();
        }
        var errors = new ArrayList<Map<String, String>>();
        Long auctionId = positiveId(rawAuctionId);
        if (auctionId == null) {
            errors.add(fieldError("auctionId", "INVALID_ID"));
        }
        UUID requestId = readUuid(json.path("requestId"));
        if (requestId == null) {
            errors.add(fieldError("requestId", "INVALID_UUID"));
        }
        JsonNode amount = json.path("amount");
        long gold = 0;
        if (!amount.isIntegralNumber()) {
            errors.add(fieldError("amount", "INVALID_INTEGER"));
        } else if (!amount.canConvertToLong()) {
            errors.add(fieldError("amount", "OUT_OF_RANGE"));
        } else {
            gold = amount.longValue();
            if (gold < 1 || gold > BidService.MAX_BID) {
                errors.add(fieldError("amount", "OUT_OF_RANGE"));
            }
        }
        return new Input(auctionId, requestId, gold, errors);
    }

    private static Long positiveId(String text) {
        try {
            long id = Long.parseLong(text);
            return id > 0 ? id : null;
        } catch (NumberFormatException exception) {
            return null;
        }
    }

    private static UUID readUuid(JsonNode node) {
        if (!node.isString()) {
            return null;
        }
        String text = node.stringValue();
        try {
            UUID id = UUID.fromString(text);
            return id.toString().equalsIgnoreCase(text) ? id : null;
        } catch (IllegalArgumentException exception) {
            return null;
        }
    }

    private static Map<String, String> fieldError(String field, String code) {
        return Map.of("field", field, "code", code);
    }

    private static ResponseEntity<ProblemDetail> problem(Code code, UUID requestId, List<Map<String, String>> errors) {
        var status = switch (code) {
            case BID_INVALID_REQUEST -> HttpStatus.BAD_REQUEST;
            case BID_AUCTION_NOT_FOUND -> HttpStatus.NOT_FOUND;
            case BID_SELLER_NOT_ALLOWED -> HttpStatus.FORBIDDEN;
            case BID_LOCK_TIMEOUT, BID_RETRY_EXHAUSTED, BID_PROCESSING_TIMEOUT -> HttpStatus.SERVICE_UNAVAILABLE;
            case BID_REQUEST_CONFLICT, BID_INSUFFICIENT_GOLD, BID_BELOW_STARTING_PRICE,
                 BID_NOT_ABOVE_CURRENT_PRICE, BID_AUCTION_NOT_STARTED, BID_AUCTION_ENDED,
                 BID_AUCTION_CANCELLED, BID_ALREADY_HIGHEST -> HttpStatus.CONFLICT;
        };
        boolean retryable = status == HttpStatus.SERVICE_UNAVAILABLE;
        var body = ProblemDetail.forStatusAndDetail(status, detail(code));
        body.setProperty("code", code.name());
        body.setProperty("retryable", retryable);
        if (requestId != null) {
            body.setProperty("requestId", requestId);
        }
        if (status == HttpStatus.BAD_REQUEST) {
            body.setProperty("errors", errors);
        }
        var response = ResponseEntity.status(status).contentType(MediaType.APPLICATION_PROBLEM_JSON);
        if (retryable) {
            response.header(HttpHeaders.RETRY_AFTER, "1");
        }
        return response.body(body);
    }

    private static String detail(Code code) {
        return switch (code) {
            case BID_INVALID_REQUEST -> "입찰 요청의 입력값을 확인해 주세요.";
            case BID_AUCTION_NOT_FOUND -> "경매를 찾을 수 없습니다.";
            case BID_REQUEST_CONFLICT -> "같은 요청 ID로 다른 입찰 금액이 이미 제출되었습니다.";
            case BID_INSUFFICIENT_GOLD -> "가용 Gold가 부족합니다.";
            case BID_BELOW_STARTING_PRICE -> "입찰 금액이 시작가보다 낮습니다.";
            case BID_NOT_ABOVE_CURRENT_PRICE -> "입찰 금액은 현재 최고가를 초과해야 합니다.";
            case BID_AUCTION_NOT_STARTED -> "경매 입찰이 아직 시작되지 않았습니다.";
            case BID_AUCTION_ENDED -> "이미 종료된 경매입니다.";
            case BID_AUCTION_CANCELLED -> "취소된 경매입니다.";
            case BID_ALREADY_HIGHEST -> "현재 최고 입찰자는 입찰가를 증액할 수 없습니다.";
            case BID_SELLER_NOT_ALLOWED -> "판매자는 자신의 경매에 입찰할 수 없습니다.";
            case BID_LOCK_TIMEOUT -> "다른 요청이 처리 중입니다. 같은 요청 ID와 입찰 금액으로 잠시 후 다시 시도해 주세요.";
            case BID_RETRY_EXHAUSTED -> "동시 요청을 처리하지 못했습니다. 같은 요청 ID와 입찰 금액으로 잠시 후 다시 시도해 주세요.";
            case BID_PROCESSING_TIMEOUT -> "처리 제한 시간을 초과했습니다. 같은 요청 ID와 입찰 금액으로 잠시 후 다시 시도해 주세요.";
        };
    }

    private record Input(Long auctionId, UUID requestId, long amount, List<Map<String, String>> errors) {
        static Input malformed() {
            return new Input(null, null, 0, List.of(Map.of("code", "MALFORMED_JSON")));
        }
    }

    private record BidResponse(String bidId, String auctionId, UUID requestId, long amount, Instant acceptedAt) {
    }
}
