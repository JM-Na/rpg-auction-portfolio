package com.example.rpgauction.bidding;

import static com.example.rpgauction.web.AuctionHttp.authenticatedMemberId;
import static com.example.rpgauction.web.AuctionHttp.fieldError;
import static com.example.rpgauction.web.AuctionHttp.positiveId;
import static com.example.rpgauction.web.AuctionHttp.readUuid;

import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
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
import com.example.rpgauction.web.AuctionHttp;

/** 입찰 요청을 서비스로 전달하고 결과를 HTTP 계약에 맞춰 반환한다. */
@RestController
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
class BidController {

    private final BidService service;

    /** 인증 회원과 경매 경로, JSON 본문을 확인해 입찰 결과를 HTTP 응답으로 변환한다. */
    @PostMapping(path = "/auctions/{auctionId}/bids", consumes = MediaType.APPLICATION_JSON_VALUE)
    Mono<ResponseEntity<?>> placeBid(@PathVariable("auctionId") String auctionId,
            @RequestBody(required = false) Mono<JsonNode> body, ServerWebExchange exchange) {
        // 서버 principal로 입찰자를 식별한다. 유효한 요청 UUID를 다른 필드 오류와 함께 돌려주기 위해 본문을 직접 검사한다.
        return authenticatedMemberId(exchange)
                .flatMap(memberId -> body
                        .map(json -> validate(auctionId, json))
                        .defaultIfEmpty(Input.malformed())
                        .onErrorReturn(ServerWebInputException.class, Input.malformed())
                        .flatMap(input -> submit(memberId, input)))
                .switchIfEmpty(Mono.fromSupplier(() -> ResponseEntity.status(HttpStatus.UNAUTHORIZED).build()));
    }

    /** 검증 오류는 즉시 반환하고, 유효한 요청은 서비스로 전달해 성공 또는 실패 응답을 만든다. */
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

    /** 경매 ID, 요청 UUID, 정수 Gold를 각각 검사하고 클라이언트가 고칠 필드를 모은다. */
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
        // gold는 필드 검증에 실패하면 서비스로 전달되지 않는 임시값이다.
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

    /** 입찰 결과 코드를 계약에 정한 HTTP 상태로 매핑해 Problem Details를 만든다. */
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
        return AuctionHttp.problem(status, code.name(), detail(code), requestId, errors);
    }

    /** 오류 코드에 대응하는 클라이언트용 설명을 반환한다. */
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

    /** 검증한 값과 발견한 필드 오류를 함께 전달한다. */
    private record Input(Long auctionId, UUID requestId, long amount, List<Map<String, String>> errors) {
        /** 필드를 특정할 수 없는 잘못된 JSON을 표현한다. */
        static Input malformed() {
            return new Input(null, null, 0, List.of(Map.of("code", "MALFORMED_JSON")));
        }
    }

    /** BIGINT ID를 문자열로 담는 승인된 입찰의 성공 응답이다. */
    private record BidResponse(String bidId, String auctionId, UUID requestId, long amount, Instant acceptedAt) {
    }
}
