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

    @ParameterizedTest
    @ValueSource(longs = {1, 1_000_000_000L})
    void acceptsAmountAtEachBoundary(long amount) {
        when(service.placeBid(42, 72, REQUEST, amount))
                .thenReturn(Mono.just(new Accepted(481, 72, REQUEST, amount, Instant.EPOCH)));
        post("{\"requestId\":\"" + REQUEST + "\",\"amount\":" + amount + "}")
                .expectStatus().isCreated();
    }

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

    @ParameterizedTest
    @ValueSource(strings = {"", "{\"amount\":", "[]", "null", "{} {}"})
    void malformedJsonReturnsAFieldlessError(String json) {
        assertProblem(post(json), 400, Code.BID_INVALID_REQUEST, false)
                .jsonPath("$.requestId").doesNotHaveJsonPath()
                .jsonPath("$.errors[0].field").doesNotHaveJsonPath()
                .jsonPath("$.errors[0].code").isEqualTo("MALFORMED_JSON");
        verifyNoInteractions(service);
    }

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

    @Test
    void requestDataCannotAuthenticateTheBidder() {
        var anonymous = WebTestClient.bindToController(new BidController(service)).build();
        anonymous.post().uri(PATH).contentType(MediaType.APPLICATION_JSON)
                .header("X-Member-Id", "42")
                .bodyValue(VALID_BODY.replace("}", ",\"memberId\":42}"))
                .exchange().expectStatus().isUnauthorized();
        verifyNoInteractions(service);
    }

    private WebTestClient.ResponseSpec post(String json) {
        return client.post().uri(PATH).contentType(MediaType.APPLICATION_JSON).bodyValue(json).exchange();
    }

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

    static WebTestClient authenticatedClient(BidController controller, long memberId) {
        Principal principal = () -> Long.toString(memberId);
        return WebTestClient.bindToController(controller)
                .webFilter((exchange, chain) -> chain.filter(new ServerWebExchangeDecorator(exchange) {
                    @Override
                    @SuppressWarnings("unchecked")
                    public <T extends Principal> Mono<T> getPrincipal() {
                        return Mono.just((T) principal);
                    }
                }))
                .build();
    }
}
