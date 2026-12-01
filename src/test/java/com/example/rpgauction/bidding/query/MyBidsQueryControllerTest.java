package com.example.rpgauction.bidding.query;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.stream.Stream;

import com.example.rpgauction.bidding.query.MyBidsQueryStore.Bid;
import com.example.rpgauction.bidding.query.MyBidsQueryStore.BidStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.server.ServerWebExchangeDecorator;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

class MyBidsQueryControllerTest {
    private final MyBidsQueryStore store = mock(MyBidsQueryStore.class);
    private final WebTestClient client = WebTestClient.bindToController(new MyBidsQueryController(store))
            .webFilter((exchange, chain) -> chain.filter(new ServerWebExchangeDecorator(exchange) {
                /** 실제 인증 계층과 같이 Principal의 이름에 회원 ID를 전달한다. */
                @Override
                @SuppressWarnings("unchecked")
                public <T extends Principal> Mono<T> getPrincipal() {
                    Principal member = () -> "42";
                    return Mono.just((T) member);
                }
            })).configureClient().responseTimeout(Duration.ofSeconds(15)).build();

    /** 잘못된 조건은 HTTP 필드 오류로 보고하고 DB 조회를 시작하지 않는다. */
    @ParameterizedTest
    @MethodSource("invalidPages")
    void rejectsInvalidPageBeforeQuery(String query, String field, String reason) {
        client.get().uri("/me/bids?" + query).exchange().expectStatus().isBadRequest()
                .expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
                .expectHeader().doesNotExist(HttpHeaders.RETRY_AFTER)
                .expectBody()
                .jsonPath("$.code").isEqualTo("BID_LIST_INVALID_REQUEST")
                .jsonPath("$.retryable").isEqualTo(false)
                .jsonPath("$.errors[0].field").isEqualTo(field)
                .jsonPath("$.errors[0].code").isEqualTo(reason)
                .jsonPath("$.requestId").doesNotHaveJsonPath();
        verifyNoInteractions(store);
    }

    private static Stream<Arguments> invalidPages() {
        return Stream.of(
                Arguments.of("memberId=1", "memberId", "UNKNOWN_PARAMETER"),
                Arguments.of("bidStatus=WON", "bidStatus", "UNKNOWN_PARAMETER"),
                Arguments.of("limit=1&limit=2", "limit", "DUPLICATE_PARAMETER"),
                Arguments.of("limit=", "limit", "INVALID_INTEGER"),
                Arguments.of("limit=1.5", "limit", "INVALID_INTEGER"),
                Arguments.of("limit=0", "limit", "OUT_OF_RANGE"),
                Arguments.of("limit=101", "limit", "OUT_OF_RANGE"),
                Arguments.of("cursor=", "cursor", "INVALID_CURSOR"),
                Arguments.of("cursor=" + cursor("1|me-items|42"), "cursor", "INVALID_CURSOR"),
                Arguments.of("cursor=" + cursor("1|me-bids|2026-11-21T05:00:00.123456789Z|42"),
                        "cursor", "INVALID_CURSOR"),
                Arguments.of("cursor=" + cursor("1|me-bids|2026-11-21T05:00:00Z|042"),
                        "cursor", "INVALID_CURSOR"),
                Arguments.of("cursor=" + cursor("1|me-bids|2026-11-21T05:00:00Z|9223372036854775808"),
                        "cursor", "INVALID_CURSOR"));
    }

    /** 일부 행이 먼저 도착해도 전체 페이지가 끝나지 않으면 5초 뒤 재시도 응답을 반환한다. */
    @Test
    void incompletePageReturnsRetryableTimeout() {
        var first = new Bid(11, 7, 500, Instant.parse("2026-11-21T05:00:00Z"), BidStatus.LEADING);
        when(store.findOwned(42, null, 21)).thenReturn(Flux.just(first).concatWith(Flux.never()));

        client.get().uri("/me/bids").exchange().expectStatus().isEqualTo(503)
                .expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
                .expectHeader().valueEquals(HttpHeaders.RETRY_AFTER, "1")
                .expectBody().jsonPath("$.code").isEqualTo("BID_LIST_PROCESSING_TIMEOUT")
                .jsonPath("$.retryable").isEqualTo(true)
                .jsonPath("$.errors").doesNotHaveJsonPath();
    }

    /** 상태를 추가하면서 기존 필드, 인코딩한 커서와 다음 페이지 조회 조건을 보존한다. */
    @Test
    void addsBidStatusToTheExistingPageShape() {
        Instant acceptedAt = Instant.parse("2026-11-21T05:00:00.123456Z");
        var leading = new Bid(11, 7, 700, acceptedAt, BidStatus.LEADING);
        var outbid = new Bid(8, 7, 500, acceptedAt.minusSeconds(1), BidStatus.OUTBID);
        when(store.findOwned(42, null, 2)).thenReturn(Flux.just(leading, outbid));

        client.get().uri("/me/bids?limit=1").exchange().expectStatus().isOk()
                .expectHeader().contentType(MediaType.APPLICATION_JSON)
                .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
                .expectBody().json("""
                        {"memberId":"42","items":[{"bidId":"11","auctionId":"7","amount":700,
                          "acceptedAt":"2026-11-21T05:00:00.123456Z","bidStatus":"LEADING"}],"nextCursor":"%s"}
                        """.formatted(cursor("1|me-bids|" + acceptedAt + "|11")), JsonCompareMode.STRICT);
    }

    /** 일반 DB 오류의 세부 내용은 응답에 포함하지 않는다. */
    @Test
    void databaseFailureReturnsGenericProblem() {
        when(store.findOwned(42, null, 21)).thenReturn(Flux.error(new DataAccessResourceFailureException("database detail")));

        client.get().uri("/me/bids").exchange().expectStatus().isEqualTo(500)
                .expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
                .expectHeader().doesNotExist(HttpHeaders.RETRY_AFTER)
                .expectBody().jsonPath("$.code").isEqualTo("BID_LIST_FAILED")
                .jsonPath("$.detail").isEqualTo("입찰 내역을 조회할 수 없습니다.")
                .jsonPath("$.retryable").isEqualTo(false)
                .jsonPath("$.errors").doesNotHaveJsonPath();
    }

    private static String cursor(String payload) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(payload.getBytes(StandardCharsets.UTF_8));
    }
}
