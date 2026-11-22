package com.example.rpgauction.inventory;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

class InventoryQueryControllerTest {
    private final InventoryQueryStore store = mock(InventoryQueryStore.class);
    private final WebTestClient client = WebTestClient.bindToController(new InventoryQueryController(store))
            .webFilter((exchange, chain) -> chain.filter(exchange.mutate().principal(Mono.just(() -> "42")).build()))
            .configureClient().responseTimeout(Duration.ofSeconds(15)).build();

    /** 조회를 준비하는 시점의 예외도 내부 세부 정보 없이 인벤토리 오류로 전달한다. */
    @Test
    void querySetupFailureReturnsInventoryProblem() {
        when(store.findOwned(42, null, 21)).thenThrow(new IllegalStateException("query setup failed"));

        client.get().uri("/me/items").exchange().expectStatus().isEqualTo(500)
                .expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
                .expectHeader().doesNotExist(HttpHeaders.RETRY_AFTER)
                .expectBody().jsonPath("$.code").isEqualTo("INVENTORY_QUERY_FAILED")
                .jsonPath("$.detail").isEqualTo("인벤토리를 조회할 수 없습니다.")
                .jsonPath("$.retryable").isEqualTo(false);
    }

    /** DB 조회가 끝나지 않으면 서버 시한에 맞춰 같은 조회를 재시도할 수 있음을 알린다. */
    @Test
    void unfinishedLookupReturnsRetryableTimeout() {
        when(store.findOwned(42, null, 21)).thenReturn(Flux.never());

        client.get().uri("/me/items").exchange().expectStatus().isEqualTo(503)
                .expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
                .expectHeader().valueEquals(HttpHeaders.RETRY_AFTER, "1")
                .expectBody().jsonPath("$.code").isEqualTo("INVENTORY_QUERY_PROCESSING_TIMEOUT")
                .jsonPath("$.retryable").isEqualTo(true);
    }
}
