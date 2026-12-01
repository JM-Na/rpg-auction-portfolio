# 내 입찰 내역 조회 API 계약

[이슈 #28](https://github.com/JM-Na/rpg-auction/issues/28)에서 다룬다. 로그인한 회원이 승인된 본인 입찰을 최신순으로 찾아 기존 상세 URI를 열 수 있게 한다. [입찰 상세 조회 계약](bid-detail-query-api.md)

개인별 거래 결과는 [#138의 설계](my-bids-result-design.md)에서 각 입찰 건의 조회 시점 상태로 확정했다.

## 요청

`GET /me/bids`는 유효한 로그인 세션 쿠키를 요구한다. Spring Security가 입력 검증보다 먼저 인증을 확인한다. 요청 본문과 CSRF 토큰은 사용하지 않는다.

| 쿼리 파라미터 | 생략 시 | 허용값 |
| --- | --- | --- |
| `limit` | `20` | ASCII 십진 숫자로 표시한 1~100의 정수. 앞에 붙은 0을 허용한다. |
| `cursor` | 첫 페이지 | 이 API가 발급한 `nextCursor` |

지원하는 파라미터를 반복하거나 빈 값 또는 미지원 파라미터를 보내면 `400`이다. `memberId`나 `bidderId` 쿼리도 지원하지 않는다.

## 성공 응답

`200 OK`, `Content-Type: application/json`, `Cache-Control: no-store`를 반환한다. 최상위에는 `memberId`, `items`, `nextCursor`가 항상 포함된다. `memberId`는 조회에 사용한 세션 Principal의 양의 BIGINT 내부 회원 ID를 담은 십진 문자열이다. 결과가 없으면 `items`는 빈 배열이고, 다음 페이지가 없으면 `nextCursor`는 `null`이다.

| 항목 필드 | 형식 | 의미 |
| --- | --- | --- |
| `bidId` | 문자열 | 양의 BIGINT 입찰 ID |
| `auctionId` | 문자열 | 양의 BIGINT 경매 ID |
| `amount` | JSON 정수 | 승인된 Gold 금액. 1~10억 |
| `acceptedAt` | 문자열 | `bids.accepted_at`에 저장한 승인 시각. ISO 8601 UTC |
| `bidStatus` | 문자열 | 해당 입찰 건의 현재 상태. `LEADING`, `OUTBID`, `PENDING_SETTLEMENT`, `WON`, `LOST` 중 하나 |

```json
{
  "memberId": "42",
  "items": [
    {"bidId":"104","auctionId":"72","amount":500,"acceptedAt":"2026-11-21T05:00:00.123456Z","bidStatus":"LEADING"}
  ],
  "nextCursor": null
}
```

기존 승인 필드 네 개는 `GET /auctions/{auctionId}/bids/{bidId}`의 값과 일치한다. 조회 URL은 경매 ID와 입찰 ID로 구성한다. 같은 POST의 멱등 재요청은 기존 승인 기록을 재사용한다. 이미 최고가에서 밀렸거나 경매가 정산된 입찰도 포함한다.

### 입찰 건별 판정

하나의 SQL에서 조회한 `statement_timestamp()`, 경매 상태, `current_bid_id`를 사용한다. 비교 대상은 회원 ID와 별개인 각 행의 `bidId`다. [상태 전이와 재입찰 예시](my-bids-result-design.md#같은-경매에-여러-번-입찰한-경우)

| `bidStatus` | 판정 |
| --- | --- |
| `LEADING` | 입찰 가능 시간에 `OPEN`이고 해당 행이 최고 입찰 |
| `OUTBID` | `OPEN`이고 다른 행이 최고 입찰. 마감 후 정산 전에도 적용 |
| `PENDING_SETTLEMENT` | `OPEN`인 경매가 마감 시각에 도달했고 해당 행이 최고 입찰 |
| `WON` | 정산 커밋으로 `CLOSED`가 됐고 해당 행이 보존된 최고 입찰 |
| `LOST` | 정산 커밋으로 `CLOSED`가 됐고 다른 행이 보존된 최고 입찰 |

정산이 커밋되기 전에는 `OPEN`의 결과를 사용한다. 승인 행이 있는데 최고 입찰 참조가 비어 있거나 입찰 시작 전·취소 상태라면 데이터 불일치로 기록하고 `500 BID_LIST_FAILED`를 반환한다.

## 정렬과 커서

최신 입찰을 먼저 찾을 수 있도록 `accepted_at DESC, id DESC`로 정렬한다. ID 역순만 쓰면 서로 다른 경매에 대한 동시 요청에서 순번과 승인 시각이 서로 다를 수 있다. 승인 시각이 같으면 숫자 ID가 큰 항목을 먼저 반환한다.

1. 첫 페이지에는 커서 조건을 적용하지 않는다. 다음 페이지에는 `(accepted_at, id) < (:lastAcceptedAt, :lastBidId)`를 적용한다.
2. 최대 `limit + 1`건을 읽은 뒤 요청한 크기까지 반환한다. 초과 행이 있으면 응답에 실제로 포함된 마지막 입찰의 시각·ID로 `nextCursor`를 만든다.
3. 버전 1 커서는 UTF-8 문자열 `1|me-bids|<acceptedAt>|<bidId>`를 패딩 없는 Base64 URL 형식으로 인코딩한다. 시각은 Java `Instant.toString()`의 UTC 표기이며 PostgreSQL 마이크로초 정밀도를 보존한다. ID는 선행 0·부호·공백 없는 양의 BIGINT 십진 표기다.
4. 서버는 128자 이하의 커서에서 버전·API 구분자·필드 수·정규 인코딩을 검사한다. 시각은 기존 경매 조회 커서와 같은 유한 PostgreSQL 범위 및 마이크로초 정밀도를 적용한다. 다시 인코딩한 값은 받은 커서와 일치해야 한다. 클라이언트는 커서를 그대로 전달한다.

각 페이지는 조회 시점의 새 PostgreSQL 스냅샷을 사용한다. 같은 데이터 집합에서는 연속 페이지에 중복·누락이 없다. 커서보다 최신 위치에 새 입찰이 커밋됐다면 첫 페이지부터 다시 조회할 때 나타난다. 조회 사이에 늦게 커밋된 입찰은 승인 시각·ID가 커서보다 이전이면 다음 페이지의 조회 대상이 될 수 있다.

## 본인 필터와 인덱스

세션 Principal에서 양의 BIGINT 내부 회원 ID를 읽고, 모든 페이지의 단일 R2DBC 조회에 `bids.bidder_id = :memberId`를 적용한다. 쿼리 파라미터, 헤더, 커서로 조회할 회원을 지정할 수 없다. 다른 회원의 커서를 사용해도 그 시각·ID는 자기 입찰 목록의 위치에만 적용된다. 본인 입찰 페이지를 먼저 자르고 경매 PK로 상태 판정에 필요한 값을 읽는다. 전체 조회는 행 잠금 없이 진행하며, 응답에는 다른 입찰 ID나 회원 ID를 담지 않는다.

기존 `(auction_id, bidder_id, id)` 유일 인덱스는 경매 ID가 앞에 있다. 회원별 최신순 조회는 Flyway V5의 `bids_bidder_accepted_at_id_idx (bidder_id, accepted_at DESC, id DESC)`를 사용한다. 본인 조건과 정렬·커서 범위를 한 인덱스로 처리할 수 있고, 입찰 INSERT에는 인덱스 갱신 비용이 추가된다. [입찰 DB 설계](bidding-db-design.md)

PostgreSQL 17에 입찰자 200명, 경매 250건, 입찰 50,000건을 준비해 `ANALYZE`와 `EXPLAIN (ANALYZE, BUFFERS)`를 실행했다. 첫 페이지와 후속 페이지 모두 `bids_bidder_accepted_at_id_idx`로 21행을 읽고 `auctions_pkey`로 행마다 경매 한 건을 조회했다. 후속 페이지는 `(accepted_at, id)`의 커서 범위도 인덱스 조건에 포함했다. 두 계획 모두 별도 정렬이 없었다.

## 오류 응답

기존 `application/problem+json`과 `Cache-Control: no-store`를 사용한다. `errors`는 `400`에만 포함하며, `requestId`는 사용하지 않는다.

| HTTP와 코드 | 조건 |
| --- | --- |
| `401 AUTH_REQUIRED` | 익명·만료 세션. 입력 검증보다 먼저 응답한다. |
| `400 BID_LIST_INVALID_REQUEST` | 미지원 이름 `UNKNOWN_PARAMETER`, 반복 `DUPLICATE_PARAMETER`, 페이지 크기 형식 `INVALID_INTEGER` 또는 범위 `OUT_OF_RANGE`, 빈 값·형식·정밀도·구분자가 잘못된 커서 `INVALID_CURSOR`. |
| `503 BID_LIST_PROCESSING_TIMEOUT` | 인증·입력 검증 후 DB 연결 대기와 페이지 조회를 포함한 5초 제한 초과. `retryable: true`, `Retry-After: 1`. |
| `500 BID_LIST_FAILED` | 기타 조회 실패. 세부 오류는 서버에 기록한다. |

`503` 외에는 `retryable: false`를 사용한다. 빈 `limit`은 `INVALID_INTEGER`로 처리하고, 각 입력 오류는 `errors`의 `field`와 `code`로 보고한다. [인벤토리 조회의 오류 규칙](inventory-query-api.md#오류)

## 구현 검증

- 실제 로그인 세션과 PostgreSQL로 본인 필터와 `memberId` 응답, 타인 커서·회원 ID 헤더의 영향, 익명·만료 세션의 인증 우선순위를 검증한다.
- 승인 시각이 같은 입찰과 마이크로초만 다른 입찰을 준비한다. 페이지 경계에서 숫자 ID와 시각의 순서를 확인하고, 동일 데이터의 연속 페이지에서 중복·누락이 없는지 검사한다.
- 빈 목록, 기본·최대 페이지 크기, 잘못된 커서, 다른 API의 커서를 검증한다. 마지막 페이지에는 다음 커서가 없는지 확인한다.
- 최초 입찰과 멱등 재요청이 한 항목으로 조회되고, 기존 상세의 네 응답 필드와 일치하는지 확인한다. 새 최고 입찰과 정산 후에도 승인 기록을 읽을 수 있는지 검증한다.
- 추월·재입찰·정산에서 같은 경매의 두 승인 행이 다른 상태를 갖는지 확인한다. 최고 입찰은 마감 경계부터 정산 대기이며, 이전 커서로 조회해도 동일 입찰 행의 최신 상태를 반환한다.
- HTTP 테스트에서 성공·오류 캐시 헤더, 일반 조회 실패 응답, 5초 타임아웃과 재시도 헤더를 확인한다.
