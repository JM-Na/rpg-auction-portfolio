package com.example.rpgauction.auction.query;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

import io.r2dbc.spi.Readable;
import lombok.RequiredArgsConstructor;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Repository;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.json.JsonMapper;

/** 읽기 전용 SQL에서 경매 상태·입찰 시각·최고가를 합쳐 목록과 상세에 공통으로 쓰는 조회 결과를 만든다. */
@Repository
@RequiredArgsConstructor
class AuctionQueryStore {

    private static final ObjectReader ITEM_OPTIONS = JsonMapper.builder().build().readerForListOf(ItemOption.class);

    // OPEN 경매의 단계는 한 SQL 안에서 고정된 statement_timestamp()로 시작·마감 경계를 판정한다.
    private static final String AUCTIONS = """
            SELECT a.id, a.item_id, d.name AS item_name, a.status, a.starting_bid_gold,
                   b.amount AS highest_bid_gold, a.listed_at, a.starts_at, a.ends_at, a.finalized_at,
                   a.item_enhancement_level,
                   CASE
                       WHEN a.status = 'CANCELLED' THEN 'CANCELLED'
                       WHEN a.status = 'CLOSED' AND a.current_bid_id IS NOT NULL THEN 'SOLD'
                       WHEN a.status = 'CLOSED' THEN 'UNSOLD'
                       WHEN statement_timestamp() < a.starts_at THEN 'WAITING'
                       WHEN statement_timestamp() < a.ends_at THEN 'BIDDING'
                       ELSE 'PENDING_SETTLEMENT'
                   END AS phase
            FROM auctions a
            JOIN item_instances i ON i.id = a.item_id
            JOIN item_definitions d ON d.id = i.item_definition_id
            LEFT JOIN bids b ON b.auction_id = a.id AND b.id = a.current_bid_id
            """;

    private final DatabaseClient db;

    /** 선택적인 이름 검색과 단계 조건을 적용한 뒤 마감 시각·ID 순서로 읽는다. */
    Flux<PublicListing> list(Phase phase, String name, AuctionItemSpecFilter spec, int limit, Position after) {
        var sql = publicPageSql(phase, name != null, spec, after != null);
        return bindPublicPage(db.sql(sql), phase, name, spec, limit, after)
                .map(row -> new PublicListing(read(row), new ItemSummary(
                        row.get("item_enhancement_level", Short.class), row.get("option_count", Integer.class))))
                .all();
    }

    static DatabaseClient.GenericExecuteSpec bindPublicPage(DatabaseClient.GenericExecuteSpec query,
            Phase phase, String name, AuctionItemSpecFilter spec, int limit, Position after) {
        query = query.bind("status", phase.status).bind("limit", limit);
        if (name != null) {
            query = query.bind("name", name);
        }
        if (spec.minEnhancement() != null) {
            query = query.bind("minEnhancement", spec.minEnhancement().shortValue());
        }
        if (spec.maxEnhancement() != null) {
            query = query.bind("maxEnhancement", spec.maxEnhancement().shortValue());
        }
        for (int index = 0; index < spec.options().size(); index++) {
            var option = spec.options().get(index);
            query = query.bind("optionCode" + index, option.code()).bind("optionMin" + index, option.minimum());
        }
        if (after != null) {
            query = query.bind("endsAt", after.endsAt().atOffset(ZoneOffset.UTC)).bind("id", after.id());
        }
        return query;
    }

    /** 영문만 접은 뒤 문자열 위치를 찾으므로 입력의 %, _, 역슬래시도 문자 그대로 비교한다. */
    static String publicPageSql(Phase phase, boolean searched, AuctionItemSpecFilter spec, boolean after) {
        String search = searched ? " AND strpos(translate(d.name, 'ABCDEFGHIJKLMNOPQRSTUVWXYZ',"
                + " 'abcdefghijklmnopqrstuvwxyz'), :name) > 0" : "";
        String boundary = after ? " AND (a.ends_at, a.id) > (:endsAt, :id)" : "";
        // 단계의 시간 조건을 CASE 밖에 두어 PostgreSQL이 OPEN 경매의 마감 시각으로 탐색 범위를 줄이게 한다.
        String phaseCondition = switch (phase) {
            case WAITING -> " AND a.starts_at > statement_timestamp()";
            case BIDDING -> " AND a.starts_at <= statement_timestamp() AND a.ends_at > statement_timestamp()";
            case PENDING_SETTLEMENT -> " AND a.ends_at <= statement_timestamp()";
            case SOLD -> " AND a.current_bid_id IS NOT NULL";
            case UNSOLD -> " AND a.current_bid_id IS NULL";
            case CANCELLED -> "";
        };
        var matches = new StringBuilder(" WHERE a.status = :status").append(phaseCondition).append(search);
        if (spec.minEnhancement() != null) {
            matches.append(" AND a.item_enhancement_level >= :minEnhancement");
        }
        if (spec.maxEnhancement() != null) {
            matches.append(" AND a.item_enhancement_level <= :maxEnhancement");
        }
        if (spec.hasOptions() != null) {
            matches.append(spec.hasOptions() ? " AND EXISTS" : " AND NOT EXISTS")
                    .append(" (SELECT 1 FROM auction_item_options o WHERE o.auction_id = a.id)");
        }
        // 조건마다 행의 존재만 확인해 옵션이 여러 개여도 경매가 한 번만 페이지에 들어오게 한다.
        for (int index = 0; index < spec.options().size(); index++) {
            matches.append("""
                     AND EXISTS (SELECT 1 FROM auction_item_options o
                                 WHERE o.auction_id = a.id AND o.option_code = :optionCode%d
                                   AND o.value >= :optionMin%d)
                    """.formatted(index, index));
        }
        // 적용된 조건과 커서로 먼저 페이지를 자른 뒤 그 페이지에 속한 경매의 옵션만 센다.
        return """
                SELECT page.*, (SELECT count(*)::int FROM auction_item_options o WHERE o.auction_id = page.id)
                               AS option_count
                FROM (
                """ + AUCTIONS + matches + boundary + " ORDER BY a.ends_at, a.id LIMIT :limit"
                + ") AS page ORDER BY page.ends_at, page.id";
    }

    /** 각 페이지의 판매자 범위는 세션 회원 ID로 고정하고 커서는 정렬 위치에만 사용한다. */
    Flux<Auction> listOwned(long sellerId, Phase phase, int limit, OwnedPosition after) {
        var query = db.sql(ownedPageSql(phase != null, after != null))
                .bind("sellerId", sellerId).bind("limit", limit);
        if (phase != null) {
            query = query.bind("status", phase.status).bind("phase", phase.name());
        }
        if (after != null) {
            query = query.bind("listedAt", after.listedAt().atOffset(ZoneOffset.UTC)).bind("id", after.id());
        }
        return query.map((row, metadata) -> read(row)).all();
    }

    /** 최신순 페이지의 마지막 등록 시각과 ID보다 작은 행을 이어 읽는다. */
    static String ownedPageSql(boolean filtered, boolean after) {
        String status = filtered ? " AND a.status = :status" : "";
        String boundary = after ? " AND (a.listed_at, a.id) < (:listedAt, :id)" : "";
        String phase = filtered ? " WHERE phase = :phase" : "";
        return "SELECT * FROM (" + AUCTIONS + " WHERE a.seller_id = :sellerId" + status + boundary
                + ") AS owned_auctions" + phase + " ORDER BY listed_at DESC, id DESC LIMIT :limit";
    }

    /** 상세에는 단계 필터를 적용하지 않는다. 행이 없으면 컨트롤러가 404를 응답한다. */
    Mono<PublicDetail> find(long id) {
        // 경매와 옵션을 한 SQL 스냅샷으로 읽고 코드순 옵션 배열을 만든다.
        return db.sql("""
                        SELECT auction.*, COALESCE((
                            SELECT jsonb_agg(jsonb_build_object('code', o.option_code, 'name', d.display_name,
                                                               'unit', d.unit, 'value', o.value)
                                             ORDER BY o.option_code COLLATE "C")
                            FROM auction_item_options o JOIN item_option_definitions d ON d.code = o.option_code
                            WHERE o.auction_id = auction.id
                        ), '[]'::jsonb)::text AS options
                        FROM (
                        """ + AUCTIONS + " WHERE a.id = :id) AS auction")
                .bind("id", id)
                .map(row -> {
                    List<ItemOption> options = ITEM_OPTIONS.readValue(row.get("options", String.class));
                    return new PublicDetail(read(row), new ItemDetail(row.get("item_enhancement_level", Short.class),
                            options.size(), options));
                })
                .one();
    }

    private static Auction read(Readable row) {
        return new Auction(
                row.get("id", Long.class), row.get("item_id", Long.class), row.get("item_name", String.class),
                row.get("status", String.class), Phase.valueOf(row.get("phase", String.class)),
                row.get("starting_bid_gold", Long.class), row.get("highest_bid_gold", Long.class),
                instant(row, "listed_at"), instant(row, "starts_at"), instant(row, "ends_at"),
                instant(row, "finalized_at"));
    }

    private static Instant instant(Readable row, String column) {
        OffsetDateTime value = row.get(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    enum Phase {
        WAITING("OPEN"), BIDDING("OPEN"), PENDING_SETTLEMENT("OPEN"),
        SOLD("CLOSED"), UNSOLD("CLOSED"), CANCELLED("CANCELLED");

        private final String status;

        Phase(String status) {
            this.status = status;
        }
    }

    record Auction(long id, long itemId, String itemName, String status, Phase phase, long startingBidGold,
                   Long highestBidGold, Instant listedAt, Instant startsAt, Instant endsAt, Instant finalizedAt) {
    }

    record Position(Instant endsAt, long id) {
    }

    record PublicListing(Auction auction, ItemSummary itemSpec) {
    }

    record PublicDetail(Auction auction, ItemDetail itemSpec) {
    }

    record ItemSummary(int enhancementLevel, int optionCount) {
    }

    record ItemDetail(int enhancementLevel, int optionCount, List<ItemOption> options) {
    }

    record ItemOption(String code, String name, String unit, int value) {
    }

    record OwnedPosition(Instant listedAt, long id) {
    }
}
