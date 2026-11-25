# 내 인벤토리 조회 API 계약

[이슈 #19](https://github.com/JM-Na/rpg-auction/issues/19)에서 확정한 계약이다. 인증된 회원에게 본인 소유 아이템을 숫자 ID 오름차순으로 제공한다. 응답에는 경매 보관 중인 항목도 포함한다.

## 요청

`GET /me/items`는 유효한 로그인 세션 쿠키를 요구한다. 서버는 인증을 확인한 뒤 쿼리를 검증한다. 읽기 요청에는 CSRF 헤더를 요구하지 않는다.

| 쿼리 파라미터 | 생략 시 | 허용값 |
| --- | --- | --- |
| `limit` | `20` | ASCII 십진 숫자로 표시한 1~100의 정수. 앞에 붙은 0은 허용한다. |
| `cursor` | 첫 페이지 | 이 API의 응답으로 받은 `nextCursor` |

같은 파라미터를 반복하거나 빈 값, 정의되지 않은 파라미터를 보내면 `400`이다. `memberId`나 `ownerId` 쿼리도 지원하지 않는다. 회원 ID 헤더가 들어와도 조회 대상은 세션의 Principal로 정한다.

## 성공 응답

`200 OK`, `Content-Type: application/json`, `Cache-Control: no-store`를 반환한다. 최상위 `memberId`는 조회에 사용한 세션 Principal의 양의 BIGINT ID를 문자열로 표현한 값이다. 각 페이지는 `items` 배열과 `nextCursor`를 함께 반환한다. 다음 페이지가 없으면 `nextCursor`는 `null`이다. 빈 결과에도 회원 ID가 포함된다. 예를 들어 회원 42의 빈 결과는 `{"memberId":"42","items":[],"nextCursor":null}`이다. 클라이언트는 회원 ID가 같은 페이지를 이어 붙이고, 회원이 바뀌면 커서 없이 다시 조회한다. [이슈 #63](https://github.com/JM-Na/rpg-auction/issues/63)

| 항목 필드 | 형식 | 의미 |
| --- | --- | --- |
| `itemId` | 문자열 | 양의 BIGINT 아이템 인스턴스 ID. 경매 등록에 사용한다. |
| `itemCode` | 문자열 | `item_definitions.code`의 아이템 종류 코드 |
| `itemName` | 문자열 | 조회 시점의 `item_definitions.name` |
| `status` | 문자열 | `AVAILABLE` 또는 `AUCTION_HELD` |
| `holdingAuctionId` | 문자열 또는 `null` | `AUCTION_HELD`이면 해당 경매의 양의 BIGINT ID, `AVAILABLE`이면 `null` |

```json
{
  "memberId": "42",
  "items": [
    {"itemId":"2","itemCode":"IRON_SWORD","itemName":"철검","status":"AVAILABLE","holdingAuctionId":null},
    {"itemId":"10","itemCode":"OAK_STAFF","itemName":"참나무 지팡이","status":"AUCTION_HELD","holdingAuctionId":"43"}
  ],
  "nextCursor": null
}
```

## 정렬과 커서

- PostgreSQL의 숫자 `item_instances.id` 기준 오름차순이다. 다음 페이지는 `id > lastItemId`인 행에서 시작한다. `limit + 1`건을 요청하고, 초과 행이 있으면 응답에 실제 포함된 마지막 아이템의 ID로 `nextCursor`를 만든다.
- 버전 1 커서는 UTF-8 문자열 `1|me-items|<lastItemId>`를 패딩 없는 Base64 URL 형식으로 인코딩한다. 서버는 길이 64자 이하, 정확한 버전과 API 구분자, 1 이상 `9223372036854775807` 이하의 정규 십진 ID를 검증한다. 앞에 붙은 0이나 부호, 공백은 커서 ID에서 허용하지 않는다. 다시 인코딩한 값이 입력과 일치해야 한다. 클라이언트는 이 값을 불투명한 문자열로 그대로 전달한다.
- 커서는 위치만 나타낸다. 다른 회원의 커서도 해당 요청의 인증 회원 범위 안에서 시작 위치만 지정한다. 커서가 가리키던 아이템이 삭제되거나 소유자가 바뀌었어도 다음 페이지는 같은 숫자 위치에서 계속 읽는다.
- 페이지마다 새로운 조회 스냅샷을 사용한다. 소유 목록이 같으면 연속 페이지에 중복·누락이 없다. 조회 사이에 소유자가 바뀌어 이전 위치보다 작은 ID를 새로 얻었다면 첫 페이지부터 다시 읽을 때 그 아이템이 나타난다.

## 소유권과 경매 보관 상태

Spring Security에서 `GET /me/items`를 인증 경로로 추가한다. 기존 서버 Principal의 이름에서 양의 BIGINT 내부 회원 ID를 읽는다. 스토어는 파라미터로 받은 인증 회원 ID를 `item_instances.owner_member_id` 조건에 바인딩한다. 커서와 회원 조건은 모두 같은 SQL에서 적용한다.

아이템 인스턴스에 정의 테이블을 조인하고, 같은 `item_id`의 `OPEN` 경매만 왼쪽 조인한다. 기존 부분 유일 인덱스가 아이템당 `OPEN` 경매를 최대 하나로 제한한다. 조인된 경매가 있으면 `AUCTION_HELD`, 없으면 `AVAILABLE`을 반환한다. 조회는 한 SQL 스냅샷에서 소유권과 보관 상태를 읽으며 행을 잠그거나 갱신하지 않는다. [아이템 소유·보관 설계](bidding-db-design.md#erd-후보)

| 경매와 정산 상태 | 목록의 결과 |
| --- | --- |
| 등록 유예, 입찰 진행, 마감 시각 경과 후 미정산 | 판매자 소유 목록에 `AUCTION_HELD`와 보관 경매 ID가 표시된다. |
| 취소 또는 유찰 커밋 | 기존 소유자 목록에 `AVAILABLE`과 `null`이 표시된다. |
| 낙찰 정산 커밋 | 판매자 목록에서 사라지며, 낙찰자 목록에 `AVAILABLE`로 나타난다. 이후 다시 등록된 경우 새 `OPEN` 경매를 표시한다. |

`AVAILABLE`은 조회 시점에 보관 경매가 없다는 뜻이다. 경매 등록은 쓰기 트랜잭션에서 소유권과 보관 여부를 다시 검사한다.

## 오류

오류는 기존 `application/problem+json` 형식의 `title`, `status`, `detail`, `code`, `retryable`과 `Cache-Control: no-store`를 사용한다. `400`에만 필드별 `errors` 배열을 포함한다.

| HTTP와 코드 | 조건 |
| --- | --- |
| `401 AUTH_REQUIRED` | 익명 또는 만료 세션. 쿼리 검증보다 먼저 판단하며, 재로그인이 필요하다. |
| `400 INVENTORY_QUERY_INVALID_REQUEST` | 반복·빈 값·미지원 파라미터, 잘못된 페이지 크기 또는 커서 |
| `503 INVENTORY_QUERY_PROCESSING_TIMEOUT` | 입력 검증 후 DB 연결 대기와 조회를 포함한 5초 제한 초과. `retryable: true`, `Retry-After: 1`. |
| `500 INVENTORY_QUERY_FAILED` | 기타 조회 실패. 내부 오류 내용을 담지 않는다. |

`503`에만 `retryable: true`를 사용한다. `errors` 항목은 `field`와 `code`를 담는다. `limit`의 빈 값·형식 오류는 `INVALID_INTEGER`, 범위 초과는 `OUT_OF_RANGE`, `cursor`의 빈 값·형식 오류는 `INVALID_CURSOR`다. 지원하는 파라미터의 반복은 `DUPLICATE_PARAMETER`, 미지원 파라미터는 `UNKNOWN_PARAMETER`로 처리한다.

## 구현 검증

- 실제 로그인 세션과 PostgreSQL에서 성공 응답의 문자열 `memberId`와 아이템 조회 범위가 같은 Principal을 따르는지 확인한다. 회원 ID 헤더와 다른 회원의 커서를 보낸 경우도 포함한다.
- 숫자 ID 순서, 페이지 크기 경계, 빈 결과, 다른 API 커서와 잘못된 커서, 만료 세션의 `401` 우선순위 및 캐시 정책을 검증한다.
- 등록 유예·입찰 진행·정산 대기의 보관 상태, 취소·유찰의 해제, 낙찰 정산의 소유권 이전을 확인한다. 기존 공개 경매 조회와 경매 쓰기의 인증·CSRF 동작도 회귀 검증한다.
