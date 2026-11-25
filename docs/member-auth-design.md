# 회원 가입·인증 API 설계

#15에서 회원 가입을, #17에서 **Spring Security WebFlux의 서버 세션과 쿠키**를 이용한 로그인·로그아웃을 구현했다. 로그인한 회원은 본인의 인벤토리·지갑·입찰을 조회하고 경매를 등록·입찰·취소할 수 있다. 첫 배포는 단일 애플리케이션과 PostgreSQL, 동일 출처 웹 클라이언트, 제한된 가입 환경을 가정한다.

## 1. 로그인 식별자

| 선택지 | 장점 | 비용과 제약 |
| --- | --- | --- |
| 로그인 ID와 표시 이름 분리 | 메일 발송 없이 가입할 수 있고, 표시 이름을 바꿔도 로그인에 영향이 없다. | 소유권이 검증된 복구 채널이 없다. |
| 이메일 | 사용자가 기억하기 쉽고 소유권 확인 후 계정 복구에 활용할 수 있다. | 소유권 검증과 메일 발송·재시도 정책이 필요하다. |
| 표시 이름 | 입력할 필드가 줄어든다. | 표시 이름을 고유하게 유지해야 하고 공개 이름과 로그인 식별자가 결합된다. |

**별도 `loginId`를 사용한다.** 가입과 로그인에서 공통으로 양끝 ASCII 공백을 제거하고, 4~32자의 ASCII 영문·숫자·밑줄만 허용한 뒤 소문자로 저장·비교한다. `Player_01`과 `player_01`은 같은 계정 키다. 표시 이름의 중복은 허용한다. 경매와 지갑에서 참조하는 회원의 내부 식별자는 기존 `members.id`다.

자격 증명은 회원당 최대 한 행을 갖는 `member_credentials`에 저장한다. 기존 회원은 자격 증명 없이도 경매·지갑에서 계속 참조할 수 있다. `members`에 직접 컬럼을 추가하면 조인이 줄지만 기존 행의 자격 증명을 채우거나 로그인 컬럼을 nullable로 두는 정책이 필요하다. [#15 저장 구조](#자격-증명-저장-구조)

## 2. 중복 가입 응답

| 선택지 | 장점 | 비용과 제약 |
| --- | --- | --- |
| `409 MEMBER_LOGIN_ID_TAKEN` | 사용자가 새 로그인 ID를 바로 선택할 수 있다. 기존 Problem Details 계약과 일관된다. | 가입 성공과 응답이 달라 계정 존재가 드러난다. |
| 신규·중복 모두 동일한 접수 응답 | HTTP 상태와 본문에서 계정 존재를 직접 노출하는 일을 줄인다. | 신규 사용자에게 다음 행동을 알려줄 별도 확인 채널이나 가입 흐름이 필요하다. 처리 시간 차이도 별도로 관리해야 한다. |

**제한된 첫 배포에서 중복 가입은 `409 MEMBER_LOGIN_ID_TAKEN`으로 확정한다.** 응답은 `application/problem+json`, `retryable: false`로 반환한다. 동일 요청의 재전송도 중복으로 처리하고 기존 계정 정보나 인증 세션을 반환하지 않는다. 공개 가입으로 전환할 때는 계정 존재 노출을 제품 정책으로 재검토한다. 로그인 실패는 가입 정책과 별개로, 계정이 없는 경우와 비밀번호가 맞지 않는 경우 모두 같은 `401 AUTH_INVALID_CREDENTIALS`를 반환한다. [OWASP 인증 지침](https://cheatsheetseries.owasp.org/cheatsheets/Authentication_Cheat_Sheet.html)

중복 판정은 정규화된 `login_id`의 PostgreSQL 유일 제약으로 확정한다. 동시 가입에서 한 요청만 커밋할 수 있고, 해당 제약 충돌만 롤백 후 `409`로 변환한다. 회원·자격 증명·지갑 생성과 가입 보너스 반영은 한 트랜잭션으로 처리한다. 한도가 충분하면 가용 1,000 Gold, 남은 한도가 1,000 미만이면 0 Gold로 지갑을 만든다. [기존 가입 보너스 정책](bidding-db-design.md#회원-가입과-gold-발행-쓰기-경로)

## 3. 인증된 요청의 회원 ID

### JWT 재검토 조건

초기에는 서버 세션으로 로그아웃을 즉시 반영하고, 브라우저의 쓰기 요청에는 CSRF 검사를 적용한다. 다음 요구가 생길 때 JWT를 재검토한다.

- 외부 인증 제공자가 발급한 액세스 토큰을 경매 API에서 직접 검증해야 한다.
- 여러 API가 같은 발급자의 토큰을 공유 세션 조회 없이 각자 검증해야 한다.
- 네이티브 앱이나 외부 API 클라이언트에 Bearer 액세스 토큰과 별도의 수명 정책을 제공해야 한다. 이 경우 불투명 Bearer 토큰도 함께 비교한다.

웹 애플리케이션 인스턴스를 늘리는 것이 유일한 요구라면 공유 세션 저장소도 비교한다. JWT 채택을 검토할 때는 발급 주체, 서명 키 교체, 발급자·대상 API·만료 검증, 갱신과 폐기 정책을 함께 결정한다. 검증된 외부 주체는 내부 `members.id`에 매핑해 기존 Principal 계약을 유지한다. [Spring Security WebFlux JWT 검증](https://docs.spring.io/spring-security/reference/reactive/oauth2/resource-server/jwt.html)

### 서버 세션과 Principal

1. `POST /auth/login`은 JSON 자격 증명을 받아 `ReactiveAuthenticationManager`에 넘긴다. 인증 관리자는 R2DBC로 사용자를 조회하고, 비밀번호 검증이 성공하면 내부 `members.id`를 가진 인증 객체를 만든다. 세션에 저장할 객체에는 필요한 회원 정보와 권한만 담고 비밀번호와 해시는 제거한다.
2. 로그인 컨트롤러와 보안 체인은 같은 세션 인증 컨텍스트 저장소를 사용한다. 로그인 요청에서 기존 세션 ID를 교체하고 이전 CSRF 토큰을 폐기한 뒤 검증된 인증 컨텍스트를 공개한다. 성공한 요청에만 새 인증 쿠키를 반환한다. [WebSessionServerSecurityContextRepository](https://docs.spring.io/spring-security/reference/7.0/api/java/org/springframework/security/web/server/context/WebSessionServerSecurityContextRepository.html)
3. 이후 요청에서 Spring Security는 쿠키의 불투명 세션 ID로 인증 컨텍스트를 복원한다. `AuctionHttp.authenticatedMemberId`는 Principal의 `getName()`에서 내부 회원 ID의 양의 BIGINT 십진 문자열을 읽는다. 본인 조회 API는 이 값으로 DB 행을 필터링하고, 지원하지 않는 회원 ID 쿼리가 들어오면 `400`을 반환한다. 판매자 본인 여부와 입찰 자격도 서버가 확인한 회원 ID로 판정한다.
4. 초기 저장소는 단일 인스턴스의 메모리 `WebSession`을 사용한다. 익명 CSRF 세션과 인증 세션은 같은 저장소의 용량 한도에 포함된다. **인증 세션의 유휴 만료는 30분이다.** 앱 재시작 후에는 다시 로그인한다. 운영에서는 HTTPS와 `Secure`, `HttpOnly`, `SameSite=Lax` 쿠키를 사용한다. 쿠키의 경로는 `/`로 하고 호스트에만 적용한다. 로그아웃은 인증 컨텍스트 제거, 세션 무효화, 쿠키 만료를 완료한 뒤 `204`를 반환한다.

### CSRF 요청 흐름과 오류 우선순위

- `WebSessionServerCsrfTokenRepository`로 토큰을 서버 세션에 보관한다. `GET /auth/csrf`는 프레임워크가 요청에 노출한 `Mono<CsrfToken>`을 구독해 `200 OK`와 `headerName`, `token`, `Cache-Control: no-store`를 반환한다. 프레임워크의 XOR 요청 처리기를 유지하고 클라이언트는 받은 토큰 표현을 그대로 헤더에 보낸다. [Spring Security WebFlux CSRF](https://docs.spring.io/spring-security/reference/7.0/reactive/exploits/csrf.html)
- [이슈 #57](https://github.com/JM-Na/rpg-auction/issues/57)의 미확정 입찰 복구에 사용할 응답 계약은 인증 세션에서 `memberId`를 추가한다. 토큰을 발급한 서버 세션의 Principal에서 얻은 양의 BIGINT 십진 문자열을 반환하며, 익명 응답에서는 이 필드를 생략한다. 프론트는 재로그인 후 저장한 회원과 이 값을 비교한다. 입찰 처리에 사용하는 회원 ID는 입찰 요청의 서버 Principal에서 읽는다. [미확정 입찰 보존과 재제출](frontend-ux.md#미확정-입찰-보존과-재제출)
- 클라이언트는 가입·로그인 전에 세션 쿠키와 토큰을 받고, 해당 POST에 쿠키와 토큰 헤더를 함께 보낸다. 로그인 성공 시 기존 CSRF 토큰을 무효화하고, 클라이언트는 새 쿠키로 토큰을 다시 조회한 후 경매 쓰기나 로그아웃을 요청한다. 세션이 끝나면 새 세션과 토큰으로 시작한다.
- 가입·로그인은 익명 접근을 허용하며 CSRF 누락·불일치는 `403 AUTH_CSRF_INVALID`다. 경매 쓰기와 로그아웃에서는 세션이 없거나 만료됐으면 CSRF 헤더 유무와 관계없이 `401 AUTH_REQUIRED`, 유효한 인증 세션에서 토큰 검사에 실패하면 `403 AUTH_CSRF_INVALID`를 반환한다. CSRF 실패 처리기는 보호 경로의 세션 인증 여부를 확인해 오류를 선택한다. CSRF에 실패한 요청은 컨트롤러에 도달하지 않는다.

### 보안 구성에서 확인할 사항

| 항목 | 적용 방안 |
| --- | --- |
| JSON API 응답 | 기본 로그인 폼과 HTTP Basic을 끈다. 미인증 요청은 인증 진입점, CSRF 오류는 보안 필터, 로그인 자격 증명 오류는 로그인 컨트롤러에서 공통 Problem Details로 반환한다. |
| 로그인 비용과 실패 처리 | 존재하지 않는 ID에도 비교 가능한 해시 검증 경로를 두고, 계정 키와 요청 출처를 기준으로 시도를 제한한다. 비밀번호·해시·세션 쿠키·CSRF 토큰은 로그에 남기지 않는다. |
| 버전과 배포 | Spring Boot가 관리하는 Security 의존성 버전을 사용한다. 초기에는 동일 출처 정책을 유지한다. 별도 출처 클라이언트나 다중 인스턴스가 필요해질 때 허용 출처와 공유 세션 저장소를 다시 결정한다. |

## 4. 인가 계층과 역할

| 계층 | 판단하는 질문 | 초기 적용 |
| --- | --- | --- |
| HTTP 요청 | 이 HTTP 메서드와 경로에 접근할 수 있는가? | `SecurityWebFilterChain`의 `authorizeExchange`에 공개·회원 경로를 명시하고 `anyExchange().denyAll()`을 마지막에 둔다. |
| 서비스 메서드 | 호출 경로와 관계없이 이 유스케이스에 별도 권한이 필요한가? | 초기 공개·회원 구분은 HTTP에서 처리한다. 운영 기능처럼 독립된 권한이 생기면 설정에서 `@EnableReactiveMethodSecurity`를 활성화하고 해당 Spring 빈의 리액티브 진입 메서드에 `@PreAuthorize`를 적용하는 방식을 검토한다. |
| 도메인 | 이 회원이 지금 이 경매에서 해당 작업을 할 수 있는가? | 컨트롤러가 서버 Principal에서 읽은 내부 회원 ID를 서비스에 명시적으로 전달한다. 서비스는 기존 트랜잭션에서 필요한 행을 잠근 뒤 아이템 소유권, 판매자 본인 여부, 현재 최고 입찰자, 경매 상태·기한을 판정한다. 기존 오류 코드와 입찰 거절의 멱등성 규칙을 적용한다. |

[Spring Security WebFlux 요청 인가](https://docs.spring.io/spring-security/reference/reactive/authorization/authorize-http-requests.html) · [Spring Security 리액티브 메서드 인가](https://docs.spring.io/spring-security/reference/7.0/reactive/authorization/method.html)

| HTTP 접근 수준 | 경로 | 규칙 |
| --- | --- | --- |
| 공개 | `GET /auctions`, `GET /auctions/{auctionId}`, `GET /auth/csrf` | `permitAll()` |
| 토큰 발급 경로의 HEAD | `HEAD /auth/csrf` | 보안 필터를 통과한 뒤 컨트롤러에서 `405 Method Not Allowed`를 반환한다. 토큰 발급은 GET에서 처리한다. |
| 공개 요청, CSRF 필요 | `POST /members`, `POST /auth/login` | `permitAll()`과 CSRF 검증 |
| 인증 회원의 조회 | `GET /me/items`, `GET /me/wallet`, `GET /me/bids`, `GET /me/auctions`, `GET /auctions/{auctionId}/bids/{bidId}` | `authenticated()`. 세션 쿠키로 조회하며 CSRF 헤더는 필요 없다. |
| 인증 회원의 쓰기 | `POST /auctions`, `POST /auctions/{auctionId}/bids`, `POST /auctions/{auctionId}/cancel`, `POST /auth/logout` | `authenticated()`과 CSRF 검증 |
| 나머지 | 새 경로와 미등록 HTTP 메서드 | 기본 거부 |

초기 계정 권한은 인증 회원 한 종류다. 한 회원은 경매마다 판매자나 입찰자가 될 수 있으므로, 그 구분은 해당 경매의 데이터에서 판단한다. 역할 테이블이나 역할 상속은 운영 기능의 요구가 생길 때 설계한다. [현재 보안 필터 설정](../src/main/java/com/example/rpgauction/member/SignupSecurity.java)

`GET /me/auctions`의 판매 경매 범위는 로그인 세션의 회원 ID와 경매의 판매자 ID로 결정한다. [내 판매 경매 목록 조회 계약](my-auctions-query-api.md)

마감·정산 배치는 HTTP 세션과 독립적으로 기존 내부 서비스 경로에서 실행한다. 메서드 인가를 추가할 때는 사용자용 진입점과 배치 진입점을 구분하고, 쓰기 권한은 작업 실행 전에 판정한다. 락을 잡아 확인해야 하는 소유권이나 경매 상태는 서비스 트랜잭션에서 판정한다.

## 회원·인증 HTTP 계약

| 요청 | 정상 응답 | 주요 오류 |
| --- | --- | --- |
| `GET /auth/csrf` | `200 OK`, `headerName`, `token`, 인증 세션에만 문자열 `memberId`(#57), 필요한 경우 세션 쿠키 | 새 세션 용량 부족 시 `503 AUTH_CSRF_SESSION_CAPACITY` |
| `POST /members` · JSON `loginId`, `password`, `displayName` | `201 Created`, 문자열 `memberId`, `displayName`, UTC `createdAt`. 로그인은 별도 요청이다. | `400 MEMBER_INVALID_REQUEST`, `403 AUTH_CSRF_INVALID`, `409 MEMBER_LOGIN_ID_TAKEN` |
| `POST /auth/login` · JSON `loginId`, `password` | `200 OK`, 세션 쿠키와 문자열 `memberId`, `displayName` | [로그인 오류 계약](#로그인-오류-계약) |
| `POST /auth/logout` | 유효한 세션을 무효화하고 쿠키를 만료시킨 뒤 `204 No Content` | [로그아웃 오류 계약](#로그아웃-오류-계약) |

입력 오류에는 기존 경매 API와 같은 Problem Details 및 `errors` 배열을 사용한다.

## #17 로그인·로그아웃 세부 계약

재로그인과 계정 전환 정책, 로그인 시도 제한, 오류 응답을 아래와 같이 확정한다. [로그인·인증 세션 이슈 #17](https://github.com/JM-Na/rpg-auction/issues/17)

### 확정된 재로그인과 계정 전환

- 로그인 POST는 **CSRF 검사 → 현재 세션의 인증 여부 → 입력·자격 증명 검증** 순서로 처리한다. 토큰이 없거나 일치하지 않으면 인증 여부에 관계없이 `403 AUTH_CSRF_INVALID`를 반환한다. 기존 세션 ID, Principal, 저장된 CSRF 토큰은 유지한다.
- 유효한 CSRF 토큰을 가진 인증 세션에서 로그인하면 `409 AUTH_ALREADY_AUTHENTICATED`를 반환한다. 로그인 본문을 읽거나 자격 증명을 확인하기 전에 거절하므로, 같은 계정·다른 계정·잘못된 비밀번호 모두 기존 세션과 인증을 유지한다.
- 계정 전환은 `POST /auth/logout`으로 기존 인증 컨텍스트와 세션을 무효화하고 쿠키를 만료시킨 뒤 진행한다. 클라이언트는 `GET /auth/csrf`에서 새 익명 쿠키와 토큰을 발급받아 다른 계정으로 로그인한다.
- 미인증 세션에서 자격 증명 검증에 실패하면 `401 AUTH_INVALID_CREDENTIALS`를 반환하고 기존 익명 세션과 토큰을 유지한다. 로그인에 성공하면 세션 ID를 교체하고 내부 회원 ID를 Principal로 저장한다. 이전 CSRF 토큰을 폐기하며, 클라이언트는 새 쿠키로 `GET /auth/csrf`를 다시 호출한다. 같은 익명 세션에서 동시 로그인 요청은 한 건만 인증에 성공한다.

### 로그인 시도 제한

CSRF와 인증 여부, 입력 검증을 통과한 로그인 시도에 대해 **정규화된 로그인 ID당 5분에 5건**, **신뢰할 수 있는 요청 IP당 1분에 30건**을 각각 최근 구간 기준으로 센다. 두 한도의 확인과 차감은 한 번에 처리한다. 로그인 성공 여부나 ID의 등록 여부에 관계없이 허용된 검증 요청을 센다. 이미 인증된 요청, 잘못된 입력, 제한으로 거절된 요청은 시도 횟수를 올리지 않는다. 제한을 넘으면 DB 조회와 해싱을 생략하고 같은 `429 AUTH_RATE_LIMITED`와 `Retry-After: 60`을 반환한다. 60초는 재요청 전 최소 대기 안내이며 로그인 ID 한도가 아직 차 있으면 다시 `429`를 받을 수 있다.

초기 단일 인스턴스에서는 만료된 항목을 정리하는 메모리 카운터를 사용한다. ID와 IP 키를 각각 최대 10,000개 보관하고, 포화 시 신규 키가 필요한 요청은 `503 AUTH_TEMPORARILY_UNAVAILABLE`로 응답한다. 앱은 WebFlux가 제공하는 연결 주소를 사용한다. 프록시 배포에는 프록시가 외부 전달 헤더를 제거하고 검증된 주소를 전달하도록 설정한 뒤, WebFlux가 그 주소를 연결 정보로 받는지 확인한다. 없는 ID도 동일한 시도 제한과 비교 가능한 Argon2id 검증 경로를 거친다. 응답에 작동한 제한 종류, 잔여 시도 횟수, 계정 존재 여부를 표시하지 않는다. 수치는 부하와 공유 IP 환경을 확인한 뒤 조정한다. [OWASP 인증 지침](https://cheatsheetseries.owasp.org/cheatsheets/Authentication_Cheat_Sheet.html) · [OWASP 요청 빈도 제한 지침](https://cheatsheetseries.owasp.org/cheatsheets/Bot_Management_and_Anti-Automation_Cheat_Sheet.html)

### 로그인 오류 계약

로그인 입력은 가입과 같은 UTF-8 JSON 미디어 타입, 본문 8 KiB 한도, 로그인 ID 정규화와 비밀번호 검증 규칙을 적용한다. 필수 문자열은 `loginId`, `password` 두 개다. 인증·CSRF 상태를 바꾸기 전 발생한 일시 오류만 자동 재시도 가능한 응답으로 분류한다.

| HTTP와 코드 | 조건 |
| --- | --- |
| `400 AUTH_INVALID_REQUEST` | 잘못된 JSON 또는 필드 오류. 가입과 같은 필드 오류 규칙을 사용한다. |
| `401 AUTH_INVALID_CREDENTIALS` | 없는 계정 또는 잘못된 비밀번호. 상태·코드·메시지를 동일하게 반환한다. |
| `403 AUTH_CSRF_INVALID` | CSRF 헤더가 없거나 세션의 토큰과 일치하지 않음. 본문 검증보다 먼저 판정한다. |
| `409 AUTH_ALREADY_AUTHENTICATED` | CSRF가 유효하고 현재 세션에 유효한 인증이 있음. 본문 검증보다 먼저 판정한다. |
| `413 AUTH_REQUEST_TOO_LARGE` | 등록된 한도를 초과한 로그인 본문 |
| `415 AUTH_UNSUPPORTED_MEDIA_TYPE` | 지원하지 않는 미디어 타입 또는 헤더 누락 |
| `429 AUTH_RATE_LIMITED` | 로그인 시도 한도 초과. `retryable: true`, `Retry-After: 60`. |
| `503 AUTH_TEMPORARILY_UNAVAILABLE` | 카운터 포화, 검증 대기열 포화 또는 일시 DB 장애. 인증 상태 변경 전 실패가 확인된 경우 `retryable: true`, `Retry-After: 1`. |
| `500 AUTH_LOGIN_FAILED` | 그 밖의 서버 오류 또는 인증 상태 변경 여부를 확정할 수 없음. |

### 로그아웃 오류 계약

`POST /auth/logout`은 본문을 요구하지 않는다. 인증 상태를 먼저 확인하고, 인증된 요청의 CSRF 토큰을 검증한 뒤 상태를 폐기한다.

| HTTP와 코드 | 조건 |
| --- | --- |
| `401 AUTH_REQUIRED` | 세션이 없거나 만료됐거나 인증되지 않음. CSRF 헤더 유무보다 우선한다. |
| `403 AUTH_CSRF_INVALID` | 인증은 유효하지만 CSRF 헤더가 없거나 일치하지 않음. 세션은 유지한다. |
| `500 AUTH_LOGOUT_FAILED` | 인증 컨텍스트 제거, 세션 무효화 또는 쿠키 만료 처리 실패. |

두 엔드포인트의 오류는 `application/problem+json`의 `title`, `status`, `detail`, `code`, `retryable`을 사용하고, `400`에만 `errors`를 추가한다. 위에서 따로 표시한 경우만 재시도 가능으로 표시한다. 로그인·로그아웃 응답은 `Cache-Control: no-store`를 사용한다. 오류 응답에 자격 증명이나 내부 오류 정보를 담지 않는다.

## #15 회원 가입 세부 계약

#15에서 확정한 자격 증명 저장 구조와 가입 계약이다. 로그인·인증 세션은 #17에서 추가했다.

### #15의 보안 적용 범위

#15에서는 `GET /auth/csrf`와 `POST /members`에 보안 체인을 적용해 익명 세션과 가입 CSRF 검증을 도입했다. #17에서 경매 경로와 로그아웃을 포함하는 전체 인가 규칙을 적용했다. 현재 접근 권한은 위의 메서드·경로 표를 따른다.

### 가입 접근과 자원 한도

첫 배포에서는 신뢰하는 리버스 프록시에서 `GET /auth/csrf`와 `POST /members`를 운영자가 허용한 네트워크 또는 VPN으로 제한한다. 애플리케이션 포트는 해당 프록시에서만 도달할 수 있게 배포한다. 제한은 토큰 발급이나 본문 읽기 전에 적용하며, 요청 출처는 프록시가 검증한 클라이언트 주소를 기준으로 한다. 프록시에서 TLS를 종료하면 앱에 `server.reactive.session.cookie.secure=true`를 설정한다. 로컬 개발에서는 루프백 접근을 허용한다. 공개 가입이 필요해지면 가입 허용 방식과 계정 존재 노출 정책을 다시 결정한다.

| 대상 | 초기 적용값 | 초과 시 |
| --- | --- | --- |
| 토큰 발급·가입 요청 | 프록시에서 출처별 각 경로에 분당 30건·10건 | `429`, 남은 대기 시간을 `Retry-After`로 전달 |
| WebSession 저장소 | 단일 인스턴스에서 익명·인증 세션을 합해 기본 1,000개. 유휴 만료는 익명 10분, 인증 30분 | 새 익명 세션 생성이 필요한 요청에 `503 AUTH_CSRF_SESSION_CAPACITY`, `Retry-After: 5` |
| 가입 요청 본문 | 최대 8 KiB. 실제 읽은 바이트에 적용하며 `Content-Length`가 없는 요청에도 적용 | `413 MEMBER_REQUEST_TOO_LARGE` |
| Argon2id 해싱 | 인스턴스당 동시 실행 2건, 대기 4건, 최대 대기 1초 | `503 MEMBER_SIGNUP_BUSY`, `Retry-After: 1` |

기존 세션으로 토큰을 읽는 요청에는 새 세션을 할당하지 않는다. CSRF에 실패한 가입 POST도 새 세션을 할당하지 않는다. 해싱 작업은 이벤트 루프와 분리하고 한도가 가득 차면 대기열에 추가하지 않는다. 대기 시간이 끝난 작업은 해싱을 시작하지 않으며, 응답이 중단돼도 실행 중인 작업의 슬롯은 실제 작업 종료 후 반환한다. 수치는 부하 측정 후 조정한다.

### 자격 증명 저장 구조

Flyway V4에서 다음 컬럼으로 `member_credentials` 테이블을 생성한다. [V4 마이그레이션](../src/main/resources/db/migration/V4__create_member_credentials.sql)

| 컬럼 | 타입과 제약 | 의미 |
| --- | --- | --- |
| `member_id` | `BIGINT PRIMARY KEY REFERENCES members(id)` | 기존 내부 회원 ID. 회원당 자격 증명 한 행을 보장한다. |
| `login_id` | `TEXT COLLATE "C" NOT NULL` · `UNIQUE` 제약 `member_credentials_login_id_key` | 소문자로 정규화된 로그인 ID. `CHECK (login_id ~ '^[a-z0-9_]{4,32}$')`로 저장 형식도 검증한다. |
| `password_hash` | `TEXT NOT NULL` | 알고리즘과 비용 파라미터, 무작위 salt가 들어 있는 Argon2id 인코딩 문자열 |

기존 회원 행과 Flyway V1~V3는 유지한다. 기존 회원의 자격 증명은 자동 생성하지 않는다. 표시 이름과 가입 시각은 `members`에 저장한다. Argon2id는 메모리 19 MiB, 반복 2회, 병렬도 1로 실행한다. 가입과 로그인은 이벤트 루프 밖의 같은 워커 풀을 사용한다. 배포 시에는 해당 환경에서 해싱 시간을 측정한다. 요청 본문과 자격 증명은 로그에 남기지 않는다. [OWASP 비밀번호 저장 지침](https://cheatsheetseries.owasp.org/cheatsheets/Password_Storage_Cheat_Sheet.html)

입력을 검증하고 비밀번호를 해싱한 뒤 R2DBC 트랜잭션을 시작한다. `members`를 생성하고 반환한 ID로 자격 증명을 넣은 다음, `gold_supply`의 보유량을 조건부 갱신하고 지갑을 만든다. `201`은 커밋을 확인한 뒤 보낸다. 로그인 ID 충돌은 SQLSTATE `23505`와 제약 이름을 함께 확인해 롤백 완료 뒤 `409`로 변환한다. 다른 제약 위반은 가입 내부 오류로 처리한다. Gold 한도 부족 시 가용·예약 잔액 모두 0으로 지갑을 만들고, `gold_supply` 행이 없으면 가입을 롤백한다. [PostgreSQL 오류 코드](https://www.postgresql.org/docs/17/errcodes-appendix.html) · [가입 보너스 쓰기 경로](bidding-db-design.md#회원-가입과-gold-발행-쓰기-경로)

가입 트랜잭션에 추가할 아이템 지급은 [신규 가입 샘플 아이템 지급](#신규-가입-샘플-아이템-지급)을 따른다.

### 요청과 입력 검증

클라이언트는 먼저 `GET /auth/csrf`로 받은 토큰과 같은 세션의 쿠키를 준비한다. `POST /members`에 쿠키와 응답의 `headerName`으로 지정된 CSRF 헤더를 보내고, `Content-Type: application/json`과 아래 세 문자열을 포함한 JSON 객체를 전송한다.

| 필드 | 검증 및 저장 |
| --- | --- |
| `loginId` | 양끝의 ASCII 공백 문자(U+0009~U+000D, U+0020)를 제거한다. 4~32 ASCII 문자이며 영문·숫자·밑줄만 허용한다. 검증 뒤 로케일에 독립적으로 소문자로 변환한다. |
| `password` | 15~128 Unicode 코드 포인트. 양끝 공백, 대소문자와 Unicode 표현을 그대로 해싱한다. |
| `displayName` | 양끝에서 Java `String.strip()` 기준 공백을 제거한 뒤 1~40 Unicode 코드 포인트. 내부 공백과 대소문자를 유지하고 제어 문자(U+0000~U+001F, U+007F~U+009F)는 거절한다. 중복을 허용한다. |

애플리케이션에서는 CSRF를 확인한 뒤 미디어 타입, 본문 크기, JSON 구조, 필드 순으로 검증한다. 미디어 타입은 `application/json`과 선택적 `charset=UTF-8`만 허용한다. 헤더 누락, 다른 charset 및 `application/*+json`은 `415`다. 프록시의 접근·요청 제한은 애플리케이션에 도달하기 전에 적용된다.

세 필드는 필수다. 같은 필드에서는 누락·`null`(`REQUIRED`), 문자열 타입(`INVALID_STRING`), 짝이 없는 UTF-16 서로게이트나 금지 문자(`INVALID_FORMAT`), 길이(`OUT_OF_RANGE`) 순으로 확인하고 첫 실패를 반환한다. `loginId`와 `displayName`의 양끝 공백은 문자·길이 검사 전에 제거한다. 예를 들어 `loginId`가 `A!`면 `INVALID_FORMAT`, `A`면 `OUT_OF_RANGE`다. 서로 다른 필드 오류는 함께 반환한다. 알 수 없는 키는 `UNKNOWN_FIELD`로 표시한다. 중복 키, 빈 본문, 최상위 JSON 객체 하나로 파싱할 수 없는 본문은 필드 없는 `MALFORMED_JSON`이다.

### 응답

`201 Created`는 `application/json`으로 아래 세 필드를 반환한다. `createdAt`은 DB에 기록된 시각의 ISO 8601 UTC 표현이다. 생성된 회원을 식별하는 `Location: /members/{memberId}`를 반환한다. 이 URI의 조회 API는 후속 기능으로 검토한다. 가입 완료 뒤 클라이언트는 별도로 로그인한다. [RFC 9110의 201 응답](https://www.rfc-editor.org/rfc/rfc9110.html#section-15.3.2)

```json
{"memberId":"42","displayName":"가을기사","createdAt":"2026-11-20T01:00:00Z"}
```

애플리케이션의 가입·토큰 응답은 `Cache-Control: no-store`를 사용한다. 애플리케이션 오류는 `application/problem+json`과 공통 `title`, `status`, `detail`, `code`, `retryable`을 반환한다. 아래 표에서 별도로 표시한 오류만 `retryable: true`다.

| HTTP와 코드 | 조건 |
| --- | --- |
| `400 MEMBER_INVALID_REQUEST` | JSON 또는 필드 검증 실패. 이 응답에만 `errors` 배열을 포함한다. |
| `403 AUTH_CSRF_INVALID` | 세션과 일치하는 CSRF 토큰이 없음. 본문을 검증하기 전에 거절한다. |
| `409 MEMBER_LOGIN_ID_TAKEN` | 정규화된 ID가 이미 등록됨. 동일 본문 재전송도 같은 오류를 받는다. |
| `413 MEMBER_REQUEST_TOO_LARGE` | 가입 본문이 8 KiB를 초과함 |
| `415 MEMBER_UNSUPPORTED_MEDIA_TYPE` | 유효한 CSRF 토큰으로 요청했으나 미디어 타입 조건을 충족하지 않음 |
| `503 AUTH_CSRF_SESSION_CAPACITY` | 토큰 발급에 필요한 새 익명 세션을 할당할 수 없음. `retryable: true`, `Retry-After: 5`. |
| `503 MEMBER_SIGNUP_BUSY` | 해싱 슬롯 대기열이 찼거나 대기 한도를 초과함. `retryable: true`, `Retry-After: 1`. |
| `503 MEMBER_SIGNUP_TEMPORARILY_UNAVAILABLE` | 일시 장애 또는 시한 초과로 가입을 완료하지 못했고, 트랜잭션 미시작 또는 롤백이 확인됨. `retryable: true`, `Retry-After: 1`. |
| `503 MEMBER_SIGNUP_OUTCOME_UNKNOWN` | 커밋 중 연결 단절이나 응답 시한 초과로 커밋 여부를 확인할 수 없음. 자동 재전송을 중단한다. |
| `500 MEMBER_SIGNUP_FAILED` | 그 밖의 처리 오류. 공개 응답에는 일반 메시지를 사용한다. |

가입 요청 및 응답에는 `requestId`가 없다. 성공 응답에 로그인 ID, 비밀번호, 해시, 잔액을 포함하지 않는다. 중복 응답은 기존 회원의 식별자나 세션을 반환하지 않는다.

### 타임아웃과 재요청

- 입력 검증 완료부터 해싱 대기·실행, DB 연결 대기, 트랜잭션 완료까지 **전체 5초**를 적용한다. PostgreSQL 트랜잭션에는 행 락 대기 **2초**를 적용하고, DB 작업을 시작할 때 남은 요청 시간으로 실행 한도를 제한한다. 시간이 끝난 요청은 새 DB 작업을 시작하지 않는다. 시한까지 진행 중인 트랜잭션의 종료를 확인하지 못하면 결과 불명을 반환한다. 응답 이후 필요한 롤백과 연결 정리는 완료한다.
- 서버는 가입 트랜잭션을 자동 재시도하지 않는다. 커밋되지 않았음을 확인한 일시 오류는 `Retry-After` 이후 같은 입력으로 재요청할 수 있다. 세션 또는 토큰이 만료됐으면 먼저 토큰을 다시 받는다.
- 결과 불명 응답이나 네트워크 단절 뒤에는 같은 자격 증명으로 먼저 로그인을 시도한다. 이후 같은 ID로 가입을 재요청해 `409`를 받으면 해당 ID가 이미 존재한다는 뜻이다.

## 신규 가입 샘플 아이템 지급

정책 적용 후 신규 가입에 성공한 회원에게 판매 가능한 **새벽길 연습검**(`STARTER_DAWNPATH_SWORD`) 1개를 한 번 지급한다. 지급 대상은 이번 가입에서 새로 생성한 회원으로 한정한다. 정규화한 로그인 ID가 이미 존재하면 기존 가입 계약에 따라 `409 MEMBER_LOGIN_ID_TAKEN`을 반환한다.

회원·자격 증명·지갑 생성, Gold 보너스 반영, 아이템 지급을 하나의 PostgreSQL 트랜잭션에서 처리한다. 아이템 지급에 실패하면 해당 가입의 모든 변경을 롤백한다. Gold 한도가 부족해 0 Gold 지갑으로 가입하는 회원도 샘플 아이템을 받는다. 커밋 후 기존 `201` 응답을 반환하며, 회원은 로그인 후 `GET /me/items`에서 아이템을 `AVAILABLE`로 확인할 수 있다. [가입 쓰기 경로](bidding-db-design.md#회원-가입과-gold-발행-쓰기-경로) · [인벤토리 조회 계약](inventory-query-api.md)

Flyway V7에서 새벽길 연습검 정의를 등록한다. 가입 트랜잭션은 `STARTER_DAWNPATH_SWORD` 코드로 정의를 찾아 신규 회원 소유의 아이템 인스턴스를 생성한다. [이슈 #45](https://github.com/JM-Na/rpg-auction/issues/45)

## 작업 범위

1. **회원 가입**에서 자격 증명 저장, 회원·지갑·Gold 트랜잭션, `POST /members`를 구현한다. 가입 요청의 CSRF 계약을 지키기 위해 `GET /auth/csrf` 및 가입 경로의 CSRF 보호까지 포함한다. 이때 익명 WebSession은 CSRF 토큰 보관에 사용한다. [회원 가입 이슈 #15](https://github.com/JM-Na/rpg-auction/issues/15)
2. **Spring Security 로그인·인증 세션**에서 로그인·로그아웃, 30분 유휴 만료, 인증 컨텍스트 저장과 세션 ID 교체, 경매 쓰기의 인증·CSRF·Principal 연계를 구현한다. 가입에서 마련한 CSRF 계약과 #17의 재로그인·계정 전환 정책을 적용한다. [로그인·인증 세션 이슈 #17](https://github.com/JM-Na/rpg-auction/issues/17)

## 검증 기준

- PostgreSQL에서 대소문자만 다른 동시 가입의 성공 한 건·중복 한 건, 보너스 중복 지급 방지, 보유량 한도 부족 시 0 Gold 지갑, 지갑 생성 실패 시 전체 롤백을 검증한다.
- #15 HTTP 테스트에서 입력 경계값과 공백·대소문자, 잘못된 JSON과 미지원 본문 형식, CSRF 우선순위, 성공·중복 응답의 필드를 검증한다.
- #15에서 본문 크기 제한과 세션·해싱 포화 응답, 락 대기 초과 후 롤백과 재요청, 커밋 결과 불명의 응답을 검증한다. 프록시의 가입 접근 제한과 요청 빈도 제한은 배포 환경에서 확인한다.
- #45에서 신규 가입자의 샘플 아이템 1개 지급, 0 Gold 지갑으로 가입하는 경우의 지급, 기존 회원과 동일 로그인 ID의 중복·동시 가입에서의 추가 지급 방지, 아이템 지급 실패 시 가입 전체 롤백을 검증한다.
- 실제 보안 필터 체인을 포함한 HTTP 테스트에서 익명 경매 조회, 로그인 전후 쿠키와 CSRF 토큰 교체, 로그아웃 후 이전 세션 거절, 만료·미인증과 토큰 오류의 `401`·`403` 구분을 확인한다.
- #17에서 로그인 `403`·`409` 우선순위와 인증 상태 유지, 로그아웃 뒤 계정 전환, 같은 로그인 ID의 정규화 변형과 독립적인 IP 한도, 시간 경과에 따른 시도 한도 회복을 검증한다.
- 실제 로그인 세션으로 등록·입찰·취소를 요청하고, 위조 회원 헤더가 있어도 서버 Principal의 ID로 권한을 판정하는지 확인한다.
- 회원 A·B의 세션을 사용해 다른 판매자의 취소가 기존 오류로 거절되고, 공개 경로와 같은 URL의 미등록 HTTP 메서드는 허용되지 않는지 확인한다. 배치가 회원 세션 없이 계속 정산하는지도 검증한다.
