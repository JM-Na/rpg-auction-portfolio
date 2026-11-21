package com.example.rpgauction.bidding.query;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.security.Principal;
import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.server.ServerWebExchangeDecorator;
import reactor.core.publisher.Mono;

class BidDetailQueryControllerTest {
    private static final String LOCATION = "/auctions/7/bids/11";
    private final BidDetailQueryStore store = mock(BidDetailQueryStore.class);
    private final WebTestClient client = WebTestClient.bindToController(new BidDetailQueryController(store))
            .webFilter((exchange, chain) -> chain.filter(new ServerWebExchangeDecorator(exchange) {
                /** 실제 인증 계층과 동일하게 서버 Principal의 이름에 내부 회원 ID를 넣는다. */
                @Override
                @SuppressWarnings("unchecked")
                public <T extends Principal> Mono<T> getPrincipal() {
                    Principal member = () -> "42";
                    return Mono.just((T) member);
                }
            }))
            .configureClient().responseTimeout(Duration.ofSeconds(15)).build();

    /** 조회가 끝나지 않을 때 컨트롤러의 실제 5초 시한과 재시도 응답을 검증한다. */
    @Test
    void slowLookupReturnsRetryableTimeout() {
        when(store.findOwned(42, 7, 11)).thenReturn(Mono.never());

        client.get().uri(LOCATION).exchange().expectStatus().isEqualTo(503)
                .expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
                .expectHeader().valueEquals(HttpHeaders.RETRY_AFTER, "1")
                .expectBody()
                .jsonPath("$.title").isNotEmpty()
                .jsonPath("$.status").isEqualTo(503)
                .jsonPath("$.code").isEqualTo("BID_QUERY_PROCESSING_TIMEOUT")
                .jsonPath("$.retryable").isEqualTo(true)
                .jsonPath("$.errors").doesNotHaveJsonPath()
                .jsonPath("$.requestId").doesNotHaveJsonPath();
    }

    /** 일반 조회 실패에서는 DB 예외 세부 정보 대신 공통 오류 메시지를 응답한다. */
    @Test
    void databaseFailureReturnsGenericProblem() {
        when(store.findOwned(42, 7, 11)).thenReturn(Mono.error(new DataAccessResourceFailureException("database detail")));

        client.get().uri(LOCATION).exchange().expectStatus().isEqualTo(500)
                .expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
                .expectHeader().doesNotExist(HttpHeaders.RETRY_AFTER)
                .expectBody()
                .jsonPath("$.status").isEqualTo(500)
                .jsonPath("$.code").isEqualTo("BID_QUERY_FAILED")
                .jsonPath("$.detail").isEqualTo("입찰을 조회할 수 없습니다.")
                .jsonPath("$.retryable").isEqualTo(false)
                .jsonPath("$.errors").doesNotHaveJsonPath()
                .jsonPath("$.requestId").doesNotHaveJsonPath();
    }
}
