package com.example.rpgauction.auction.query;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.concurrent.TimeoutException;

import com.example.rpgauction.auction.query.AuctionQueryStore.Auction;
import com.example.rpgauction.auction.query.AuctionQueryStore.Phase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

class AuctionQueryControllerTest {

    private final AuctionQueryStore store = mock(AuctionQueryStore.class);
    private final WebTestClient client = WebTestClient.bindToController(new AuctionQueryController(store)).build();

    @ParameterizedTest
    @CsvSource({
            "/auctions/9223372036854775808, auctionId, INVALID_ID",
            "/auctions/0, auctionId, INVALID_ID",
            "/auctions?phase=OPEN, phase, INVALID_PHASE",
            "/auctions?phase=, phase, INVALID_PHASE",
            "/auctions?phase, phase, INVALID_PHASE",
            "/auctions?limit=, limit, INVALID_INTEGER",
            "/auctions?limit=1.5, limit, INVALID_INTEGER",
            "/auctions?limit=0, limit, OUT_OF_RANGE",
            "/auctions?limit=101, limit, OUT_OF_RANGE",
            "/auctions?limit=999999999999999999999, limit, OUT_OF_RANGE",
            "/auctions?limit=1&limit=2, limit, DUPLICATE_PARAMETER",
            "/auctions?cursor=broken, cursor, INVALID_CURSOR",
            "/auctions?cursor=, cursor, INVALID_CURSOR",
            "/auctions?status=OPEN, status, UNKNOWN_PARAMETER"
    })
    void invalidInputsReturnFieldErrors(String uri, String field, String code) {
        client.get().uri(uri).exchange().expectStatus().isBadRequest()
                .expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
                .expectBody()
                .jsonPath("$.code").isEqualTo("AUCTION_QUERY_INVALID_REQUEST")
                .jsonPath("$.retryable").isEqualTo(false)
                .jsonPath("$.errors[0].field").isEqualTo(field)
                .jsonPath("$.errors[0].code").isEqualTo(code)
                .jsonPath("$.requestId").doesNotHaveJsonPath();
        verifyNoInteractions(store);
    }

    @Test
    void defaultListReturnsAnEmptyUncachedPage() {
        when(store.list(Phase.BIDDING, 21, null)).thenReturn(Flux.empty());

        client.get().uri("/auctions").exchange().expectStatus().isOk()
                .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
                .expectBody().json("{\"items\":[],\"nextCursor\":null}");
    }

    @Test
    void anonymousDetailReturnsThePublicFields() {
        var listedAt = Instant.parse("2026-11-19T11:45:00Z");
        var startsAt = Instant.parse("2026-11-19T11:50:00Z");
        var endsAt = Instant.parse("2026-11-19T23:50:00Z");
        when(store.find(Long.MAX_VALUE)).thenReturn(Mono.just(new Auction(Long.MAX_VALUE, 2, "Sword",
                "OPEN", Phase.BIDDING, 500, null, listedAt, startsAt, endsAt, null)));

        client.get().uri("/auctions/" + Long.MAX_VALUE).exchange().expectStatus().isOk()
                .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
                .expectBody().json("""
                        {"auctionId":"9223372036854775807","itemId":"2","itemName":"Sword","status":"OPEN",
                         "phase":"BIDDING","startingBidGold":500,"highestBidGold":null,
                         "listedAt":"2026-11-19T11:45:00Z","startsAt":"2026-11-19T11:50:00Z",
                         "endsAt":"2026-11-19T23:50:00Z","finalizedAt":null}
                        """, org.springframework.test.json.JsonCompareMode.STRICT);
    }

    @Test
    void missingAuctionReturnsNotFound() {
        when(store.find(Long.MAX_VALUE)).thenReturn(Mono.empty());

        client.get().uri("/auctions/" + Long.MAX_VALUE).exchange().expectStatus().isNotFound()
                .expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .expectBody()
                .jsonPath("$.code").isEqualTo("AUCTION_NOT_FOUND")
                .jsonPath("$.retryable").isEqualTo(false)
                .jsonPath("$.errors").doesNotHaveJsonPath();
    }

    @Test
    void timeoutReturnsRetryableProblem() {
        when(store.find(1)).thenReturn(Mono.error(new TimeoutException()));

        client.get().uri("/auctions/1").exchange().expectStatus().isEqualTo(503)
                .expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .expectHeader().valueEquals(HttpHeaders.RETRY_AFTER, "1")
                .expectBody()
                .jsonPath("$.code").isEqualTo("AUCTION_QUERY_PROCESSING_TIMEOUT")
                .jsonPath("$.retryable").isEqualTo(true);
    }

    @Test
    void unexpectedFailureReturnsGenericProblem() {
        when(store.find(1)).thenReturn(Mono.error(new IllegalStateException("internal database detail")));

        client.get().uri("/auctions/1").exchange().expectStatus().is5xxServerError()
                .expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .expectBody()
                .jsonPath("$.code").isEqualTo("AUCTION_QUERY_FAILED")
                .jsonPath("$.status").isEqualTo(500)
                .jsonPath("$.detail").isEqualTo("경매를 조회할 수 없습니다.")
                .jsonPath("$.retryable").isEqualTo(false);
    }

    /** 목록과 상세 모두 쿼리를 준비하다 발생한 예외에도 같은 공개 오류 계약을 사용한다. */
    @ParameterizedTest
    @ValueSource(strings = {"/auctions", "/auctions/1"})
    void querySetupFailureReturnsGenericProblem(String uri) {
        when(store.list(Phase.BIDDING, 21, null)).thenThrow(new IllegalStateException("query setup failed"));
        when(store.find(1)).thenThrow(new IllegalStateException("query setup failed"));

        client.get().uri(uri).exchange().expectStatus().isEqualTo(500)
                .expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
                .expectBody().jsonPath("$.code").isEqualTo("AUCTION_QUERY_FAILED")
                .jsonPath("$.retryable").isEqualTo(false);
    }
}
