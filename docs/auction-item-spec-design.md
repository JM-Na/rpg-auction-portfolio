# 아이템 옵션·강화와 공개 경매 검색 설계

[#139](https://github.com/JM-Na/rpg-auction/issues/139)의 범위는 저장 구조, 기존 데이터 호환, 경매 등록 당시의 옵션·강화 보존, 공개 목록·상세 조회다. 현재 `item_definitions`는 종류의 코드·이름을 저장하고 `item_instances`는 소유자와 종류를 참조한다. 경매는 `item_instances.id`를 참조한다. 이름 검색 #37, 가입 아이템 지급 #45, 후보 QA #137, 입찰 결과 #138이 선행됐다. [현재 DB 구조](bidding-db-design.md#첫-마이그레이션의-테이블과-제약) · [공개 경매 API](auction-query-api.md)

## 저장 모델 선택

| 선택지 | 장점 | 비용 |
| --- | --- | --- |
| **정의 + 인스턴스 + 옵션 행 · 추천** | 공통 장비 정보와 개별 강화·옵션의 수명이 분리된다. 옵션 코드 FK, 코드별 중복 방지, 숫자 범위 비교를 SQL로 표현하기 쉽다. | 옵션을 읽으려면 자식 행을 조회한다. 공개 목록에서 결과를 경매 한 건으로 유지하도록 쿼리를 구성해야 한다. |
| 인스턴스의 강화 컬럼 + 옵션 `jsonb` | 옵션 종류를 추가할 때 행 형태를 유연하게 다룬다. 전체 옵션 문서를 한 번에 읽기 쉽다. | 키·값·단위를 일관되게 강제할 검증이 필요하다. 키 존재와 수치 범위 검색은 조건별로 인덱싱 방법을 검토해야 한다. [PostgreSQL 17 JSON 타입](https://www.postgresql.org/docs/17/datatype-json.html) |
| 인스턴스에 옵션별 컬럼 | 정해진 소수의 스탯을 읽는 SQL이 짧다. | 옵션 종류마다 컬럼·마이그레이션이 필요하고, 빈 값의 의미가 여러 컬럼에 퍼진다. |

- **기본 장비** `item_definitions`에 고유 코드와 표시 이름을 둔다. 같은 종류가 공유하는 기본 스탯이 필요해지면 정의에 둔다. 현재 데이터에는 코드와 이름을 사용한다.
- **개별 아이템** `item_instances.enhancement_level`에 현재 강화 단계를 둔다. `SMALLINT NOT NULL DEFAULT 0`, 허용 범위는 `0..15`다. `0`은 미강화다. 기존 아이템 ID, 소유자 FK와 보관 상태 규칙을 유지한다.
- **옵션** `item_option_definitions`에 코드·표시 이름·단위를 두고, `item_instance_options`에 아이템별 수치를 저장한다. `(item_id, option_code)`가 PK여서 같은 코드의 수치는 한 개다. 옵션 행 `0`건이 옵션 없음이다. 값은 `INTEGER` `1..10000`이다. 한 코드가 나타내는 단위는 고정하고, 다른 단위가 필요하면 새 코드를 추가한다.

| 초기 코드 | 단위 | 값의 해석 |
| --- | --- | --- |
| `ATTACK_POWER` | `POINTS` | `10`은 공격력 +10 |
| `CRITICAL_RATE` | `BASIS_POINTS` | `250`은 치명타 확률 +2.50%p, `10000`은 +100%p |

## 경매에 표시할 값

| 선택지 | 과거 경매에서 보이는 값 | 영향 |
| --- | --- | --- |
| 개별 아이템 현재값 조회 | 소유권 이전 뒤 해당 아이템을 강화하면 과거 경매에도 새 값이 보인다. | 복사 쓰기는 없고 쿼리가 짧다. 과거의 거래 조건을 재현하려면 별도 이력이 필요하다. |
| **등록 시 값 복사 · 추천** | 같은 아이템을 수정하고 다시 등록해도 각 경매는 등록 당시의 강화·옵션을 보여준다. | 강화 값과 작은 옵션 행 집합을 경매마다 저장한다. 등록 성공과 복사를 한 트랜잭션에서 커밋한다. |

`auctions.item_enhancement_level`과 `auction_item_options`에 등록 시점의 값을 저장한다. 등록 요청은 현재와 같이 `itemId`로 아이템을 지정한다. 값은 기존 등록 트랜잭션이 아이템 행을 잠그고 소유권과 `OPEN` 보관을 확인한 뒤 DB에서 읽는다. 신규 경매와 옵션 행 복사가 함께 실패하거나 함께 커밋돼야 한다. 같은 등록 요청의 재생은 원래 경매와 복사본을 재사용한다. 취소·정산은 이 값에 영향을 주지 않는다. [등록 저장소](../src/main/java/com/example/rpgauction/auction/RegistrationStore.java) · [경매 등록 API와 멱등성](bidding-db-design.md#경매-등록-api와-멱등성)

향후 개별 아이템의 강화·옵션 변경 경로는 같은 아이템 행을 잠그고 `OPEN` 보관 여부를 확인해야 한다. 마감 예정 시각이 지났더라도 정산 커밋 전 `OPEN`이면 보관 중이다. 첫 범위에서는 옵션·강화 변경 API와 강화 비용·확률은 후속 과제로 둔다. 새 검색 기능 검증에는 격리 환경의 데이터 픽스처를 사용한다. 기존 `itemName`과 `q`는 계속 정의의 조회 시점 이름을 사용한다.

## ERD

옵션·강화 관련 컬럼만 표시한다. `PK, FK`가 표시된 두 옵션 테이블의 키는 각각 두 컬럼을 합친 복합 PK다.

```mermaid
erDiagram
    MEMBERS ||..o{ ITEM_INSTANCES : owns
    MEMBERS ||..o{ AUCTIONS : sells
    ITEM_DEFINITIONS ||..o{ ITEM_INSTANCES : defines
    ITEM_INSTANCES ||..o{ AUCTIONS : listed_in
    ITEM_INSTANCES ||--o{ ITEM_INSTANCE_OPTIONS : has
    ITEM_OPTION_DEFINITIONS ||--o{ ITEM_INSTANCE_OPTIONS : defines
    AUCTIONS ||--o{ AUCTION_ITEM_OPTIONS : records
    ITEM_OPTION_DEFINITIONS ||--o{ AUCTION_ITEM_OPTIONS : defines

    MEMBERS {
        bigint id PK
    }
    ITEM_DEFINITIONS {
        bigint id PK
        text code UK
        text name
    }
    ITEM_INSTANCES {
        bigint id PK
        bigint item_definition_id FK
        bigint owner_member_id FK
        smallint enhancement_level "Current level, default 0"
    }
    ITEM_OPTION_DEFINITIONS {
        text code PK
        text display_name
        text unit
    }
    ITEM_INSTANCE_OPTIONS {
        bigint item_id PK, FK
        text option_code PK, FK
        integer value
    }
    AUCTIONS {
        bigint id PK
        bigint item_id FK
        bigint seller_id FK
        smallint item_enhancement_level "Level at registration, default 0"
        text status
        timestamptz ends_at
    }
    AUCTION_ITEM_OPTIONS {
        bigint auction_id PK, FK
        text option_code PK, FK
        integer value
    }
```

## 기존 데이터 이행과 복귀

| 선택지 | 적용 결과 |
| --- | --- |
| **기본값 컬럼과 빈 옵션 행 · 추천** | 기존 아이템과 모든 단계의 경매를 `+0`, 옵션 없음으로 읽는다. 기존 행과 FK를 보존한다. V7까지는 옵션·강화 값의 원본이 없으므로 기존 데이터를 이 값으로 해석할 수 있다. |
| NULL 도입 후 배치 이행 | 실제 값이 알려지지 않은 경우에는 `미확인`을 유지할 수 있다. 현재 데이터에서 이 상태를 도입하면 필터·상세·이전 앱의 처리 경우가 늘어난다. |
| 이름·종류에서 값을 추정해 일괄 채우기 | 별도의 원본이 있을 때만 정확히 이행할 수 있다. 현재 DB의 이름과 종류로 개별 옵션·강화 또는 과거 등록값을 복원할 수 없다. |

1. Flyway V8에서 `item_instances`와 `auctions`에 상수 기본값 `0`인 강화 컬럼을 추가한다. 새 옵션 카탈로그만 초기화하고 두 옵션 테이블은 빈 상태로 시작한다. 기존 행의 ID·소유권·입찰·Gold·정산 결과를 검증 전후로 대조한다. PostgreSQL 17의 상수 기본값은 기존 행을 하나씩 갱신하는 작업을 피할 수 있다. 실제 규모의 DDL 락과 `CHECK` 검증 비용은 배포 준비 때 확인한다. [Flyway V8](../src/main/resources/db/migration/V8__add_auction_item_specs.sql) · [PostgreSQL 17 컬럼 추가](https://www.postgresql.org/docs/17/ddl-alter.html#DDL-ALTER-ADDING-A-COLUMN) · [ALTER TABLE 잠금과 검증](https://www.postgresql.org/docs/17/sql-altertable.html#SQL-ALTERTABLE-NOTES)
2. 기존 `INSERT`에서 새 컬럼을 생략하면 `0`이 적용된다. 같은 볼륨에서 이전 앱으로 복귀해 회원 가입, 옵션 없는 아이템 등록, 거래 조회가 가능한지 검증한다. 새 마이그레이션 이력과 옵션 데이터를 보존한 뒤 새 앱으로 다시 올려 조회를 대조한다. [Flyway 복귀 리허설](staging-deployment.md#staging-https-실행-경로와-flyway-복귀)
3. 구버전과 신버전이 함께 쓰는 구간에는 옵션·강화가 들어간 실제 아이템의 발급·변경을 보류한다. 해당 데이터가 활성화되면 구버전의 등록 쓰기가 잘못된 기본값을 저장할 수 있고, 구버전 화면은 거래 조건에 포함된 옵션·강화를 표시할 수 없다. 이 상태에서는 복사와 사양 표시를 지원하는 릴리스로 복귀한다. 호환 릴리스가 없으면 판매 등록과 입찰을 제한한 상태에서 호환 버전으로 복구하는 절차를 먼저 준비한다. 호환되는 쓰기와 복귀 경로가 준비돼야 옵션·강화가 있는 운영 데이터를 발급한다.

## 공개 검색 계약

`GET /auctions`의 기존 `q`, `phase`, `limit`, `cursor`를 유지한다. 유효 단계 기본값은 `BIDDING`이다. 추가 조건은 모두 **AND**다. 검색 대상은 경매 등록 당시의 옵션과 강화 수치다.

| 파라미터 | 허용값 | 생략 시 |
| --- | --- | --- |
| `minEnhancement` / `maxEnhancement` | 포함 경계인 `0..15`의 ASCII 정수. 한쪽만 지정할 수 있고 양쪽을 지정하면 `min <= max` | 해당 경계 미적용 |
| `hasOptions` | `true`는 옵션 한 개 이상, `false`는 옵션 없음. 소문자 `true`·`false`만 허용 | 옵션 유무 전체 |
| `option` | 코드와 최소값을 `CODE:MIN`으로 지정. 서로 다른 코드 최대 2개까지 파라미터 반복을 허용한다. 카탈로그의 대문자 코드와 `1..10000`의 ASCII 정수를 사용 | 수치 조건 없음 |

- `option=ATTACK_POWER:10&option=CRITICAL_RATE:250`은 공격력 10 이상 **그리고** 치명타 확률 250bp 이상이다. 두 조건이 같은 경매의 등록 옵션에서 각각 충족돼야 한다. 코드의 옵션 행이 없으면 해당 조건에 일치하지 않는다. `&`는 각각의 파라미터를 연결하며, `:`는 URL에서 `%3A`로 인코딩해도 된다.
- `hasOptions=false&maxEnhancement=0`에는 `+0`이고 옵션이 없는 경매가 들어간다. 강화된 아이템에도 옵션이 없을 수 있다. `hasOptions=false`와 `option`의 조합은 `400`이다. `hasOptions=true`는 개별 옵션 조건과 함께 주어지면 동일한 존재 조건이 이미 충족되므로 정규화할 때 생략한다.
- 예시 `GET /auctions?q=검&minEnhancement=3&maxEnhancement=5&option=ATTACK_POWER%3A10&option=CRITICAL_RATE%3A250`은 입찰 가능 단계, 이름에 `검`을 포함, `+3..+5` 및 두 옵션을 모두 충족하는 경매를 반환한다.
- 반복 허용은 `option`만 해당한다. 먼저 개수를 확인해 두 개를 초과하면 `TOO_MANY_OPTIONS`로 응답한다. 최대 개수 안에서는 잘못된 코드·형식·수치를 `INVALID_OPTION`, 유효한 같은 코드의 반복은 `DUPLICATE_OPTION`으로 처리한다. 단일 필드 반복은 기존 `DUPLICATE_PARAMETER`, 미지원 파라미터는 `UNKNOWN_PARAMETER`다. 강화 값의 형식·범위는 각각 `INVALID_INTEGER`·`OUT_OF_RANGE`, 역전된 범위는 `maxEnhancement`의 `INVALID_RANGE`, 옵션 유무 오입력·충돌은 `hasOptions`의 `INVALID_BOOLEAN`·`CONFLICTING_FILTERS`로 응답한다. 기존 `400 AUCTION_QUERY_INVALID_REQUEST`와 `errors` 형식을 사용한다. [기존 오류 계약](auction-query-api.md#오류)

첫 범위는 옵션별 최소값과 AND를 지원한다. OR, 숫자 상한, 옵션 수치순 정렬은 별도 요구가 생기면 조건 의미와 실행 계획을 함께 검토한다.

## 목록·상세 응답

기존 필드와 `Cache-Control: no-store`를 유지하고 중첩 `itemSpec`을 추가한다. 목록은 비교에 필요한 강화 단계와 옵션 개수를, 상세는 옵션 코드·표시 이름·단위·값을 모두 제공한다. 상세의 옵션 배열은 코드 오름차순으로 고정한다. 기존 경매와 옵션 없는 신규 경매는 옵션 개수 `0`, 상세 옵션 배열 `[]`를 반환한다. 공개 응답에는 기존 공개 범위와 아이템 사양만 담는다. [기존 공개 필드](auction-query-api.md#상세-조회와-공개-필드)

| 위치 | `itemSpec` 예시 |
| --- | --- |
| 목록 항목 | `{"enhancementLevel":4,"optionCount":2}` |
| 상세 | `{"enhancementLevel":4,"optionCount":2,"options":[{"code":"ATTACK_POWER","name":"공격력","unit":"POINTS","value":10},{"code":"CRITICAL_RATE","name":"치명타 확률","unit":"BASIS_POINTS","value":250}]}` |

## 정렬·커서 호환

- 정렬은 `(ends_at, id)` ASC다. ID는 숫자로 비교하고 다음 페이지는 마지막 위치에 엄격한 `>` 조건을 적용한다. 필터를 먼저 적용하고 `limit + 1`개 경매를 읽는다. 다음 커서는 실제 반환된 마지막 경매로 만든다.
- 추가 필터가 없는 요청은 현행 v1(이름 없음)과 v2(이름 있음)의 형식·검증·발급을 유지한다. 추가 필터가 있는 요청은 **v3**을 사용한다. 추가 필터의 명시적 범위는 기본값을 포괄하더라도 요청 조건에 포함한다. v1·v2와 v3은 각자의 조건 범위에서만 사용할 수 있다.
- v3은 `3|<조건 해시>|<endsAt>|<auctionId>`를 패딩 없는 Base64URL로 인코딩한다. 조건 해시는 UTF-8 정규 배열의 SHA-256을 패딩 없는 Base64URL로 표현한다. 배열의 순서는 `[phase, q, minEnhancement, maxEnhancement, hasOptions, [[optionCode,minValue],...]]`다. `phase`는 유효 기본값을 반영하고 `q`는 기존과 같은 앞뒤 공백 제거·영문 대소문자 규칙을 사용한다. 생략한 단일 필드는 `null`, 옵션이 없으면 `[]`다. 숫자는 정수로 직렬화하고 옵션은 코드순으로 정렬한다. 공백 없는 JSON으로 직렬화한다.
- 옵션 순서나 숫자의 선행 0만 달라지면 같은 커서를 사용할 수 있다. 정규화 이후 필터를 추가·제거·변경하면 이전 커서는 `400`의 `INVALID_CURSOR`로 처리한다. `limit`은 해시 입력에서 제외해 같은 조건에서 바꿀 수 있다. v3도 기존 입력 길이, UTC 시각의 PostgreSQL 마이크로초 정밀도, 양의 BIGINT, 정규 인코딩 검증을 따른다. 페이지마다 새 DB 스냅샷을 읽는다. [현행 커서 동작](auction-query-api.md#정렬과-페이지) · [현재 인코딩 코드](../src/main/java/com/example/rpgauction/auction/query/AuctionQueryController.java)
- 화면에서 필터 적용 시 이전 결과와 커서를 비우고 첫 페이지를 조회한다. 상세에서 목록으로 돌아가거나 로그인 후 상세로 복귀할 때 `q`, `phase`, 강화 범위, 옵션 유무와 `option`의 반복 값을 복원한다. `cursor`는 복귀 URL의 검색 조건에 넣지 않는다. [현재 복귀 경로 처리](../frontend/src/market/marketRoutes.ts)

## 조회 계획과 인덱스

옵션 수치와 존재 여부는 경매별 `EXISTS`·`NOT EXISTS`로 확인한다. 여러 옵션 행을 먼저 펼쳐 목록의 경매 수를 세면 행이 중복될 수 있다. 검색 조건을 모두 적용한 다음 페이지를 자르고, 목록에 포함할 옵션 개수는 페이지에 들어온 경매만 집계한다. 상세는 한 경매의 옵션 행을 한 번에 읽는다. 모든 값은 R2DBC 바인딩으로 전달한다.

1. 기준안은 기존 `OPEN`의 `(ends_at, id)` 인덱스와 새 옵션 테이블의 `(auction_id, option_code)` PK를 사용한다. `EXPLAIN (ANALYZE, BUFFERS)`로 필터 없음, 옵션 없음, 희소 옵션 한 개와 두 개 조합, 강화 범위, `q`·비기본 단계와 짧고 깊은 커서를 비교한다. 기존 이름 검색의 5천 경매를 회귀 기준으로 사용하고, 5만 경매 분포에서도 비교한다. [기존 이름 검색 실행 계획](auction-query-api.md#이름-검색-실행-계획) · [OPEN 인덱스](../src/main/resources/db/migration/V3__index_open_auctions_for_settlement.sql)
2. 희소 옵션에서 많은 경매를 건너뛴다면 `(option_code, value, auction_id)` B-tree로 옵션 후보를 찾는 계획을 비교한다. 강화 필터는 실제 선택도와 마감 정렬 비용을 함께 측정한다. 선행 컬럼에 범위가 걸리는 인덱스로 마감순 정렬까지 해결한다고 가정하지 않는다. 추가 인덱스는 첫·후속 페이지의 실제 행 수, 버퍼, 쓰기·공간 비용이 개선되는 경우에 제안한다. [PostgreSQL 17 복합 인덱스](https://www.postgresql.org/docs/17/indexes-multicolumn.html)

### 2단계 실행 계획 검증

PostgreSQL 17 Testcontainers에서 5천·5만 경매를 각각 채운 뒤 `ANALYZE`를 실행했다. 운영 목록과 같은 SQL에 `LIMIT 21`을 바인딩해 첫 페이지, 첫 응답의 마지막 항목 직후, 전체 마감순 위치의 90% 지점을 비교했다. 아래는 로컬 전체 빌드에서 측정한 PostgreSQL 실행 시간(ms)이다. 첫 페이지에 결과가 20건 이하인 경우에도 같은 SQL의 후속 탐색 비용을 보기 위해 마지막 결과를 경계로 측정했다.

| 조건 | 5천 건 첫 / 다음 | 5만 건 첫 / 다음 / 90% 지점 |
| --- | ---: | ---: |
| 기본 입찰 가능 | 0.10 / 0.11 | 0.10 / 0.10 / 0.12 |
| 이름만 | 3.59 / 0.22 | 3.59 / 3.75 / 3.60 |
| 옵션 없음 | 0.12 / 0.12 | 0.12 / 0.12 / 0.13 |
| 희소 옵션 한 개 | 1.47 / 1.53 | 1.25 / 1.30 / 1.31 |
| 희소 옵션과 두 번째 옵션 조합 | 0.44 / 0.42 | 2.94 / 2.86 / 2.77 |
| 강화 범위 | 0.10 / 0.12 | 0.11 / 0.11 / 0.11 |
| 대기 단계·이름·강화·옵션 조합 | 0.21 / 0.21 | 0.18 / 0.19 / 0.21 |

- 5만 건 기본 조회는 첫·다음 페이지가 `auctions_open_settlement_order`를 사용했다. 다음 페이지의 인덱스 조건에는 `(ends_at, id)` 경계가 들어갔다. 옵션 개수는 잘라낸 21행에만 복합 PK로 읽었고, 공유 버퍼 적중은 첫 123개·다음 122개였다.
- 5만 건에서 희소 옵션 조건 두 개를 결합하면 PostgreSQL이 옵션 행을 먼저 스캔해 후보를 해시 조인하고, 경매 PK로 조회한 뒤 마감순을 정렬했다. 첫 페이지의 정렬 입력은 77행, 공유 버퍼 적중은 첫 1,079개·다음 1,018개였다. 이번 단계는 기존 인덱스를 사용한다.

`./gradlew test --tests '*AuctionQueryIntegrationTest.explainsFirstAndFollowingPublicPages'`로 재현할 수 있다. 원문 실행 계획은 Gradle 테스트 보고서에서 해당 테스트 클래스의 표준 출력에 남는다. [실행 계획 통합 테스트](../src/test/java/com/example/rpgauction/auction/query/AuctionQueryIntegrationTest.java)

## 검증 기준과 구현 순서

| 검사 | 통과 기준 |
| --- | --- |
| **Flyway 이행·복귀** | V7에 기존 회원·아이템, 입찰 있는 `OPEN`, 정산·유찰·취소 경매를 준비한다. 적용 후 ID·Gold·소유권·입찰·정산 결과와 V1–V7 이력을 대조한다. 기존 경매·신규 가입 아이템이 `+0`과 옵션 없음으로 읽히고, 같은 볼륨 이전 앱 복귀 및 옵션 없는 등록이 통과한다. 옵션이 있는 신규 DB의 백업·복원에서 강화·옵션 복사본도 대조한다. |
| **제약과 등록 트랜잭션** | 코드 FK, 복합 PK 중복, 강화·옵션 수치의 양 끝과 범위 밖을 검증한다. 같은 종류의 두 아이템에 서로 다른 값을 넣고 각각 등록해 복사본을 확인한다. 옵션 저장 실패 시 등록 전체가 롤백되고 멱등 재요청은 복사본을 중복 생성하지 않는다. 정산·소유권 이전 뒤 아이템을 바꾸어 재등록해도 이전 경매의 값은 보존된다. |
| **검색과 페이지** | 옵션 0개·한 개·두 개, 부분 충족과 값 경계, 옵션 없이 강화된 아이템과 `+0` 강화 범위를 검증한다. 이름·단계와 합성한 요청, 같은 마감 시각의 숫자 ID 순서, `limit + 1`, 중복·누락, 빈 목록과 마지막 커서를 확인한다. v1·v2와 같은 조건의 v3, 정규화 동등성, 조건 변경·제거·추가 시 `INVALID_CURSOR`를 대조한다. |
| **HTTP·화면** | 필드 타입·기존 계약·개인 필드 미노출과 `400` 오류 예시, 기존 조회 타임아웃·재시도 응답을 검증한다. Playwright에서 필터 초기화·더 보기·상세/로그인 복귀 시 반복 옵션 유지와 늦게 도착한 이전 목록 무시를 검사한다. 실제 API Web smoke에서 옵션·강화가 다른 샘플을 등록해 검색과 상세를 확인하고 기존 입찰·정산 및 #138 결과도 회귀 검증한다. |

구현 순서는 **① Flyway와 제약·이전 앱 복귀 ② 등록 시 복사와 공개 조회·실행 계획 ③ 검색 UI와 실제 API 회귀**다. 1단계에서는 SQL로 기본값과 옵션 행을 검증한다. 공개 API의 `itemSpec`과 필터, 등록 시 스냅샷 쓰기는 2단계에서 적용한다.

### V8 이행 검증 기록

- PostgreSQL 17 Testcontainers의 `PostgresConnectionTest` 8건이 통과했다. V7에 준비한 낙찰·예약 입찰·유찰·취소 경매에서 강화 기본값 및 옵션 없음, 입찰·요청 키·Gold·아이템 소유권의 보존, V1–V7 이력 일치와 V8 재실행을 확인했다.
- 격리 HTTPS 리허설에서 `15b28d9`의 이전 앱에서 V8 후보로 전환한 뒤 이전 앱으로 복귀하고 V8 후보를 다시 기동했다. 같은 PostgreSQL 컨테이너·시작 시각·볼륨을 사용했고 V1–V8과 V8 적용 후 스키마를 보존했다. HTTPS 재로그인 후 낙찰 500 Gold 이력, 예약 200 Gold 경매, 자산 조회가 일치했다. 복귀한 이전 앱에서 가입과 판매 등록으로 생긴 행도 SQL에서 `+0`과 옵션 없음으로 읽혔다. [검증에 사용한 복귀 리허설](staging-deployment.md#staging-https-실행-경로와-flyway-복귀)
