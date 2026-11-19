# 경매 목록·상세 조회 API 계약

[이슈 #13](https://github.com/JM-Na/rpg-auction/issues/13)에서 확정한 계약이다. 기본 목록에는 입찰 가능 경매만 노출한다.

## 목록 조회

`GET /auctions`는 `200 OK`와 `items`, `nextCursor`를 담은 JSON 객체를 반환한다. 빈 결과는 `{"items":[],"nextCursor":null}`이다.

| 쿼리 파라미터 | 생략 시 | 허용값 |
| --- | --- | --- |
| `phase` | `BIDDING` | 아래 표의 단계 중 하나. 대소문자를 구분한다. |
| `limit` | `20` | 1~100 범위의 10진 정수 |
| `cursor` | 첫 페이지 | 직전 응답의 `nextCursor` |

같은 파라미터를 반복하거나 빈 값 또는 정의되지 않은 파라미터를 보내면 `400`을 반환한다.

| `phase` | DB 상태 | 판정 조건 |
| --- | --- | --- |
| `WAITING` | `OPEN` | 기준 시각 < `startsAt` |
| `BIDDING` | `OPEN` | `startsAt` ≤ 기준 시각 < `endsAt` |
| `PENDING_SETTLEMENT` | `OPEN` | `endsAt` ≤ 기준 시각 |
| `SOLD` | `CLOSED` | 최고 입찰 있음 |
| `UNSOLD` | `CLOSED` | 최고 입찰 없음 |
| `CANCELLED` | `CANCELLED` | 상태가 취소로 확정됨 |

목록과 상세는 각 요청의 조회 SQL 시작 시각(`statement_timestamp()`)을 기준으로 단계와 가격을 계산한다. 조회 결과는 해당 SQL의 스냅샷을 반영한다. `BIDDING`은 경매 상태와 시간 조건을 뜻한다. 실제 입찰 요청에서는 판매자 여부, 최고 입찰자 여부, 금액 및 잔액을 포함한 [입찰 조건](bidding-requirements.md#합의된-동작)을 다시 판정한다.

### 정렬과 페이지

- 모든 단계에서 `(endsAt, auctionId)` 오름차순으로 정렬한다. 경매 ID는 DB의 숫자 순서로 비교한다.
- 다음 페이지는 커서의 마지막 `(endsAt, auctionId)`보다 뒤에 있는 항목을 반환한다. `limit + 1`건을 조회해 다음 항목이 있는지 확인하고, 응답에 담은 마지막 항목으로 `nextCursor`를 생성한다. 추가 항목이 없으면 `nextCursor`는 `null`이다.
- 커서는 클라이언트가 그대로 전달하는 불투명 문자열이다. 서버는 버전, 단계, 마감 시각과 경매 ID를 검증한다. 다른 단계의 커서는 `400`을 반환한다. 같은 단계에서 페이지 크기는 바꿀 수 있다.
- 조회 대상이 동일하면 연속 페이지에서 중복과 누락이 없다. 각 페이지는 요청 시점의 데이터를 읽으므로 시간이 지나거나 정산·취소가 진행되면 조회 대상이 달라질 수 있다. 목록을 새로 탐색하려면 첫 페이지부터 요청한다.

## 상세 조회와 공개 필드

`GET /auctions/{auctionId}`는 양의 BIGINT 경매 ID를 받는다. 유효한 경매의 등록 응답에 있는 `Location`을 따라가면 모든 단계에서 `200 OK`와 상세 객체를 받는다.

| 필드 | 목록 | 상세 | 형식과 의미 |
| --- | --- | --- | --- |
| `auctionId`, `itemId` | 포함 | 포함 | 양의 BIGINT를 나타내는 JSON 문자열 |
| `itemName` | 포함 | 포함 | 조회 시점의 아이템 정의 이름 |
| `status` | 포함 | 포함 | DB 상태 `OPEN`, `CLOSED`, `CANCELLED` |
| `phase` | 포함 | 포함 | 위 표에 따라 계산한 단계 |
| `startingBidGold` | 포함 | 포함 | 경매 시작가. JSON 정수 |
| `highestBidGold` | 포함 | 포함 | 성공한 최고 입찰 금액. JSON 정수 또는 `null`. 낙찰된 경매에서는 낙찰가다. |
| `startsAt`, `endsAt` | 포함 | 포함 | UTC ISO 8601 입찰 시작·종료 시각 |
| `listedAt` | — | 포함 | UTC ISO 8601 등록 시각 |
| `finalizedAt` | — | 포함 | UTC ISO 8601 정산·취소 완료 시각. `OPEN`이면 `null`. |

두 API는 익명 조회를 허용하고 `Cache-Control: no-store`를 반환한다. 공개 계약은 표의 필드로 제한한다. 회원 식별자와 표시 이름, 잔액, 요청 ID, 개별 입찰 식별자는 공개 범위에서 제외한다.

## 오류

기존 경매 API의 `application/problem+json`과 `code`, `retryable` 필드를 사용한다. `400`에는 `{"field":"…","code":"…"}` 객체 배열인 `errors`를 포함한다. 두 GET에는 `requestId`가 없다.

| HTTP | `code` | 조건 |
| --- | --- | --- |
| `400` | `AUCTION_QUERY_INVALID_REQUEST` | 잘못된 경로 ID 또는 목록 파라미터. `retryable: false`. |
| `404` | `AUCTION_NOT_FOUND` | 유효한 ID의 경매가 없음. `retryable: false`. |
| `503` | `AUCTION_QUERY_PROCESSING_TIMEOUT` | 입력 검증 후 DB 연결 대기와 조회를 포함한 5초 제한 초과. `retryable: true`, `Retry-After: 1`. |
| `500` | `AUCTION_QUERY_FAILED` | 기타 예기치 않은 조회 실패. `retryable: false`. 응답의 오류 설명은 일반 메시지로 통일한다. |

`errors`의 사유 코드는 경로 ID에 `INVALID_ID`, 단계에 `INVALID_PHASE`, 페이지 크기 형식과 범위에 각각 `INVALID_INTEGER`와 `OUT_OF_RANGE`, 커서 오류에 `INVALID_CURSOR`를 사용한다. 지원하는 파라미터를 반복하면 `DUPLICATE_PARAMETER`, 정의되지 않은 파라미터에는 `UNKNOWN_PARAMETER`를 사용한다.

## 구현 시 검증할 항목

- PostgreSQL 통합 테스트에서 `startsAt`에 도달한 행은 포함되고 `endsAt`에 도달한 행은 제외되는지 확인한다. 단계별 목록·상세 노출과 입찰 없음, 최고가 변경, 낙찰 후 금액 보존을 확인한다.
- 같은 마감 시각을 가진 경매를 여러 페이지에 배치해 숫자 ID 순서, 중복과 누락 여부, 마지막 커서와 빈 목록을 확인한다. 필터 불일치 커서와 잘못된 입력도 검증한다.
- HTTP 테스트에서 등록 성공의 `Location`을 익명으로 조회하고, 문자열 ID, UTC 시각, 공개 필드, Problem Details를 확인한다.
