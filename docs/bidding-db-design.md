# 입찰 ERD 및 DB 쓰기 경로

[DB 설계 이슈 #1](https://github.com/JM-Na/rpg-auction/issues/1) · [등록 이슈 #7](https://github.com/JM-Na/rpg-auction/issues/7) · [취소 이슈 #9](https://github.com/JM-Na/rpg-auction/issues/9) · [마감·정산 이슈 #11](https://github.com/JM-Na/rpg-auction/issues/11) · [입찰 요구사항](bidding-requirements.md)

Gold 보존, 입찰 변경의 원자성, 확정 거절의 저장, 멱등성 키 범위는 기존 합의를 따른다. **마감과 정산은 한 트랜잭션**에서 처리하고, **신규 입찰은 필요한 락을 모두 얻은 뒤의 DB 시각**으로 판정한다. **등록 후 5분간 판매자만 취소할 수 있으며**, 입찰 기간은 유예가 끝나는 시점부터 시작한다. 아이템 보관, 회원·지갑 동시 생성, 멱등성 복합 FK, Gold의 타입과 한도, 트랜잭션 격리 수준과 락 기준은 확정 사항이다. 미결정 항목은 아래에 따로 표시한다.

## ERD 후보

아래는 초기 설계에서 채택한 경매 거래 테이블과 V2에서 추가한 등록 요청 키다. 회원 인증에 사용하는 V4의 자격 증명 테이블은 회원 설계에서 설명한다. [자격 증명 저장 구조](member-auth-design.md#자격-증명-저장-구조)

```mermaid
erDiagram
    MEMBERS ||--|| WALLETS : owns
    MEMBERS ||--o{ AUCTIONS : sells
    MEMBERS ||--o{ BIDS : places
    MEMBERS ||--o{ BID_REQUESTS : submits
    MEMBERS ||--o{ ITEM_INSTANCES : owns
    ITEM_DEFINITIONS ||--o{ ITEM_INSTANCES : defines
    ITEM_INSTANCES ||--o{ AUCTIONS : listed_in
    AUCTIONS ||--o{ BIDS : records
    AUCTIONS ||--o{ BID_REQUESTS : receives
    BIDS o|--o| AUCTIONS : is_current_for
    BIDS o|--o| BID_REQUESTS : is_result_of

    MEMBERS {
        bigint id PK "GENERATED ALWAYS AS IDENTITY"
        string display_name
        timestamptz created_at
    }
    WALLETS {
        bigint member_id PK, FK
        bigint available_gold
        bigint reserved_gold
    }
    GOLD_SUPPLY {
        smallint id PK "single row"
        bigint outstanding_gold
    }
    AUCTIONS {
        bigint id PK "GENERATED ALWAYS AS IDENTITY"
        bigint seller_id FK
        uuid registration_request_id "unique with seller_id"
        bigint item_id FK
        bigint starting_bid_gold
        string status
        timestamptz listed_at
        timestamptz starts_at
        timestamptz ends_at
        timestamptz finalized_at "nullable while OPEN"
        bigint current_bid_id FK "nullable"
    }
    ITEM_DEFINITIONS {
        bigint id PK "GENERATED ALWAYS AS IDENTITY"
        string code UK
        string name
    }
    ITEM_INSTANCES {
        bigint id PK "GENERATED ALWAYS AS IDENTITY"
        bigint item_definition_id FK
        bigint owner_member_id FK
    }
    BIDS {
        bigint id PK "GENERATED ALWAYS AS IDENTITY"
        bigint auction_id FK
        bigint bidder_id FK
        bigint amount
        timestamptz accepted_at
    }
    BID_REQUESTS {
        bigint member_id PK, FK
        bigint auction_id PK, FK
        uuid request_id PK
        bigint requested_amount
        string outcome
        bigint bid_id FK "nullable"
    }
```

| 테이블 | 역할 및 제약 |
| --- | --- |
| `members` | 표시 이름과 생성 시각을 저장한다. 판매자·입찰자·아이템 소유자, 지갑과 멱등성 요청은 내부 회원 ID인 `members.id`를 참조한다. 가입 중복은 정규화한 `member_credentials.login_id`의 유일 제약으로 판별한다. |
| `wallets` | `member_id`를 PK이자 FK로 써서 회원당 지갑을 최대 하나로 제한한다. 회원과 지갑을 같은 트랜잭션에서 생성한다. `available_gold`와 `reserved_gold`는 각각 0 이상이며, 가입 시 예약 잔액은 0이고 가용 잔액은 보너스 지급 여부에 따라 1,000 또는 0이다. |
| `gold_supply` | 시스템의 전체 보유량을 추적하는 단일 행이다. `id = 1` 제약과 PK로 행을 하나로 제한하고, 빈 DB에는 초기값 0으로 생성한다. `outstanding_gold`는 전체 지갑의 가용·예약 Gold 합과 일치해야 하며, `NOT NULL`과 `CHECK`로 0 이상 `10^15` 이하로 제한한다. |
| `auctions` | 판매자(`seller_id → members.id`), 등록 아이템(`item_id → item_instances.id`), 시작가(`starting_bid_gold`, 필수), 상태, 등록·입찰 시작·마감 예정 시각, 마감·취소 처리 시각(`finalized_at`), 현재 최고 입찰을 담는다. 시작가는 `1 <= starting_bid_gold <= 1000000000`이다. 아이템당 `OPEN` 경매는 최대 하나이며 종료된 경매 이력은 여러 건일 수 있다. `listed_at < starts_at < ends_at`를 보장한다. `finalized_at`은 `OPEN`이면 NULL, `CLOSED` 또는 `CANCELLED`이면 필수다. 첫 입찰 전 `current_bid_id`는 NULL이다. `(id, current_bid_id)`가 `bids(auction_id, id)`를 참조한다. |
| `item_definitions` | 아이템 종류별로 고유 코드와 이름을 저장한다. 같은 종류의 검 여러 개가 정의 하나를 참조한다. |
| `item_instances` | 실제 소유·경매 등록 단위인 개별 아이템이다. 종류는 `item_definition_id`, 소유자는 `owner_member_id`로 참조한다. 보관 여부는 해당 아이템의 `OPEN` 경매 존재로 판정한다. 소유자는 낙찰 정산 전까지 판매자로 유지한다. |
| `bids` | 성공한 입찰의 이력을 추가한다. `bidder_id`는 `members.id`를 참조하고 금액은 `1 <= amount <= 1000000000`이다. 최고 입찰 참조용 `UNIQUE (auction_id, id)`, 멱등성 결과 참조용 `UNIQUE (auction_id, bidder_id, id)`를 둔다. |
| `bid_requests` | PK는 `(member_id, auction_id, request_id)`이고 `request_id`는 `UUID`다. `member_id`는 요구사항의 `userId`에 해당한다. 성공 결과의 `(auction_id, member_id, bid_id)`는 `bids(auction_id, bidder_id, id)`를 참조한다. `outcome`은 필수이고, 성공일 때만 `bid_id`가 있도록 `CHECK`하며 NULL이 아닌 `bid_id`에는 유일성을 둔다. 거절은 사유를 기록한다. 같은 키의 다른 금액은 기존 결과를 덮어쓰지 않는다. |

`auctions(item_id) WHERE status = 'OPEN'` 부분 유일 인덱스로 아이템이 두 경매에 동시에 보관되는 것을 DB에서 막는다. 유예 중인 경매와 마감 시각이 지났으나 정산이 커밋되지 않은 경매도 `OPEN`에 포함된다. 보관 상태를 아이템에 따로 저장하지 않는다. V2는 등록용 `registration_request_id UUID`와 `UNIQUE (seller_id, registration_request_id)`를 추가했다.

### 추가 테이블을 검토할 조건

| 테이블 후보 | 도입 기준 |
| --- | --- |
| `gold_movements` | 초기 지급·예약·해제·정산 등 Gold 변동 이력을 조회하거나 잔액을 대사해야 할 때 검토한다. 도입한다면 지갑과 원장 기록을 같은 트랜잭션에 쓴다. |
| `auction_settlements` | 수수료, 여러 지급 항목, 별도 정산 영수증이 필요할 때 검토한다. 현재는 마감된 경매와 최고 입찰 이력에서 상태·구매자·판매자·금액을 확인할 수 있다. |
| `inventory_slots` 또는 별도 예약 테이블 | 보관함·슬롯·수량 등 위치 모델이 필요하면 인벤토리 테이블을, 경매 외의 예약이나 별도 예약 수명 주기가 필요하면 예약 테이블을 검토한다. 지금은 아이템 소유권과 `OPEN` 경매, 지갑과 최고 입찰로 표현한다. |

이 후보들은 현재 쓰기 경로의 필수 테이블로 포함하지 않는다. 회원 정보와 아이템 종류는 참조의 기준이고, 입찰과 마감에서는 지갑·경매·입찰·요청 기록·개별 아이템이 변경 대상이다.

최고가와 최고 입찰자는 `current_bid_id`가 가리키는 불변의 `bids` 행에서 읽는다. `OPEN` 경매의 현재 최고 입찰 금액이 해당 경매에서 예약한 Gold다. 마감 시각이 지났어도 정산이 커밋되기 전에는 예약을 유지한다. 마감 후 같은 참조는 낙찰 이력으로 남으며 활성 예약 합계에는 포함하지 않는다. 경매별 예약 합계와 `wallets.reserved_gold`의 일치는 같은 트랜잭션의 갱신과 통합 테스트로 검증한다.

본인 입찰 내역은 V5의 `(bidder_id, accepted_at DESC, id DESC)` 인덱스를 사용한다. 경매별 입찰 이력에 필요한 `(auction_id, accepted_at, id)` 인덱스는 해당 조회 기능을 구현할 때 검토한다. 마감 배치의 조회는 V3의 `(ends_at, id) WHERE status = 'OPEN'` 부분 인덱스를 사용한다. [내 입찰 내역 조회 계약](my-bids-query-api.md)

내 판매 경매 목록은 세션의 회원 ID로 `auctions.seller_id`를 제한하고 `(listed_at, id)` 내림차순으로 읽는다. 아이템이 낙찰자에게 이전된 뒤에도 판매자와 경매의 관계는 `auctions.seller_id`에 남는다. Flyway V6에 판매자 조건, 최신순 정렬, 커서 범위를 지원하는 `auctions (seller_id, listed_at DESC, id DESC)` B-tree 인덱스를 추가한다. 구현 시 전체 단계와 `phase` 필터의 실행 계획을 검증한다. [내 판매 경매 목록 조회 계약](my-auctions-query-api.md)

## Gold 타입과 상한

- 가용·예약 잔액, 시작가, 성공 입찰 금액, 기록하는 요청 금액에 `BIGINT`를 쓴다. 시작가와 성공 입찰 금액은 `NOT NULL`과 범위 `CHECK`로 **1~1,000,000,000 Gold**를 보장한다. 입찰 요청의 금액이 이 범위를 벗어나면 `400`으로 처리하고 멱등성 결과를 저장하지 않는다.
- 모든 지갑의 가용·예약 Gold를 합한 전체 보유량은 **10^15 Gold** 이하다. 가입 보너스를 포함해 새 Gold를 만드는 경로는 `gold_supply`의 단일 행을 갱신하고, 지갑 지급과 함께 커밋하거나 롤백한다.
- 건별 상한은 지갑별 보유 한도가 아니다. 입찰·예약 해제·마감 정산은 기존 Gold를 이동하므로 전체 보유량을 바꾸지 않으며, 이 경로에서 전체 잔액을 합산하거나 전역 락을 획득할 필요는 없다. 낙찰 대금도 판매자 지갑에 건별 상한을 다시 적용하지 않는다.

## 입찰 유예와 시간 경계

등록에 필요한 락을 획득한 뒤 DB 시각을 한 번 읽어 `listed_at`으로 기록한다. 그 시점에 `starts_at = listed_at + 5분`과 `ends_at = starts_at + 선택한 12시간 또는 24시간`을 함께 계산해 저장한다. 예를 들어 10:00에 12시간 경매를 등록하면 10:05에 입찰이 시작하고 22:05에 마감한다.

등록 직후부터 마감 또는 취소까지 저장 상태를 `OPEN`으로 두고, DB 시각과 저장된 시각을 비교해 유예 중과 입찰 중을 구분한다. 입찰 시작을 위해 별도 상태 갱신 작업을 두지 않는다. 아래의 시각은 각 작업에 필요한 락을 획득한 뒤 읽은 DB 시각이다.

| `OPEN` 경매의 구간 | 판매자 등록 취소 | 신규 입찰 |
| --- | --- | --- |
| `시각 < starts_at` | 허용 | 시작 전이므로 거절 |
| `starts_at <= 시각 < ends_at` | 거절 | 다른 입찰 조건 충족 시 허용 |
| `ends_at <= 시각` | 거절 | 입찰 기한 만료로 거절 |

## 회원 가입과 Gold 발행 쓰기 경로

전체 보유량의 컬럼명은 `gold_supply.outstanding_gold`로 확정한다. 모든 지갑의 가용·예약 Gold를 합한 값이다. 향후 Gold를 소각하면 이 값은 줄지만 누적 발행량은 그대로다.

| 경로 | 읽기·락 | 쓰기 |
| --- | --- | --- |
| 신규 가입, 한도 충분 | 회원 신규 생성 확인, `gold_supply` 단일 행을 조건부 갱신, 샘플 아이템 정의 조회 | 회원과 자격 증명을 생성하고, 전체 보유량을 1,000 늘리는 변경과 가용 1,000·예약 0 Gold 지갑, 샘플 아이템 1개를 함께 저장한다. |
| 신규 가입, 남은 한도 1,000 미만 | 동일한 조건부 갱신에서 한도 부족 확인, 샘플 아이템 정의 조회 | 회원과 자격 증명, 가용·예약 잔액이 모두 0인 지갑, 샘플 아이템 1개를 함께 저장한다. |
| 이미 생성된 회원의 가입 재시도 | 기존 가입 여부 확인 | 기존 중복 가입 정책에 따라 처리한다. |

회원·자격 증명 생성, 조건부 보유량 증가, 지갑 생성, 샘플 아이템 지급은 같은 트랜잭션에서 처리한다. 새 회원을 만든 경우에만 보너스와 아이템 지급을 시도한다. 양의 지급액에 대해 `outstanding_gold <= 한도 - 지급액`일 때만 증가시키는 단일 `UPDATE`를 실행한다. `READ COMMITTED`에서 같은 행을 갱신하는 요청은 앞선 갱신이 끝날 때까지 기다리고, PostgreSQL은 갱신된 행에서 조건을 다시 평가한다. `gold_supply` 행 누락이나 DB 오류가 발생하면 가입을 롤백한다. [PostgreSQL 17 격리 수준](https://www.postgresql.org/docs/17/transaction-iso.html)

Flyway V7에서 `item_definitions`에 **새벽길 연습검**(`STARTER_DAWNPATH_SWORD`) 정의 한 건을 등록한다. 가입에서는 고유 코드로 정의 ID를 조회해 `item_instances` 행 한 건을 생성한다. `item_definition_id`는 이 정의를, `owner_member_id`는 신규 회원을 참조한다. 신규 아이템은 인벤토리에서 `AVAILABLE`로 보이고 기존 경매 등록 경로를 사용할 수 있다. 지급이 실패하면 해당 가입의 회원, 자격 증명, 지갑, Gold 보유량 갱신과 아이템 쓰기를 모두 롤백한다. [신규 가입 샘플 아이템 지급](member-auth-design.md#신규-가입-샘플-아이템-지급)

## 공통 락 순서

기존 회원의 지갑에 새 Gold를 지급하는 경로는 전체 보유량 행을 먼저 갱신한 뒤 지갑을 변경한다. 입찰·취소·마감·정산에서는 전체 보유량 행을 사용하지 않는다. 거래에 필요한 지갑은 임의 삭제하지 않는다. 경매 등록 시 판매자 지갑의 존재를 확인한다.

1. **입찰·취소·마감**은 **기존 경매 → 필요한 지갑(회원 ID 오름차순, 중복 제거) → 필요한 아이템** 순서로 잠근다. 입찰은 아이템 락을 사용하지 않고 취소는 지갑 락을 사용하지 않는다. 유찰 마감은 지갑 락을 사용하지 않는다. 마감 배치는 후보 ID를 조회한 뒤 경매 한 건씩 별도 트랜잭션에서 실제 상태와 기한을 다시 확인한다.
2. **등록·일반 인벤토리 변경**은 아이템을 먼저 잠근다. 잠근 다음 **별도 일반 `SELECT`**로 해당 아이템의 `OPEN` 경매를 확인한다. 보관 중이면 변경을 거절한다. 아이템을 잠근 상태에서 기존 경매나 지갑을 다시 잠그지 않는다. 마감이 경매를 잠근 채 같은 아이템을 기다리는 상황에서 순서를 역전시키면 교착될 수 있다.

경매 쓰기 트랜잭션은 `READ COMMITTED`를 사용한다. 경매·지갑·아이템을 잠글 때 PK와 FK 참조 대상 키를 변경하지 않는 경로의 기본 행 락은 `FOR NO KEY UPDATE`다. 이 모드와 합의한 획득 순서를 함께 적용한다. 키 변경이나 삭제를 도입하는 경로는 필요한 락을 별도로 검토한다. 실제 DDL에서 외래 키 검사가 획득하는 락과의 상호작용도 검증한다. [PostgreSQL 17 행 락](https://www.postgresql.org/docs/17/explicit-locking.html)

## 입찰 API와 멱등성 기록

JSON 본문에서 `requestId`(UUID)와 `amount`를 받는다. `requestId`는 DB의 `bid_requests.request_id`에 대응하고, 요청을 구분하는 범위는 기존과 같은 `(member_id, auction_id, request_id)`다. 먼저 JSON·UUID·금액 범위를 검증한다. 유효한 요청은 대상 경매를 잠금 조회한 뒤 기존 결과를 확인하고, 신규 요청에 대해서만 입찰 조건을 판정한다.

| 처리 결과 | HTTP 응답 | `bid_requests` 처리 |
| --- | --- | --- |
| 입찰 성공 | `201 Created` | `ACCEPTED`와 입찰 ID를 같은 트랜잭션에서 기록한다. |
| 경매 상태·입찰 가능 시간·상대 금액 조건 불충족, 잔액 부족, 현재 최고 입찰자의 증액 | `409 Conflict` | 정상 거절 결과를 기록하고 커밋한다. |
| 판매자의 자기 경매 입찰 | `403 Forbidden` | 정상 거절 결과를 기록하고 커밋한다. |
| 유효한 요청의 같은 키와 같은 금액 | 기존 `201`, `409` 또는 `403` | 기존 결과를 반환한다. |
| 유효한 요청의 같은 키와 다른 금액 | `409 BID_REQUEST_CONFLICT` | 기존 결과를 유지한다. |
| 잘못된 JSON·UUID·금액 형식 또는 금액 범위 위반 | `400 BID_INVALID_REQUEST` | DB 입찰 처리를 시작하지 않으며 결과를 저장하지 않는다. |
| 대상 경매 없음 | `404 BID_AUCTION_NOT_FOUND` | 경매 행을 찾을 수 없으면 결과를 저장하지 않고 종료한다. |

일시적 실패의 `503` 응답과 같은 요청 ID·금액으로 재시도하는 규칙은 [입찰 전체 처리 제한과 오류 응답](#입찰-전체-처리-제한과-오류-응답)을 따른다.

### 성공 응답

커밋된 입찰은 `201 Created`와 `Location: /auctions/{auctionId}/bids/{bidId}`를 반환한다. 입찰자 본인은 이 URI에서 승인 당시 기록을 조회할 수 있다. [입찰 상세 조회 계약](bid-detail-query-api.md)

```json
{
  "bidId": "481",
  "auctionId": "72",
  "requestId": "97ea9d15-431a-490c-bb16-80528e2e08fe",
  "amount": 500,
  "acceptedAt": "2026-11-19T01:30:00Z"
}
```

`bidId`와 `auctionId`는 `BIGINT` 정밀도를 보존하도록 JSON 문자열로 반환한다. `requestId`는 UUID 문자열이고 `amount`는 정수 Gold다. `acceptedAt`은 필요한 락을 모두 획득한 뒤 입찰을 승인한 DB 판정 시각이며, `bids.accepted_at`에 저장한 값을 UTC로 직렬화한다. 같은 키와 금액의 성공 재요청에는 저장된 입찰 기준으로 같은 본문과 `Location`을 반환한다.

### 정상 거절 응답

정상 거절은 아래 사유 코드를 `bid_requests.outcome`에 저장하고, 커밋 후 Problem Details(`application/problem+json`)로 응답한다.

| 사유 | HTTP | `code` |
| --- | --- | --- |
| 가용 Gold 부족 | `409 Conflict` | `BID_INSUFFICIENT_GOLD` |
| 첫 입찰이 시작가 미만 | `409 Conflict` | `BID_BELOW_STARTING_PRICE` |
| 기존 최고가 이하 | `409 Conflict` | `BID_NOT_ABOVE_CURRENT_PRICE` |
| 입찰 시작 전 | `409 Conflict` | `BID_AUCTION_NOT_STARTED` |
| 입찰 기한 만료 또는 이미 마감 | `409 Conflict` | `BID_AUCTION_ENDED` |
| 취소된 경매 | `409 Conflict` | `BID_AUCTION_CANCELLED` |
| 현재 최고 입찰자가 다시 입찰 | `409 Conflict` | `BID_ALREADY_HIGHEST` |
| 판매자의 자기 경매 입찰 | `403 Forbidden` | `BID_SELLER_NOT_ALLOWED` |

```json
{
  "title": "Conflict",
  "status": 409,
  "code": "BID_INSUFFICIENT_GOLD",
  "detail": "가용 Gold가 부족합니다.",
  "requestId": "97ea9d15-431a-490c-bb16-80528e2e08fe",
  "retryable": false
}
```

`retryable: false`는 같은 요청의 결과가 확정됐다는 뜻이다. 같은 키와 금액으로 재요청하면 당시의 상태와 사유 코드를 반환한다. 잔액 충전이나 입찰 시작 후처럼 조건이 달라져 새 입찰을 제출하려면 새 `requestId`를 사용한다.

### 입력·대상·요청 키 오류

세 오류의 응답 형식은 Problem Details(`application/problem+json`)다. 본문에 `title`, `status`, `code`, `detail`, `retryable: false`를 담고, 유효한 UUID를 읽을 수 있을 때만 `requestId`를 포함한다. 유효한 입력을 처리한 뒤 발생하는 `404`와 금액 충돌 `409`에는 `requestId`가 포함된다. `retryable: false`는 같은 요청을 그대로 자동 재시도해도 해결되지 않는다는 의미다.

| 상황 | HTTP | `code` | 클라이언트 동작 |
| --- | --- | --- | --- |
| 잘못된 JSON, UUID, 금액 형식 또는 금액 범위 위반 | `400 Bad Request` | `BID_INVALID_REQUEST` | `errors`를 보고 입력을 수정한다. |
| 대상 경매 없음 | `404 Not Found` | `BID_AUCTION_NOT_FOUND` | 경매 ID를 확인하거나 목록을 새로고침한다. |
| 같은 요청 키와 다른 금액 | `409 Conflict` | `BID_REQUEST_CONFLICT` | 기존 결과를 확인하려면 원래 요청 ID와 금액을 사용한다. 새 금액으로 입찰하려면 새 요청 ID를 사용한다. |

`errors` 배열은 `400`에만 포함하며, 각 항목에 오류 `code`와 식별할 수 있을 때 `field`를 담는다. 잘못된 UUID는 `requestId`의 `INVALID_UUID`, 금액 범위 위반은 `amount`의 `OUT_OF_RANGE`로 표시한다. JSON 자체를 읽을 수 없으면 `field` 없이 `MALFORMED_JSON`을 사용한다.

```json
{
  "title": "Bad Request",
  "status": 400,
  "code": "BID_INVALID_REQUEST",
  "detail": "입찰 요청의 입력값을 확인해 주세요.",
  "retryable": false,
  "errors": [
    { "field": "requestId", "code": "INVALID_UUID" }
  ]
}
```

`400`과 `404`는 멱등성 결과를 저장하지 않는다. 금액 충돌 `409`는 새 결과를 저장하지 않고 기존 결과를 유지한다.

## 입찰에서 읽고 쓰는 행

입찰 서비스는 요청 한 번의 DB 작업을 R2DBC `TransactionalOperator`로 감싼다. 진입점에 바깥 트랜잭션을 두지 않고, 재시도는 이 경계 밖에 둔다. 정상 거절은 거절 기록을 저장한 뒤 결과 값으로 완료해 커밋한다. 데드락 오류(`40P01`)는 안에서 처리하지 않고 경계 밖으로 전파한다. 롤백이 끝난 다음, 같은 요청 ID로 새 트랜잭션에서 경매 락부터 다시 수행한다. [Spring의 TransactionalOperator](https://docs.spring.io/spring-framework/reference/data-access/transaction/programmatic.html) · [PostgreSQL 17 오류 코드](https://www.postgresql.org/docs/17/errcodes-appendix.html)

`READ COMMITTED`에서 먼저 PK로 대상 경매를 `FOR NO KEY UPDATE`로 잠근다. 그다음 **별도 SQL 문에서** `bid_requests`를 읽어 대기 중 다른 트랜잭션이 커밋한 결과를 볼 수 있게 한다. 보관된 동일 키를 먼저 검사해야, 경매가 마감된 뒤에도 기존 성공이나 거절을 그대로 재생할 수 있다. 신규 요청만 현재 상태와 최고 입찰을 확인하고 필요한 지갑을 공통 순서에 따라 잠근다. [PostgreSQL 17 격리 수준](https://www.postgresql.org/docs/17/transaction-iso.html)

신규 요청의 입찰 금액은 건별 상한을 포함한 허용 범위 안에 있어야 한다. 경매 락을 얻은 뒤 판매자와 현재 최고 입찰자를 확인한다. 요청자가 둘 중 하나와 같으면 입찰을 거절한다. 최고 입찰이 없으면 요청 금액을 등록된 시작가와 비교하고, 최고 입찰이 있으면 그 금액과 비교한다. 추월당한 회원의 재입찰은 일반 신규 입찰과 동일하게 처리한다.

| 경로 | 읽기·락 | 쓰기 |
| --- | --- | --- |
| 첫 입찰 성공 | 경매 락, 멱등성 키 조회, 요청가가 `starting_bid_gold` 이상인지 확인, 신규 입찰자 지갑 락 | 신규 지갑의 가용 Gold를 예약으로 이동. `bids` 추가, `auctions.current_bid_id` 갱신, 성공 결과 추가. |
| 다른 사용자가 최고 입찰자 교체 | 경매 락, 멱등성 키·기존 최고 입찰 조회, 요청가가 기존 최고가를 초과하는지 확인, 신규·기존 입찰자 지갑 락 | 신규 입찰 금액 예약, 기존 최고 입찰 금액 해제. 새 입찰 추가, 경매의 참조 갱신, 성공 결과 추가. |
| 판매자 본인 입찰 또는 현재 최고 입찰자의 증액 | 경매 락, 멱등성 키 조회, 판매자 또는 현재 최고 입찰자와 요청자 비교. 지갑 락은 필요하지 않다. | 거절 결과만 저장한다. 기존 최고 입찰과 Gold 예약은 유지한다. |
| 상태·입찰 가능 시간·금액 조건 거절 | 경매 락, 멱등성 키·필요한 경우 기존 최고 입찰 조회. 시간 판정에 앞서 해당 요청에 필요한 락을 획득. | 시작 전, 기한 만료 등 사유가 담긴 거절 결과 추가. |
| 잔액 부족 | 위 공통 절차로 필요한 지갑을 잠근 뒤 신규 입찰자의 가용 잔액 확인 | 거절 결과만 추가. 기존 최고 입찰자의 예약은 유지. |
| 동일 키, 동일 요청 | 경매 락, 기존 결과 조회 | 기존 결과 반환. |
| 동일 키, 다른 금액 | 경매 락, 기존 요청 금액 조회 | 충돌 응답. 기존 결과 유지. |
| 데드락으로 롤백된 요청 재처리 | 같은 키로 새 트랜잭션 시작. 경매, 요청 결과, 현재 최고 입찰과 잔액을 다시 읽음. | 재검증 결과에 따라 성공 또는 거절을 커밋. 기존 확정 결과가 있으면 그대로 반환. |

성공한 입찰과 결과는 모두 같은 트랜잭션에서 커밋한다. 성공 결과를 삽입할 때 요청 금액과 입찰 금액은 같은 값에서 기록하고, 복합 외래 키로 결과가 같은 경매와 회원의 입찰을 가리키도록 보장한다. 정상 거절은 결과만 저장하고 커밋한다. 같은 경매의 입찰 경로가 모두 경매 락부터 획득하면 같은 멱등성 키의 신규 처리가 직렬화되고, PK가 DB에서도 중복 삽입을 차단한다. 대상 경매가 없으면 `404`를 반환하며 경매를 참조할 멱등성 행은 삽입하지 않는다. 데드락 재시도는 [확정된 재시도 정책](#입찰-재시도와-락-대기-제한)을 따른다.

신규 입찰은 필요한 락을 모두 얻은 뒤 `clock_timestamp()`를 한 번 읽는다. `OPEN`이고 `starts_at <= 판정 시각 < ends_at`일 때만 입찰할 수 있다. 락 대기 중 마감에 도달하면 거절하며, 기한 전에 판정을 통과했다면 커밋이 기한을 지나도 유효하다. 유예 중에 확정된 거절도 같은 요청 키로 재시도하면 그대로 반환한다. 입찰이 시작된 뒤 다시 입찰하려면 새 요청 키를 사용한다. 이미 닫힌 경매나 동일 키 재요청은 추가 지갑 락 없이 처리할 수 있다. [PostgreSQL 17 날짜·시간 함수](https://www.postgresql.org/docs/17/functions-datetime.html)

## 경매 등록 API와 멱등성

`POST /auctions`의 JSON 본문은 다음 형식이다. `itemId`는 양의 BIGINT를 표현하는 문자열이고, `startingBidGold`는 1~1,000,000,000 사이의 정수다. `durationHours`는 정수 12 또는 24이며 `requestId`는 필수 UUID다. 판매자는 인증 정보에서 식별한다.

```json
{
  "itemId": "471",
  "startingBidGold": 500,
  "durationHours": 12,
  "requestId": "97ea9d15-431a-490c-bb16-80528e2e08fe"
}
```

등록이 커밋되면 `201 Created`와 `Location: /auctions/72`를 반환한다. `auctionId`와 `itemId`는 JSON 문자열이며 시각은 UTC로 직렬화한다. 이 URI를 익명으로 조회하면 해당 경매의 현재 단계와 최고가를 확인할 수 있다. [경매 상세 조회 계약](auction-query-api.md#상세-조회와-공개-필드)

```json
{
  "auctionId": "72",
  "itemId": "471",
  "requestId": "97ea9d15-431a-490c-bb16-80528e2e08fe",
  "startingBidGold": 500,
  "status": "OPEN",
  "listedAt": "2026-11-19T10:00:00Z",
  "startsAt": "2026-11-19T10:05:00Z",
  "endsAt": "2026-11-19T22:05:00Z"
}
```

오류는 Problem Details(`application/problem+json`) 형식으로 `title`, `status`, `code`, `detail`, `retryable`을 반환한다. 파싱 가능한 유효한 UUID가 있으면 `requestId`를 포함한다. 입력 오류인 `400`에만 `errors` 배열을 담고, 각 항목에 `code`와 식별 가능한 경우 `field`를 둔다.

| 조건 | HTTP | `code` | `retryable` |
| --- | --- | --- | --- |
| 잘못된 JSON, 아이템 ID, 시작가, 기간 또는 UUID | `400 Bad Request` | `AUCTION_INVALID_REQUEST` | `false` |
| 아이템이 없거나 판매자 소유가 아님 | `404 Not Found` | `AUCTION_ITEM_NOT_FOUND` | `false` |
| 아이템이 이미 `OPEN` 경매에 보관 중 | `409 Conflict` | `AUCTION_ITEM_ALREADY_LISTED` | `false` |
| 같은 판매자의 확정 키에 다른 등록 내용 | `409 Conflict` | `AUCTION_REQUEST_CONFLICT` | `false` |
| 락 대기 초과 (`55P03`) | `503 Service Unavailable` | `AUCTION_REGISTRATION_LOCK_TIMEOUT` | `true` |
| 전체 처리 시간 초과 (PostgreSQL의 `25P04` 포함) | `503 Service Unavailable` | `AUCTION_REGISTRATION_PROCESSING_TIMEOUT` | `true` |
| 데드락 (`40P01`) | `503 Service Unavailable` | `AUCTION_REGISTRATION_DEADLOCK` | `true` |

`503`은 `Retry-After: 1`을 포함한다. 클라이언트는 1초 뒤 같은 `requestId`와 같은 등록 내용으로 재시도한다. 전체 제한이 커밋과 겹쳤다면 등록이 이미 반영됐을 수 있으며, 이 경우 다음 요청에 기존 성공 응답을 반환한다.

성공한 등록은 경매 행의 `registration_request_id`에 요청 UUID를 저장한다. `(seller_id, registration_request_id)`의 유일성은 상태와 관계없이 적용된다. 입력 검증 후 이 키로 먼저 조회하고 아이템 ID, 시작가, `ends_at - starts_at`에서 구한 기간을 비교한다. 모두 같으면 저장된 등록 데이터로 기존 `201`, 등록 당시 본문, 같은 `Location`을 재생한다. 본문의 `status`는 등록 당시의 `OPEN`이며, 이후 경매 상태나 아이템 소유권이 바뀌어도 같은 응답을 반환한다. 등록 당시의 아이템·시작가·시각과 요청 키를 보존한다. 같은 키로 유효한 등록 내용을 바꾸면 `409 AUCTION_REQUEST_CONFLICT`를 반환하고 기존 결과를 유지한다.

경매와 성공 결과는 같은 행으로 커밋한다. 아이템 락을 기다리는 사이 다른 요청이 같은 키를 확정할 수 있으므로, 락을 얻은 뒤 소유권이나 보관 여부로 거절하기 전에 확정 결과를 별도 SQL로 다시 조회한다. 같은 판매자가 동일 키로 서로 다른 아이템을 동시에 등록하면 판매자별 유일 키가 중복 삽입을 막는다. 경합에서 패한 요청은 새 경매를 남기지 않고 이미 커밋된 경매를 조회해 재생 또는 충돌을 판정한다. 정상 거절과 일시적 실패는 결과를 저장하지 않는다. 성공 기록이 없는 요청은 이후 재요청에서 현재 조건으로 다시 판정한다.

### 경매 등록 처리 제한

락 획득 한 건당 `lock_timeout`을 **2초**로 설정한다. 전체 **5초** 제한은 인증과 입력 검증 후 첫 DB 연결을 기다리는 시점부터 적용하며, 락·쿼리·롤백·커밋을 포함한다. PostgreSQL의 정리 제한과 연결 오류 판정은 [입찰 전체 처리 제한](#입찰-전체-처리-제한과-오류-응답)과 같은 기준을 쓴다. 데드락은 트랜잭션을 롤백하고 서버에서 자동 재시도하지 않는다. 커밋 전에 실패해 롤백되면 경매와 요청 키가 모두 남지 않는다.

## 경매 등록 취소 API와 중복 처리

`POST /auctions/{auctionId}/cancel`의 경로 인자로 양의 BIGINT 경매 ID를 받는다. 요청 본문과 `requestId`가 없는 요청이며, 요청 회원은 인증 정보에서 식별한다.

최초 취소가 커밋되거나 같은 판매자가 이미 취소된 경매를 다시 요청하면 `200 OK`를 반환한다. `auctionId`는 JSON 문자열이고 `cancelledAt`은 그 경매의 최초 `finalized_at`을 UTC로 직렬화한 값이다.

```json
{
  "auctionId": "72",
  "status": "CANCELLED",
  "cancelledAt": "2026-11-19T10:03:00Z"
}
```

등록·입찰 API와 같은 Problem Details 형식을 취소의 `400`, `403`, `404`, `409`, `503`에도 사용한다. 이 요청의 오류에는 `requestId` 항목이 없고, `retryable`은 `503`에서만 `true`다. 경매 ID 검증에 실패하면 `400`의 `errors`에 해당 필드를 담는다.

| 조건 | HTTP | `code` |
| --- | --- | --- |
| 잘못된 경매 ID | `400 Bad Request` | `AUCTION_CANCEL_INVALID_REQUEST` |
| 인증 정보 없음 | `401 Unauthorized` | — |
| 대상 경매 없음 | `404 Not Found` | `AUCTION_NOT_FOUND` |
| 판매자가 아닌 회원 | `403 Forbidden` | `AUCTION_CANCEL_FORBIDDEN` |
| 이미 마감된 경매 | `409 Conflict` | `AUCTION_CANCEL_ALREADY_CLOSED` |
| 유예가 끝난 `OPEN` 경매 | `409 Conflict` | `AUCTION_CANCEL_WINDOW_EXPIRED` |
| 락 대기 초과 (`55P03`) | `503 Service Unavailable` | `AUCTION_CANCEL_LOCK_TIMEOUT` |
| 전체 처리 초과 (`25P04` 또는 시한 도달 후 `08006` 포함) | `503 Service Unavailable` | `AUCTION_CANCEL_PROCESSING_TIMEOUT` |
| 데드락 (`40P01`) | `503 Service Unavailable` | `AUCTION_CANCEL_DEADLOCK` |

취소 트랜잭션은 먼저 경매를 `FOR NO KEY UPDATE`로 잠그고 판매자를 확인한다. 같은 판매자가 요청했고 상태가 이미 `CANCELLED`라면, 저장된 상태와 최초 `finalized_at`으로 응답을 재구성한다. 동시 취소 요청은 경매 락으로 순서가 정해지고, 뒤따른 요청은 앞선 커밋의 결과를 반환한다. 유예 종료 및 해당 아이템의 이후 재등록과 관계없이 기존 경매의 결과를 사용한다. 중복 처리는 경매 행의 상태와 시각을 사용한다.

신규 취소는 `OPEN` 경매의 아이템을 이어서 잠근 뒤 `clock_timestamp()`를 한 번 읽는다. `판정 시각 < starts_at`이면 `CANCELLED`와 판정 시각인 `finalized_at`을 같은 쓰기로 확정한다. 판정 시각이 `starts_at`과 같거나 이후이면 입찰 건수와 관계없이 거절한다. 락을 기다리는 동안 유예가 끝난 경우에도 이 기준을 적용한다.

### 경매 등록 취소 처리 제한

락 획득 한 건당 **2초**, 요청 전체 **5초**를 적용한다. 전체 제한은 인증 및 입력 검증 이후 DB 연결 대기부터 시작해 락·쿼리·롤백·커밋을 포함한다. PostgreSQL 트랜잭션 정리 제한과 연결 오류 판정은 [입찰 전체 처리 제한](#입찰-전체-처리-제한과-오류-응답)과 같은 기준을 쓴다. 시한 전의 `08006`은 연결 실패로 전파한다.

세 가지 일시적 실패는 Problem Details의 `retryable: true`와 `Retry-After: 1`을 반환한다. 데드락은 트랜잭션을 롤백하고 서버에서 자동 재시도하지 않는다. 클라이언트는 1초 뒤 같은 판매자 인증으로 같은 경매 ID에 취소를 다시 요청한다. 전체 제한과 커밋이 겹쳐 이미 취소됐다면 최초 `cancelledAt`을 담은 `200`을 반환한다. 이전 시도가 롤백됐다면 새 트랜잭션에서 상태와 DB 시각을 다시 확인하고, 그사이 유예가 끝난 `OPEN` 경매는 `409 AUCTION_CANCEL_WINDOW_EXPIRED`로 거절한다.

## 마감 배치와 정산

마감 스케줄러는 이전 배치가 완료된 후 **5초**를 기다렸다가 다음 배치를 실행한다. 전체 순회를 시작할 때 PostgreSQL 시각을 한 번 읽어 순회 기준으로 고정한다. 매 배치는 `status = 'OPEN' AND ends_at <= 순회 기준 시각`인 경매 중 마지막 조회 위치보다 뒤에 있는 후보를 `(ends_at, id)` 오름차순으로 최대 **20건** 조회한다. 후보 조회는 쓰기 트랜잭션과 분리하고, 경매마다 별도 쓰기 트랜잭션을 사용해 조회 순서대로 순차 처리한다. 입찰 기한은 스케줄러 실행 시각과 관계없이 `ends_at`이다.

조회 위치는 마지막으로 시도를 마친 경매의 `(ends_at, id)`다. 성공·건너뜀·실패 모두 개별 시도가 끝날 때 위치를 전진시킨다. 후보 조회 자체가 실패하면 기존 조회 위치와 순회 기준 시각을 유지한다. 조회 결과가 **20건 미만**이면 해당 후보를 모두 시도한 뒤 위치와 기준 시각을 초기화하고, 다음 배치에서 새 순회를 시작한다. 결과가 정확히 20건이면 다음 배치가 같은 기준 시각과 이어지는 위치를 사용한다. 조회 위치와 기준 시각은 메모리에 보관한다. 앱 재시작 후 처음부터 조회하면 기한이 지난 `OPEN` 경매가 다시 후보가 된다.

경매 행을 먼저 잠그고 상태와 기한을 다시 확인한다. 이미 `CLOSED`·`CANCELLED`이거나 DB 시각이 `ends_at`보다 이르면 변경 없이 종료한다. DB 시각이 `ends_at`과 같은 순간부터 마감을 처리할 수 있다.

| 경로 | 추가 락 | 같은 트랜잭션에서 확정하는 변경 |
| --- | --- | --- |
| 낙찰 | 낙찰자와 판매자 지갑을 회원 ID 오름차순으로 잠근 뒤 아이템 행 락 | 낙찰자의 예약 Gold에서 최고 입찰 금액을 차감해 판매자의 가용 Gold에 더한다. 아이템을 낙찰자에게 이전하고 `current_bid_id`를 보존한다. 경매의 `CLOSED` 상태와 DB 처리 시각인 `finalized_at`을 기록한다. |
| 유찰 | 아이템 행 락 | 경매의 `CLOSED` 상태와 `finalized_at`을 기록한다. Gold와 소유권을 유지한다. |

두 경로 모두 `CLOSED`의 커밋으로 열린 경매의 아이템 보관을 해제한다. 이후 실제 소유자가 아이템을 다시 등록할 수 있다. 같은 경매의 동시 마감은 경매 락으로 실행 순서가 정해지며, 뒤따른 작업은 확정된 상태와 최초 `finalized_at`을 유지한다.

개별 경매에서 커밋 전 실패가 발생하면 Gold, 아이템, 경매 변경을 함께 롤백한다. 배치는 남은 후보를 계속 처리한다. 해당 경매가 기한이 지난 `OPEN` 상태로 남아 있으면 다음 **전체 순회**에서 새 트랜잭션으로 재처리한다. 연결 오류와 커밋이 겹쳐 이미 `CLOSED`라면 후속 조회에서 후보에서 제외되고, 같은 경매를 직접 다시 마감해도 변경 없이 종료한다.

### 배치 조회 시한

- 후보 조회는 연결 대기, 필요한 DB 기준 시각 조회, 후보 페이지 수집 및 읽기 트랜잭션 종료까지 총 **5초**로 제한한다. 시간 초과 시 일부 수집된 후보를 폐기하고 정산과 통계 조회를 건너뛴다. 조회 위치와 이미 확보한 기준 시각을 보존해 다음 배치에서 이어서 조회한다. 기준 시각 조회 중 시간 초과됐다면 다음 배치에서 새 시각을 읽는다. 정상 빈 페이지는 순회를 마치고 지연 통계를 조회한다.
- 지연 통계는 개별 경매 시도가 모두 끝난 뒤, 연결 대기부터 읽기 트랜잭션 종료까지 별도 **2초**로 제한한다. 시간 초과돼도 커밋된 정산과 처리 집계는 보존한다. 통계가 실패하거나 생략되면 `oldestOverdueMs=unavailable`을 남긴다. 정상 조회에서 미정산 경매가 없을 때 값은 `0`이다. 두 조회는 같은 배치에서 즉시 재시도하지 않는다.
- 두 조회는 각각 별도 읽기 트랜잭션에서 실행한다. 연결을 얻은 뒤 앱 시한의 남은 시간에 정리 여유 **50ms**를 더해 현재 트랜잭션의 PostgreSQL `transaction_timeout`을 설정한다. 앱에서 조회를 취소한 뒤에도 서버에서 대기 중인 SQL을 정리하기 위한 시한이다. [PostgreSQL 트랜잭션 시한](https://www.postgresql.org/docs/17/runtime-config-client.html#GUC-TRANSACTION-TIMEOUT)

### 개별 처리 제한과 운영 로그

경매 한 건의 락 대기 제한은 획득 한 건당 **2초**, 전체 처리 제한은 **5초**다. 전체 시간에는 DB 연결 대기, 락, 쿼리, 롤백과 커밋이 포함된다. PostgreSQL의 트랜잭션 정리 제한과 처리 시한의 연결 오류 판정은 [입찰 전체 처리 제한](#입찰-전체-처리-제한과-오류-응답)과 같은 기준을 사용한다. 데드락과 시간 초과는 같은 배치에서 즉시 재시도하지 않는다.

| 수준 | 기록 항목 |
| --- | --- |
| `INFO` | 배치 ID, 조회·낙찰·유찰·건너뜀·개별 정산 실패 건수, 배치 소요 시간, 가장 오래된 미정산 경매의 지연 시간, 후보 조회와 지연 통계의 단계별 결과 |
| `WARN` | 조회 타임아웃의 배치 ID, 단계, 제한과 소요 시간, 후보 조회인 경우 기준 시각과 커서. 개별 정산의 락 대기 초과·전체 처리 초과·데드락이면 경매 ID, 예정 마감 시각, 실패 사유, 확인 가능한 SQLSTATE와 시도 소요 시간 |
| `ERROR` | 후보·통계의 일반 조회 오류. 지갑 누락, 낙찰 대금에 필요한 예약 Gold 부족, 아이템 소유권 불일치 등 정산 불변식 위반의 경매 ID, 실패 단계와 원인 예외 |

정상 마감은 배치 요약에 집계한다. 미정산 경매는 DB 시각이 `ends_at`에 도달한 `OPEN` 행이다. 가장 오래된 미정산 경매의 지연 시간을 밀리초로 내림하고, 미정산 경매가 있으면 최소 `1`로 기록한다. 정확히 마감 시각이거나 지연 시간이 1ms 미만인 경우에도 미정산 경매가 없는 정상 조회의 `0`과 구분된다.

### 정산 운영 알림

#136의 범위는 배치 지연·실패를 운영자가 확인할 수 있도록 판정하고, 발생과 회복을 전달하는 것이다. `AuctionSettlementBatch`가 완료 시 기존 `INFO` 요약에 사용하는 `batchId`, `fetched`, `failed`, `elapsedMs`, `oldestOverdueMs`, `candidateQuery`, `lagQuery`를 판정에도 전달한다. 요약을 만드는 시점의 값을 사용하면 로그 문구나 출력 형식이 달라져도 같은 기준으로 판정할 수 있다. 요약마다 한 번만 평가하며, 시도별 `WARN`·`ERROR`는 같은 `batchId`의 원인 확인에 사용한다. [이슈 #136](https://github.com/JM-Na/rpg-auction/issues/136) · [배치 요약 코드](../src/main/java/com/example/rpgauction/auction/AuctionSettlementBatch.java)

#### 판정과 회복

`failed`는 개별 경매 정산의 실패 건수다. 후보 조회 실패는 `candidateQuery`로 별도 판정한다. `lagQuery=OK`와 0 이상의 숫자가 함께 들어올 때 지연을 관측한 것으로 본다. `0`은 마감 후 `OPEN`으로 남은 경매가 없다는 뜻이고 `unavailable`은 지연을 알 수 없다는 뜻이다. 스케줄러가 배치를 끝낸 뒤 5초를 기다리므로, 표의 연속 횟수는 완료된 배치 수다.

| 상황 | 발생 기준 | 회복 기준 |
| --- | --- | --- |
| 정상 또는 일시적 지연 | 두 조회가 `OK`, `failed=0`, 지연이 60초 미만이면 일상 배치 요약을 남긴다. 단발성 장애와 임계치에 도달하기 전 관측은 기존 로그로 확인한다. | 활성 알림이 있으면 해당 행의 회복 기준을 적용한다. |
| 후보 조회 반복 실패 | `candidateQuery=TIMEOUT` 또는 `ERROR`가 3배치 연속이다. 두 결과가 섞여도 후보 조회 실패 한 종류로 집계한다. | `candidateQuery=OK`가 2배치 연속이다. 빈 페이지도 성공한 조회에 포함한다. |
| 개별 정산 반복 실패 | 후보 조회가 성공한 최근 5배치 중 3배치 이상에서 `failed>0`이고 현재 배치도 실패한 경우다. 성공 배치는 최대 5개만 보관하고, 후보 조회가 실패한 배치는 이 창에서 제외한다. 순회 중 정상 페이지가 섞여도 반복 실패를 감지한다. | 2배치 연속으로 후보 조회가 `OK`, `failed=0`이고 관측한 지연이 30초 미만이다. 회복 시 이전 실패 기록을 비워 다시 발생 기준을 평가한다. |
| 지연 누적 | 관측한 `oldestOverdueMs >= 60_000`이 3배치 연속이다. 정상 처리 건수가 있어도 오래된 미정산 경매가 남는지 확인한다. | 관측한 `oldestOverdueMs < 30_000`이 2배치 연속이다. 30초 이상 60초 미만은 활성 상태를 유지한다. |
| 통계 조회 불가 | 실제 지연 통계 조회의 `lagQuery=TIMEOUT` 또는 `ERROR`가 3배치 연속이다. | 숫자 지연을 정상 조회한 배치가 2회 연속이다. 지연이 여전히 크면 지연 누적 알림은 각각의 기준으로 판정한다. |

- 후보 타임아웃의 `lagQuery=SKIPPED`는 후보 실패 알림에 반영한다. 통계 조회 실패 횟수에는 포함하지 않는다. 일반 후보 오류 뒤 통계가 실제로 실행되면 그 결과를 독립적으로 판정한다.
- 지연을 관측하지 못한 배치는 지연의 발생·회복 연속 횟수를 끊고 활성 알림을 유지한다. `SKIPPED`는 통계 조회 불가의 발생·회복 연속 횟수도 끊는다. 후보 조회 실패 또는 지연 관측 불가는 개별 정산 반복 실패의 회복 연속 횟수를 끊는다. 조회 상태와 값이 맞지 않는 요약은 진단 로그로 확인하고 해당 신호를 관측 불가로 처리한다.
- 60초와 30초의 서로 다른 경계는 임계값 주변을 오갈 때의 알림 반복을 줄인다. 이 값과 연속 횟수는 첫 릴리스의 초기값이다. 통합 QA에서 배치 소요 시간과 정상 지연을 측정해 조정 여부를 판단한다. [릴리스 후보 통합 QA #137](https://github.com/JM-Na/rpg-auction/issues/137)

#### 중복 방지와 전달

- 환경과 알림 종류별로 정상, 발생 대기, 활성, 회복 대기 상태를 메모리에 둔다. 최근 완료 `batchId` 64개를 기록해 같은 요약이 다시 들어오면 카운터를 한 번만 전진시킨다. 하나의 장애에 동일한 알림 ID를 붙이고 `발생`과 `회복` 전환에서 각각 한 번만 전송 대기열에 넣는다. 회복 후 발생 기준을 다시 충족하면 새 알림 ID로 발송한다.
- 단일 스케줄러 인스턴스를 기준으로 한다. 재시작 후 새 배치부터 다시 집계하므로 계속된 장애는 임계치에 도달하면 다시 알릴 수 있다. 재시작 자체로 회복을 발송하지 않는다. 인스턴스 간 중복 방지와 배치 요약이 전혀 나오지 않는 프로세스·수집기 장애는 별도 가용성 감시가 필요하다.
- 판정과 전송 등록은 기존 배치 요약 시점에 한다. 전송은 별도 작업자가 최대 32건의 대기열에서 처리한다. HTTP 시도 한 건에는 총 3초 제한을 둔다. 전송 오류와 대기열 초과는 알림 ID를 포함한 운영 로그로 확인한다. 배치는 전송 대기열에 즉시 등록을 시도한 뒤 종료하며, 알림 판정은 이미 수집한 배치 요약만 사용한다.

| 수신 방식 | 사용 범위 |
| --- | --- |
| 전환 로그 | 기본 개발·CI에서 사용한다. 발생·회복과 전송 진단은 앱 로그에서 `batchId`와 알림 ID로 확인한다. |
| 비공개 Discord 채널의 HTTPS Webhook | 스테이징 수신 채널이다. 운영 담당자와 릴리스 QA 담당자가 같은 채널에서 발생·회복과 대응 기록을 확인한다. 환경별로 명시적으로 켜고 Webhook URL은 배포 비밀값으로 주입한다. [스테이징 알림 설정](staging-deployment.md#정산-운영-알림-켜기) |
| 이메일 또는 별도 알림 시스템 | 수신자 분리, 당직 또는 인스턴스 간 상태 공유가 필요할 때 검토한다. |

Webhook 메시지에는 환경, 릴리스 SHA, 알림 종류·ID, 발생 또는 회복 시각, `batchId`, 실패 건수, 지연과 조회 상태, 로그 확인 위치를 넣는다. 멘션을 비활성화하고 전송 본문과 전송 진단에서 Webhook URL·자격 증명·회원 정보를 제외한다. Discord 전송은 `wait=true`로 확인한다. HTTP 클라이언트의 TCP 오류 자동 재시도를 끄고, `429` 응답만 제공된 재시도 시각을 지켜 최초 등록 후 30초 안에서 한 번 재시도한다. 확인 응답이 없거나 그 밖의 전송 오류가 생기면 운영 로그에 남긴다. 같은 알림 ID의 발생 결과를 확인한 뒤, 수신이 확인된 장애에 채널 회복 메시지를 보낸다. 상태 전환은 전송 설정·성공 여부와 관계없이 앱 로그에 남는다. [Discord Webhook](https://docs.discord.com/developers/resources/webhook#execute-webhook) · [Discord 요청 제한](https://docs.discord.com/developers/topics/rate-limits)

#### 대응 절차

1. 메시지의 환경과 릴리스 SHA를 확인한다. 스테이징에서는 대상 Compose 프로젝트의 `staging logs --since 15m app`을 읽고 `batchId`로 배치 요약과 후보 조회·통계 조회·개별 시도 로그를 대조한다. [스테이징 명령 준비](staging-deployment.md#첫-실행)
2. 후보·통계 조회 장애는 DB 가용성, 연결 대기, 락과 SQLSTATE부터 확인한다. 개별 정산 실패는 `auctionId`, 실패 단계와 같은 경매의 다음 순회를 확인한다. 지연 누적은 가장 오래된 마감 후 `OPEN` 경매와 최근 배치의 `fetched`, `sold`, `unsold`, `failed`를 확인해 적체가 줄고 있는지 판단한다.
3. 원인을 해소한 뒤 스케줄러의 다음 배치를 확인한다. 개별 정산 문제는 해당 경매 상태, 양쪽 Gold와 아이템 소유권을 조회해 결과를 대조한다. 정산 불변식 위반이 확인되면 증거를 보존하고 릴리스 판단에 반영한다. 복구가 필요하면 완료 백업과 릴리스 복귀 절차를 사용한다. 마지막으로 회복 로그와 같은 알림 ID의 회복 메시지를 확인한다. [릴리스 전환과 복귀](staging-deployment.md#릴리스-전환과-복귀)

#### 격리 환경 검증

판정은 배치 요약을 순서대로 넣는 단위 테스트로 경계와 알림 횟수를 확인한다. PostgreSQL 17 통합 검증은 독립 Testcontainers DB와 모의 Webhook 수신기를 사용한다. 지연은 테스트 경매의 마감 시각으로 재현하고 후보·통계 조회 실패는 기존 잠금·시한 검증을 재사용한다. [기존 정산 배치 검증](../src/test/java/com/example/rpgauction/auction/AuctionSettlementBatchIntegrationTest.java)

Docker가 실행 중일 때 `bash ./gradlew --no-daemon test --tests '*Settlement*'`로 정산 검증을 실행한다. Windows PowerShell에서는 `./gradlew.bat --no-daemon test --tests '*Settlement*'`를 사용한다.

| 사례 | 확인 기준 |
| --- | --- |
| 정상·일시적 장애 | 정상 빈 배치의 `0`, 정상 낙찰, 1~2회 조회 실패, 60초 직전의 지연에서 알림이 없다. 같은 배치 요약을 중복 전달해도 발생 조건에 먼저 도달하지 않는다. |
| 반복 실패 | 후보 조회 실패의 세 번째 배치와 개별 정산 실패 `실패 → 정상 → 실패 → 정상 → 실패`에서 각각 발생을 한 번 기록한다. 후보 타임아웃의 `SKIPPED`로 통계 조회 불가 알림이 발생하지 않고, 후속 후보와 다음 배치가 진행된다. |
| 지연 누적 | 60초 미만과 60초 경계를 구분하고 60초 이상 3배치에서 한 번 발생한다. 이후 계속 지연돼도 추가 발송 없이 활성 상태를 유지한다. |
| 통계 조회 불가 | 통계 타임아웃·오류 3배치에서 한 번 발생한다. `unavailable`은 0으로 취급되지 않으며 활성 지연을 회복시키지 않는다. 통계 조회 전 확정된 정산 결과가 유지된다. |
| 회복과 재발 | 유효한 회복 배치 2회 뒤 같은 알림 ID의 회복이 한 번 발생한다. 지연 30초 경계, 중간 관측 불가, 회복 뒤 재발, 프로세스 재시작을 구분한다. 재발은 새 ID로 발생한다. |
| 채널 전송 실패와 거래 회귀 | 모의 수신기로 요청 본문, 수신 확인, `429` 재시도, 타임아웃, 대기열 초과와 전송 비활성화를 확인한다. 전달 실패 중에도 다음 배치가 실행되고 기존 정산의 Gold·아이템·경매 상태 커밋과 중복 정산 방지 기준을 통과한다. |

## 등록·마감·취소에서 읽고 쓰는 행

등록 시에는 아이템을 잠근 뒤 소유자가 판매자와 일치하는지, 별도 조회로 `OPEN` 경매가 없는지 확인한다. 취소와 마감도 같은 아이템 행을 잠근 상태에서 경매 상태를 바꾼다. 따라서 인벤토리 변경은 아이템 락을 얻은 뒤 보관 종료나 소유권 변경을 함께 볼 수 있다.

| 경로 | 읽기·락 | 쓰기 |
| --- | --- | --- |
| 경매 등록 | 입력 검증과 판매자별 멱등성 결과 조회. 신규 요청은 판매자 지갑 존재 확인, 아이템 락, 멱등성 결과 재조회, 소유권 확인, 별도 SQL로 `OPEN` 경매 없음 확인, DB 등록 시각 조회 | 요청 ID와 시작가, 등록·입찰 시작·마감 시각을 담은 `OPEN` 경매 행을 삽입한다. 아이템과 지갑은 갱신하지 않는다. |
| 마감 시각 도달, 입찰 있음 | 경매 락, `OPEN` 및 DB 시각이 `ends_at` 이상인지 확인, 최고 입찰 조회. 낙찰자·판매자 지갑을 회원 ID 순으로 잠근 뒤 아이템을 잠그고 소유자가 판매자인지 확인 | 낙찰자 예약 Gold에서 낙찰 금액을 빼고 판매자 가용 Gold에 같은 금액을 더한다. 아이템 소유자를 낙찰자로 바꾸고, 최고 입찰 참조를 유지한 채 경매를 `CLOSED`로 바꿔 보관을 해제한다. |
| 마감 시각 도달, 입찰 없음 | 경매 락, 상태·시각·최고 입찰 없음 확인, 아이템 락과 판매자 소유권 확인 | 경매만 `CLOSED`로 바꾼다. 보관이 해제되어 판매자 인벤토리에서 이용할 수 있고, Gold와 아이템 소유권은 그대로다. |
| 이미 마감·취소됨 또는 마감 전 | 경매 락, 상태·DB 시각 확인 | 변경 없이 종료한다. |
| 유예 중 판매자의 등록 취소 | 경매 락, 판매자·`OPEN` 확인, 보관 아이템 락 후 DB 시각이 `starts_at`보다 이른지 확인 | 경매를 `CANCELLED`로 바꾸고 같은 쓰기에서 `finalized_at`을 기록해 보관을 해제한다. |
| 같은 판매자의 중복 취소 | 경매 락, 판매자·`CANCELLED` 확인, 최초 `finalized_at` 확인 | 저장된 결과로 기존 `200`을 반환한다. |
| 입찰 시작 이후 취소, 마감 상태 또는 취소 권한 없음 | 경매 락, 요청자와 상태 확인. 시간 판정이 필요한 `OPEN`이면 보관 아이템 락 후 DB 시각 확인 | 취소를 거절한다. |

마감과 취소는 상태를 바꾸는 같은 쓰기에서 DB 시각을 `finalized_at`에 기록한다. 이 값은 마감·취소를 처리한 시각이며 예정 마감 시각인 `ends_at`과 구분한다. 마감 상태와 처리 시각, Gold 이동, 아이템 이동은 함께 커밋하거나 모두 롤백한다. 중복 마감은 경매 락을 얻은 뒤 상태를 다시 확인하므로 커밋된 정산을 반복하지 않는다. 실패한 마감은 새 트랜잭션에서 다시 처리할 수 있다. 실패나 지연으로 상태가 `OPEN`에 남아 있더라도 기한이 지난 신규 입찰은 거절한다.

입찰·마감·취소는 같은 경매 행에서 순서가 정해진다. 마감이 먼저 커밋되면 대기하던 신규 입찰은 최신 상태로 거절된다. 기한 전에 판정을 통과한 입찰이 먼저 커밋되면 마감은 그 입찰을 반영한다. 유예 중 판정을 통과한 취소가 먼저 커밋되면 대기하던 입찰은 취소 상태를 보고 거절한다. 취소가 락을 기다리는 동안 시작 시각에 도달했다면 입찰이 아직 없더라도 취소를 거절한다.

## 첫 마이그레이션의 테이블과 제약

V1에서 자체 생성하는 PK인 `members.id`, `item_definitions.id`, `item_instances.id`, `auctions.id`, `bids.id`는 모두 `BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY`다. 지갑 PK는 회원 ID, 전체 보유량 PK는 고정값 1, 멱등성 요청의 PK는 회원·경매·요청 ID의 조합이다. 표에서 NULL을 허용하는 항목을 제외한 컬럼은 필수다.

| 테이블 | 초기 컬럼과 제약 |
| --- | --- |
| `members` | `id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY`, `display_name TEXT`, `created_at TIMESTAMPTZ`. 표시 이름에 유일성을 부여하지 않는다. |
| `wallets` | `member_id BIGINT`를 PK 겸 회원 FK로 둔다. `available_gold`, `reserved_gold`는 `BIGINT`, 각각 0 이상이다. |
| `gold_supply` | `id SMALLINT` PK, `CHECK (id = 1)`, `outstanding_gold BIGINT`는 0~`10^15`. 빈 DB에 `(1, 0)`을 초기화한다. |
| `item_definitions`, `item_instances` | 두 테이블의 `id`는 `BIGINT IDENTITY` PK. 종류의 `code TEXT`는 유일하고 `name TEXT`를 둔다. 개별 아이템의 `item_definition_id`, `owner_member_id`는 각각 종류와 회원을 참조하는 `BIGINT` FK다. |
| `auctions` | `id`는 `BIGINT IDENTITY` PK이며, `seller_id`와 `item_id`는 각각 회원과 개별 아이템의 `BIGINT` FK다. `starting_bid_gold BIGINT`는 1~10억, `status TEXT`는 `OPEN/CLOSED/CANCELLED`로 제한한다. `listed_at/starts_at/ends_at`은 `TIMESTAMPTZ`이며 순서를 검사한다. `finalized_at TIMESTAMPTZ`는 `OPEN`에서만 NULL이고, `current_bid_id BIGINT`는 NULL을 허용하되 취소 시 반드시 NULL이다. 최고 입찰에는 같은 경매를 확인하는 복합 FK를 두고, 아이템당 `OPEN` 하나를 부분 유일 인덱스로 보장한다. |
| `bids` | `id`는 `BIGINT IDENTITY` PK이며, `auction_id`와 `bidder_id`는 경매와 회원의 `BIGINT` FK다. `amount BIGINT`는 1~10억, `accepted_at TIMESTAMPTZ`는 필수다. 최고 입찰 및 멱등성 참조를 위해 `(auction_id, id)`, `(auction_id, bidder_id, id)`에 각각 유일성을 둔다. |
| `bid_requests` | `member_id/auction_id BIGINT`에 각각 회원·경매 FK를 두고, `request_id UUID`와 함께 복합 PK를 구성한다. `requested_amount BIGINT`와 `outcome TEXT`를 둔다. `bid_id BIGINT`는 성공에서만 필수이고 거절이면 NULL이다. NULL이 아닌 `bid_id`는 유일하며, 성공 시 같은 경매와 같은 회원의 입찰을 가리키는 복합 FK를 둔다. |

V1의 생성 순서는 **회원 → 지갑·공급량·아이템 종류 → 개별 아이템 → 경매 → 입찰 → 경매의 최고 입찰 복합 FK → 멱등성 결과**다. 회원·아이템·거래 이력의 외래 키는 참조 중인 행의 삭제를 막는다. 회원과 지갑을 함께 만들고 Gold 총량을 유지하는 책임은 쓰기 트랜잭션에 있다.

첫 스키마는 Flyway의 [V1 마이그레이션](../src/main/resources/db/migration/V1__create_auction_schema.sql)으로 관리한다. `outcome`은 성공 코드 `ACCEPTED` 또는 확정된 비즈니스 거절 사유 코드를 담는 단일 필드다. HTTP 상태와 멱등성 결과의 기록 기준은 [입찰 API 계약](#입찰-api와-멱등성-기록)을 따른다.

V1에는 PK·유일 제약과 아이템당 `OPEN` 하나를 보장하는 부분 유일 인덱스를 포함한다. V3에는 마감 배치의 후보 검색을 지원하는 `(ends_at, id) WHERE status = 'OPEN'` 부분 인덱스를 추가한다.

### Flyway 마이그레이션 읽기

- V1의 `auctions_one_open_per_item`은 `OPEN`인 행에만 적용되어, 같은 아이템의 여러 경매 이력을 남길 수 있다. `auctions_current_bid_fk`는 현재 최고 입찰이 같은 경매 소속인지 검증한다. `bid_requests`의 복합 외래 키는 성공 결과가 같은 경매와 입찰자의 입찰을 참조하도록 보장한다.
- [V2 마이그레이션](../src/main/resources/db/migration/V2__add_auction_registration_request_id.sql)의 `auctions_seller_registration_request_key`는 상태와 관계없이 판매자별 요청 UUID를 유일하게 유지한다. V1에서 이미 생성된 경매에는 등록 요청 키가 없어 새 컬럼이 NULL이다. 등록 API는 새 요청에 UUID를 요구한다.

## 입찰 재시도와 락 대기 제한

| 항목 | 확정 정책 |
| --- | --- |
| 데드락 재시도 | 최초 1회에 자동 재시도 최대 2회, 총 3회. SQLSTATE `40P01`만 자동 재시도한다. |
| 백오프 | 첫 재시도 기준 50ms, 두 번째 기준 100ms에 ±25% 무작위 편차를 준다. 대기는 이전 트랜잭션이 롤백된 뒤에 한다. |
| 락 대기 제한 | 시도마다 트랜잭션 시작 직후 `lock_timeout = '2s'`를 현재 트랜잭션에 적용한다. 락 획득 한 건당 제한이며, 아래의 전체 처리 제한도 함께 적용한다. |
| 락 대기 초과 | `55P03`은 일시적 경합으로 처리한다. 자동 재시도나 확정 거절 기록 없이 롤백하고, 호출자가 같은 요청 ID로 재시도할 수 있게 한다. |

PostgreSQL의 기본 `deadlock_timeout`은 1초다. 락 대기 제한 2초는 기본 설정에서 데드락 감지가 먼저 실행될 여유를 준다. `SET LOCAL`의 적용 범위는 현재 트랜잭션이다. [락 감지 설정](https://www.postgresql.org/docs/17/runtime-config-locks.html) · [락 대기 제한](https://www.postgresql.org/docs/17/runtime-config-client.html#GUC-LOCK-TIMEOUT) · [SET LOCAL](https://www.postgresql.org/docs/17/sql-set.html)

### 입찰 전체 처리 제한과 오류 응답

인증·기본 입력 검증 뒤 첫 DB 연결을 기다리기 시작하는 시점부터 **전체 5초**를 적용한다. 이 제한은 트랜잭션과 재시도 바깥에서 적용하며, 트랜잭션마다 초기화하지 않는다. DB 연결 대기, 쿼리·락 대기, 롤백, 백오프와 재시도, 커밋을 모두 포함한다. 5초 제한이 먼저 도달하면 남은 재시도 횟수가 있어도 새 시도를 시작하지 않는다.

매 시도에서 PostgreSQL 17의 트랜잭션 로컬 `transaction_timeout`은 요청의 남은 시간에 50ms를 더해 설정한다. 앱의 응답 제한은 5초이며, DB 제한은 남은 SQL과 락을 정리하는 안전장치다. `25P04`나 요청 시한에 도달한 뒤 발생한 연결 실패(`08006`)는 전체 처리 초과로 응답한다. 시한 전의 `08006`은 연결 실패로 전파한다. [PostgreSQL 17 트랜잭션 제한](https://www.postgresql.org/docs/17/runtime-config-client.html#GUC-TRANSACTION-TIMEOUT)

아래 세 응답은 모두 `503 Service Unavailable`, `Content-Type: application/problem+json`, `Retry-After: 1`을 사용한다. [HTTP 503 표준](https://www.rfc-editor.org/rfc/rfc9110.html#section-15.6.4) · [Problem Details 표준](https://www.rfc-editor.org/rfc/rfc9457.html)

| 조건 | `code` | 처리 |
| --- | --- | --- |
| 락 대기 초과(`55P03`) | `BID_LOCK_TIMEOUT` | 롤백한다. 자동 재시도와 확정 거절 기록 없이 응답한다. |
| 데드락(`40P01`) 자동 재시도 2회 소진 | `BID_RETRY_EXHAUSTED` | 마지막 시도의 롤백이 끝난 뒤 확정 거절 기록 없이 응답한다. |
| 전체 처리 시간 5초 초과 | `BID_PROCESSING_TIMEOUT` | 새 재시도를 시작하지 않는다. 커밋 시점과 겹쳤다면 입찰이 이미 반영됐을 수 있으므로 응답에서 롤백을 보장하지 않는다. |

```json
{
  "title": "Service Unavailable",
  "status": 503,
  "code": "BID_LOCK_TIMEOUT",
  "detail": "다른 요청이 처리 중입니다. 같은 요청 ID와 입찰 금액으로 잠시 후 다시 시도해 주세요.",
  "requestId": "97ea9d15-431a-490c-bb16-80528e2e08fe",
  "retryable": true
}
```

클라이언트는 1초 뒤 **같은 요청 ID와 같은 입찰 금액**으로 재시도한다. 이미 커밋된 결과가 있으면 이를 반환하고, 결과 없이 롤백됐다면 현재 상태를 다시 검증해 처리한다. 세 오류는 `bid_requests`에 확정 거절로 추가하지 않는다.

## 남은 결정

이력 정리나 회원 탈퇴를 도입하기 전에 입찰 이력·멱등성 결과의 보관 기간과 보관 종료 후 같은 요청 키의 처리 방식을 결정한다. 참조 중인 회원·경매·입찰을 삭제하거나 키를 바꾸는 기능을 추가할 때는 외래 키와 락 순서가 기존 거래 이력에 미치는 영향도 검토한다.

아이템 구조는 디아블로 II의 기본 장비와 개별 옵션 구분을, 검색 필터는 메이플 옥션의 조건 조합을 참고한다. 개별 아이템의 옵션·강화 구조, 이행, 경매 필터는 [#139 설계](auction-item-spec-design.md)에 정리한다. [디아블로 II 아이템 안내](https://classic.battle.net/diablo2exp/items/magic.shtml) · [메이플 옥션 검색 안내](https://maplestory.nexon.com/Guide/N23GameInformation/Articles/394)

## 검증 기준

- 성공은 `201`, 응답 필드 5개와 `Location`을 반환하고, 같은 요청에는 동일한 성공 응답을 반환하는지 확인한다. 각 정상 거절은 확정된 `409` 또는 `403`과 사유 코드를 사용하고 Problem Details의 `retryable`은 `false`여야 한다. 같은 키에 다른 금액은 기존 결과를 유지하고, 잘못된 입력의 `400`과 없는 경매의 `404`는 `bid_requests`에 행을 남기지 않아야 한다.
- 입력·대상·요청 키 오류는 확정된 Problem Details 코드와 `retryable: false`를 반환하는지 확인한다. `errors`는 `400`에만 존재하고, `requestId`는 유효한 UUID를 읽을 수 없으면 생략해야 한다.
- 정상 거절이 지갑·입찰 이력을 바꾸지 않고 멱등성 결과만 커밋하는지 확인한다. 데드락 후에는 실패한 시도의 변경이 남지 않고, 같은 요청 ID로 새 트랜잭션을 시작해 현재 상태를 다시 검증하는지 확인한다. 반복 데드락은 최초 시도를 포함해 총 3회로 제한한다.
- 락 대기 초과 시 자동 재시도와 멱등성 결과 저장이 없고, 락이 풀린 뒤 같은 요청 ID로 다시 입찰할 수 있는지 확인한다.
- 세 실패 경로에서 HTTP 503, 각 오류 코드, Problem Details 형식과 `Retry-After: 1`을 검증한다. 전체 5초 제한이 재시도마다 초기화되지 않으며, 커밋과 시간 초과가 겹친 경우 같은 요청 ID·금액으로 저장된 결과를 반환해 Gold가 중복 반영되지 않는지 확인한다.
- 시작가와 입찰 금액의 범위 경계에서 1과 1,000,000,000은 허용하고 0과 1,000,000,001은 거절하는지 확인한다.
- 남은 한도가 1,000인 상태에서 두 회원이 동시에 가입하면 한 명은 1,000 Gold, 다른 한 명은 0 Gold로 가입하는지 확인한다. 남은 한도가 999면 0 Gold로 가입해야 한다. 기존 회원의 재시도와 지갑 생성 실패 후에도 전체 보유량이 중복 증가하지 않고 지갑 합과 일치하는지 확인한다.
- 새 DB와 기존 V6 DB에 V7을 적용해 `STARTER_DAWNPATH_SWORD` 정의가 한 건 등록되는지 확인한다. V7 적용 전후 기존 회원의 인벤토리 구성이 같은지 비교한다.
- 보너스 한도와 관계없이 기존에 없던 로그인 ID로 성공한 가입당 샘플 아이템이 1개 생성되는지 확인한다. 같은 로그인 ID의 재요청·동시 가입은 지급 횟수를 늘리지 않아야 한다. 아이템 지급 실패 시 회원·자격 증명·지갑·아이템 행과 보유량 증가가 모두 롤백되는지 확인한다.
- 첫 입찰은 시작가와 같을 때 허용하고 더 낮으면 거절한다. 이후 입찰은 현재 최고가와 같으면 거절한다. 판매자의 입찰과 현재 최고 입찰자의 증액은 거절 결과만 남기며, 다른 회원에게 추월당한 뒤에는 일반 입찰 조건으로 다시 입찰할 수 있는지 확인한다.
- 지갑 생성을 실패시켰을 때 회원만 남지 않는지, 같은 회원에게 지갑을 중복 생성할 수 없는지 확인한다. 성공 결과에 다른 회원이나 경매의 입찰을 연결하거나, 거절 결과에 입찰 ID를 연결하면 제약에서 거부되는지도 확인한다.
- 가용 Gold 700으로 서로 다른 경매에 500·400을 동시에 입찰하면 하나만 성공하고, 가용/예약 Gold가 각각 200/500 또는 300/400인지 확인한다. 같은 키의 동시 처리가 한 번만 반영되는지, 거절이 재생되는지, 부분 변경이 롤백되는지도 확인한다.
- 입찰과 마감의 실행 순서가 바뀌는 경우, 락 대기 중 마감 시각을 넘기는 경우, 마감 중 실패와 중복 마감을 검증한다. 실패나 중복 실행에서도 Gold가 중복 이전되지 않고 아이템 소유권과 보관 상태가 Gold와 함께 반영되는지 확인한다. 유찰 시 Gold는 변하지 않고 아이템만 반환한다.
- 마감 배치가 `(ends_at, id)` 순서로 최대 20건을 순차 처리하는지 확인한다. 배치 조회 실패 시 같은 위치에서 재개하고, 반복 실패한 경매 뒤의 후보가 진행되며, 미정산 경매를 다음 전체 순회나 앱 재시작 후 다시 처리할 수 있는지 검증한다.
- 후보 조회 시한이 DB 기준 시각 조회와 페이지 수집에 함께 적용되고, 부분 결과를 정산하지 않는지 확인한다. 실제 PostgreSQL 락 대기에서 두 조회의 취소 후 SQL이 종료되고 다음 배치가 재개되는지 확인한다. 통계 시간 초과 전 커밋된 정산과 집계가 유지되고 다음 배치에서 중복 정산이 발생하지 않는지 검증한다.
- 개별 마감의 락 대기 2초·전체 처리 5초와 데드락 후 다음 후보 진행을 검증한다. 배치 요약과 개별 실패 로그에 예정 마감 시각, 실패 원인 등 필요한 항목이 남는지 확인한다.
- 시작 직전에는 판매자만 취소할 수 있고 입찰은 거절되는지, 정확히 시작 시각에는 취소가 거절되고 입찰이 가능한지 확인한다. 시작 경계에서 입찰과 취소가 경합하는 경우, 락 대기 중 취소 기한을 넘기는 경우, 취소 후 아이템 반환, 보관 중 재등록과 일반 인벤토리 사용 거절도 검증한다.
- 동시·반복 취소는 같은 판매자에게 동일한 `200`과 최초 `cancelledAt`을 반환하는지, 아이템 재등록 후 이전 경매의 재요청이 새 경매에 영향을 주지 않는지 확인한다.
- 락 대기 2초, 전체 5초 제한, 데드락의 각 `503` 코드와 `Retry-After: 1`을 검증한다. 실제 데드락에서 변경이 롤백되고 서버 자동 재시도가 없으며, 같은 경매 ID로 다시 요청하면 당시 상태와 시각으로 판정하는지 확인한다.
- 같은 아이템에 동시 등록하면 한 건만 성공하는지, 마감 시각이 지났으나 아직 `OPEN`인 경매의 아이템은 재등록할 수 없는지 확인한다. 인벤토리 변경과 마감이 경합할 때 아이템 소유권이 어긋나지 않고, 판매자와 낙찰자가 서로 뒤바뀐 두 경매를 동시에 정산해도 지갑 락을 같은 순서로 획득하는지 검증한다.
- 등록에서는 12·24시간을 각각 입찰 시작 시각부터 보장하는지, 확정 결과가 경매 상태 변경 이후에도 같은 `201`·본문·`Location`으로 재생되는지 확인한다. 동일 판매자가 같은 키로 다른 아이템을 동시에 등록할 때 새 경매는 하나만 남고 다른 요청은 `409`가 되는지 검증한다.
- 등록 거절 후 성공 결과가 남지 않고, 조건이 바뀌면 같은 요청을 새로 판정하는지 확인한다. 락 대기 2초·전체 처리 5초·데드락의 각 `503` 응답 코드와 `Retry-After: 1`을 검증한다. 데드락에 서버 재시도가 없고, 커밋되지 않은 요청은 같은 키로 재처리할 수 있는지 확인한다.
