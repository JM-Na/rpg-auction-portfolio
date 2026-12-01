# 프론트엔드 로컬 실행

React·TypeScript·Vite 앱이다. [`frontend/.node-version`](.node-version)의 Node.js `24.22.3`과 이 배포판에 포함된 npm을 사용한다. 아래 명령은 저장소 루트에서 실행한다.

## 개발 서버와 API

1. 로컬 PostgreSQL을 `docker compose up -d --wait`로 준비한다.
2. 별도 터미널에서 백엔드를 시작한다. 기본 주소는 `http://127.0.0.1:8080`이다.
3. 프론트 의존성을 설치하고 개발 서버를 시작한다.

| 작업 | Windows PowerShell | Linux / macOS |
| --- | --- | --- |
| 백엔드 시작 | `.\gradlew.bat bootRun` | `bash ./gradlew bootRun` |
| 프론트 설치 | `npm.cmd --prefix frontend ci` | `npm --prefix frontend ci` |
| 프론트 시작 | `npm.cmd --prefix frontend run dev` | `npm --prefix frontend run dev` |
| UI 테스트용 Chromium 설치 | `npm.cmd --prefix frontend exec -- playwright install --only-shell chromium` | `npm --prefix frontend exec -- playwright install --only-shell chromium` |
| 프론트 검사 | `npm.cmd --prefix frontend run check` | `npm --prefix frontend run check` |

브라우저에서 `http://127.0.0.1:5173/market`을 연다. Vite는 `/`, `/market`, `/account`, `/login`에서 같은 React 앱 진입점을 제공한다. `/auctions`, `/auth`, `/me`, `/members`와 각 하위 경로는 기존 API로 전달한다. 클라이언트는 `fetch('/auctions')`처럼 상대 경로를 사용한다. 프록시는 API의 상태와 본문, `Set-Cookie`, `Location`, `Retry-After`, `Cache-Control` 헤더를 전달한다.

백엔드 포트를 바꿔 실행할 때는 `frontend/.env.local`에 개발 프록시 대상을 지정하고 Vite를 다시 시작한다.

```dotenv
RPG_AUCTION_API_TARGET=http://127.0.0.1:18081
```

## 검사와 CI

`check`는 ESLint, TypeScript 타입 검사, 프록시·UI 테스트, Vite 빌드를 순서대로 실행한다. 프록시 테스트는 실제 Vite 개발 서버와 테스트용 HTTP 백엔드를 임시 루프백 포트에서 실행해 경로와 HTTP 전달을 확인한다. UI 테스트는 Chromium과 모의 API 응답으로 목록의 검색, 단계, URL 복원, 페이지 상태를 확인한다. Linux에서 브라우저 시스템 라이브러리가 필요한 경우 Playwright의 `install` 명령에 `--with-deps`를 추가한다.

`Frontend build and test`는 `main` 대상 PR과 `main` 푸시에서 프론트 코드나 다음 공유 파일이 변경될 때 동일한 `npm ci`와 `check`를 실행한다.

- `frontend/**`
- `.github/workflows/frontend-ci.yml`
- `docs/frontend-ux.md`
- `docs/auction-query-api.md`

루트의 `Build and test`는 기존 백엔드 검사를 담당한다. [프론트 개발 설계](../docs/monorepo-development-design.md) · [경매 목록 API](../docs/auction-query-api.md)

### 실패 진단 아티팩트

GitHub Actions에서 실패한 실행의 **Summary → Artifacts**를 열어 다음 파일을 다운로드할 수 있다. 보관 기간은 7일이며 이름 끝의 숫자는 실행 시도 번호다.

| 아티팩트 | 로컬 파일 | 확인할 수 있는 정보 |
| --- | --- | --- |
| `frontend-playwright-failure-<시도 번호>` | `frontend/test-diagnostics/frontend-playwright.json` | 실행 결과, 러너 오류 건수, 실패한 테스트 파일과 줄, 실패 단계 종류와 위치, 재시도 번호와 소요 시간 |
| `web-smoke-failure-<시도 번호>` | `frontend/test-diagnostics/web-smoke.json` | 실패한 시나리오 단계, 오류 유형, 정리 실패 여부, 전체 및 단계 소요 시간 |

아티팩트에는 위 JSON만 담는다. 로그인 입력값, 세션 쿠키, CSRF 토큰이 들어갈 수 있는 화면 캡처, 첨부 파일, 네트워크 데이터와 원본 오류 메시지는 수집 대상에서 제외한다. 로컬 Playwright 실패 화면은 기존대로 `frontend/test-results/`에서 확인할 수 있다.

검사가 통과하거나, 의존성 설치 등 진단 파일 생성 전 단계에서 실패하면 아티팩트가 생성되지 않는다. 실패 단계의 로그는 같은 Actions 실행의 **Jobs**에서 확인한다.

## 실제 API 거래 스모크 테스트

Java 21, 로컬 Docker 엔진, 위 표의 프론트 의존성과 Playwright Chromium을 준비한다. Docker는 Unix 소켓 또는 Windows 로컬 명명된 파이프로 연결한다. 먼저 현재 소스의 Spring Boot JAR를 빌드하고, 이후 `test:smoke`로 같은 흐름을 다시 실행할 수 있다. 백엔드 소스를 변경하면 JAR를 다시 빌드한다.

| 작업 | Windows PowerShell | Linux / macOS |
| --- | --- | --- |
| 현재 백엔드 실행 JAR 빌드 | `.\gradlew.bat --no-daemon bootJar` | `bash ./gradlew --no-daemon bootJar` |
| 실제 API 거래 스모크 | `npm.cmd --prefix frontend run test:smoke` | `npm --prefix frontend run test:smoke` |

실행마다 PostgreSQL 17 컨테이너와 Spring·Vite의 임시 루프백 포트를 사용한다. 판매자와 두 입찰자는 실제 API로 가입하고 각자의 Chromium 세션에서 로그인한다. 판매자가 지급 아이템을 등록하면 두 입찰자가 같은 공개 상세에서 500 Gold, 700 Gold 순으로 입찰한다. 각 입찰 응답과 최고가·입찰 내역을 확인한다. 700 Gold 입찰 후 첫 입찰자의 예약 500 Gold가 풀리고, 두 번째 입찰자의 700 Gold가 예약되는지 확인한다. [최고가 갱신 스모크 #84](https://github.com/JM-Na/rpg-auction/issues/84)

임시 DB의 해당 경매 시각을 앞당기고 실제 배치가 낙찰을 확정할 때까지 기다린다. 판매 목록의 낙찰가 700 Gold와 확정 시각을 공개 상세와 비교한다. 판매자·첫 입찰자·낙찰자의 가용 잔액은 각각 1,700·1,000·300 Gold이고, 예약은 모두 0이며 총 Gold는 3,000이다. 같은 아이템 ID가 낙찰자에게 이전됐는지 인벤토리와 DB에서 확인한다. [거래 스모크 #78](https://github.com/JM-Na/rpg-auction/issues/78)

재입찰 시나리오에서는 최고 입찰자의 추가 입찰이 `409 BID_ALREADY_HIGHEST`로 거절되는지 확인한다. 두 번째 입찰자가 300 Gold로 추월하면 첫 입찰자의 기존 상세 탭에서 최소 입찰가 301 Gold와 가용 1,000 Gold를 확인하고 301 Gold 입찰을 제출한다. 자동 마감 후 같은 탭에서 입찰 모달이 열리지 않고 승인 기록이 그대로인지 대조한다. [재입찰 스모크 #106](https://github.com/JM-Na/rpg-auction/issues/106)

별도 판매자 세션에서 등록 유예 중 취소의 `200` 응답과 판매 목록의 `CANCELLED` 표시, 같은 아이템의 반환을 검증한다. 반환된 아이템을 다시 등록하고 취소 확인창을 연 뒤 임시 DB에서 해당 경매의 입찰 시작 시각을 앞당긴다. `409 AUCTION_CANCEL_WINDOW_EXPIRED` 안내, 갱신된 판매 목록의 `BIDDING`, 같은 경매의 아이템 보관 상태 유지를 확인한다. [판매 취소 스모크 #80](https://github.com/JM-Na/rpg-auction/issues/80)

입찰이 없는 경매는 임시 DB에서 해당 경매의 시각을 앞당기고 실제 배치가 유찰을 확정할 때까지 기다린다. 판매 목록에 유찰과 확정 시각이 표시되고, 같은 아이템이 판매 가능한 상태로 반환되는지 확인한다. 판매자 지갑의 가용·예약·총 Gold도 마감 전후에 대조한다. [유찰 스모크 #82](https://github.com/JM-Na/rpg-auction/issues/82)

동시 입찰은 가용 700 Gold인 같은 회원의 두 탭에서 500 Gold와 400 Gold를 제출한다. 임시 DB에서 지갑 행을 잠깐 잠그고 별도 연결의 `pg_blocking_pids`로 두 입찰의 락 대기를 확인한 뒤 해제한다. 한 건은 승인되고 다른 건은 잔액 부족으로 거절되며, 승인 금액만 최고가와 예약에 반영되는지 확인한다. [동시 입찰 스모크 #86](https://github.com/JM-Na/rpg-auction/issues/86)

입찰 응답 유실 시나리오에서는 실제 서버의 첫 `201`을 받은 뒤 브라우저에 전달될 응답만 끊는다. 같은 화면에서 동일한 `requestId`와 금액으로 재제출하면 원래 `201`·본문·`Location`이 반환되는지 확인한다. 재제출 전후 입찰 기록은 한 건, 가용·예약·총 Gold는 500·500·1,000으로 유지되는지 대조한다. [응답 유실 후 재제출 스모크 #88](https://github.com/JM-Na/rpg-auction/issues/88)

세션 만료 후 입찰 복구 시나리오에서는 별도 API 클라이언트가 서버 세션을 무효화한다. 원래 탭은 기존 쿠키로 `401 AUTH_REQUIRED`를 받고 미확정 입찰을 유지한다. 다른 회원으로 로그인하면 원래 금액과 재제출 버튼이 나타나지 않고 입찰 요청도 전송되지 않는다. 처음 입찰한 회원으로 다시 로그인해 동일한 `requestId`와 금액을 제출하면 최초 `201`·본문·`Location`이 돌아오고, 원래 입찰 기록 한 건과 예약 500 Gold가 유지되는지 확인한다. [세션 만료 후 입찰 복구 스모크 #94](https://github.com/JM-Na/rpg-auction/issues/94)

판매 등록 응답 유실도 실제 서버가 `201`을 반환한 뒤 재현한다. 같은 탭을 새로고침하면 아이템은 경매 보관 중으로 표시된다. 등록 요청 복구에서 동일한 `requestId`와 본문을 재제출해 기존 `201`·본문·`Location`을 확인한다. 재제출 전후 최초 경매 한 건과 같은 아이템의 보관 상태를 대조한다. [판매 등록 재제출 스모크 #90](https://github.com/JM-Na/rpg-auction/issues/90)

세션 만료 후 판매 등록 복구 시나리오에서는 응답 유실 뒤 서버 세션을 무효화한다. 같은 탭의 인벤토리 조회에서 `401 AUTH_REQUIRED`를 받고 저장된 요청이 보존되는지 확인한다. 다른 회원은 그 요청을 보거나 재제출할 수 없다. 원래 판매자로 돌아와 동일한 본문을 재제출하면 최초 `201`·본문·`Location`이 반환되고, 경매 한 건과 같은 아이템의 `AUCTION_HELD` 상태 및 보관 경매 ID가 유지되는지 확인한다. [세션 만료 후 판매 등록 복구 스모크 #96](https://github.com/JM-Na/rpg-auction/issues/96)

판매 취소 응답 유실은 실제 서버가 `200`을 반환한 뒤 재현한다. 판매 목록의 **취소 결과 다시 확인**에서 같은 경매 ID로 재요청해 `200`과 최초 `cancelledAt`을 확인한다. 경매는 `CANCELLED`로 유지되고 같은 아이템이 인벤토리에 판매 가능 상태로 한 건만 남는지 대조한다. [판매 취소 재시도 스모크 #92](https://github.com/JM-Na/rpg-auction/issues/92)

세션 만료 후 판매 취소 복구는 실제 취소 응답을 유실시킨 뒤 서버 세션을 무효화한다. 같은 탭에 저장한 요청이 보존되고 다른 회원에게는 표시되거나 전송되지 않는지 확인한다. 원래 판매자로 재로그인해 직접 재시도하면 최초 `200`·`cancelledAt`, 경매의 `CANCELLED` 상태, 판매자 인벤토리의 동일 아이템 한 건이 유지되는지 대조하고 복구 키의 삭제를 확인한다. [세션 만료 후 판매 취소 복구 스모크 #98](https://github.com/JM-Na/rpg-auction/issues/98)

강화·옵션 검색은 임시 DB에 사양이 다른 아이템 23개를 준비하고 실제 등록 API로 경매를 만든다. 두 옵션을 모두 만족하는 21건을 20건과 1건으로 이어 읽을 때 실제 v3 커서를 확인한다. 두 번째 페이지의 상세에서 강화·옵션 값을 읽고, 로그인과 목록 복귀 후 조건 유지 및 기본 입찰 가능 목록으로 초기화되는지 확인한다. [강화·옵션 검색 #139](https://github.com/JM-Na/rpg-auction/issues/139)

성공하거나 오류가 나면 스모크가 시작한 브라우저, 개발 서버, Spring과 임시 컨테이너를 정리한다. 실행 ID와 실패한 단계를 콘솔에서 확인할 수 있다. 이 명령은 기존 `check`와 별도로 실행한다. [이슈 #72](https://github.com/JM-Na/rpg-auction/issues/72)

GitHub Actions의 `Browser bid smoke`도 같은 명령을 실행한다. `main` 대상 PR과 `main` 푸시에서 프론트 실행 파일, 스모크 코드, 경매 등록·입찰·정산·취소·판매 목록 조회 등 시나리오에 관련된 백엔드 실행 경로가 바뀌면 적용한다. [워크플로와 적용 경로](../.github/workflows/web-smoke.yml)

프론트 빌드 산출물을 실제 API와 같은 HTTPS 주소에서 제공하려면 [비공개 스테이징 배포](../docs/staging-deployment.md)를 따른다.
