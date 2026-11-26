# RPG Auction 단일 저장소 개발 구성 설계

프론트엔드와 백엔드는 같은 저장소와 `main`을 쓰고 각자의 도구로 빌드한다. 백엔드는 루트의 Gradle 구조에서 빌드하고, 웹 앱은 첫 화면 구현부터 `frontend/`에 둔다. 화면 설계, API 계약, 개발 절차는 `docs/`에 둔다. Figma 원본은 Figma에서 관리하고 화면 설계 문서와 구현 이슈에서 해당 프레임에 연결한다. 화면 흐름과 페이지 후보는 [프론트엔드 설계 초안](frontend-ux.md)에 있다.

## 현재 구성과 추가 시점

| 경로 | 구성 |
| --- | --- |
| `src/`, `build.gradle`, `gradlew*` | Spring WebFlux·R2DBC·Flyway 백엔드. 기존 루트 구조에서 실행한다. |
| `AGENTS.md`, `docs/development-workflow.md` | 기존 공통 작업 절차와 백엔드 지침을 제공한다. |
| `docs/frontend-ux.md`, 이 문서 | 페이지, 사용자 플로우, 화면 상태표, Figma 링크와 프론트 개발 절차를 관리한다. |
| `frontend/` | 프론트 전용 `AGENTS.md`를 둔다. 첫 화면 구현 시 앱과 패키지 잠금 파일을 추가한다. |
| `.github/workflows/ci.yml` | 기존 Java 빌드·테스트와 Compose 검증을 실행한다. |
| `.github/workflows/frontend-ci.yml` | 프론트 빌드·테스트가 준비되면 추가할 독립 워크플로의 후보 경로다. |
| `compose.yaml`, `compose.scenario.yaml` | 로컬 개발용과 로컬 경매 시나리오용 PostgreSQL을 각각 실행한다. |
| `compose.web.yaml` | 전체 웹 스택을 반복해서 띄워야 할 때 추가할 후보. 실제 브라우저 검증과 함께 도입 여부를 결정한다. |

기존 구조의 근거는 [개발 워크플로](development-workflow.md), [CI 워크플로](../.github/workflows/ci.yml), [개발 Compose](../compose.yaml), [시나리오 Compose](../compose.scenario.yaml)에 있다.

## 프론트엔드 작업 워크플로

착수, PR 검토, Squash 제목·Description과 병합 후 확인은 백엔드와 프론트가 같은 절차를 따른다. [공통 개발 워크플로](development-workflow.md#pr과-병합) · [작업 단위 완료 확인](development-workflow.md#작업-단위-완료-확인)

- 프론트 이슈에는 사용자 흐름, 관련 API 계약·Figma 링크와 확인할 화면 상태를 적는다.
- 한 흐름에서 UI와 API를 함께 바꿔야 하면 한 이슈와 PR에서 검토할 수 있다. 오류 코드와 응답 필드가 바뀌면 API 문서, 화면 상태표, 영향을 받는 검사 결과를 연결한다. [입찰 요구사항](bidding-requirements.md)

백엔드 단독 변경의 작업 지침과 PR 검증은 기존 개발 워크플로를 따른다. 공개 API나 인증 동작의 변경이 실제 화면에 영향을 주면 해당 계약과 화면 상태를 함께 확인한다. [백엔드 검증 명령](development-workflow.md#검증) · [화면 흐름과 상태표](frontend-ux.md)

## AGENTS.md와 가드레일

| 적용 위치 | 규칙 또는 강제 방식 |
| --- | --- |
| 루트 `AGENTS.md` | 공통 작업 절차와 기존 백엔드 지침을 제공한다. 백엔드 구현·DB·Gradle·Compose는 이 지침과 기존 개발 워크플로에 따라 작업한다. |
| `frontend/AGENTS.md` | API 계약, 화면·API 경로, 인증 처리, 프론트 검증과 잠금 파일 지침을 둔다. 프론트 CI에도 이 지침을 적용한다. |
| GitHub 규칙 | 저장소 플랜에서 지원할 때는 `main`에 PR과 필수 검사, 리뷰 대화 해결을 요구한다. 강제 푸시와 삭제 제한은 기존 워크플로에 따라 소유자가 관리한다. |
| CI | 안정적인 검사 이름, 읽기 권한의 PR 워크플로, 전체 커밋 SHA로 고정한 외부 액션, 고정한 런타임·잠금 파일, 실패 시 원인을 확인할 수 있는 결과를 사용한다. |
| DB 검증 하네스 | 시나리오 시작 전에 실제 Docker 엔진, Compose 프로젝트, DB 포트·볼륨을 확인한다. 운영 설정이나 기본 개발 DB로 연결이 바뀐 상태에서는 테스트 데이터를 쓰기 전에 종료한다. |

프론트 작업은 루트의 공통 절차와 프론트 전용 지침을 함께 따른다. 백엔드 명령은 기존 개발 워크플로에서, 프론트 명령은 프론트 실행 문서에서 관리한다. 응답 규칙은 API 계약 문서에서 관리한다. [루트 지침](../AGENTS.md) · [프론트 지침](../frontend/AGENTS.md) · [저장소 규칙 설정 절차](development-workflow.md#github-최초-설정)

프로토타입 적용 시점의 GitHub 조회에서 `main`의 보호는 비활성 상태다. 현재 비공개 저장소의 Rulesets 조회는 플랜 제한으로 거절됐다. GitHub에서 보호를 적용할 수 있을 때까지 소유자가 PR에서 최신 커밋의 검사 결과와 리뷰를 수동으로 확인한다.

에이전트 작업은 이슈와 관련 `AGENTS.md`·계약 확인, 변경과 검증, 실패 원인 확인, 결과 보고 순서로 진행한다. 계약이 확정되지 않은 경우 이슈에 결정할 내용과 영향을 기록한다. 검증이 실패하면 재현 명령과 관련 로그를 남기고 요청 범위 안에서 원인을 수정한 뒤 관련 검사를 다시 실행한다.

## 로컬 실행과 Compose

```mermaid
flowchart LR
    Browser["브라우저"] --> Web["프론트 개발 서버 또는 운영 게이트웨이"]
    Web -->|화면 경로| UI["프론트 화면"]
    Web -->|기존 API 경로| API["Spring WebFlux"]
    API --> DB["PostgreSQL 17"]
```

로컬 백엔드 작업은 `docker compose up -d --wait`로 DB를 띄우고 호스트에서 Gradle 앱을 실행한다. 웹 화면을 개발할 때는 여기에 프론트 개발 서버를 띄우고, 브라우저는 프론트 개발 서버 한 주소에 접속한다. 화면 경로 후보는 `/market`, `/account`, `/login`이다. 프록시는 `/auctions`, `/auth`, `/me`, `/members`와 하위 경로를 기존 API로 전달한다. 브라우저 코드는 상대 URL을 사용한다.

프록시는 HTTP 상태, 세션 쿠키, CSRF 헤더와 `Location`, `Retry-After`, `Cache-Control`을 전달한다. SPA 화면 폴백은 화면 경로에만 적용한다. 응답을 잃은 입찰의 재시도는 클라이언트에서 API 계약에 따라 같은 요청 ID와 금액으로 처리한다. 인증·입찰 흐름은 현재 동일 출처와 서버 세션 설계를 따른다. [회원 가입·인증 설계](member-auth-design.md) · [입찰 요구사항](bidding-requirements.md)

| 환경 | DB와 실행 방식 | 검증 기준 |
| --- | --- | --- |
| 로컬 개발 | `compose.yaml`의 PostgreSQL 17을 `127.0.0.1:5432`에서 사용한다. Gradle 앱은 호스트에서 띄우고, 웹 개발 서버는 프론트 작업에 사용한다. | 현재 개발 볼륨을 사용한다. Compose 프로젝트 이름을 바꾸는 변경은 기존 볼륨에 미치는 영향을 확인한다. |
| 로컬 경매 시나리오 | `compose.scenario.yaml`의 `rpg-auction-scenario` 프로젝트를 사용한다. DB는 `127.0.0.1:15432`, 스크립트가 띄우는 앱은 `127.0.0.1:18081`이다. | 실행별 계정·아이템을 쓰고 이전 실행 데이터와 볼륨을 보존한다. 스크립트가 띄운 앱은 종료한다. |
| 백엔드 CI | 통합 테스트가 Testcontainers로 PostgreSQL을 시작한다. | Docker 준비 상태와 기존 Java 통합 테스트를 확인한다. Compose 개발 DB를 준비하는 단계는 로컬 실행에서 사용한다. |
| 브라우저 통합 검증 | 통합 검증 전용 실행이 앱·웹·전용 DB를 준비한다. Compose로 관리할 경우 별도 프로젝트와 DB 볼륨을 사용한다. | 실행마다 격리된 데이터, DB 및 HTTP 준비 확인, 제한 시간, 종료·실패 처리를 갖춘다. 컨테이너 앱의 JDBC와 R2DBC가 같은 전용 DB를 가리키는지 확인한다. |

개발용 DB와 시나리오용 DB의 실효 프로젝트·볼륨이 다른지는 현재 CI에서 확인한다. 세 번째 Compose 구성을 추가하면 실효 프로젝트·볼륨·공개 포트와 건강 상태 검증을 확장한다. 운영에서는 웹과 API를 하나의 HTTPS 출처로 연결한다. 현재 인메모리 세션에 맞춰 초기 백엔드는 단일 인스턴스로 설계하고, 배포 환경과 게이트웨이는 별도 결정으로 남긴다. [로컬 시나리오 설계](local-auction-scenario.md) · [현재 CI](../.github/workflows/ci.yml)

## CI와 검증 하네스

하네스는 같은 검증을 개발자와 CI가 반복 실행하는 데 필요한 명령, 데이터 준비, 기대 결과, 실패 진단을 묶는다. 루트에서 기존 Gradle Wrapper를 쓰고, 프론트 도구가 확정되면 프론트 패키지 스크립트를 로컬과 CI의 공통 진입점으로 쓴다.

| 검사 | 실행 시점과 검증 범위 |
| --- | --- |
| 기존 `Build and test` | `main` 대상 PR과 `main` 푸시에서 현재 이름과 트리거를 유지한다. 고정된 Java 21, Gradle Wrapper, Compose DB 격리, Docker, 전체 Gradle 테스트, 실패 보고서 업로드를 계속 실행한다. |
| `Frontend build and test` 후보 | `frontend/`에 잠금 파일과 실제 검사가 생길 때 별도 워크플로로 추가한다. 프론트 코드·설정이나 화면 동작에 직접 영향을 주는 계약 변경에서 고정한 Node와 잠금 파일로 설치하고 린트, 타입 검사, 테스트, 빌드를 실행한다. |
| `Web smoke` | `main` 대상 PR과 `main` 푸시에서 프론트 실행 파일, 스모크 코드, 관련 백엔드 API와 실행 구성을 변경하면 별도 `Browser bid smoke` 검사를 실행한다. 임시 PostgreSQL과 분리된 브라우저 세션으로 판매 등록, 입찰 승인, Gold 예약, 입찰 내역, 실제 정산과 양쪽 잔액·아이템 소유권을 검증한다. 유예 중 취소와 아이템 반환, 확인창을 연 뒤 유예 종료로 인한 거절과 보관 유지도 검증한다. [적용 경로](../.github/workflows/web-smoke.yml) |
| 로컬 경매 시나리오 | 기존 PowerShell 명령으로 등록부터 마감·정산까지 확인한다. 브라우저 스모크는 별도 실행 진입점을 두고, 기존 스크립트의 DB 격리와 데이터 준비 방식을 참고한다. |

`Build and test`는 `main` 대상 PR에서 공통으로 확인한다. 프론트 검사는 프론트와 화면에 영향을 주는 계약에 적용한다. `Browser bid smoke`는 해당 브라우저 시나리오가 사용하는 백엔드 경로 변경에도 적용한다. 각 검사 결과는 PR에서 확인한다. 프론트 CI와 스모크 워크플로는 잠금 파일과 `npm ci`를 사용한다.

| 확인 대상 | 로컬·CI에서 쓸 진입점 |
| --- | --- |
| 백엔드 | Windows는 `.\gradlew.bat --no-daemon build`, Linux/macOS와 현재 CI는 `bash ./gradlew --no-daemon build` |
| Compose | 각 파일을 `docker compose -f <파일> config --format json`으로 독립 해석하고 현재 CI의 실효 프로젝트·볼륨 비교를 사용한다. |
| 프론트 | `npm` 선택 시 루트에서 `npm --prefix frontend ci`로 잠금 파일 기준 설치 후 `npm --prefix frontend run check`로 린트·타입·테스트·빌드를 실행하는 구성을 후보로 둔다. |
| 로컬 경매 | 현재 README의 PowerShell 명령과 `scripts/verify-local-auction.ps1`을 사용한다. |

| 하네스 시나리오 | 기대 결과 |
| --- | --- |
| UI 테스트의 모의 API 응답 | 빈 목록, 최고가 변경, 잔액 부족, 정산 중을 표시한다. 가격 변경 응답을 받으면 새 최소 입찰가를 확인한 뒤 다시 제출한다. |
| 응답 유실 후 재시도 | 같은 사용자, 요청 ID, 금액을 사용한다. 확정된 결과를 중복으로 표시하거나 새 입찰을 만들지 않는지 확인한다. |
| 실제 브라우저의 정상 입찰 | 시작 잔액 1,000 Gold인 계정이 500 Gold를 입찰하면 승인 결과와 가용·예약 Gold 각 500을 확인한다. 내 입찰 내역에서 승인 기록을 확인한다. |
| 테스트 시작·실패·종료 | DB와 HTTP 준비를 제한 시간 안에서 확인한다. 실패 시 관찰한 상태, 실행 ID와 실패 지점을 남긴다. 출력물과 브라우저 기록의 비밀번호·쿠키·CSRF 토큰 노출을 방지한다. |

판매 등록부터 실제 정산까지의 흐름과 판매 취소 브라우저 스모크는 `npm --prefix frontend run test:smoke`로 독립 실행한다. JAR 빌드와 테스트 준비는 [프론트 실행 문서](../frontend/README.md#실제-api-거래-스모크-테스트)를 따른다.

## 적용 순서와 완료 기준

| 단계 | 변경 범위와 완료 기준 |
| --- | --- |
| 워크플로 정리 | 프론트 전용 지침과 설계 문서를 추가한다. 기존 백엔드 지침·실행 파일의 diff와 `Build and test`의 Compose 격리 검사 결과를 확인한다. |
| 프론트 기반 | `frontend/`에 앱, 잠금 파일, 로컬 프록시, 실행 가능한 체크를 추가한다. Windows와 Linux/macOS 실행 방법을 기록한다. 백엔드 단독 PR은 기존 검사로, 프론트와 공유 계약 변경은 프론트 검사까지 검증한다. |
| 첫 입찰 화면 | 화면 설계와 API 계약에 맞춰 브라우저 스모크를 연결한다. 실제 세션과 CSRF, 입찰·지갑·내역을 통과시키고 개발 DB와 테스트 데이터가 섞이지 않는지 검증한다. 필요하면 이 단계에서 웹 통합용 Compose를 추가한다. |
| 배포 | 비공개 단일 Linux 호스트를 대상으로 HTTPS 게이트웨이와 단일 Spring, 스테이징 DB를 구성한다. 빌드 산출물 배포 순서, 같은 출처의 API, 세션과 이전 릴리스 복귀를 검증한다. [스테이징 배포](staging-deployment.md) |

프론트 프레임워크와 패키지 관리자, 배포 대상, 웹 통합용 Compose 도입 여부는 각각 첫 프론트 기반, 배포, 브라우저 통합 검증 단계에서 결정한다.
