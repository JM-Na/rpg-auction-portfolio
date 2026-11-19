package com.example.rpgauction.auction;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.security.Principal;
import java.time.Instant;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.server.ServerWebExchangeDecorator;
import reactor.core.publisher.Mono;

import com.example.rpgauction.auction.CancellationResult.Cancelled;
import com.example.rpgauction.auction.CancellationResult.Code;
import com.example.rpgauction.auction.CancellationResult.Failure;

class AuctionCancellationControllerTest {

    private static final long AUCTION_ID = 9_007_199_254_740_993L;
    private final AuctionCancellationService service = mock(AuctionCancellationService.class);
    private final WebTestClient client = authenticatedClient(new AuctionCancellationController(service), 42);

    /** 본문 없는 요청에 200과 정밀도가 유지된 경매 ID 및 UTC 시각이 반환되는지 확인한다. */
    @Test
    void returnsOkWithStringIdAndOriginalCancellationTime() {
        when(service.cancel(42, AUCTION_ID)).thenReturn(Mono.just(
                new Cancelled(AUCTION_ID, Instant.parse("2026-11-19T10:03:00.123456Z"))));

        post(Long.toString(AUCTION_ID)).expectStatus().isOk()
                .expectHeader().contentTypeCompatibleWith(MediaType.APPLICATION_JSON)
                .expectHeader().doesNotExist(HttpHeaders.LOCATION)
                .expectHeader().doesNotExist(HttpHeaders.RETRY_AFTER)
                .expectBody().json("""
                        {
                          "auctionId": "9007199254740993",
                          "status": "CANCELLED",
                          "cancelledAt": "2026-11-19T10:03:00.123456Z"
                        }
                        """, JsonCompareMode.STRICT);
    }

    /** 정상 거절 및 세 가지 503 사유를 HTTP 상태와 오류 필드로 매핑하는지 확인한다. */
    @ParameterizedTest
    @CsvSource({
            "AUCTION_NOT_FOUND, 404",
            "AUCTION_CANCEL_FORBIDDEN, 403",
            "AUCTION_CANCEL_ALREADY_CLOSED, 409",
            "AUCTION_CANCEL_WINDOW_EXPIRED, 409",
            "AUCTION_CANCEL_LOCK_TIMEOUT, 503",
            "AUCTION_CANCEL_PROCESSING_TIMEOUT, 503",
            "AUCTION_CANCEL_DEADLOCK, 503"
    })
    void mapsEachFailureToTheAgreedProblemDetails(Code code, int status) {
        when(service.cancel(42, AUCTION_ID)).thenReturn(Mono.just(new Failure(code)));
        var response = post(Long.toString(AUCTION_ID));
        if (status == 503) {
            response.expectHeader().valueEquals(HttpHeaders.RETRY_AFTER, "1");
        } else {
            response.expectHeader().doesNotExist(HttpHeaders.RETRY_AFTER);
        }
        assertProblem(response, status, code).jsonPath("$.errors").doesNotHaveJsonPath();
    }

    /** 잘못된 양의 BIGINT 경로 값은 취소 서비스 호출 전에 400으로 거절한다. */
    @ParameterizedTest
    @ValueSource(strings = {"not-an-id", "0", "-1", "9223372036854775808"})
    void rejectsInvalidAuctionIdWithoutCallingService(String auctionId) {
        assertProblem(post(auctionId).expectHeader().doesNotExist(HttpHeaders.RETRY_AFTER),
                400, Code.AUCTION_CANCEL_INVALID_REQUEST)
                .jsonPath("$.errors[0].field").isEqualTo("auctionId")
                .jsonPath("$.errors[0].code").isEqualTo("INVALID_ID");
        verifyNoInteractions(service);
    }

    /** 요청 헤더의 회원 ID를 인증으로 사용하지 않는지 확인한다. */
    @Test
    void returnsUnauthorizedWithoutTrustedPrincipal() {
        var anonymous = WebTestClient.bindToController(new AuctionCancellationController(service)).build();
        anonymous.post().uri("/auctions/{auctionId}/cancel", AUCTION_ID)
                .header("X-Member-Id", "42")
                .exchange().expectStatus().isUnauthorized().expectBody().isEmpty();
        verifyNoInteractions(service);
    }

    /** 본문 없이 지정한 경매의 취소를 요청한다. */
    private WebTestClient.ResponseSpec post(String auctionId) {
        return client.post().uri("/auctions/{auctionId}/cancel", auctionId).exchange();
    }

    /** 취소 오류의 공통 필드와 요청 UUID가 생략되는 규칙을 검증한다. */
    static WebTestClient.BodyContentSpec assertProblem(WebTestClient.ResponseSpec response, int status, Code code) {
        return response.expectStatus().isEqualTo(status)
                .expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .expectBody()
                .jsonPath("$.title").isEqualTo(HttpStatus.valueOf(status).getReasonPhrase())
                .jsonPath("$.status").isEqualTo(status)
                .jsonPath("$.code").isEqualTo(code.name())
                .jsonPath("$.detail").isNotEmpty()
                .jsonPath("$.retryable").isEqualTo(status == 503)
                .jsonPath("$.requestId").doesNotHaveJsonPath();
    }

    /** 서버가 제공한 회원 principal을 테스트 요청에 주입한다. */
    static WebTestClient authenticatedClient(AuctionCancellationController controller, long memberId) {
        Principal principal = () -> Long.toString(memberId);
        return WebTestClient.bindToController(controller)
                .webFilter((exchange, chain) -> chain.filter(new ServerWebExchangeDecorator(exchange) {
                    /** 인증된 테스트 회원의 principal을 반환한다. */
                    @Override
                    @SuppressWarnings("unchecked")
                    public <T extends Principal> Mono<T> getPrincipal() {
                        return Mono.just((T) principal);
                    }
                }))
                .build();
    }
}
