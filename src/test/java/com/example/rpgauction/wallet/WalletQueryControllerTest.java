package com.example.rpgauction.wallet;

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

class WalletQueryControllerTest {
    private final WalletQueryStore store = mock(WalletQueryStore.class);
    private final WebTestClient client = WebTestClient.bindToController(new WalletQueryController(store))
            .webFilter((exchange, chain) -> chain.filter(new ServerWebExchangeDecorator(exchange) {
                /** 실서버 세션과 같은 형식으로 테스트 요청에 내부 회원 ID를 주입한다. */
                @Override
                @SuppressWarnings("unchecked")
                public <T extends Principal> Mono<T> getPrincipal() {
                    Principal member = () -> "42";
                    return Mono.just((T) member);
                }
            }))
            .configureClient().responseTimeout(Duration.ofSeconds(15)).build();

    /** 완료되지 않는 조회에서 HTTP 클라이언트보다 서버 시한이 먼저 만료되는지 확인한다. */
    @Test
    void slowLookupReturnsRetryableTimeout() {
        when(store.findOwned(42)).thenReturn(Mono.never());

        client.get().uri("/me/wallet").exchange().expectStatus().isEqualTo(503)
                .expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
                .expectHeader().valueEquals(HttpHeaders.RETRY_AFTER, "1")
                .expectBody()
                .jsonPath("$.title").isNotEmpty()
                .jsonPath("$.status").isEqualTo(503)
                .jsonPath("$.code").isEqualTo("WALLET_QUERY_PROCESSING_TIMEOUT")
                .jsonPath("$.retryable").isEqualTo(true)
                .jsonPath("$.errors").doesNotHaveJsonPath()
                .jsonPath("$.requestId").doesNotHaveJsonPath();
    }

    /** DB 예외 세부 정보는 로그에만 남고, 응답에는 지갑 누락과 같은 일반 오류가 나온다. */
    @Test
    void databaseFailureReturnsGenericProblem() {
        when(store.findOwned(42)).thenReturn(Mono.error(new DataAccessResourceFailureException("database detail")));

        client.get().uri("/me/wallet").exchange().expectStatus().isEqualTo(500)
                .expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
                .expectHeader().doesNotExist(HttpHeaders.RETRY_AFTER)
                .expectBody()
                .jsonPath("$.title").isNotEmpty()
                .jsonPath("$.status").isEqualTo(500)
                .jsonPath("$.code").isEqualTo("WALLET_QUERY_FAILED")
                .jsonPath("$.detail").isEqualTo("지갑을 조회할 수 없습니다.")
                .jsonPath("$.retryable").isEqualTo(false)
                .jsonPath("$.errors").doesNotHaveJsonPath()
                .jsonPath("$.requestId").doesNotHaveJsonPath();
    }
}
