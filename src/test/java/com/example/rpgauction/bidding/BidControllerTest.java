package com.example.rpgauction.bidding;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.security.Principal;
import java.time.Instant;
import java.util.UUID;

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

import com.example.rpgauction.bidding.BidResult.Accepted;
import com.example.rpgauction.bidding.BidResult.Code;
import com.example.rpgauction.bidding.BidResult.Failure;

class BidControllerTest {

    private static final UUID REQUEST = UUID.fromString("97ea9d15-431a-490c-bb16-80528e2e08fe");
    private static final String PATH = "/auctions/72/bids";
    private static final String VALID_BODY = "{\"requestId\":\"" + REQUEST + "\",\"amount\":500}";

    private final BidService service = mock(BidService.class);
    private final WebTestClient client = authenticatedClient(new BidController(service), 42);

    /** 입찰 성공 응답에서 BIGINT 정밀도, UTC 승인 시각과 Location을 확인한다. */
    @Test
    void returnsCreatedWithStringIdsUtcTimeAndLocation() {
        long bidId = 9_007_199_254_740_993L;
        when(service.placeBid(42, 72, REQUEST, 500))
                .thenReturn(Mono.just(new Accepted(bidId, 72, REQUEST, 500,
                        Instant.parse("2026-11-19T01:30:00.123456Z"))));

        post(VALID_BODY).expectStatus().isCreated()
                .expectHeader().valueEquals(HttpHeaders.LOCATION, PATH + "/" + bidId)
                .expectHeader().contentTypeCompatibleWith(MediaType.APPLICATION_JSON)
                .expectBody()
                .json("""
                        {
                          "bidId": "9007199254740993",
                          "auctionId": "72",
                          "requestId": "97ea9d15-431a-490c-bb16-80528e2e08fe",
                          "amount": 500,
                          "acceptedAt": "2026-11-19T01:30:00.123456Z"
                        }
                        """, JsonCompareMode.STRICT);
    }

    /** 입찰 사유별 상태와 Problem Details, 503의 Retry-After를 검증한다. */
    @ParameterizedTest
    @CsvSource({
            "BID_AUCTION_NOT_FOUND, 404",
            "BID_REQUEST_CONFLICT, 409",
            "BID_INSUFFICIENT_GOLD, 409",
            "BID_BELOW_STARTING_PRICE, 409",
            "BID_NOT_ABOVE_CURRENT_PRICE, 409",
            "BID_AUCTION_NOT_STARTED, 409",
            "BID_AUCTION_ENDED, 409",
            "BID_AUCTION_CANCELLED, 409",
            "BID_ALREADY_HIGHEST, 409",
            "BID_SELLER_NOT_ALLOWED, 403",
            "BID_LOCK_TIMEOUT, 503",
            "BID_RETRY_EXHAUSTED, 503",
            "BID_PROCESSING_TIMEOUT, 503"
    })
    void mapsEachServiceFailureToProblemDetails(Code code, int status) {
        when(service.placeBid(42, 72, REQUEST, 500)).thenReturn(Mono.just(new Failure(code)));
        boolean retryable = status == 503;
        var response = post(VALID_BODY);
        if (retryable) {
            response.expectHeader().valueEquals(HttpHeaders.RETRY_AFTER, "1");
        } else {
            response.expectHeader().doesNotExist(HttpHeaders.RETRY_AFTER);
        }
        assertProblem(response.expectHeader().doesNotExist(HttpHeaders.LOCATION), status, code, retryable)
                .jsonPath("$.requestId").isEqualTo(REQUEST.toString())
                .jsonPath("$.errors").doesNotHaveJsonPath();
    }

    /** 숫자 형식과 범위 오류를 거절하면서 올바른 요청 UUID를 보존하는지 확인한다. */
    @ParameterizedTest
    @CsvSource(textBlock = """
            0, OUT_OF_RANGE
            1000000001, OUT_OF_RANGE
            9223372036854775808, OUT_OF_RANGE
            500.0, INVALID_INTEGER
            "500", INVALID_INTEGER
            null, INVALID_INTEGER
            """, quoteCharacter = '\'')
    void amountErrorsPreserveAValidRequestId(String amount, String code) {
        var response = post("{\"requestId\":\"" + REQUEST + "\",\"amount\":" + amount + "}");
        assertProblem(response, 400, Code.BID_INVALID_REQUEST, false)
                .jsonPath("$.requestId").isEqualTo(REQUEST.toString())
                .jsonPath("$.errors[0].field").isEqualTo("amount")
                .jsonPath("$.errors[0].code").isEqualTo(code);
        verifyNoInteractions(service);
    }

    /** Gold 최솟값과 최댓값을 서비스에 그대로 전달하는지 검사한다. */
    @ParameterizedTest
    @ValueSource(longs = {1, 1_000_000_000L})
    void acceptsAmountAtEachBoundary(long amount) {
        when(service.placeBid(42, 72, REQUEST, amount))
                .thenReturn(Mono.just(new Accepted(481, 72, REQUEST, amount, Instant.EPOCH)));
        post("{\"requestId\":\"" + REQUEST + "\",\"amount\":" + amount + "}")
                .expectStatus().isCreated();
    }

    /** 잘못된 UUID와 축약 UUID가 오류 응답에서 생략되는지 검사한다. */
    @ParameterizedTest
    @CsvSource({"'not-a-uuid'", "'1-1-1-1-1'"})
    void invalidUuidIsNotEchoed(String uuid) {
        var response = post("{\"requestId\":\"" + uuid + "\",\"amount\":500}");
        assertProblem(response, 400, Code.BID_INVALID_REQUEST, false)
                .jsonPath("$.requestId").doesNotHaveJsonPath()
                .jsonPath("$.errors[0].field").isEqualTo("requestId")
                .jsonPath("$.errors[0].code").isEqualTo("INVALID_UUID");
        verifyNoInteractions(service);
    }

    /** 읽을 수 없는 JSON이 필드명 없는 MALFORMED_JSON 응답으로 변환되는지 확인한다. */
    @ParameterizedTest
    @ValueSource(strings = {"", "{\"amount\":", "[]", "null", "{} {}"})
    void malformedJsonReturnsAFieldlessError(String json) {
        assertProblem(post(json), 400, Code.BID_INVALID_REQUEST, false)
                .jsonPath("$.requestId").doesNotHaveJsonPath()
                .jsonPath("$.errors[0].field").doesNotHaveJsonPath()
                .jsonPath("$.errors[0].code").isEqualTo("MALFORMED_JSON");
        verifyNoInteractions(service);
    }

    /** 경매 경로가 유효하지 않아도 본문의 유효한 UUID를 포함해 400을 반환하는지 확인한다. */
    @Test
    void invalidAuctionPathKeepsTheValidRequestIdWithoutCallingTheService() {
        var response = client.post().uri("/auctions/not-an-id/bids")
                .contentType(MediaType.APPLICATION_JSON).bodyValue(VALID_BODY).exchange();
        assertProblem(response, 400, Code.BID_INVALID_REQUEST, false)
                .jsonPath("$.requestId").isEqualTo(REQUEST.toString())
                .jsonPath("$.errors[0].field").isEqualTo("auctionId")
                .jsonPath("$.errors[0].code").isEqualTo("INVALID_ID");
        verifyNoInteractions(service);
    }

    /** 클라이언트가 회원 ID를 보내도 서버 인증을 대체할 수 없는지 확인한다. */
    @Test
    void requestDataCannotAuthenticateTheBidder() {
        var anonymous = WebTestClient.bindToController(new BidController(service)).build();
        anonymous.post().uri(PATH).contentType(MediaType.APPLICATION_JSON)
                .header("X-Member-Id", "42")
                .bodyValue(VALID_BODY.replace("}", ",\"memberId\":42}"))
                .exchange().expectStatus().isUnauthorized();
        verifyNoInteractions(service);
    }

    /** 입찰 엔드포인트에 원시 JSON 요청을 보낸다. */
    private WebTestClient.ResponseSpec post(String json) {
        return client.post().uri(PATH).contentType(MediaType.APPLICATION_JSON).bodyValue(json).exchange();
    }

    /** 공통 입찰 오류 필드와 재시도 가능 여부를 검증한다. */
    private static WebTestClient.BodyContentSpec assertProblem(WebTestClient.ResponseSpec response,
            int status, Code code, boolean retryable) {
        return response.expectStatus().isEqualTo(status)
                .expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .expectBody()
                .jsonPath("$.title").isEqualTo(HttpStatus.valueOf(status).getReasonPhrase())
                .jsonPath("$.status").isEqualTo(status)
                .jsonPath("$.code").isEqualTo(code.name())
                .jsonPath("$.detail").isNotEmpty()
                .jsonPath("$.retryable").isEqualTo(retryable);
    }

    /** 테스트 입찰자의 서버 principal을 제공하는 클라이언트를 만든다. */
    static WebTestClient authenticatedClient(BidController controller, long memberId) {
        Principal principal = () -> Long.toString(memberId);
        return WebTestClient.bindToController(controller)
                .webFilter((exchange, chain) -> chain.filter(new ServerWebExchangeDecorator(exchange) {
                    /** 인증된 테스트 입찰자의 principal을 반환한다. */
                    @Override
                    @SuppressWarnings("unchecked")
                    public <T extends Principal> Mono<T> getPrincipal() {
                        return Mono.just((T) principal);
                    }
                }))
                .build();
    }
}
