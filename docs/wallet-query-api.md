# 내 Gold 잔액 조회 API 계약

[이슈 #24](https://github.com/JM-Na/rpg-auction/issues/24)에서 다루는 계약이다. 로그인한 회원이 입찰에 사용할 수 있는 Gold와 이미 예약된 Gold를 조회한다.

## 요청

`GET /me/wallet`은 유효한 로그인 세션 쿠키를 요구한다. 경로 변수, 쿼리 파라미터, 요청 본문은 사용하지 않는다. 읽기 요청에는 CSRF 토큰을 요구하지 않는다.

- Spring Security가 인증을 먼저 확인한다. 익명·만료 세션은 미지원 쿼리를 보냈더라도 `401 AUTH_REQUIRED`로 응답한다.
- 인증된 요청에 쿼리 파라미터가 있으면 이름마다 `UNKNOWN_PARAMETER`로 보고한다. 값이 비어 있거나 같은 이름이 반복돼도 해당 이름의 오류는 하나만 반환한다.
- 조회 대상은 서버가 세션의 Principal에서 읽은 내부 회원 ID로 정한다. 회원 ID가 담긴 헤더는 조회 대상 결정에 사용하지 않는다.

## 성공 응답

`200 OK`, `Content-Type: application/json`, `Cache-Control: no-store`를 반환한다.

| 필드 | 형식 | 의미 |
| --- | --- | --- |
| `memberId` | 양의 BIGINT를 담은 십진 문자열 | 지갑 조회에 사용한 세션 Principal의 내부 회원 ID |
| `availableGold` | 0 이상의 JSON 정수 | 지금 사용할 수 있는 Gold. `wallets.available_gold`에서 읽는다. |
| `reservedGold` | 0 이상의 JSON 정수 | 입찰 등에 예약된 Gold. `wallets.reserved_gold`에서 읽는다. |
| `totalGold` | 0 이상의 JSON 정수 | 같은 응답의 `availableGold + reservedGold` |

```json
{
  "memberId": "42",
  "availableGold": 700,
  "reservedGold": 300,
  "totalGold": 1000
}
```

두 잔액은 `wallets.member_id = :memberId` 조건을 적용한 단일 R2DBC 조회에서 함께 읽는다. 조회 시점의 커밋된 잔액으로 합계를 계산하며, 행 잠금이나 갱신은 수행하지 않는다. Gold 전체 보유량 상한은 `10^15`로, 계약상 금액은 JavaScript가 정밀도를 유지하는 정수 범위 안에 있다. [Gold 불변식](bidding-requirements.md)

## 오류 응답

오류 응답은 기존 `application/problem+json` 형식의 `title`, `status`, `detail`, `code`, `retryable`과 `Cache-Control: no-store`를 사용한다. `requestId`는 사용하지 않는다.

| HTTP와 코드 | 조건과 처리 |
| --- | --- |
| `401 AUTH_REQUIRED` | 익명 또는 만료 세션. `retryable: false`이며 재로그인이 필요하다. |
| `400 WALLET_QUERY_INVALID_REQUEST` | 미지원 쿼리 파라미터. `retryable: false`이며 `errors` 배열에 `{"field":"memberId","code":"UNKNOWN_PARAMETER"}` 형식으로 쿼리 이름과 사유를 담는다. |
| `500 WALLET_QUERY_FAILED` | 인증된 회원의 지갑 행 누락 또는 그 밖의 조회 실패. `retryable: false`이며 공통 오류 메시지를 반환한다. |
| `503 WALLET_QUERY_PROCESSING_TIMEOUT` | 인증과 쿼리 검증을 마친 뒤 DB 연결 대기와 조회 결과 수신을 포함한 5초 제한 초과. `retryable: true`와 `Retry-After: 1`을 반환한다. |

가입은 지갑을 같은 트랜잭션에서 생성하므로 지갑 누락은 데이터 불변식 위반이다. 서버 로그에는 내부 회원 ID와 누락 사유를 남긴다. 클라이언트에는 다른 조회 실패와 동일한 `500` 응답을 보내며, 정상적인 0 Gold 지갑은 세 금액이 모두 0인 `200`으로 반환한다. 이 조회에서 지갑을 생성하거나 복구하지 않는다. [회원 가입과 Gold 발행](bidding-db-design.md#회원-가입과-gold-발행-쓰기-경로)

`503`을 받은 클라이언트는 1초 뒤 같은 GET 요청을 다시 보낼 수 있다. `errors` 배열은 `400`에만 포함하고 `Retry-After`는 `503`에만 붙인다.

## 구현 검증

- 실제 로그인 세션과 PostgreSQL로 가입 보너스가 반영된 지갑과 정상적인 0 Gold 지갑을 조회한다. 입찰 성공 후 가용 잔액이 줄고 예약 잔액이 증가하며 합계가 유지되는지 확인한다.
- 잔액이 서로 다른 두 회원을 준비해 각각 자신의 ID와 잔액을 확인한다. 다른 회원 ID를 헤더에 넣어도 응답의 ID와 잔액이 바뀌지 않고, 회원 ID 쿼리는 `400`인지 검증한다. 익명·만료 세션의 `401`이 쿼리 검증보다 앞서는지 확인한다.
- 인증 회원의 지갑이 없는 경우와 일반 DB 오류를 각각 재현해 같은 `500` 응답을 확인한다. 시간 제한을 넘기는 조회에서 `503`과 `Retry-After: 1`을 검증한다.
- 성공·오류의 응답 형식, 캐시 헤더와 CSRF 토큰 없이 조회할 수 있는지 확인한다.
