# 입찰 요구사항

이 문서는 입찰의 기대 동작과 DB 설계에 필요한 입력을 기록한다.

## 합의된 동작

- 사용자별로 `Total Gold = Available Gold + Reserved Gold` 관계를 유지한다.
- 회원과 지갑은 같은 트랜잭션에서 생성한다. 생성이 완료된 회원은 지갑을 하나 갖는다.
- 새 회원에게 가입 보너스 1,000 Gold를 가용 잔액으로 한 번 지급한다. 전체 보유량 상한까지 남은 여유가 1,000 Gold 미만이면 가입을 허용하고 지갑을 0 Gold로 생성한다. 지급한 Gold는 회원·지갑 생성과 같은 트랜잭션에서 전체 보유량에 반영한다.
- Gold는 정수이며, DB 금액 컬럼은 `BIGINT`를 사용한다. 경매 시작가와 개별 입찰 금액은 각각 **1 이상 1,000,000,000 Gold 이하**다.
- 시스템 전체 보유량은 모든 지갑의 가용 Gold와 예약 Gold의 합이며, 최대 **10^15 Gold**다. 새로운 Gold가 생기는 지급·발행 경로에서 상한을 지킨다. 입찰, 예약 해제, 정산은 기존 Gold를 옮기므로 전체 보유량을 바꾸지 않는다.
- 입찰이 성공하면 신규 입찰자의 Gold를 예약하고, 이전 최고 입찰자가 있으면 기존 예약을 해제한다. Gold 변경, 경매 최고가와 최고 입찰자 변경, 입찰 이력, 멱등성 결과는 같은 PostgreSQL 트랜잭션에서 커밋하거나 함께 롤백한다.
- 첫 입찰은 시작가 이상이어야 하고, 이후 입찰은 현재 최고가를 초과해야 한다.
- 판매자는 자신의 경매에 입찰할 수 없다. 현재 최고 입찰자는 같은 경매에 새 입찰을 제출해 자기 입찰가를 증액할 수 없다. 다른 회원이 최고 입찰자가 된 뒤에는 기존 최고 입찰자도 일반 입찰 조건을 충족하면 다시 입찰할 수 있다.
- 잔액 부족, 입찰가·입찰 자격 조건 미충족, 경매 상태 미충족은 비즈니스 거절이다. 확정된 거절 결과도 멱등성 기록으로 커밋한다.
- 멱등성 범위는 `(userId, auctionId, requestId)`다. 같은 키와 같은 요청은 확정된 결과를 반환하고, 같은 키로 다른 입찰금액을 보내면 충돌로 거절한다. 롤백된 요청은 같은 요청 ID로 재처리할 수 있다.
- 사용 가능 Gold가 700인 사용자가 서로 다른 경매에 500과 400을 동시에 입찰하고 다른 입찰 조건을 모두 충족하면 정확히 하나만 성공한다. 검증에서는 어느 입찰이 성공할지 고정하지 않고 최종 잔액과 예약 Gold를 확인한다.

- 경매 등록 후 5분은 입찰 유예 시간이다. 유예 중에는 입찰할 수 없으며 판매자만 등록을 취소할 수 있다. 입찰 시작 시각에 도달하면 성공한 입찰이 없어도 취소할 수 없다.
- 경매 기간은 **12시간 또는 24시간**으로 고정하며 입찰 시작 시각부터 계산한다. 신규 입찰은 필요한 락을 모두 획득한 뒤 읽은 DB 시각이 입찰 시작 시각 이상이고 마감 시각 미만일 때만 허용한다. 락 대기 중 마감 시각에 도달했다면 요청이 먼저 도착했어도 거절한다.
- 경매 마감은 낙찰 확정, 낙찰자와 판매자 간 Gold 정산, 아이템 이전과 마감 상태 기록을 하나의 PostgreSQL 트랜잭션으로 처리한다. 낙찰자가 없으면 Gold 변경 없이 보관 중인 아이템을 판매자 인벤토리로 돌려준다.
- 아이템당 `OPEN` 경매는 하나만 허용한다. `OPEN` 경매가 있는 아이템은 경매 전용 보관 상태이며 일반 인벤토리에서 사용하거나 거래·재등록할 수 없다. 유예 중과 마감 시각이 지났으나 정산되지 않은 경우도 포함한다. 유예 중 판매자가 등록을 취소하면 보관을 해제한다.

## 확정된 경매 등록 API 계약

- `POST /auctions`의 JSON 본문에 `itemId`(양의 BIGINT를 표현하는 문자열), `startingBidGold`(1~10억 정수), `durationHours`(12 또는 24), `requestId`(필수 UUID)를 받는다. 판매자 ID는 인증 정보에서 가져온다.
- 성공 시 `201 Created`, `Location: /auctions/{auctionId}`와 함께 `auctionId`, `itemId`, `requestId`, `startingBidGold`, `status`, `listedAt`, `startsAt`, `endsAt`을 반환한다. ID는 문자열로, 시각은 UTC로 반환하며, 최초 응답의 `status`는 `OPEN`이다.
- 멱등성 범위는 `(sellerId, requestId)`다. 성공한 등록의 요청 ID를 `auctions.registration_request_id`에 저장하고, `(seller_id, registration_request_id)`를 유일 키로 둔다. 같은 판매자가 같은 아이템·시작가·기간으로 재요청하면 기존 `201`, 동일한 본문과 `Location`을 반환한다. 이미 성공한 키에서 세 값 중 하나라도 바꾸면 `409 AUCTION_REQUEST_CONFLICT`를 반환하고 기존 결과를 보존한다.
- 잘못된 입력은 `400 AUCTION_INVALID_REQUEST`, 아이템이 없거나 판매자 소유가 아니면 `404 AUCTION_ITEM_NOT_FOUND`, 아이템이 이미 `OPEN` 경매에 보관 중이면 `409 AUCTION_ITEM_ALREADY_LISTED`를 반환한다. 정상 거절은 저장하지 않는다. 성공 기록이 없는 요청을 다시 보내면 재요청 시점의 조건으로 판정한다. 오류는 [등록 API 오류 계약](bidding-db-design.md#경매-등록-api와-멱등성)의 Problem Details 형식을 사용한다.
- 등록의 락 대기 제한은 획득 한 건당 **2초**이고, 전체 처리 제한은 인증과 입력 검증 뒤 DB 연결 대기부터 커밋까지 **5초**다. 데드락은 롤백하고 서버에서 자동 재시도하지 않는다.
- 락 대기 초과, 전체 처리 초과, 데드락에는 각각 `AUCTION_REGISTRATION_LOCK_TIMEOUT`, `AUCTION_REGISTRATION_PROCESSING_TIMEOUT`, `AUCTION_REGISTRATION_DEADLOCK`을 반환한다. 세 경우 모두 `503 Service Unavailable`, `retryable: true`, `Retry-After: 1`을 사용한다. 클라이언트는 1초 뒤 같은 요청 ID와 같은 본문으로 재시도한다. 전체 처리 초과 전에 커밋됐다면 재시도는 기존 성공을 재생한다.

## 확정된 경매 등록 취소 API 계약

- `POST /auctions/{auctionId}/cancel`의 경로에서 양의 BIGINT 경매 ID를 받는다. 요청 본문과 `requestId`는 없으며, 요청 회원은 인증 정보에서 식별한다.
- 최초 성공과 같은 판매자의 중복 취소는 `200 OK`와 `auctionId`(문자열), `status: "CANCELLED"`, `cancelledAt`(UTC)을 반환한다. 중복 취소는 경매에 저장된 최초 `finalized_at`을 사용한다. 유예가 끝났거나 아이템이 재등록된 뒤에도 이전 경매의 성공 결과를 반환한다.
- 신규 취소는 판매자의 `OPEN` 경매에 대해, 경매 행과 아이템 행을 순서대로 잠근 뒤 읽은 DB 시각이 `starts_at`보다 이른 경우에만 성공한다. 최초 취소는 `CANCELLED`와 `finalized_at`을 함께 확정한다.
- 잘못된 경매 ID는 `400 AUCTION_CANCEL_INVALID_REQUEST`, 인증 정보가 없으면 `401 Unauthorized`, 없는 경매는 `404 AUCTION_NOT_FOUND`, 판매자가 아닌 회원은 `403 AUCTION_CANCEL_FORBIDDEN`을 반환한다. 이미 마감된 경매는 `409 AUCTION_CANCEL_ALREADY_CLOSED`, 유예가 끝난 `OPEN` 경매는 `409 AUCTION_CANCEL_WINDOW_EXPIRED`를 반환한다.
- 락 대기는 획득 한 건당 **2초**, 전체 처리는 인증과 입력 검증 뒤 DB 연결 대기부터 커밋까지 **5초**로 제한한다. 락 대기 초과, 전체 처리 초과, 데드락은 각각 `AUCTION_CANCEL_LOCK_TIMEOUT`, `AUCTION_CANCEL_PROCESSING_TIMEOUT`, `AUCTION_CANCEL_DEADLOCK`으로 응답한다. 세 경우 모두 `503 Service Unavailable`, `retryable: true`, `Retry-After: 1`을 반환한다.
- 데드락이 발생하면 취소 트랜잭션을 롤백하고 서버는 자동 재시도하지 않는다. 클라이언트는 `Retry-After: 1`에 따라 같은 판매자 인증으로 1초 뒤 같은 경매 ID에 다시 요청한다. 이미 취소가 확정됐다면 최초 성공 응답을 반환하며, 성공 기록이 없다면 현재 상태와 DB 시각으로 취소 가능 여부를 다시 판단한다. [경매 등록 취소 API와 중복 처리](bidding-db-design.md#경매-등록-취소-api와-중복-처리)

## 확정된 입찰 API 계약

- 입찰 요청은 JSON 본문의 `requestId`로 UUID를 받는다. 클라이언트는 같은 입찰을 재시도할 때 요청 ID와 금액을 그대로 보낸다.
- 새 입찰이 성공하면 `201 Created`와 `bidId`, `auctionId`, `requestId`, `amount`, `acceptedAt`을 반환한다. 개별 입찰 URI인 `/auctions/{auctionId}/bids/{bidId}`를 `Location` 헤더로 제공한다. 상세 조회 `GET`은 후속 작업이다.
- 입찰 상태·시간·금액·잔액 조건이 맞지 않거나 현재 최고 입찰자가 다시 입찰하면 `409 Conflict`로 응답한다. 판매자가 자기 경매에 입찰하면 `403 Forbidden`을 반환한다. 이 정상 거절은 [확정된 사유 코드](bidding-db-design.md#정상-거절-응답)를 멱등성 결과로 저장하고, Problem Details(`application/problem+json`)에 `retryable: false`를 담아 반환한다.
- 잘못된 입력은 `400 BID_INVALID_REQUEST`, 대상 경매가 없으면 `404 BID_AUCTION_NOT_FOUND`를 반환한다. 두 경우 모두 멱등성 결과를 저장하지 않는다.
- 같은 키와 같은 금액에는 기존 결과와 HTTP 상태를 그대로 반환한다. 성공 재응답에는 같은 `Location`을 포함하고, 정상 거절 재응답에는 같은 사유 코드를 사용한다. 유효한 요청에서 같은 키로 다른 금액을 제출하면 `409 BID_REQUEST_CONFLICT`를 반환하고 이전 기록을 유지한다.
- 위 세 오류는 모두 Problem Details(`application/problem+json`)에 `retryable: false`를 담아 반환한다. `errors` 배열은 `400`에만 포함하고, `requestId`는 유효한 UUID를 읽을 수 있을 때만 포함한다. 자세한 응답 형식은 [입력·대상·요청 키 오류](bidding-db-design.md#입력대상요청-키-오류)를 따른다.

## 확정된 DB 처리 기준

경매 쓰기 트랜잭션은 PostgreSQL의 `READ COMMITTED`와 비관적 락을 사용한다. 락을 거는 행의 키를 변경하지 않는 경로에서는 `FOR NO KEY UPDATE`를 기본으로 사용한다. 입찰·취소·마감은 기존 경매를 먼저 잠그고 필요한 지갑을 회원 ID 오름차순으로 잠근 뒤 필요한 아이템을 잠근다. 등록·일반 인벤토리 변경은 아이템을 먼저 잠그고 별도 일반 조회로 보관 여부를 확인한다.

입찰 한 번의 처리 전체를 R2DBC `TransactionalOperator`로 감싼다. 정상 거절은 멱등성 결과를 저장한 뒤 정상 결과 값으로 완료해 커밋한다. 데드락은 오류를 트랜잭션 밖으로 전파하고, 롤백이 끝난 뒤 경계 밖에서 같은 요청 ID로 전체 작업을 제한적으로 다시 수행한다. 새 트랜잭션에서 최고가·잔액·기한을 다시 검증한다.

입찰 중 데드락(`40P01`)은 최초 시도 이후 최대 2회 자동 재시도한다. 롤백 후 첫 재시도는 50ms, 두 번째는 100ms를 기준으로 각각 ±25% 무작위 백오프를 적용한다. 락 대기 제한은 획득 한 건당 2초다. 락 대기 초과(`55P03`)는 자동 재시도하거나 멱등성 거절 결과를 저장하지 않고 롤백한다. 호출자는 같은 요청 ID로 다시 시도할 수 있다.

입찰 처리 전체 제한은 인증과 기본 입력 검증을 끝내고 첫 DB 연결을 기다리는 시점부터 5초다. DB 연결 대기, 락, 쿼리, 롤백, 백오프, 재시도, 커밋을 모두 포함한다. 제한에 도달하면 새 시도를 시작하지 않는다.

락 대기 초과, 데드락 재시도 소진, 전체 처리 시간 초과에는 각각 `BID_LOCK_TIMEOUT`, `BID_RETRY_EXHAUSTED`, `BID_PROCESSING_TIMEOUT` 코드와 HTTP `503 Service Unavailable`을 반환한다. 응답은 Problem Details(`application/problem+json`) 형식이며 `Retry-After: 1`을 포함한다. 이 응답을 확정된 입찰 거절로 새로 기록하지 않는다. 클라이언트는 1초 뒤 **같은 요청 ID와 같은 입찰 금액**으로 재시도한다. 처리 시간 초과와 커밋이 겹친 경우에도 같은 요청을 다시 보내면 이미 저장된 결과를 확인할 수 있다.

새 Gold를 발행하는 경로는 현재 전체 보유량을 담은 단일 행의 `gold_supply.outstanding_gold`를 조건부로 갱신한다. 한도가 충분할 때만 증가시키며, 지갑 지급과 함께 커밋하거나 함께 롤백한다.

## DB 설계에서 결정할 사항

미결정 사항과 결정 순서는 [ERD·DB 쓰기 경로의 남은 결정](bidding-db-design.md#남은-결정)을 따른다. 트랜잭션 규칙은 관련 쓰기 경로와 함께 검토한 뒤 구현 전에 가드레일로 기록한다. 같은 행에 접근하는 새 경로가 추가되면 관련 규칙을 다시 검토한다.

락 동작을 별도로 확인할 필요가 있으면, 관찰용 연결에서 PostgreSQL의 `pg_blocking_pids`로 실제 차단 관계를 확인하고 락 해제 후 대기하던 요청이 진행되는지 검증한다.

입찰 이력 및 멱등성 기록의 보관 기간은 해당 기능 설계에서 결정한다.
