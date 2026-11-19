package com.example.rpgauction.auction;

import static com.example.rpgauction.web.AuctionHttp.authenticatedMemberId;
import static com.example.rpgauction.web.AuctionHttp.fieldError;
import static com.example.rpgauction.web.AuctionHttp.positiveId;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import com.example.rpgauction.auction.CancellationResult.Cancelled;
import com.example.rpgauction.auction.CancellationResult.Code;
import com.example.rpgauction.auction.CancellationResult.Failure;
import com.example.rpgauction.web.AuctionHttp;

/** 경매 취소 결과를 최초 성공과 중복 요청에 공통인 HTTP 응답으로 반환한다. */
@RestController
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
class AuctionCancellationController {

    private final AuctionCancellationService service;

    /** 인증 정보를 확인하고 경로의 경매 ID로 취소한다. 요청 본문은 계약에 없다. */
    @PostMapping("/auctions/{auctionId}/cancel")
    Mono<ResponseEntity<?>> cancel(@PathVariable("auctionId") String auctionId, ServerWebExchange exchange) {
        return authenticatedMemberId(exchange)
                .flatMap(memberId -> submit(memberId, auctionId))
                .switchIfEmpty(Mono.fromSupplier(() -> ResponseEntity.status(HttpStatus.UNAUTHORIZED).build()));
    }

    /** 경매 ID를 검사하고 DB에 저장된 최초 취소 시각을 응답에 담는다. */
    private Mono<ResponseEntity<?>> submit(long memberId, String rawAuctionId) {
        Long auctionId = positiveId(rawAuctionId);
        if (auctionId == null) {
            return Mono.just(problem(Code.AUCTION_CANCEL_INVALID_REQUEST));
        }
        return service.cancel(memberId, auctionId)
                .map(result -> switch (result) {
                    case Cancelled cancelled -> ResponseEntity.ok(new CancellationResponse(
                            Long.toString(cancelled.auctionId()), "CANCELLED", cancelled.cancelledAt()));
                    case Failure failure -> problem(failure.code());
                });
    }

    /** 취소 사유를 HTTP 상태에 대응시키고 공통 Problem Details 형식을 적용한다. */
    private static ResponseEntity<ProblemDetail> problem(Code code) {
        var status = switch (code) {
            case AUCTION_CANCEL_INVALID_REQUEST -> HttpStatus.BAD_REQUEST;
            case AUCTION_NOT_FOUND -> HttpStatus.NOT_FOUND;
            case AUCTION_CANCEL_FORBIDDEN -> HttpStatus.FORBIDDEN;
            case AUCTION_CANCEL_ALREADY_CLOSED, AUCTION_CANCEL_WINDOW_EXPIRED -> HttpStatus.CONFLICT;
            case AUCTION_CANCEL_LOCK_TIMEOUT, AUCTION_CANCEL_PROCESSING_TIMEOUT,
                 AUCTION_CANCEL_DEADLOCK -> HttpStatus.SERVICE_UNAVAILABLE;
        };
        var detail = switch (code) {
            case AUCTION_CANCEL_INVALID_REQUEST -> "경매 ID를 확인해 주세요.";
            case AUCTION_NOT_FOUND -> "경매를 찾을 수 없습니다.";
            case AUCTION_CANCEL_FORBIDDEN -> "판매자만 경매를 취소할 수 있습니다.";
            case AUCTION_CANCEL_ALREADY_CLOSED -> "이미 마감된 경매입니다.";
            case AUCTION_CANCEL_WINDOW_EXPIRED -> "경매 등록 취소 유예 시간이 끝났습니다.";
            case AUCTION_CANCEL_LOCK_TIMEOUT -> "경매 취소에 필요한 락을 기다리는 시간이 초과되었습니다.";
            case AUCTION_CANCEL_PROCESSING_TIMEOUT -> "경매 취소 처리 제한 시간을 초과했습니다.";
            case AUCTION_CANCEL_DEADLOCK -> "동시 요청이 서로 기다려 경매를 취소할 수 없었습니다.";
        };
        // 요청 UUID를 사용하지 않는 취소의 오류에는 requestId가 포함되지 않는다.
        List<Map<String, String>> errors = status == HttpStatus.BAD_REQUEST
                ? List.of(fieldError("auctionId", "INVALID_ID")) : List.of();
        return AuctionHttp.problem(status, code.name(), detail, null, errors);
    }

    /** 최초 취소 시각을 유지하고 BIGINT 경매 ID는 문자열로 반환한다. */
    private record CancellationResponse(String auctionId, String status, Instant cancelledAt) {
    }
}
