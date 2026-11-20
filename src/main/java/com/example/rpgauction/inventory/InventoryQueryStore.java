package com.example.rpgauction.inventory;

import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Repository;
import reactor.core.publisher.Flux;

/** 인증된 회원의 소유권과 열린 경매를 한 SQL 스냅샷에서 읽는다. */
@Repository
class InventoryQueryStore {
    private static final String OWNED_ITEMS = """
            SELECT i.id, d.code, d.name, a.id AS holding_auction_id
            FROM item_instances i
            JOIN item_definitions d ON d.id = i.item_definition_id
            LEFT JOIN auctions a ON a.item_id = i.id AND a.status = 'OPEN'
            WHERE i.owner_member_id = :memberId
            """;

    private final DatabaseClient db;

    InventoryQueryStore(DatabaseClient db) {
        this.db = db;
    }

    /** 커서는 위치에만 적용한다. 부분 유일 인덱스가 아이템 한 건당 열린 경매를 하나로 제한한다. */
    Flux<Item> findOwned(long memberId, Long after, int limit) {
        String boundary = after == null ? "" : " AND i.id > :after";
        var query = db.sql(OWNED_ITEMS + boundary + " ORDER BY i.id LIMIT :limit")
                .bind("memberId", memberId).bind("limit", limit);
        if (after != null) {
            query = query.bind("after", after);
        }
        return query.map((row, metadata) -> new Item(row.get("id", Long.class),
                row.get("code", String.class), row.get("name", String.class),
                row.get("holding_auction_id", Long.class))).all();
    }

    record Item(long id, String code, String name, Long holdingAuctionId) {
    }
}
