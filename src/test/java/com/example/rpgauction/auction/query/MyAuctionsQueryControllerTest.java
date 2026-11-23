package com.example.rpgauction.auction.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import com.example.rpgauction.auction.query.AuctionQueryStore.Auction;
import com.example.rpgauction.auction.query.AuctionQueryStore.Phase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.server.ServerWebExchangeDecorator;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

class MyAuctionsQueryControllerTest {
    private final AuctionQueryStore store = mock(AuctionQueryStore.class);
    private final WebTestClient client = WebTestClient.bindToController(new MyAuctionsQueryController(store))
            .webFilter((exchange, chain) -> chain.filter(new ServerWebExchangeDecorator(exchange) {
                /** 인증 계층과 같은 형태의 세션 회원 식별자를 컨트롤러에 전달한다. */
                @Override
                @SuppressWarnings("unchecked")
                public <T extends Principal> Mono<T> getPrincipal() {
                    Principal member = () -> "42";
                    return Mono.just((T) member);
                }
            })).configureClient().responseTimeout(Duration.ofSeconds(15)).build();

    /** 계약에 열거한 입력 오류를 필드별로 반환하고 DB 조회는 시작하지 않는다. */
    @ParameterizedTest
    @MethodSource("invalidPages")
    void invalidPageReturnsFieldProblemWithoutQuerying(String query, String field, String reason) {
        client.get().uri("/me/auctions?" + query).exchange().expectStatus().isBadRequest()
                .expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
                .expectHeader().doesNotExist(HttpHeaders.RETRY_AFTER)
                .expectBody()
                .jsonPath("$.status").isEqualTo(400)
                .jsonPath("$.code").isEqualTo("AUCTION_LIST_INVALID_REQUEST")
                .jsonPath("$.retryable").isEqualTo(false)
                .jsonPath("$.errors.length()").isEqualTo(1)
                .jsonPath("$.errors[0].field").isEqualTo(field)
                .jsonPath("$.errors[0].code").isEqualTo(reason)
                .jsonPath("$.requestId").doesNotHaveJsonPath();
        verifyNoInteractions(store);
    }

    /** 필드 오류 유형과 단계가 다른 커서 및 정밀도가 잘못된 커서를 준비한다. */
    private static Stream<Arguments> invalidPages() {
        return Stream.of(
                Arguments.of("phase=", "phase", "INVALID_PHASE"),
                Arguments.of("phase=waiting", "phase", "INVALID_PHASE"),
                Arguments.of("limit=1.5", "limit", "INVALID_INTEGER"),
                Arguments.of("limit=101", "limit", "OUT_OF_RANGE"),
                Arguments.of("phase=SOLD&phase=WAITING", "phase", "DUPLICATE_PARAMETER"),
                Arguments.of("sellerId=7", "sellerId", "UNKNOWN_PARAMETER"),
                Arguments.of("cursor=", "cursor", "INVALID_CURSOR"),
                Arguments.of("phase=BIDDING&cursor=" + cursor("WAITING", "2026-11-21T05:00:00Z"),
                        "cursor", "INVALID_CURSOR"),
                Arguments.of("cursor=" + cursor("ALL", "2026-11-21T05:00:00.123456789Z"),
                        "cursor", "INVALID_CURSOR"));
    }

    /** 첫 행이 도착한 뒤에도 페이지 제한이 적용되고 시간 초과 시 조회를 취소한다. */
    @Test
    void incompletePageTimesOutAfterFiveSecondsWithoutRetrying() throws InterruptedException {
        var listed = Instant.parse("2026-11-21T05:00:00Z");
        var first = new Auction(11, 7, "Sword", "OPEN", Phase.BIDDING, 500, null,
                listed, listed.plusSeconds(300), listed.plusSeconds(43_500), null);
        var cancelled = new CountDownLatch(1);
        when(store.listOwned(42, null, 21, null)).thenReturn(Flux.just(first)
                .concatWith(Flux.<Auction>never()).doOnCancel(cancelled::countDown));

        long started = System.nanoTime();
        client.get().uri("/me/auctions").exchange().expectStatus().isEqualTo(503)
                .expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
                .expectHeader().valueEquals(HttpHeaders.RETRY_AFTER, "1")
                .expectBody()
                .jsonPath("$.status").isEqualTo(503)
                .jsonPath("$.code").isEqualTo("AUCTION_LIST_PROCESSING_TIMEOUT")
                .jsonPath("$.retryable").isEqualTo(true)
                .jsonPath("$.errors").doesNotHaveJsonPath()
                .jsonPath("$.requestId").doesNotHaveJsonPath()
                .jsonPath("$.items").doesNotHaveJsonPath();
        assertThat(Duration.ofNanos(System.nanoTime() - started).toMillis()).isBetween(4_850L, 9_000L);
        assertThat(cancelled.await(1, TimeUnit.SECONDS)).isTrue();
        verify(store).listOwned(42, null, 21, null);
    }

    /** 조회를 준비하거나 구독하는 중의 오류를 같은 일반 응답으로 변환한다. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void queryFailureReturnsGenericProblem(boolean duringSetup) {
        var failure = new DataAccessResourceFailureException("internal database detail");
        var query = when(store.listOwned(42, null, 21, null));
        if (duringSetup) {
            query.thenThrow(failure);
        } else {
            query.thenReturn(Flux.error(failure));
        }

        client.get().uri("/me/auctions").exchange().expectStatus().isEqualTo(500)
                .expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
                .expectHeader().doesNotExist(HttpHeaders.RETRY_AFTER)
                .expectBody()
                .jsonPath("$.status").isEqualTo(500)
                .jsonPath("$.code").isEqualTo("AUCTION_LIST_FAILED")
                .jsonPath("$.detail").isEqualTo("판매 경매를 조회할 수 없습니다.")
                .jsonPath("$.retryable").isEqualTo(false)
                .jsonPath("$.errors").doesNotHaveJsonPath()
                .jsonPath("$.requestId").doesNotHaveJsonPath();
    }

    /** 검증 대상 단계와 시각을 실제 커서의 바깥 인코딩으로 감싼다. */
    private static String cursor(String phase, String time) {
        String payload = "1|me-auctions|" + phase + "|" + time + "|7";
        return Base64.getUrlEncoder().withoutPadding().encodeToString(payload.getBytes(StandardCharsets.UTF_8));
    }
}
