# 내 판매 경매 목록 조회 API 계약

[이슈 #32](https://github.com/JM-Na/rpg-auction/issues/32)에서 다룬다. 로그인한 회원은 자신이 등록한 경매의 진행 상태와 판매 결과를 최근 등록순으로 조회할 수 있다.

## 요청과 본인 확인

`GET /me/auctions`는 유효한 로그인 세션을 요구한다. 인증을 입력 검증보다 먼저 수행한다. 요청 본문과 CSRF 토큰은 사용하지 않는다. 모든 페이지에서 세션의 회원 ID를 `auctions.seller_id`와 비교한다. 낙찰로 아이템 소유자가 바뀌어도 해당 경매는 원래 판매자의 목록에 남는다. 조회 요청이나 커서로 판매자 범위를 지정할 수 없다. [회원·인증 설계](member-auth-design.md)

| 쿼리 파라미터 | 생략 시 | 허용값 |
| --- | --- | --- |
| `phase` | 전체 단계 | `WAITING`, `BIDDING`, `PENDING_SETTLEMENT`, `SOLD`, `UNSOLD`, `CANCELLED` 중 하나 |
| `limit` | `20` | 1~100 범위의 정수 |
| `cursor` | 첫 페이지 | 직전 응답에서 받은 `nextCursor` |

`phase`를 지정하면 해당 단계만 반환한다. DB의 `status`와 입찰 시작·종료 시각을 이용해 각 조회의 SQL 시작 시각(`statement_timestamp()`)에 단계를 판정한다. 경계와 단계 값의 의미는 공개 경매 조회와 같다. [경매 목록·상세 조회 계약](auction-query-api.md#목록-조회)

## 정렬과 페이지

- `listed_at DESC, id DESC`로 정렬한다. 등록 시각이 같으면 숫자 ID가 큰 경매를 먼저 반환한다.
- 다음 페이지는 직전 응답에 포함된 마지막 `(listed_at, id)`보다 작은 위치부터 읽는다. `limit + 1`건으로 다음 페이지의 존재 여부를 판정한다. 다음 페이지가 있으면 마지막 반환 항목을 기준으로 커서를 발급한다.
- 커서는 클라이언트가 그대로 전달하는 문자열이다. 필터를 바꿀 때는 커서를 생략하고 첫 페이지부터 요청한다. 같은 필터에서는 페이지 크기를 바꿀 수 있다.
- 각 페이지는 조회 시점의 PostgreSQL 스냅샷을 사용한다. 대상 집합이 같으면 연속 페이지에서 중복과 누락이 없다. 새 등록이나 단계 이동이 발생하면 다음 페이지의 조회 대상은 달라질 수 있다.

### 커서 인코딩과 검증

- 버전 1 커서는 `1|me-auctions|<phase>|<listedAt>|<auctionId>`를 UTF-8로 직렬화한 뒤, 패딩 없는 Base64URL로 인코딩한다. `phase`가 생략된 목록은 커서 내부에 `ALL`을 사용한다. 요청의 `phase`에는 표의 단계 값만 허용한다.
- 디코딩 전에 길이 1~128자와 Base64URL 문자 집합을 확인한다. 디코딩 후 버전, API 구분자, 필드 수, 요청과 커서의 `phase` 일치를 확인한다. 시각은 `Instant.toString()`의 UTC 표기와 PostgreSQL에서 표현 가능한 유한 범위 및 마이크로초 정밀도를 사용한다. 경매 ID는 선행 0·부호·공백 없는 양의 BIGINT 십진 표기다. 재인코딩한 값이 받은 문자열과 일치해야 한다. 검증에 실패하면 `400`을 반환하고 `errors`에 `INVALID_CURSOR`를 넣는다.
- 커서는 서명 없이 발급한다. 커서에는 응답에 공개되는 조회 위치와 필터만 담는다. 올바른 형식으로 값을 바꾸면 자기 목록의 조회 위치를 바꿀 수 있다. 조회 권한은 매번 세션의 회원 ID를 `auctions.seller_id`에 바인딩해 제한한다. 다른 판매자에게 발급된 커서도 세션 본인의 목록에서만 위치로 적용된다.
- JDK의 Java4Shell(CVE-2026-114938) 패치는 Base64 디코더의 메모리 손상을 수정한다. 커서 서명은 서버가 발급한 값을 검증하는 별도의 수단이다. 이 API는 형식이 유효한 조회 위치를 허용하므로 서명을 요구하지 않는다. [Adoptium 보안 공지](https://adoptium.net/news/2026/11/temurin-november-2026-cspu-java4shell/)

## 응답과 낙찰 정보

성공 시 `200 OK`와 `memberId`, `items`, `nextCursor`를 반환한다. `memberId`는 해당 조회에 사용한 인증 회원 ID를 나타내는 양의 BIGINT JSON 문자열이며, 모든 페이지에 포함한다. 마지막 페이지의 `nextCursor`는 `null`이다. 회원 ID가 42이고 결과가 없으면 `{"memberId":"42","items":[],"nextCursor":null}`을 반환한다.

아래 필드는 `items`의 각 경매에 포함한다.

| 필드 | 의미 |
| --- | --- |
| `auctionId`, `itemId` | 양의 BIGINT를 나타내는 JSON 문자열 |
| `itemName` | 조회 시점의 아이템 정의 이름 |
| `status`, `phase` | 저장된 경매 상태와 조회 시점의 단계 |
| `startingBidGold` | 시작가. JSON 정수 |
| `highestBidGold` | 최고 입찰 금액. 입찰이 없으면 `null`. `SOLD` 단계에서는 확정 낙찰가 |
| `listedAt`, `startsAt`, `endsAt` | 등록·입찰 시작·입찰 종료 시각. ISO 8601 UTC |
| `finalizedAt` | 정산 또는 취소 확정 시각. ISO 8601 UTC. `OPEN`이면 `null` |

`PENDING_SETTLEMENT`의 `highestBidGold`는 정산을 기다리는 최고 입찰가다. `SOLD`에서는 같은 필드와 `finalizedAt`으로 낙찰 금액과 확정 시각을 전달한다. 낙찰자의 회원 ID와 표시 이름, 개별 입찰 ID는 응답에 포함하지 않는다. `auctionId`로 기존 공개 경매 상세를 열 수 있다.

## 오류 응답과 조회 시간 제한

성공과 오류 응답에 `Cache-Control: no-store`를 적용한다. 오류는 기존 [내 입찰 내역 조회 계약](my-bids-query-api.md)과 같은 `application/problem+json`을 사용한다. `errors`는 `400`에만 포함하고 각 항목에는 `field`와 `code`를 넣는다. `requestId`는 사용하지 않는다.

| HTTP와 코드 | 조건 |
| --- | --- |
| `401 AUTH_REQUIRED` | 익명 또는 만료 세션. 입력 검증보다 먼저 반환한다. |
| `400 AUCTION_LIST_INVALID_REQUEST` | 잘못되거나 비어 있는 단계 `INVALID_PHASE`, 잘못된 페이지 크기 형식 `INVALID_INTEGER`, 페이지 크기 범위 초과 `OUT_OF_RANGE`, 잘못되거나 필터가 다른 커서 `INVALID_CURSOR`, 반복 파라미터 `DUPLICATE_PARAMETER`, 미지원 파라미터 `UNKNOWN_PARAMETER` |
| `503 AUCTION_LIST_PROCESSING_TIMEOUT` | 인증·입력 검증 이후 DB 연결 대기부터 페이지 조회 완료까지 5초 초과. `retryable: true`와 `Retry-After: 1`을 반환한다. |
| `500 AUCTION_LIST_FAILED` | 기타 조회 실패. 응답에는 일반 오류 메시지를 사용하고 세부 원인은 서버에 기록한다. |

`503` 외에는 `retryable: false`를 반환한다. 시간 초과 시 서버에서 자동으로 재시도하지 않는다.

## 판매자별 조회 인덱스

Flyway V6에 `auctions (seller_id, listed_at DESC, id DESC)` B-tree 인덱스를 추가한다. 판매자 동등 조건과 등록순 정렬, 다음 페이지의 커서 범위에 사용한다. `phase` 전용 인덱스는 첫 버전에 포함하지 않는다. PostgreSQL 17에서 첫 페이지, 후속 페이지, `phase` 필터가 있는 조회의 실행 계획을 `EXPLAIN (ANALYZE, BUFFERS)`로 확인한다. [입찰 DB 설계](bidding-db-design.md)
