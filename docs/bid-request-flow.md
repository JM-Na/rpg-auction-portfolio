# 입찰 요청의 실행 흐름

이 문서는 현재 WebFlux·R2DBC 입찰 구현을 JPA 서비스에 익숙한 독자가 읽기 위한 안내다. 업무 계약과 DB 규칙은 [입찰 요구사항](bidding-requirements.md)과 [DB 설계](bidding-db-design.md)를 참고한다.

## JPA에서 익숙한 구성과 대응

| JPA 프로젝트에서 익숙한 구성 | 현재 코드 |
| --- | --- |
| REST 컨트롤러 | `BidController`가 서버 Principal에서 회원 ID를 읽고, 입력과 HTTP 응답을 처리한다. |
| 업무 서비스 | `BidService`가 검증, 락 획득, Gold 예약, 결과 기록 순서를 제어한다. |
| 커스텀 Repository | `BidStore`가 `DatabaseClient`로 SQL을 실행하고 결과 행을 서비스에서 쓰는 값으로 변환한다. |
| `@Transactional(isolation = Isolation.READ_COMMITTED)` | `BidService.placeBid()`의 `.as(transaction::transactional)`이 입찰 한 시도를 감싼다. |

## 요청에서 커밋까지

1. **인증과 입력 검증.** Spring Security가 경매 쓰기 요청의 인증과 CSRF를 확인한다. `POST /auctions/{auctionId}/bids`의 컨트롤러는 서버 Principal에서 회원 ID를 읽고 경매 ID, 요청 UUID, 입찰 금액을 검증한 뒤 서비스를 호출한다. [보안 체인](../src/main/java/com/example/rpgauction/member/SignupSecurity.java#L46) · [BidController.placeBid](../src/main/java/com/example/rpgauction/bidding/BidController.java#L44)
2. **시도별 트랜잭션과 경매 락.** 서비스는 요청 전체 시한을 한 번 정한다. 각 시도는 별도 `READ COMMITTED` 트랜잭션에서 DB 제한을 설정하고 경매 한 행을 `FOR NO KEY UPDATE`로 잠근다. 경매가 없으면 `BID_AUCTION_NOT_FOUND`를 반환한다. [격리 수준 설정](../src/main/java/com/example/rpgauction/bidding/BidService.java#L45) · [BidService.placeBid](../src/main/java/com/example/rpgauction/bidding/BidService.java#L56) · [BidService.processOnce](../src/main/java/com/example/rpgauction/bidding/BidService.java#L83) · [BidStore.lockAuction](../src/main/java/com/example/rpgauction/bidding/BidStore.java#L31)
3. **기존 요청 결과 확인.** 경매 락을 얻은 뒤 별도 SQL로 `(회원 ID, 경매 ID, 요청 ID)`의 결과를 읽는다. 락 대기 중 앞선 요청이 커밋한 결과도 이 조회에서 볼 수 있다. 같은 금액이면 성공·거절을 재생하고, 금액이 다르면 `BID_REQUEST_CONFLICT`를 반환한다. 기존 결과가 없을 때 신규 입찰을 처리한다. [기존 요청 조회 분기](../src/main/java/com/example/rpgauction/bidding/BidService.java#L93) · [BidService.replay](../src/main/java/com/example/rpgauction/bidding/BidService.java#L100)
4. **입찰 조건과 지갑 락.** 판매자 본인 여부와 경매 상태를 확인하고, 첫 입찰이면 시작가, 후속 입찰이면 최고 입찰자와 최고가를 검사한다. 이후 신규 입찰자와 직전 최고 입찰자의 지갑을 **회원 ID 오름차순**으로 하나씩 잠근다. 두 지갑의 락이 필요하면 같은 순서를 적용해 교착 가능성을 줄인다. [BidService.processNew](../src/main/java/com/example/rpgauction/bidding/BidService.java#L111) · [BidService.lockWallets](../src/main/java/com/example/rpgauction/bidding/BidService.java#L148) · [BidStore.lockWallet](../src/main/java/com/example/rpgauction/bidding/BidStore.java#L68)
5. **DB 시각과 가용 Gold 확인.** 필요한 지갑 락을 모두 획득한 뒤 `clock_timestamp()`를 읽는다. 이 시각이 입찰 시작 이상, 마감 미만이고 신규 입찰자의 가용 잔액이 충분해야 승인한다. 락을 기다리는 사이에 마감된 경우도 이 시각으로 판정한다. 승인 시각은 `bids.accepted_at`에 저장하고 응답의 `acceptedAt`으로 반환한다. [지갑 락 이후 DB 시각 조회](../src/main/java/com/example/rpgauction/bidding/BidService.java#L141) · [BidService.evaluateFunds](../src/main/java/com/example/rpgauction/bidding/BidService.java#L159) · [BidStore.databaseTime](../src/main/java/com/example/rpgauction/bidding/BidStore.java#L77)
6. **쓰기와 응답.** 신규 입찰자의 Gold를 예약하고 직전 최고 입찰자의 예약을 해제한다. 이어서 `bids`에 입찰을 추가하고, `auctions.current_bid_id`를 갱신한 뒤, `bid_requests`에 성공 결과를 저장한다. 같은 트랜잭션이 커밋되면 컨트롤러가 `201 Created`와 `Location`을 반환한다. [BidService.evaluateFunds](../src/main/java/com/example/rpgauction/bidding/BidService.java#L171) · [BidController.submit](../src/main/java/com/example/rpgauction/bidding/BidController.java#L57)

잔액 부족·가격 미달 같은 **업무상 거절**은 `reject()`가 사유를 저장하고 정상 결과 값으로 반환하므로 커밋된다. 트랜잭션 안에서 SQL 실행이 실패하면 예외가 전파돼 앞선 지갑 변경도 함께 롤백된다. 데드락은 트랜잭션 바깥에서 최대 두 번 재시도한다. 각 락 획득 시도의 대기 상한은 2초이며, 전체 요청 시한 5초에는 DB 연결 대기, 커밋, 재시도와 백오프가 포함된다. [BidService.reject](../src/main/java/com/example/rpgauction/bidding/BidService.java#L191) · [BidService.deadlockRetry](../src/main/java/com/example/rpgauction/bidding/BidService.java#L198) · [전체 시한과 재시도 경계](../src/main/java/com/example/rpgauction/bidding/BidService.java#L62) · [BidStore.setTimeouts](../src/main/java/com/example/rpgauction/bidding/BidStore.java#L20)

## JPA 서비스로 표현한 의사 코드

아래 코드는 제어 흐름을 비교하는 예시다. `repo`는 락, DB 시각, 즉시 실행해야 하는 DML을 명시하는 커스텀 JPA Repository를 뜻한다. PostgreSQL의 동일한 락 모드를 재현하려면 네이티브 SQL로 `FOR NO KEY UPDATE`를 지정한다. `checkAuction`은 판매자와 경매 상태를, `checkPrice`는 시작가와 최고 입찰 조건을 검사한다.

```java
@Service
class JpaBidAttemptService {
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public BidResult placeOnce(Command cmd, Deadline deadline) {
        repo.setPostgresLimits(deadline.remaining());
        var auction = repo.lockAuction(cmd.auctionId());
        if (auction == null) {
            return failure(BID_AUCTION_NOT_FOUND);
        }

        var previous = repo.findRequest(cmd.memberId(), cmd.auctionId(), cmd.requestId());
        if (previous != null) {
            return replayOrConflict(previous, cmd.amount());
        }

        var auctionError = checkAuction(cmd, auction);
        if (auctionError != null) {
            return rejectAndRecord(cmd, auctionError);
        }
        var highest = auction.currentBidId() == null
                ? null : repo.findHighestBid(auction.currentBidId());
        var priceError = checkPrice(cmd, auction, highest);
        if (priceError != null) {
            return rejectAndRecord(cmd, priceError);
        }

        var wallets = new HashMap<Long, Long>();
        for (long memberId : walletIdsInAscendingOrder(cmd.memberId(), highest)) {
            wallets.put(memberId, repo.lockWallet(memberId));
        }
        var decisionAt = repo.databaseTime();
        if (decisionAt.isBefore(auction.startsAt())) {
            return rejectAndRecord(cmd, BID_AUCTION_NOT_STARTED);
        }
        if (!decisionAt.isBefore(auction.endsAt())) {
            return rejectAndRecord(cmd, BID_AUCTION_ENDED);
        }
        if (wallets.get(cmd.memberId()) < cmd.amount()) {
            return rejectAndRecord(cmd, BID_INSUFFICIENT_GOLD);
        }

        repo.changeReservation(cmd.memberId(), cmd.amount());
        if (highest != null) {
            repo.changeReservation(highest.memberId(), -highest.amount());
        }
        long bidId = repo.insertBid(cmd, decisionAt);
        repo.setCurrentBid(cmd.auctionId(), bidId);
        repo.insertResult(cmd, ACCEPTED, bidId);
        return accepted(cmd, bidId, decisionAt);
    }

    private BidResult rejectAndRecord(Command cmd, Code code) {
        repo.insertResult(cmd, code, null);
        return failure(code);
    }
}
```

JPA 예시에서 외부 서비스는 전체 시한을 공유하며 **별도 Spring 빈의 프록시**를 통해 `placeOnce()`를 호출한다. DB 예외가 경계를 빠져나와 롤백된 뒤, 외부 서비스가 데드락에 한해 다음 시도를 호출한다. 이 구조가 현재 코드의 `.as(transaction::transactional)` 바깥에 있는 `.retryWhen(...)`에 대응한다. 의사 코드에서 전체 시한 집행과 오류 변환은 외부 서비스의 책임으로 둔다. [Spring의 선언적 트랜잭션 프록시](https://docs.spring.io/spring-framework/reference/data-access/transaction/declarative/annotations.html)

## Reactor 연산자를 동기 코드처럼 읽기

| 연산자 | 현재 입찰 코드 | JPA 의사 코드에서 같은 역할 |
| --- | --- | --- |
| `Mono.flatMap` | 경매 조회 값으로 기존 결과를 조회하거나, 새 `bidId`로 최고 입찰을 갱신한다. | `long bidId = repo.insertBid(...)` 다음 줄에서 `repo.setCurrentBid(..., bidId)`를 호출하는 것과 같다. 앞 단계 값이 비어 있으면 함수가 실행되지 않으며, 경매 조회는 `switchIfEmpty`로 404 경로를 연결한다. |
| `then` | 예약 변경이 성공적으로 완료된 뒤 입찰을 삽입한다. | `repo.changeReservation(...)`을 호출하고 다음 줄에 `repo.insertBid(...)`를 실행하는 순서다. 앞 단계 결과 값이 필요 없는 곳에 쓴다. |
| `Flux.concatMap` | 정렬된 회원 ID마다 `store.lockWallet(id)`를 실행한다. | `for` 루프에서 지갑을 하나씩 잠그는 것과 같다. 앞 지갑 조회가 끝난 뒤 다음 조회를 시작하므로 락 획득 순서를 유지한다. |

입찰 코드를 따라 읽을 때는 `processOnce()`에서 경매 락과 기존 결과 확인을 보고, `lockWallets()`에서 지갑 락 순서를, `evaluateFunds()`에서 실제 쓰기 순서를 확인하면 된다. [입찰 서비스](../src/main/java/com/example/rpgauction/bidding/BidService.java#L83) · [Reactor concatMap API](https://projectreactor.io/docs/core/release/api/reactor/core/publisher/Flux.html#concatMap(java.util.function.Function))
