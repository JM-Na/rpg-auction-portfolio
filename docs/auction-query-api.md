# 경매 목록·상세 조회 API 계약

[이슈 #13](https://github.com/JM-Na/rpg-auction/issues/13)에서 확정한 계약이다. 기본 목록에는 입찰 가능 경매만 노출한다. 아이템 이름 검색은 [이슈 #37](https://github.com/JM-Na/rpg-auction/issues/37)에서 추가한다.

경매 등록 시의 옵션·강화 저장 방식은 [#139 설계](auction-item-spec-design.md)에 정리한다.

## 목록 조회

`GET /auctions`는 `200 OK`와 `items`, `nextCursor`를 담은 JSON 객체를 반환한다. 빈 결과는 `{"items":[],"nextCursor":null}`이다.

| 쿼리 파라미터 | 생략 시 | 허용값 |
| --- | --- | --- |
| `q` | 이름 필터 없음 | 앞뒤 공백을 제거한 뒤 한 글자 이상 남는 아이템 이름 검색어 |
| `phase` | `BIDDING` | 아래 표의 단계 중 하나. 대소문자를 구분한다. |
| `minEnhancement`, `maxEnhancement` | 각 경계 미적용 | 등록 당시 강화의 포함 경계. 0~15의 ASCII 정수, `min <= max`. |
| `hasOptions` | 옵션 유무 전체 | 옵션이 한 개 이상이면 `true`, 없으면 `false`. 소문자만 허용한다. |
| `option` | 옵션별 수치 조건 없음 | `CODE:MIN`. `ATTACK_POWER` 또는 `CRITICAL_RATE`와 1~10,000의 ASCII 정수. 서로 다른 코드 최대 두 개까지 반복할 수 있다. |
| `limit` | `20` | 1~100 범위의 10진 정수 |
| `cursor` | 첫 페이지 | 직전 응답의 `nextCursor` |

`option`을 제외한 파라미터를 반복하거나 빈 값 또는 정의되지 않은 파라미터를 보내면 `400`을 반환한다.

| `phase` | DB 상태 | 판정 조건 |
| --- | --- | --- |
| `WAITING` | `OPEN` | 기준 시각 < `startsAt` |
| `BIDDING` | `OPEN` | `startsAt` ≤ 기준 시각 < `endsAt` |
| `PENDING_SETTLEMENT` | `OPEN` | `endsAt` ≤ 기준 시각 |
| `SOLD` | `CLOSED` | 최고 입찰 있음 |
| `UNSOLD` | `CLOSED` | 최고 입찰 없음 |
| `CANCELLED` | `CANCELLED` | 상태가 취소로 확정됨 |

목록과 상세는 각 요청의 조회 SQL 시작 시각(`statement_timestamp()`)을 기준으로 단계와 가격을 계산한다. 조회 결과는 해당 SQL의 스냅샷을 반영한다. `BIDDING`은 경매 상태와 시간 조건을 뜻한다. 실제 입찰 요청에서는 판매자 여부, 최고 입찰자 여부, 금액 및 잔액을 포함한 [입찰 조건](bidding-requirements.md#합의된-동작)을 다시 판정한다.

### 아이템 이름 검색

- `q`가 있으면 아이템 정의의 이름에 검색어가 연속된 문자열로 들어 있는 경매를 반환한다. `검`은 `철제 장검`과 일치한다. `%`, `_`, `\`는 입력한 문자 그대로 검색한다.
- 검색어의 앞뒤 공백을 제거하고 내부 공백은 보존한다. 영문 `A`–`Z`와 `a`–`z`의 대소문자를 구분하지 않는다. ` Sword `와 `sword`는 동일한 검색 조건이고, `Iron  Sword`와 `Iron Sword`의 내부 공백은 서로 다르다.
- `q`를 생략하면 이름 필터를 적용하지 않는다. `q=` 또는 공백만 보낸 요청과 널 문자(`U+0000`)가 포함된 요청은 `400 AUCTION_QUERY_INVALID_REQUEST`를 반환한다. `errors`에 `{"field":"q","code":"INVALID_QUERY"}`를 담는다.
- 검색어 길이는 기존 HTTP 요청 길이 제한을 따른다. 검색이 있는 커서에는 정규화한 검색어의 고정 길이 해시를 담는다.
- 검색 조건과 단계 조건을 모두 만족하는 경매를 반환한다. `phase`를 생략하면 검색할 때도 기본 단계인 `BIDDING`을 적용한다.

### 강화·옵션 검색

강화 범위와 옵션 유무·최소값은 경매 등록 당시 값에 적용한다. 이름·단계를 포함해 지정한 조건을 모두 충족한 경매를 반환한다. `option=ATTACK_POWER:10&option=CRITICAL_RATE:250`이면 한 경매에 두 코드가 각각 최소값 이상으로 있어야 한다. `hasOptions=false`는 개별 옵션 조건과 함께 쓸 수 없다. 개별 옵션 조건과 함께 보낸 `hasOptions=true`는 생략과 같은 조건이다.

### 정렬과 페이지

- 모든 단계에서 `(endsAt, auctionId)` 오름차순으로 정렬한다. 경매 ID는 DB의 숫자 순서로 비교한다.
- 다음 페이지는 커서의 마지막 `(endsAt, auctionId)`보다 뒤에 있는 항목을 반환한다. `limit + 1`건을 조회해 다음 항목이 있는지 확인하고, 응답에 담은 마지막 항목으로 `nextCursor`를 생성한다. 추가 항목이 없으면 `nextCursor`는 `null`이다.
- 커서는 클라이언트가 그대로 전달하는 불투명 문자열이다. 서버는 버전과 마감 시각·경매 ID를 검증하고, 발급 시점의 정규화한 검색어와 유효 `phase`가 현재 요청과 같은지 확인한다. `q` 생략은 이름 필터 없음으로, `phase` 생략은 `BIDDING`으로 비교한다. 검색어를 추가·변경·제거하거나 단계를 바꾼 뒤 이전 커서를 제출하면 `400`을 반환하고 `errors`에 `INVALID_CURSOR`를 담는다. 같은 조건에서는 페이지 크기를 바꿀 수 있다.
- 강화·옵션 필터가 없는 요청은 이름 없는 v1과 이름 있는 v2 커서를 유지한다. 강화·옵션 필터가 하나라도 있으면 정규화한 전체 조건을 해시하는 [v3 커서](auction-item-spec-design.md#정렬커서-호환)를 사용한다. 옵션 조건 순서, 숫자 선행 0, 함께 지정한 `hasOptions=true`의 생략은 동일한 검색 조건으로 처리한다.
- 조회 대상이 동일하면 연속 페이지에서 중복과 누락이 없다. 각 페이지는 요청 시점의 데이터를 읽으므로 시간이 지나거나 정산·취소가 진행되면 조회 대상이 달라질 수 있다. 목록을 새로 탐색하려면 첫 페이지부터 요청한다.

## 상세 조회와 공개 필드

`GET /auctions/{auctionId}`는 양의 BIGINT 경매 ID를 받는다. 유효한 경매의 등록 응답에 있는 `Location`을 따라가면 모든 단계에서 `200 OK`와 상세 객체를 받는다.

| 필드 | 목록 | 상세 | 형식과 의미 |
| --- | --- | --- | --- |
| `auctionId`, `itemId` | 포함 | 포함 | 양의 BIGINT를 나타내는 JSON 문자열 |
| `itemName` | 포함 | 포함 | 조회 시점의 아이템 정의 이름 |
| `itemSpec` | `enhancementLevel`, `optionCount` | `enhancementLevel`, `optionCount`, `options` | 등록 당시 강화와 옵션. 옵션은 코드 오름차순이며 각 행은 `code`, `name`, `unit`, `value`를 담는다. 옵션이 없으면 개수는 `0`, 배열은 `[]`다. |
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

`errors`의 사유 코드는 경로 ID에 `INVALID_ID`, 유효하지 않은 검색어에 `INVALID_QUERY`, 단계에 `INVALID_PHASE`, 페이지 크기와 강화의 형식·범위에 각각 `INVALID_INTEGER`와 `OUT_OF_RANGE`, 커서 오류에 `INVALID_CURSOR`를 사용한다. 단일 파라미터 반복은 `DUPLICATE_PARAMETER`, 정의되지 않은 파라미터는 `UNKNOWN_PARAMETER`다.

강화 범위가 역전되면 `maxEnhancement`에 `INVALID_RANGE`를 반환한다. 옵션 유무 형식 오류와 옵션 최소값 조건과의 충돌은 각각 `hasOptions`의 `INVALID_BOOLEAN`·`CONFLICTING_FILTERS`다. `option`에 두 개를 초과하면 `TOO_MANY_OPTIONS`, 형식·코드·최소값이 잘못되면 `INVALID_OPTION`, 유효한 같은 코드를 반복하면 `DUPLICATE_OPTION`을 반환한다.

## 구현 시 검증할 항목

- PostgreSQL 통합 테스트에서 `startsAt`에 도달한 행은 포함되고 `endsAt`에 도달한 행은 제외되는지 확인한다. 단계별 목록·상세 노출과 입찰 없음, 최고가 변경, 낙찰 후 금액 보존을 확인한다.
- 같은 마감 시각을 가진 경매를 여러 페이지에 배치해 숫자 ID 순서, 중복과 누락 여부, 마지막 커서와 빈 목록을 확인한다. 필터 불일치 커서와 잘못된 입력도 검증한다.
- 이름 검색에서 한글·영문 부분 일치, 앞뒤 공백 제거, 내부 공백 보존, 영문 대소문자 무시, 패턴 문자의 문자 그대로 검색, 단계 필터와 빈 결과를 검증한다. HTTP 테스트에서 빈 검색어의 `400`, 동일 조건의 다음 페이지, 검색어·단계 변경에 대한 `INVALID_CURSOR`, 검색어 없는 기존 커서의 호환을 확인한다.
- HTTP 테스트에서 등록 성공의 `Location`을 익명으로 조회하고, 문자열 ID, UTC 시각, 공개 필드, Problem Details를 확인한다.

### 이름 검색 실행 계획

PostgreSQL 17에서 입찰 가능 경매 5,000건 중 20건에 일치하는 `sword` 검색의 첫 페이지(`LIMIT 21`)를 `EXPLAIN (ANALYZE, BUFFERS)`로 확인했다. 경매와 아이템을 조인한 뒤 정의의 기본 키로 이름을 가져와 부분 일치를 검사하고, 일치한 20건을 마감 시각과 ID 순으로 정렬했다. 이 샘플에서 DB 실행 시간은 약 25ms였다.

이번 샘플 결과를 기준으로 검색 전용 인덱스 도입은 보류한다. 이름 필터가 조인한 행에 적용되므로 경매 수와 검색 트래픽이 늘면 실제 데이터 분포로 다시 측정한다.
