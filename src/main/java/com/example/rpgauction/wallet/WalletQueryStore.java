package com.example.rpgauction.wallet;

import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Repository;
import reactor.core.publisher.Mono;

/** 같은 PostgreSQL 조회에서 본인 지갑의 가용·예약 Gold를 함께 읽는다. */
@Repository
class WalletQueryStore {
    private final DatabaseClient db;

    WalletQueryStore(DatabaseClient db) {
        this.db = db;
    }

    /** 서버에서 받은 회원 ID를 기본 키에 바인딩한다. 지갑이 없으면 빈 Mono로 완료한다. */
    Mono<Balance> findOwned(long memberId) {
        return db.sql("""
                SELECT available_gold, reserved_gold
                FROM wallets
                WHERE member_id = :memberId
                """)
                .bind("memberId", memberId)
                .map((row, metadata) -> new Balance(row.get("available_gold", Long.class),
                        row.get("reserved_gold", Long.class)))
                .one();
    }

    record Balance(long availableGold, long reservedGold) {
    }
}
