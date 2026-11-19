package com.example.rpgauction.auction;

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
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.ServerWebInputException;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;

import com.example.rpgauction.auction.RegistrationResult.Code;
import com.example.rpgauction.auction.RegistrationResult.Failure;
import com.example.rpgauction.auction.RegistrationResult.Registered;
import com.example.rpgauction.web.AuctionHttp;

/** 경매 등록 요청을 서비스로 전달하고 결과를 HTTP 계약에 맞춰 반환한다. */
@RestController
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
class AuctionRegistrationController {

    private final AuctionRegistrationService service;

    /** 인증된 판매자를 식별하고 JSON 본문을 검사해 등록 요청을 처리한다. */
    @PostMapping(path = "/auctions", consumes = MediaType.APPLICATION_JSON_VALUE)
    Mono<ResponseEntity<?>> register(@RequestBody(required = false) Mono<JsonNode> body, ServerWebExchange exchange) {
        // 판매자는 인증 principal에서 식별한다. 본문을 직접 검사해 필드 오류와 유효한 요청 UUID를 함께 반환한다.
        return authenticatedMemberId(exchange)
                .flatMap(sellerId -> body.map(AuctionRegistrationController::validate)
                        .defaultIfEmpty(Input.malformed())
                        .onErrorReturn(ServerWebInputException.class, Input.malformed())
                        .flatMap(input -> submit(sellerId, input)))
                .switchIfEmpty(Mono.fromSupplier(() -> ResponseEntity.status(HttpStatus.UNAUTHORIZED).build()));
    }

    /** 검증 오류를 반환하거나 등록 결과를 201 및 Location으로 변환한다. */
    private Mono<ResponseEntity<?>> submit(long sellerId, Input input) {
        if (!input.errors().isEmpty()) {
            return Mono.just(problem(Code.AUCTION_INVALID_REQUEST, input.requestId(), input.errors()));
        }
        return service.register(sellerId, input.itemId(), input.startingBidGold(), input.durationHours(), input.requestId())
                // 최초 응답과 재생 응답 모두 등록 당시의 OPEN을 사용한다. BIGINT ID는 정밀도 보존을 위해 문자열로 보낸다.
                .map(result -> switch (result) {
                    case Registered auction -> ResponseEntity.created(URI.create("/auctions/" + auction.auctionId()))
                            .body(new RegistrationResponse(Long.toString(auction.auctionId()),
                                    Long.toString(auction.itemId()), auction.requestId(), auction.startingBidGold(),
                                    "OPEN", auction.listedAt(), auction.startsAt(), auction.endsAt()));
                    case Failure failure -> problem(failure.code(), input.requestId(), List.of());
                });
    }

    /** 요청 필드를 검사하고 유효한 키와 필드별 오류를 함께 수집한다. */
    private static Input validate(JsonNode json) {
        if (!json.isObject()) {
            return Input.malformed();
        }
        var errors = new ArrayList<Map<String, String>>();
        JsonNode item = json.path("itemId");
        Long itemId = item.isString() ? positiveId(item.stringValue()) : null;
        if (itemId == null) {
            errors.add(fieldError("itemId", "INVALID_ID"));
        }
        UUID requestId = readUuid(json.path("requestId"));
        if (requestId == null) {
            errors.add(fieldError("requestId", "INVALID_UUID"));
        }
        JsonNode gold = json.path("startingBidGold");
        // startingBid와 hours의 초기값은 파싱 실패 시의 임시값이다. 오류가 있으면 submit에서 DB 호출을 건너뛴다.
        long startingBid = 0;
        if (!gold.isIntegralNumber()) {
            errors.add(fieldError("startingBidGold", "INVALID_INTEGER"));
        } else if (gold.canConvertToLong()) {
            startingBid = gold.longValue();
            if (startingBid < 1 || startingBid > AuctionRegistrationService.MAX_STARTING_BID) {
                errors.add(fieldError("startingBidGold", "OUT_OF_RANGE"));
            }
        } else {
            errors.add(fieldError("startingBidGold", "OUT_OF_RANGE"));
        }
        JsonNode duration = json.path("durationHours");
        int hours = 0;
        // 변환 범위를 먼저 확인해 큰 정수가 잘려 12나 24로 해석되는 일을 방지한다.
        if (!duration.isIntegralNumber()) {
            errors.add(fieldError("durationHours", "INVALID_INTEGER"));
        } else {
            if (duration.canConvertToInt()) {
                hours = duration.intValue();
            }
            if (!AuctionRegistrationService.isSupportedDuration(hours)) {
                errors.add(fieldError("durationHours", "UNSUPPORTED_DURATION"));
            }
        }
        return new Input(itemId, requestId, startingBid, hours, errors);
    }

    /** 등록 사유 코드를 계약에 정한 HTTP 상태와 Problem Details로 변환한다. */
    private static ResponseEntity<ProblemDetail> problem(Code code, UUID requestId, List<Map<String, String>> errors) {
        var status = switch (code) {
            case AUCTION_INVALID_REQUEST -> HttpStatus.BAD_REQUEST;
            case AUCTION_ITEM_NOT_FOUND -> HttpStatus.NOT_FOUND;
            case AUCTION_ITEM_ALREADY_LISTED, AUCTION_REQUEST_CONFLICT -> HttpStatus.CONFLICT;
            case AUCTION_REGISTRATION_LOCK_TIMEOUT, AUCTION_REGISTRATION_PROCESSING_TIMEOUT,
                 AUCTION_REGISTRATION_DEADLOCK -> HttpStatus.SERVICE_UNAVAILABLE;
        };
        var detail = switch (code) {
            case AUCTION_INVALID_REQUEST -> "경매 등록 요청의 입력값을 확인해 주세요.";
            case AUCTION_ITEM_NOT_FOUND -> "등록할 아이템을 찾을 수 없습니다.";
            case AUCTION_ITEM_ALREADY_LISTED -> "이미 경매에 등록된 아이템입니다.";
            case AUCTION_REQUEST_CONFLICT -> "같은 요청 ID로 다른 내용의 경매가 이미 등록되었습니다.";
            case AUCTION_REGISTRATION_LOCK_TIMEOUT -> "아이템 등록에 필요한 락을 기다리는 시간이 초과되었습니다.";
            case AUCTION_REGISTRATION_PROCESSING_TIMEOUT -> "경매 등록 처리 제한 시간을 초과했습니다.";
            case AUCTION_REGISTRATION_DEADLOCK -> "동시 요청이 서로 기다려 경매를 등록할 수 없었습니다.";
        };
        return AuctionHttp.problem(status, code.name(), detail, requestId, errors);
    }

    /** 등록 입력값과 해당 입력에서 찾은 오류를 묶는다. */
    private record Input(Long itemId, UUID requestId, long startingBidGold, int durationHours,
            List<Map<String, String>> errors) {
        /** 본문이 비었거나 JSON 객체로 읽을 수 없는 입력을 표현한다. */
        static Input malformed() {
            return new Input(null, null, 0, 0, List.of(Map.of("code", "MALFORMED_JSON")));
        }
    }

    /** 최초 등록과 성공 재생에 공통으로 사용하는 응답 본문이다. */
    private record RegistrationResponse(String auctionId, String itemId, UUID requestId, long startingBidGold,
            String status, Instant listedAt, Instant startsAt, Instant endsAt) {
    }
}
