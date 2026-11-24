package com.example.rpgauction.member;

import java.time.Instant;
import java.time.OffsetDateTime;

import lombok.RequiredArgsConstructor;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Repository;
import reactor.core.publisher.Mono;

/**
 * 가입의 PostgreSQL 쓰기 쿼리를 제공한다. 트랜잭션 경계는 {@link SignupService}가 관리하고,
 * 회원 행을 생성해 받은 ID를 자격 증명, 지갑과 지급 아이템에서 참조한다.
 */
@Repository
@RequiredArgsConstructor
class SignupStore {

    private static final long BONUS = 1_000;
    private static final long GOLD_LIMIT = 1_000_000_000_000_000L;
    private static final String STARTER_ITEM_CODE = "STARTER_DAWNPATH_SWORD";
    private final DatabaseClient db;

    /** 트랜잭션에 한해 고정 락 대기 한도와 요청에서 남은 처리 시간을 적용한다. */
    Mono<Void> setTimeouts(long timeoutMillis) {
        return db.sql("""
                SELECT set_config('lock_timeout', '2s', true),
                       set_config('transaction_timeout', :timeout, true)
                """).bind("timeout", timeoutMillis + "ms").fetch().one().then();
    }

    /** 응답에 사용할 ID와 시각은 DB에 실제로 저장된 값을 받는다. */
    Mono<Member> createMember(String displayName) {
        return db.sql("""
                INSERT INTO members (display_name, created_at)
                VALUES (:displayName, statement_timestamp())
                RETURNING id, display_name, created_at
                """).bind("displayName", displayName)
                .map((row, metadata) -> new Member(row.get("id", Long.class),
                        row.get("display_name", String.class),
                        row.get("created_at", OffsetDateTime.class).toInstant())).one();
    }

    Mono<Void> saveCredentials(long memberId, String loginId, String passwordHash) {
        return db.sql("""
                INSERT INTO member_credentials (member_id, login_id, password_hash)
                VALUES (:memberId, :loginId, :passwordHash)
                """).bind("memberId", memberId).bind("loginId", loginId)
                .bind("passwordHash", passwordHash).fetch().rowsUpdated().then();
    }

    /** 보유량 확인과 증가를 단일 UPDATE로 처리해 동시 가입에서도 전체 Gold 한도를 지킨다. */
    Mono<Long> issueBonus() {
        return db.sql("""
                UPDATE gold_supply SET outstanding_gold = outstanding_gold + :bonus
                WHERE id = 1 AND outstanding_gold <= :lastEligible
                """).bind("bonus", BONUS).bind("lastEligible", GOLD_LIMIT - BONUS)
                .fetch().rowsUpdated().flatMap(rows -> rows == 1 ? Mono.just(BONUS) : noBonus());
    }

    /** 갱신이 없으면 한도 부족과 보유량 행 누락을 구분한다. 누락은 트랜잭션 실패로 처리한다. */
    private Mono<Long> noBonus() {
        return db.sql("SELECT id FROM gold_supply WHERE id = 1")
                .map((row, metadata) -> 0L).one()
                .switchIfEmpty(Mono.error(new IllegalStateException("Missing gold_supply singleton")));
    }

    /** 실제 지급한 보너스를 가용 잔액에 담고, 예약 잔액은 0으로 시작한다. */
    Mono<Void> createWallet(long memberId, long bonus) {
        return db.sql("""
                INSERT INTO wallets (member_id, available_gold, reserved_gold)
                VALUES (:memberId, :bonus, 0)
                """).bind("memberId", memberId).bind("bonus", bonus).fetch().rowsUpdated().then();
    }

    /** V7의 아이템 정의를 고유 코드로 찾아 지급한다. 정의가 누락되면 가입을 롤백한다. */
    Mono<Void> grantStarterItem(long memberId) {
        return db.sql("""
                INSERT INTO item_instances (item_definition_id, owner_member_id)
                SELECT id, :memberId FROM item_definitions WHERE code = :code
                """).bind("memberId", memberId).bind("code", STARTER_ITEM_CODE)
                .fetch().rowsUpdated().flatMap(rows -> rows == 1 ? Mono.empty()
                        : Mono.error(new IllegalStateException("Missing signup starter item definition")));
    }

    record Member(long id, String displayName, Instant createdAt) {
    }
}
