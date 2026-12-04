# RPG Auction

RPG Auction은 RPG 아이템을 Gold로 거래하는 웹 경매장입니다. 강화 단계와 옵션으로 장비를 검색하고 입찰할 수 있습니다. 경매가 끝나면 정산 배치가 판매자에게 대금을 지급하고 낙찰자에게 아이템을 넘깁니다.

![강화 +4~+5, 공격력 10점 이상, 치명타 확률 250bp 이상으로 검색한 경매 목록. 새벽길 강철검 한 건이 표시된다.](docs/portfolio/media/market-filter.jpg)

[시연 영상 다운로드 (1분 7초)](docs/portfolio/media/auction-demo.webm?raw=true) · [장면별 기록](docs/portfolio/auction-demo.md) · [로컬에서 실행](#거래-시연) · [입찰 트랜잭션 설계](docs/bid-request-flow.md)

## 핵심 설계와 검증

### 동시 입찰에서 지갑을 잠그는 이유

경매 행을 먼저 잠그고, 필요한 지갑 행은 회원 ID 순서로 잠급니다. 지갑 락을 얻을 때 읽은 가용 잔액으로 승인 여부를 판단합니다. 서로 다른 경매에 입찰해도 같은 지갑의 잔액 확인과 예약은 차례로 처리됩니다. 실제 PostgreSQL에서 가용 700 Gold로 두 경매에 500 Gold와 400 Gold를 동시에 입찰했습니다. 한 건만 승인·예약됐고, 다른 입찰은 잔액 부족으로 거절됐습니다. [요청부터 커밋까지](docs/bid-request-flow.md) · [입찰 통합 테스트](src/test/java/com/example/rpgauction/bidding/BidServiceIntegrationTest.java)

### 승인 응답이 사라졌을 때

회원 ID·경매 ID·요청 ID를 키로 입찰 결과를 저장합니다. 승인된 입찰과 Gold 예약, 요청 결과는 한 트랜잭션에서 커밋합니다. 같은 회원이 같은 경매에 요청 ID와 금액을 그대로 보내면 저장한 결과를 돌려줍니다. 브라우저 테스트에서 첫 승인 응답을 가로채 전달하지 않고 같은 요청을 다시 보냈습니다. 재시도에서도 서버는 같은 `201 Created`, 응답 본문과 `Location`을 반환했습니다. 입찰 기록은 한 건이었고 예약 금액도 그대로였습니다. [입찰 요청 계약](docs/bidding-requirements.md) · [실제 API 브라우저 테스트](frontend/test/smoke/bid.mjs)

### 정산 마지막 단계의 실패

낙찰자의 예약 Gold 차감, 판매자 지급, 아이템 이전과 경매 종료를 한 트랜잭션으로 처리합니다. 테스트에서는 마지막 경매 상태 갱신을 실패시켜 먼저 처리한 지갑과 아이템 변경이 함께 롤백되는지 확인했습니다. 실패 조건을 제거한 뒤 다시 정산해 거래가 완료되는 것도 확인했습니다. [정산 설계](docs/bidding-db-design.md) · [정산 통합 테스트](src/test/java/com/example/rpgauction/auction/AuctionSettlementIntegrationTest.java)

### 원본 DB 없이 복원하기

원본 DB에 연결할 수 없는 Linux 환경에서 완료 백업을 새 PostgreSQL 볼륨에 복원했습니다. 경매·입찰 기록, 회원별 가용·예약 Gold, 아이템 소유권을 백업 기준값과 대조했습니다. 체크섬이 맞지 않는 백업은 볼륨 생성 전에 막았습니다. 복원한 DB의 Gold 대사가 어긋나거나 아이템 사양이 백업 보고서와 다르면 앱 기동 전에 멈추는지도 확인했습니다. [복구 리허설과 회귀 테스트](docs/staging-deployment.md#백업-복원-회귀-ci)

현재 실행 단위는 앱 한 개와 PostgreSQL입니다. Spring WebFlux가 HTTP 요청을 받고, 서비스가 R2DBC 트랜잭션을 구성합니다. 저장소에서는 `DatabaseClient`로 PostgreSQL의 행 락과 조건부 갱신을 SQL에 명시합니다. Flyway는 앱 시작 시 JDBC로 같은 DB의 스키마를 갱신합니다.

## 구현된 API

| 사용 목적 | 경로 | 계약 |
| --- | --- | --- |
| 공개 경매 탐색 | `GET /auctions`, `GET /auctions/{auctionId}` | 기본 목록은 입찰 가능 시간인 경매를 마감 임박순으로 보여줍니다. [경매 조회](docs/auction-query-api.md) |
| 회원 가입과 로그인 | `GET /auth/csrf`, `POST /members`, `POST /auth/login`, `POST /auth/logout` | Spring Security 세션을 앱 메모리에 저장합니다. 30분 동안 활동이 없거나 앱을 재시작하면 다시 로그인해야 합니다. [인증·CSRF](docs/member-auth-design.md) |
| 판매와 입찰 | `POST /auctions`, `POST /auctions/{auctionId}/cancel`, `POST /auctions/{auctionId}/bids` | 인증된 회원의 CSRF 토큰이 필요합니다. 등록 후 5분간 판매자가 취소할 수 있고, 이후 12시간 또는 24시간 동안 입찰을 받습니다. [경매 쓰기 계약](docs/bidding-requirements.md) |
| 내 자산과 입찰 기록 | `GET /me/items`, `GET /me/wallet`, `GET /me/bids`, `GET /auctions/{auctionId}/bids/{bidId}` | 서버 세션의 회원 ID로 본인 데이터를 조회합니다. [인벤토리](docs/inventory-query-api.md) · [지갑](docs/wallet-query-api.md) · [입찰 내역](docs/my-bids-query-api.md) · [입찰 상세](docs/bid-detail-query-api.md) |
| 내 판매 경매 | `GET /me/auctions` | 본인이 등록한 경매를 최근 등록순으로 조회하고 `phase`로 좁힐 수 있습니다. [내 판매 경매 목록](docs/my-auctions-query-api.md) |

## 로컬 실행

Java 21과 Docker Compose를 준비한 뒤, Windows PowerShell에서 PostgreSQL과 앱을 시작합니다.

```powershell
docker compose up -d --wait
.\gradlew.bat bootRun
```

Linux와 macOS에서는 같은 Compose 명령을 실행한 뒤 `bash ./gradlew bootRun`으로 앱을 시작합니다.

새 PowerShell에서 공개 목록을 조회합니다. 새 DB의 첫 응답은 `{"items":[],"nextCursor":null}`입니다.

```powershell
Invoke-RestMethod http://127.0.0.1:8080/auctions | ConvertTo-Json
```

기본 개발 DB에 적용된 스키마 버전과 전체 Gold 발행량도 확인할 수 있습니다.

```powershell
docker compose exec -T postgres psql -U rpg_auction -d rpg_auction -c "SELECT version, description, success FROM flyway_schema_history ORDER BY installed_rank;"
docker compose exec -T postgres psql -U rpg_auction -d rpg_auction -c "SELECT id, outstanding_gold FROM gold_supply;"
```

새 DB에서는 버전별 `success`가 모두 `t`이고, 가입 전 `gold_supply`의 초기 행은 `(1, 0)`입니다. 스키마 변경과 인덱스는 버전 순으로 확인할 수 있습니다. [Flyway 마이그레이션](src/main/resources/db/migration)

로컬 기본 DB는 `127.0.0.1:5432/rpg_auction`입니다. DB 주소를 변경할 때는 `R2DBC_URL`과 `FLYWAY_URL`을 모두 같은 DB로 지정합니다. JDBC 주소는 `jdbc:postgresql://`, R2DBC 주소는 `r2dbc:postgresql://`로 시작합니다. 계정은 `R2DBC_USERNAME`, `R2DBC_PASSWORD`로 지정할 수 있고, 마이그레이션 전용 계정이 필요하면 `FLYWAY_USER`, `FLYWAY_PASSWORD`를 사용합니다.

## 거래 시연

영상에서는 두 입찰자가 같은 경매에서 서로 추월하고, 정산 후 낙찰자가 아이템을 받습니다. 입찰이 없어 아이템이 반환된 장면도 담았습니다. [영상과 장면별 기록](docs/portfolio/auction-demo.md)

로컬 런처로 장비 다섯 종 검색과 500 Gold 입찰 한 건의 정산을 따라 할 수 있습니다. Windows PowerShell, Java 21, Docker Desktop의 로컬 Linux 엔진, [`frontend/.node-version`](frontend/.node-version)의 Node.js를 준비하고 저장소 루트에서 실행합니다.

```powershell
npm.cmd --prefix frontend ci
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\scripts\run-auction-demo.ps1
```

판매자·입찰자용 비밀번호를 가려진 프롬프트에 각각 15~128자로 입력합니다. 런처가 전용 PostgreSQL, Spring API, Vite를 시작합니다. `DEMO_READY`에 표시된 [경매 목록](http://127.0.0.1:15173/market)을 열고 `sellerLogin`, `bidderLogin`으로 일반 창과 시크릿 창에 각각 로그인합니다.

1. 공개 경매 목록에서 `search`에 나온 `시연-<run>`을 검색하면 다섯 건이 나옵니다. `강화·옵션 필터`를 열고 `옵션 없음`을 적용하면 `+0`인 A만 나옵니다. 옵션 유무를 `전체`로 돌린 뒤 `공격력 최소값 (점)`에 `10`만 적용하면 네 건이 나옵니다.
2. 최소 강화 `4`, 최대 강화 `5`, 공격력 `10`, 치명타 확률 최소값 `250`을 함께 적용하면 B 한 건이 남습니다. 상세에서 `+4`, `10점`, `2.5%`를 확인합니다.
3. 입찰자 창에서 B에 **500 Gold**를 입찰합니다. 입찰 내역과 지갑의 가용 **500 Gold**, 예약 **500 Gold**를 확인한 뒤 런처 터미널에 `settle`을 입력합니다. 런처는 B의 마감 시각을 당기고 실제 정산 배치가 `SOLD`를 기록할 때까지 기다립니다.
4. `DEMO_SETTLED`가 나오면 판매자 지갑 **1,500 / 0 / 1,500 Gold**, 낙찰자 지갑 **500 / 0 / 500 Gold**를 가용·예약·총액 순으로 확인합니다. 판매 내역의 낙찰가를 공개 상세와 비교합니다. 런처는 양쪽 인벤토리와 DB를 대조해 경매의 `itemId`가 낙찰자 `winnerId`에게 이전됐음을 출력합니다.
5. 런처에 `q`를 입력하면 그 실행의 Spring과 Vite가 종료됩니다. 다음 실행은 새 계정과 샘플을 만들며, 이전 거래와 데모 볼륨을 보존합니다. 데모 PostgreSQL도 중지하려면 `docker compose -f compose.demo.yaml stop postgres`를 실행합니다.

데모는 루프백 DB `25432`, API `18082`, 웹 `15173`을 사용합니다. 해당 포트가 점유됐거나 원격 Docker, 외부 DB 연결 설정, 일치하지 않는 컨테이너·볼륨이 감지되면 쓰기 전에 종료합니다. 실패 메시지의 실행 ID, 단계, 로그 경로로 진단할 수 있습니다. [시연 설계와 검증 기준](docs/local-auction-scenario.md#포트폴리오-시연)

## 빌드와 테스트

Java 21과 실행 중인 Docker 엔진이 필요합니다. 전체 빌드에는 WebTestClient HTTP 테스트와 Testcontainers의 PostgreSQL 17 통합 테스트가 포함됩니다. 테스트가 자체 DB를 시작하므로 기본 개발 DB가 꺼져 있어도 실행할 수 있습니다.

```powershell
.\gradlew.bat --no-daemon build
```

Linux와 macOS에서는 `bash ./gradlew --no-daemon build`를 사용합니다. 연결과 스키마 제약만 확인하려면 `build` 대신 `test --tests "*PostgresConnectionTest"`를 실행합니다.

### 로컬 경매 시나리오 검증

Java 21과 Docker Desktop의 로컬 Linux 엔진을 준비한 뒤, 저장소 루트에서 실행합니다.

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\scripts\verify-local-auction.ps1
```

전용 Compose DB와 임시 앱으로 회원 가입, 가입 때 받은 새벽길 연습검 등록, 입찰, 자동 정산을 확인합니다. DB 포트는 `15432`, 앱 포트는 `18081`이며 둘 다 루프백에 바인딩됩니다. 실행 결과에 경매·입찰·아이템 ID와 지갑 잔액이 표시됩니다. 앱은 종료하고 전용 DB와 이전 실행 결과는 보존합니다. [로컬 경매 시나리오](docs/local-auction-scenario.md)

개발은 이슈 단위로 진행하며 PR에서 전체 빌드와 테스트를 실행합니다. [개발 워크플로](docs/development-workflow.md) · [에이전트 작업 규칙](AGENTS.md)

## 라이선스와 자산 출처

프로젝트에서 작성한 소스 코드에는 [MIT 라이선스](LICENSE)를 적용합니다. 프로젝트 자체 아트와 [시연 자료](docs/portfolio/)의 저작권은 권리자에게 유보됩니다. 제3자 자산은 각각의 라이선스를 따릅니다.

- 경매소 문양, 아치, 감정대 인장과 새벽길 연습검 그림은 RPG Auction 디자인 시안에서 가져왔습니다.
- 철과 구리 표면은 Poly Haven의 CC0 1.0 텍스처를 가공했습니다. [Poly Haven 라이선스](https://polyhaven.com/license) · [사용한 텍스처](frontend/src/assets/arsenal/SOURCES.md)
- 도현체, Arsenal Sans KR(IBM Plex Sans KR 기반), Barlow Condensed는 SIL Open Font License 1.1을 따릅니다. [서체 출처](frontend/src/assets/arsenal/SOURCES.md) · [도현체 OFL](frontend/src/assets/arsenal/OFL-do-hyeon.txt) · [Arsenal Sans KR OFL](frontend/src/assets/arsenal/OFL-ibm-plex-sans-kr.txt) · [Barlow Condensed OFL](frontend/src/assets/arsenal/OFL-barlow-condensed.txt)
