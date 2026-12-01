package com.example.rpgauction.auction.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import com.example.rpgauction.auction.query.AuctionQueryStore.Auction;
import com.example.rpgauction.auction.query.AuctionQueryStore.ItemDetail;
import com.example.rpgauction.auction.query.AuctionQueryStore.ItemOption;
import com.example.rpgauction.auction.query.AuctionQueryStore.ItemSummary;
import com.example.rpgauction.auction.query.AuctionQueryStore.Phase;
import com.example.rpgauction.auction.query.AuctionQueryStore.Position;
import com.example.rpgauction.auction.query.AuctionQueryStore.PublicDetail;
import com.example.rpgauction.auction.query.AuctionQueryStore.PublicListing;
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

    private static final AuctionItemSpecFilter NO_FILTER = new AuctionItemSpecFilter(null, null, null, List.of());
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
            "/auctions?q=, q, INVALID_QUERY",
            "/auctions?q, q, INVALID_QUERY",
            "/auctions?q=%20%09%20, q, INVALID_QUERY",
            "/auctions?q=sword%00, q, INVALID_QUERY",
            "/auctions?q=sword&q=shield, q, DUPLICATE_PARAMETER",
            "/auctions?status=OPEN, status, UNKNOWN_PARAMETER",
            "/auctions?minEnhancement, minEnhancement, INVALID_INTEGER",
            "/auctions?minEnhancement=-1, minEnhancement, INVALID_INTEGER",
            "/auctions?maxEnhancement=16, maxEnhancement, OUT_OF_RANGE",
            "/auctions?minEnhancement=18446744073709551616, minEnhancement, OUT_OF_RANGE",
            "/auctions?minEnhancement=4&maxEnhancement=3, maxEnhancement, INVALID_RANGE",
            "/auctions?minEnhancement=1&minEnhancement=1, minEnhancement, DUPLICATE_PARAMETER",
            "/auctions?hasOptions, hasOptions, INVALID_BOOLEAN",
            "/auctions?hasOptions=True, hasOptions, INVALID_BOOLEAN",
            "/auctions?hasOptions=false&option=ATTACK_POWER:1, hasOptions, CONFLICTING_FILTERS",
            "/auctions?option&option&option, option, TOO_MANY_OPTIONS",
            "/auctions?option=ATTACK_POWER:1&option=ATTACK_POWER:02, option, DUPLICATE_OPTION",
            "/auctions?option, option, INVALID_OPTION",
            "/auctions?option=ATTACK_POWER:0, option, INVALID_OPTION",
            "/auctions?option=CRITICAL_RATE:10001, option, INVALID_OPTION",
            "/auctions?option=attack_power:2, option, INVALID_OPTION",
            "/auctions?option=ATTACK_POWER:2:3, option, INVALID_OPTION"
    })
    void invalidInputsReturnFieldErrors(String uri, String field, String code) {
        client.get().uri(URI.create(uri)).exchange().expectStatus().isBadRequest()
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
        when(store.list(Phase.BIDDING, null, NO_FILTER, 21, null)).thenReturn(Flux.empty());

        client.get().uri("/auctions").exchange().expectStatus().isOk()
                .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
                .expectBody().json("{\"items\":[],\"nextCursor\":null}");
    }

    /** 긴 한글 검색어와 가장 긴 단계 이름에서도 발급된 커서를 다음 요청에서 받는다. */
    @Test
    void searchCursorFitsExistingLimitAndRoundTrips() {
        String name = "긴검".repeat(70);
        Instant end = Instant.parse("2026-11-21T05:00:00.123456Z");
        long firstId = Long.MAX_VALUE - 1;
        var first = new Auction(firstId, 1L, name, "OPEN", Phase.PENDING_SETTLEMENT, 500, null,
                end.minusSeconds(600), end.minusSeconds(300), end, null);
        var second = new Auction(Long.MAX_VALUE, 2L, name, "OPEN", Phase.PENDING_SETTLEMENT, 500, null,
                end.minusSeconds(600), end.minusSeconds(300), end, null);
        var firstRow = new PublicListing(first, new ItemSummary(0, 0));
        var secondRow = new PublicListing(second, new ItemSummary(0, 0));
        when(store.list(Phase.PENDING_SETTLEMENT, name, NO_FILTER, 2, null))
                .thenReturn(Flux.just(firstRow, secondRow));
        when(store.list(Phase.PENDING_SETTLEMENT, name, NO_FILTER, 2, new Position(end, firstId)))
                .thenReturn(Flux.just(secondRow));

        var cursor = new AtomicReference<String>();
        client.get().uri("/auctions?phase=PENDING_SETTLEMENT&limit=1&q={name}", name).exchange()
                .expectStatus().isOk().expectBody().jsonPath("$.nextCursor").value(String.class, value -> {
                    assertThat(value.length()).isBetween(1, 160);
                    cursor.set(value);
                });
        client.get().uri("/auctions?phase=PENDING_SETTLEMENT&limit=1&q={name}&cursor={cursor}", name, cursor.get())
                .exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.items[0].auctionId").isEqualTo(Long.toString(Long.MAX_VALUE));
    }

    @Test
    void anonymousDetailReturnsThePublicFields() {
        var listedAt = Instant.parse("2026-11-19T11:45:00Z");
        var startsAt = Instant.parse("2026-11-19T11:50:00Z");
        var endsAt = Instant.parse("2026-11-19T23:50:00Z");
        var auction = new Auction(Long.MAX_VALUE, 2, "Sword",
                "OPEN", Phase.BIDDING, 500, null, listedAt, startsAt, endsAt, null);
        var spec = new ItemDetail(4, 1, List.of(new ItemOption("ATTACK_POWER", "공격력", "POINTS", 10)));
        when(store.find(Long.MAX_VALUE)).thenReturn(Mono.just(new PublicDetail(auction, spec)));

        client.get().uri("/auctions/" + Long.MAX_VALUE).exchange().expectStatus().isOk()
                .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
                .expectBody().json("""
                        {"auctionId":"9223372036854775807","itemId":"2","itemName":"Sword","status":"OPEN",
                         "phase":"BIDDING","startingBidGold":500,"highestBidGold":null,
                         "listedAt":"2026-11-19T11:45:00Z","startsAt":"2026-11-19T11:50:00Z",
                         "endsAt":"2026-11-19T23:50:00Z","finalizedAt":null,
                         "itemSpec":{"enhancementLevel":4,"optionCount":1,
                                     "options":[{"code":"ATTACK_POWER","name":"공격력","unit":"POINTS","value":10}]}}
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

    @ParameterizedTest
    @ValueSource(strings = {"/auctions/1", "/auctions?minEnhancement=4"})
    void timeoutReturnsRetryableProblem(String uri) {
        when(store.find(1)).thenReturn(Mono.error(new TimeoutException()));
        when(store.list(Phase.BIDDING, null, new AuctionItemSpecFilter(4, null, null, List.of()), 21, null))
                .thenReturn(Flux.error(new TimeoutException()));

        client.get().uri(uri).exchange().expectStatus().isEqualTo(503)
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
        when(store.list(Phase.BIDDING, null, NO_FILTER, 21, null))
                .thenThrow(new IllegalStateException("query setup failed"));
        when(store.find(1)).thenThrow(new IllegalStateException("query setup failed"));

        client.get().uri(uri).exchange().expectStatus().isEqualTo(500)
                .expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
                .expectBody().jsonPath("$.code").isEqualTo("AUCTION_QUERY_FAILED")
                .jsonPath("$.retryable").isEqualTo(false);
    }
}
