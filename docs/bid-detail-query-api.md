# 본인 입찰 상세 조회 API 계약

[이슈 #26](https://github.com/JM-Na/rpg-auction/issues/26)에서 다루는 계약이다. 입찰에 성공한 회원은 `201 Created` 응답의 `Location`에서 승인 당시의 입찰 기록을 읽을 수 있다. 최초 성공과 멱등 재요청은 같은 URI를 반환한다. [입찰 요구사항](bidding-requirements.md)

## 요청과 조회 권한

`GET /auctions/{auctionId}/bids/{bidId}`에는 유효한 로그인 세션 쿠키가 필요하다. 이 조회에는 CSRF 토큰, 요청 본문, 쿼리 파라미터를 사용하지 않는다.

| 경로 변수 | 검증 | 의미 |
| --- | --- | --- |
| `auctionId` | 기존 경매 API와 같은 양의 BIGINT 검증 | 입찰이 속한 경매 ID |
| `bidId` | 기존 경매 API와 같은 양의 BIGINT 검증 | 승인된 입찰 ID |

Spring Security가 인증을 먼저 확인한다. 인증된 요청에서는 경로 ID를 먼저 검증하고, 유효한 경로에 쿼리가 있으면 미지원 파라미터로 처리한다. 잘못된 경로 ID는 필드별로 보고하고, 미지원 쿼리는 값이나 반복 횟수와 관계없이 이름별로 한 번 보고한다.

서버는 세션 Principal의 이름에서 내부 회원 ID를 읽는다. `bids`에서 `auction_id = :auctionId`, `id = :bidId`, `bidder_id = :memberId`가 모두 맞는 행을 단일 R2DBC 조회로 읽는다. 회원 ID 헤더나 쿼리로 조회 대상을 선택할 수 없다. 판매자를 포함해 입찰자 본인이 아닌 회원에게는 해당 기록을 반환하지 않는다.

경매 상태나 현재 최고 입찰 여부를 조회 조건에 사용하지 않는다. 새 최고 입찰이나 정산 이후에도 같은 URI에서 승인 당시의 금액과 시각을 읽을 수 있다. 기존 `bids` 테이블만 사용하며 행 잠금이나 갱신을 수행하지 않는다. [입찰 DB 설계](bidding-db-design.md)

## 성공 응답

`200 OK`, `Content-Type: application/json`, `Cache-Control: no-store`를 반환한다.

| 필드 | 형식 | 의미 |
| --- | --- | --- |
| `auctionId` | 문자열 | 양의 BIGINT 경매 ID |
| `bidId` | 문자열 | 양의 BIGINT 입찰 ID |
| `amount` | JSON 정수 | 승인된 Gold 금액. 1~10억 |
| `acceptedAt` | 문자열 | `bids.accepted_at`에 저장된 승인 시각. ISO 8601 UTC |

```json
{
  "auctionId": "72",
  "bidId": "104",
  "amount": 500,
  "acceptedAt": "2026-11-21T05:00:00Z"
}
```

네 값은 같은 입찰의 POST 성공 응답과 일치한다. `requestId`는 POST 요청의 멱등성에 사용하며 상세 응답 필드에서 제외한다. 현재 최고 입찰 여부, 입찰자 ID, 판매자 ID도 상세 응답에 포함하지 않는다.

## 오류 응답

기존 `application/problem+json` 형식의 `title`, `status`, `detail`, `code`, `retryable`과 `Cache-Control: no-store`를 사용한다. `requestId`는 포함하지 않는다.

| HTTP와 코드 | 조건과 처리 |
| --- | --- |
| `401 AUTH_REQUIRED` | 익명·만료 세션. 경로 ID와 쿼리를 검증하기 전에 응답한다. |
| `400 BID_QUERY_INVALID_REQUEST` | 잘못된 경로 ID는 `INVALID_ID`, 미지원 쿼리 이름은 `UNKNOWN_PARAMETER`로 보고한다. `errors` 배열의 각 항목은 `field`와 `code`를 담는다. |
| `404 BID_NOT_FOUND` | 없는 입찰, 경매 ID 불일치, 타인 입찰에 같은 코드와 설명을 반환한다. |
| `500 BID_QUERY_FAILED` | 기타 조회 오류. 내부 오류 세부 정보는 서버 로그에 남기고 공통 오류 메시지를 반환한다. |
| `503 BID_QUERY_PROCESSING_TIMEOUT` | 인증과 입력 검증 후 DB 연결 대기와 조회 결과 수신을 포함한 5초 제한을 초과한 경우다. `Retry-After: 1`을 반환한다. |

`503`만 `retryable: true`이고, 클라이언트는 1초 뒤 같은 GET을 다시 보낼 수 있다. `errors`는 `400`에만 포함한다.

## Location과 구현 검증

1. PostgreSQL에 연결한 서버에서 실제 로그인 세션과 CSRF 토큰으로 입찰 POST를 보내 `201`을 받는다. 응답의 `Location` 값으로 GET을 보내 `200`과 캐시 헤더를 확인하고, 입찰 ID·경매 ID·금액·승인 시각을 POST 응답과 대조한다. GET에는 CSRF 토큰을 보내지 않는다.
2. 같은 회원이 같은 요청 UUID와 금액으로 입찰 POST를 재전송한다. `201`과 최초 응답과 동일한 `Location`을 확인하고, 그 URI를 다시 조회해 같은 기록을 받는지 검증한다.
3. 다른 회원이 더 높은 금액으로 입찰한 뒤, 처음 입찰한 회원이 원래 URI를 다시 조회한다. 정산이 커밋된 뒤에도 같은 네 값이 반환되는지 확인한다.
4. 같은 URI를 판매자·다른 입찰자의 세션으로 요청한다. 존재하지 않는 입찰 ID나 다른 경매 ID로 조회한 경우와 동일한 `404` 문제 응답이 오는지 검증한다. 회원 ID 헤더를 추가해도 조회 권한은 바뀌지 않는다.
5. 익명·만료 세션은 잘못된 ID를 보내도 `401`을 반환하는지 확인한다. 인증 세션으로 잘못된 경로 ID와 미지원 쿼리를 보내 `400` 응답을 검증한다. 완료되지 않는 조회와 일반 DB 오류를 재현해 각각 `503`과 `500`의 응답 형식·캐시·재시도 헤더를 확인한다.
