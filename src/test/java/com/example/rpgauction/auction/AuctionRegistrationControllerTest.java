package com.example.rpgauction.auction;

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

import com.example.rpgauction.auction.RegistrationResult.Code;
import com.example.rpgauction.auction.RegistrationResult.Failure;
import com.example.rpgauction.auction.RegistrationResult.Registered;

class AuctionRegistrationControllerTest {

    private static final UUID REQUEST_ID = UUID.fromString("97ea9d15-431a-490c-bb16-80528e2e08fe");
    private static final long ITEM_ID = 9_007_199_254_740_993L;
    private static final String REQUEST = """
            {"itemId":"9007199254740993","startingBidGold":500,"durationHours":12,"requestId":"%s"}
            """.formatted(REQUEST_ID);

    private final AuctionRegistrationService service = mock(AuctionRegistrationService.class);
    private final WebTestClient client = authenticatedClient(new AuctionRegistrationController(service), 42);

    /** 등록 성공 응답의 201, Location, BIGINT 문자열과 시각 필드를 확인한다. */
    @Test
    void returnsCreatedWithLocationAndTheOriginalRegistrationFields() {
        long auctionId = 9_007_199_254_740_995L;
        when(service.register(42, ITEM_ID, 500, 12, REQUEST_ID)).thenReturn(Mono.just(new Registered(
                auctionId, ITEM_ID, REQUEST_ID, 500, Instant.parse("2026-11-19T10:00:00Z"),
                Instant.parse("2026-11-19T10:05:00Z"), Instant.parse("2026-11-19T22:05:00Z"))));

        post(REQUEST).expectStatus().isCreated()
                .expectHeader().valueEquals(HttpHeaders.LOCATION, "/auctions/" + auctionId)
                .expectHeader().contentTypeCompatibleWith(MediaType.APPLICATION_JSON)
                .expectBody().json("""
                        {
                          "auctionId": "9007199254740995",
                          "itemId": "9007199254740993",
                          "requestId": "97ea9d15-431a-490c-bb16-80528e2e08fe",
                          "startingBidGold": 500,
                          "status": "OPEN",
                          "listedAt": "2026-11-19T10:00:00Z",
                          "startsAt": "2026-11-19T10:05:00Z",
                          "endsAt": "2026-11-19T22:05:00Z"
                        }
                        """, JsonCompareMode.STRICT);
    }

    /** 각 등록 실패의 상태, 사유 코드와 503 재시도 헤더를 확인한다. */
    @ParameterizedTest
    @CsvSource({
            "AUCTION_ITEM_NOT_FOUND, 404",
            "AUCTION_ITEM_ALREADY_LISTED, 409",
            "AUCTION_REQUEST_CONFLICT, 409",
            "AUCTION_REGISTRATION_LOCK_TIMEOUT, 503",
            "AUCTION_REGISTRATION_PROCESSING_TIMEOUT, 503",
            "AUCTION_REGISTRATION_DEADLOCK, 503"
    })
    void mapsEachFailureToTheAgreedProblemDetails(Code code, int status) {
        when(service.register(42, ITEM_ID, 500, 12, REQUEST_ID)).thenReturn(Mono.just(new Failure(code)));
        var response = post(REQUEST);
        if (status == 503) {
            response.expectHeader().valueEquals(HttpHeaders.RETRY_AFTER, "1");
        } else {
            response.expectHeader().doesNotExist(HttpHeaders.RETRY_AFTER);
        }
        assertProblem(response.expectHeader().doesNotExist(HttpHeaders.LOCATION), status, code)
                .jsonPath("$.requestId").isEqualTo(REQUEST_ID.toString())
                .jsonPath("$.errors").doesNotHaveJsonPath();
    }

    /** 필드마다 잘못된 값을 넣어 400 형식과 유효한 요청 UUID의 반환을 확인한다. */
    @ParameterizedTest
    @CsvSource(textBlock = """
            itemId, "9007199254740993", 9007199254740993, INVALID_ID
            itemId, "9007199254740993", "9223372036854775808", INVALID_ID
            startingBidGold, 500, 0, OUT_OF_RANGE
            startingBidGold, 500, 1000000001, OUT_OF_RANGE
            startingBidGold, 500, 9223372036854775808, OUT_OF_RANGE
            startingBidGold, 500, "500", INVALID_INTEGER
            durationHours, 12, 6, UNSUPPORTED_DURATION
            durationHours, 12, 2147483660, UNSUPPORTED_DURATION
            durationHours, 12, 12.0, INVALID_INTEGER
            """, quoteCharacter = '\'')
    void rejectsInvalidFieldsAndEchoesAValidRequestId(String field, String original, String invalid, String code) {
        String prefix = "\"" + field + "\":";
        var response = post(REQUEST.replace(prefix + original, prefix + invalid));
        assertProblem(response, 400, Code.AUCTION_INVALID_REQUEST)
                .jsonPath("$.requestId").isEqualTo(REQUEST_ID.toString())
                .jsonPath("$.errors[0].field").isEqualTo(field)
                .jsonPath("$.errors[0].code").isEqualTo(code);
        verifyNoInteractions(service);
    }

    /** 일반 오류 UUID와 축약 UUID가 응답에 포함되지 않는지 검증한다. */
    @ParameterizedTest
    @ValueSource(strings = {"not-a-uuid", "1-1-1-1-1"})
    void rejectsInvalidUuidWithoutEchoingIt(String requestId) {
        assertProblem(post(REQUEST.replace(REQUEST_ID.toString(), requestId)), 400, Code.AUCTION_INVALID_REQUEST)
                .jsonPath("$.requestId").doesNotHaveJsonPath()
                .jsonPath("$.errors[0].field").isEqualTo("requestId")
                .jsonPath("$.errors[0].code").isEqualTo("INVALID_UUID");
        verifyNoInteractions(service);
    }

    /** 요청 UUID를 빼면 등록 서비스 호출 전에 거절되는지 확인한다. */
    @Test
    void requiresRequestId() {
        var response = post(REQUEST.replace(",\"requestId\":\"" + REQUEST_ID + "\"", ""));
        assertProblem(response, 400, Code.AUCTION_INVALID_REQUEST)
                .jsonPath("$.requestId").doesNotHaveJsonPath()
                .jsonPath("$.errors[0].field").isEqualTo("requestId");
        verifyNoInteractions(service);
    }

    /** 파싱할 수 없는 본문이 필드명 없는 MALFORMED_JSON 응답으로 처리되는지 확인한다. */
    @ParameterizedTest
    @ValueSource(strings = {"", "{\"itemId\":", "[]", "null", "{} {}"})
    void unreadableBodyReturnsAFieldlessProblem(String json) {
        assertProblem(post(json), 400, Code.AUCTION_INVALID_REQUEST)
                .jsonPath("$.requestId").doesNotHaveJsonPath()
                .jsonPath("$.errors[0].field").doesNotHaveJsonPath()
                .jsonPath("$.errors[0].code").isEqualTo("MALFORMED_JSON");
        verifyNoInteractions(service);
    }

    /** 클라이언트가 본문과 헤더에 회원 ID를 보내도 서버 인증을 대체할 수 없는지 확인한다. */
    @Test
    void bodyAndHeadersCannotAuthenticateTheSeller() {
        var anonymous = WebTestClient.bindToController(new AuctionRegistrationController(service)).build();
        anonymous.post().uri("/auctions").contentType(MediaType.APPLICATION_JSON)
                .header("X-Member-Id", "42").bodyValue(REQUEST.replace("}", ",\"sellerId\":42}"))
                .exchange().expectStatus().isUnauthorized();
        verifyNoInteractions(service);
    }

    /** 등록 엔드포인트에 원시 JSON을 전송한다. */
    private WebTestClient.ResponseSpec post(String json) {
        return client.post().uri("/auctions").contentType(MediaType.APPLICATION_JSON).bodyValue(json).exchange();
    }

    /** 공통 Problem Details 필드와 재시도 가능 여부를 검증한다. */
    private static WebTestClient.BodyContentSpec assertProblem(WebTestClient.ResponseSpec response, int status, Code code) {
        return response.expectStatus().isEqualTo(status)
                .expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .expectBody()
                .jsonPath("$.title").isEqualTo(HttpStatus.valueOf(status).getReasonPhrase())
                .jsonPath("$.status").isEqualTo(status)
                .jsonPath("$.code").isEqualTo(code.name())
                .jsonPath("$.detail").isNotEmpty()
                .jsonPath("$.retryable").isEqualTo(status == 503);
    }

    /** 서버가 제공한 판매자 principal을 재현하는 등록 테스트 클라이언트를 만든다. */
    static WebTestClient authenticatedClient(AuctionRegistrationController controller, long sellerId) {
        // 실제 인증 계층과 같은 형태의 principal을 테스트 요청에 주입한다.
        Principal principal = () -> Long.toString(sellerId);
        return WebTestClient.bindToController(controller)
                .webFilter((exchange, chain) -> chain.filter(new ServerWebExchangeDecorator(exchange) {
                    /** 인증된 테스트 판매자의 principal을 반환한다. */
                    @Override
                    @SuppressWarnings("unchecked")
                    public <T extends Principal> Mono<T> getPrincipal() {
                        return Mono.just((T) principal);
                    }
                }))
                .build();
    }
}
