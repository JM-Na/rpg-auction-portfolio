# 비공개 HTTPS 스테이징 배포

첫 배포는 단일 Linux 호스트의 Docker Compose로 구성한다. Nginx가 하나의 HTTPS 출처에서 정적 프론트와 Spring API를 제공한다. PostgreSQL은 스테이징 전용 볼륨을 사용한다. 원격 스테이징에 접속할 때는 승인된 계정으로 SSH 터널을 열어 로컬 브라우저에서 검증한다. [Compose 구성](../deploy/staging/compose.yaml) · [이슈 #76](https://github.com/JM-Na/rpg-auction/issues/76)

## 연결과 저장소

| 영역 | 구성 |
| --- | --- |
| 브라우저 | `https://localhost:18443`으로 접속한다. 호스트에 공개하는 포트는 루프백의 `18443`이다. |
| 웹 | Nginx가 프론트 빌드의 정적 파일을 제공한다. 화면 경로에만 HTML 폴백을 적용하고 `/auctions`, `/auth`, `/me`, `/members`와 하위 경로는 Spring에 전달한다. |
| API | 단일 Spring 인스턴스가 로그인과 세션, CSRF, 경매를 처리한다. Nginx가 전달 헤더를 다시 작성하고 Spring은 해당 연결 정보와 Secure 쿠키를 사용한다. |
| 데이터베이스 | `rpg-auction-staging` 프로젝트의 `staging-db` 볼륨을 사용한다. Spring과 DB 사이의 내부 네트워크에 연결한다. |

루프백과 SSH 접근으로 가입·CSRF 발급 경로를 함께 제한한다. Nginx는 연결 출처별로 `/auth/csrf`를 분당 30건, `/members`를 분당 10건으로 제한하고 초과하면 `429`와 `Retry-After`를 반환한다. 단일 호스트의 터널을 공유하는 클라이언트가 동일 출처로 관측되면 제한도 공유한다. HTTPS 세션 쿠키의 `Secure`, `HttpOnly`, `SameSite=Lax` 속성을 검증한다. [Nginx 구성](../deploy/staging/nginx.conf) · [회원 인증과 첫 배포 기준](member-auth-design.md#가입-접근과-자원-한도)

## 첫 실제 배포 체크리스트

`5b13454`의 격리 PC 웹 HTTPS QA 결과를 첫 배포의 검증 근거로 사용한다. 아래 항목은 실제 Linux 호스트에서 확인한다. [후보 QA #137](https://github.com/JM-Na/rpg-auction/issues/137)

- [ ] **HTTPS 인증서** 실제 접속 이름이 인증서 SAN에 포함되는지 확인한다. PC 브라우저에서 신뢰 체인과 유효기간을 확인하고 인증서 경고 없이 화면과 API에 접속한다.
- [ ] **접속 경로** 승인된 SSH 계정과 호스트 키 지문을 확인한다. 필요한 VPN 또는 점프 호스트를 거쳐 PC의 루프백 터널로 접속하고, 서버의 HTTPS 포트가 루프백에만 게시되는지 확인한다. [연결과 저장소](#연결과-저장소)
- [ ] **릴리스 적용·전환** 배포 SHA와 실제 호스트의 JAR·정적 파일 체크섬을 대조한다. 기존 릴리스가 있으면 현재 SHA와 DB 볼륨을 기록하고 완료 백업을 확인한 뒤 같은 볼륨에서 `app`·`web`을 전환한다. 적용 뒤 PC에서 HTTPS 재로그인과 기존 거래·Gold·아이템 조회를 확인한다. [릴리스 전환과 복귀](#릴리스-전환과-복귀)

## 첫 실행

배포할 커밋을 체크아웃한 깨끗한 작업 트리의 루트에서 실행한다. Java 21, [고정한 Node.js](../frontend/.node-version), Docker Engine 28 이상과 Compose, OpenSSL을 준비한다. 두 빌드가 끝나면 같은 커밋의 `app.jar`와 `web/`을 SHA별 릴리스 디렉터리로 이동한다. 원격 호스트에서는 준비된 릴리스, 인증서와 프로젝트 파일을 권한 있는 경로에 놓고 같은 Compose 설정을 사용한다. [Docker 루프백 포트 게시](https://docs.docker.com/engine/network/port-publishing/#publishing-ports)

```bash
staging_dir="${XDG_DATA_HOME:-$HOME/.local/share}/rpg-auction-staging"
release=$(git rev-parse HEAD)
export RPG_STAGING_RELEASE_DIR="$staging_dir/releases/$release"
export RPG_STAGING_TLS_DIR="$staging_dir/tls"

(
  set -euo pipefail
  install -d -m 700 "$staging_dir" "$RPG_STAGING_TLS_DIR" "$staging_dir/releases"
  if [ -e "$RPG_STAGING_RELEASE_DIR" ]; then
    printf '해당 SHA의 릴리스 디렉터리가 이미 있습니다. %s\n' "$RPG_STAGING_RELEASE_DIR" >&2
    exit 1
  fi
  draft=$(mktemp -d "$staging_dir/releases/.build-$release.XXXXXX")
  trap 'rm -rf -- "$draft"' EXIT

  bash ./gradlew --no-daemon bootJar
  npm --prefix frontend ci
  npm --prefix frontend run build -- --outDir "$draft/web"
  install -m 644 build/libs/rpg-auction-0.0.1-SNAPSHOT.jar "$draft/app.jar"
  test -s "$draft/web/index.html"
  find "$draft/web" -type d -exec chmod 755 {} +
  find "$draft/web" -type f -exec chmod 644 {} +
  mv -T -- "$draft" "$RPG_STAGING_RELEASE_DIR"
)
```

스테이징용 DB 암호와 인증서는 최초에 생성한다. 암호 파일과 개인 키는 스테이징 호스트의 접근이 제한된 경로에 보관한다. 인증서는 검증 클라이언트가 신뢰하도록 준비한다. 아래는 로컬 검증용 자체 서명 인증서를 만드는 예다.

```bash
if [ ! -f "$staging_dir/db.env" ]; then
  (umask 077; printf 'RPG_STAGING_DB_PASSWORD=%s\n' "$(openssl rand -hex 24)" > "$staging_dir/db.env")
fi
openssl req -x509 -newkey rsa:3072 -sha256 -nodes -days 30 \
  -subj /CN=localhost -addext 'subjectAltName=DNS:localhost,IP:127.0.0.1' \
  -keyout "$RPG_STAGING_TLS_DIR/key.pem" -out "$RPG_STAGING_TLS_DIR/cert.pem"

staging() {
  docker compose --env-file "$staging_dir/db.env" -f deploy/staging/compose.yaml "$@"
}
test -s "$RPG_STAGING_RELEASE_DIR/app.jar" &&
  test -s "$RPG_STAGING_RELEASE_DIR/web/index.html" &&
  staging config --quiet &&
  staging up -d --wait &&
  curl --noproxy localhost --fail --cacert "$RPG_STAGING_TLS_DIR/cert.pem" \
    "https://localhost:${RPG_STAGING_HTTPS_PORT:-18443}/auctions?limit=1"
```

DB 준비 후 Spring이 Flyway를 적용한다. Spring의 경매 조회가 준비되면 게이트웨이가 시작한다. 원격 검증은 `ssh -N -L 18443:127.0.0.1:18443 <staging-host>`로 연결하고, 같은 URL의 `/market`, `/signup`, `/account/inventory`에서 화면과 로그인 복귀를 확인한다. 사용 중인 호스트 포트가 있으면 `RPG_STAGING_HTTPS_PORT`와 접속 URL을 함께 바꾼다.

### 정산 운영 알림 켜기

기본 Compose와 오프라인 복구는 정산 알림의 발생·회복을 앱 로그로 기록한다. Discord를 연결할 스테이징에서만 배포 환경의 비밀값 `RPG_STAGING_SETTLEMENT_DISCORD_WEBHOOK_URL`에 비공개 채널의 HTTPS Webhook URL을 주입하고 `compose.alerts.yaml`을 함께 사용한다. 같은 스테이징을 관리할 때 동일한 Compose 파일을 지정한다. [선택 Compose 설정](../deploy/staging/compose.alerts.yaml) · [알림 기준과 대응](bidding-db-design.md#정산-운영-알림)

```bash
staging -f deploy/staging/compose.alerts.yaml config --quiet
```

처음 실행할 때는 위와 같은 `-f` 옵션으로 `up -d --wait`를 실행한다. 실행 중인 스테이징은 다음 릴리스 전환 때 `app`과 `web`을 같은 설정으로 전환한다. 전환과 복귀 모두 `RPG_STAGING_RELEASE_DIR`을 바꾸면 앱이 JAR 마운트에 쓰는 그 경로의 마지막 디렉터리 이름에서 알림에 표시할 전체 SHA를 읽는다. 설정을 검증할 때는 `config --quiet`으로 Webhook URL의 콘솔 출력을 피한다. [릴리스 전환과 복귀](#릴리스-전환과-복귀)

## 스테이징 HTTPS 검사

`Staging HTTPS`는 `main` 대상 PR과 `main` 푸시에서 `deploy/staging/**`, 검사 워크플로, 공용 검증 스크립트 또는 프론트 검증 도구 설정이 바뀌면 실행된다. 현재 커밋의 Spring JAR와 프론트 빌드 한 벌을 검증한다. [Staging HTTPS 워크플로](../.github/workflows/staging-https.yml) · [이슈 #120](https://github.com/JM-Na/rpg-auction/issues/120)

- `docker compose config`로 설정을 해석하고, 검사용 DB 볼륨·내부 네트워크와 루프백 HTTPS 포트를 확인한다. Compose 환경 변수와 `SPRING_APPLICATION_JSON`에서 표기가 다른 R2DBC·Flyway 키도 대조해 모두 그 프로젝트의 `db`를 가리킬 때만 서비스를 시작한다. 이 검사에서 DB URL과 Spring JSON은 Compose 환경 변수로 지정한다. 이후 `nginx -t`와 HTTPS 기동을 확인한다. [Spring Boot 설정 우선순위](https://docs.spring.io/spring-boot/4.1/reference/features/external-config.html)
- Chromium에서 `/market` 화면과 동일 출처의 `/auctions` 응답을 확인한다. 임시 인증서를 신뢰한 HTTPS 요청으로 HTML의 `no-store`와 조건부 요청의 `200`, 해시 JavaScript의 1년 `immutable` 캐시와 파일 내용을 검사한다.
- 성공과 실패 모두 검사용 컨테이너와 네트워크를 종료하고 DB 볼륨을 보존한다. 로컬 로그는 `.gradle/staging-https-checks/` 아래에 남으며, CI 실패 시 `result.log`와 `compose.log`를 아티팩트로 확인할 수 있다.

로컬에서는 [첫 실행](#첫-실행)과 같은 방식으로 현재 빌드의 `app.jar`와 `web/`을 전체 커밋 SHA 이름의 디렉터리에 준비한다. 프론트 의존성과 Chromium을 설치한 뒤 절대 경로를 전달한다.

```bash
npm --prefix frontend run test:staging-https -- "$release_dir"
```

실패 검증이 필요하면 `deploy/staging/`을 별도 디렉터리에 복사하고, 그 안의 설정을 수정한 뒤 복사본 `compose.yaml`의 절대 경로를 두 번째 인자로 전달한다. 실패하면 0이 아닌 종료 코드와 진단을 남긴다. 기동한 검사 프로젝트의 이름은 로그에서 확인한다.

`Web smoke`는 애플리케이션 변경에서 Vite·Spring·PostgreSQL을 연결해 거래와 미확정 요청 복구를 검증한다. [릴리스 전환·롤백 리허설](#릴리스-전환롤백-리허설)은 두 릴리스의 전환과 복귀, 기존 거래 데이터 및 Flyway 이력 보존을 확인할 때 수동으로 실행한다. 두 HTTPS 검사는 같은 Compose 기동과 HTTPS·캐시 검증 코드를 사용한다. [Web smoke 워크플로](../.github/workflows/web-smoke.yml)

## 릴리스 전환과 복귀

전환 전에 현재 릴리스 경로를 기록하고 스테이징 DB를 별도 파일에 백업한다. 새 버전의 `app.jar`와 `web/index.html`을 준비하고, 이전 앱이 새 스키마에서도 동작하는지 확인한다.

```bash
export RPG_STAGING_DB_ENV_FILE="$staging_dir/db.env"
source_project=rpg-auction-staging
backup=$(bash scripts/staging-db-backup.sh backup "$source_project" "$staging_dir/backups")
```

명령이 성공하면 `backup`에 완료 백업의 경로가 저장된다. `archive.dump`와 `gold-and-items.json`은 동일한 PostgreSQL 읽기 스냅샷을 사용한다. 덤프를 끝까지 읽어 검증하고 두 파일의 SHA-256을 만든 뒤 같은 파일 시스템에서 임시 디렉터리를 `backup-*`로 이름을 바꾼다. 실패하면 임시 파일을 정리한다. 중단 뒤 남은 `.partial.*`는 복원 대상으로 사용하지 않는다. [pg_dump의 스냅샷 옵션](https://www.postgresql.org/docs/17/app-pgdump.html) · [이슈 #121](https://github.com/JM-Na/rpg-auction/issues/121)

백업이 성공하면 새 릴리스를 지정하고 전환한다. Discord를 켠 스테이징은 아래 `release_options`에 `-f deploy/staging/compose.alerts.yaml`을 넣는다. 복귀에서도 같은 옵션을 사용한다.

```bash
export RPG_STAGING_RELEASE_DIR="$staging_dir/releases/<다음-릴리스-SHA>"
release_options=()
# Discord를 켠 스테이징에서는 release_options=(-f deploy/staging/compose.alerts.yaml)
test -n "${backup:-}" &&
  (cd -- "$backup" && sha256sum --check SHA256SUMS) &&
  test -s "$RPG_STAGING_RELEASE_DIR/app.jar" &&
  test -s "$RPG_STAGING_RELEASE_DIR/web/index.html" &&
  staging "${release_options[@]}" config --quiet &&
  staging "${release_options[@]}" stop web &&
  staging "${release_options[@]}" up -d --wait app &&
  staging "${release_options[@]}" up -d --wait --no-deps --force-recreate web &&
  curl --noproxy localhost --fail --cacert "$RPG_STAGING_TLS_DIR/cert.pem" \
    "https://localhost:${RPG_STAGING_HTTPS_PORT:-18443}/auctions?limit=1"
```

전환 시 잠시 접속이 중단된다. HTTPS 공개 목록과 로그인·본인 조회가 통과하면 새 릴리스를 사용한다. 문제가 있으면 기록한 이전 호환 릴리스 경로를 지정하고 같은 전환 순서를 실행한다. 이전 정적 파일과 기존 DB 행을 확인하고 다시 로그인해 본인 조회를 검사한다. 메모리 세션은 Spring 재시작 때 종료된다. 스키마 변경과 이전 앱이 호환되지 않는 경우 의도한 복구 지점과 쓰기 중단 여부를 확인한 뒤 별도 DB 복구 절차를 적용한다.

### 릴리스 전환·롤백 리허설

이전과 신규 릴리스의 커밋을 별도 작업 트리에 체크아웃하고, 각각 [첫 실행](#첫-실행)의 빌드 절차로 `releases/<전체 커밋 SHA>/app.jar`와 `web/`을 준비한다. 전환을 확인할 수 있도록 서로 다른 해시의 진입 JavaScript가 포함된 두 프론트 빌드를 고른다. 두 앱 릴리스가 전환 후의 DB 스키마에서 동작해야 한다.

최신 작업 트리의 루트에서 실행한다. 로컬 Linux Docker 엔진과 Compose, OpenSSL, 프론트에서 고정한 Node.js, Playwright Chromium이 필요하다. 두 릴리스 경로에는 절대 경로를 사용한다.

```bash
npm --prefix frontend ci
npm --prefix frontend exec -- playwright install --only-shell chromium
npm --prefix frontend run test:staging-release -- \
  "$staging_dir/releases/$previous_sha" "$staging_dir/releases/$next_sha"
```

- 실행마다 새 Compose 프로젝트와 PostgreSQL 볼륨, 루프백 HTTPS 포트를 사용한다. 이전 → 신규 → 이전 순서로 배포하면서 JAR 해시와 읽기 전용 마운트, `nginx -t`, 같은 DB 컨테이너·볼륨을 확인한다.
- 원본 빌드를 복사한 뒤 두 HTML의 크기와 수정 시각을 맞춘다. 같은 Chromium 탭에서 현재 HTML·해시 JavaScript와 동일 출처 API를 확인한다. 전환과 롤백에서 이전 ETag와 수정 시각을 각각 보내도 현재 HTML이 200으로 응답하고 해시 자산이 1년 `immutable` 캐시를 유지하는지 확인한다.
- 처음 배포에서 테스트 회원 두 명과 판매·입찰을 만들고, 해당 경매의 시각만 당겨 실제 Spring 배치가 정산하도록 한다. 롤백 후 두 회원으로 다시 로그인해 낙찰 결과, 입찰 기록, 양쪽 Gold 잔액과 같은 아이템의 소유권을 대조한다.

실행 로그 경로는 시작 시 출력한다. `.gradle/staging-release-rehearsals/` 아래 해당 실행의 `result.log`에서 릴리스 SHA, 통과·실패 단계와 실패 원인을 확인한다. `compose.log`에는 전환 직전과 종료 시의 PostgreSQL·Spring·Nginx 로그가 남는다. 정상 종료와 검증 실패 시 실행이 시작한 서비스만 종료하고 검증용 PostgreSQL 볼륨을 보존한다. [이슈 #113](https://github.com/JM-Na/rpg-auction/issues/113)

### Staging HTTPS 실행 경로와 Flyway 복귀

[#135](https://github.com/JM-Na/rpg-auction/issues/135)는 자동 HTTPS 검사의 실행 경로를 보강한다. 자동 검사 `--check`는 한 릴리스의 Compose·Nginx, `/market`에서의 동일 출처 `GET /auctions`와 HTML·해시 자산 캐시를 검증한다. 두 릴리스의 스키마 호환성은 `--flyway-rollback`으로 같은 PostgreSQL 볼륨에서 확인한다. [워크플로](../.github/workflows/staging-https.yml) · [릴리스 검사 스크립트](../frontend/test/smoke/staging-release.mjs)

#### 자동 실행 경로

`main` 대상 PR과 `main` 푸시에 같은 경로 목록을 적용한다. 경로는 스테이징에서 기동하는 JAR, 배포하는 프론트 빌드, 배포 설정과 검증 스크립트의 입력을 기준으로 선정한다. 공유 모듈의 변경도 반영하기 위해 Java와 프론트 런타임 소스를 디렉터리 단위로 포함한다. [GitHub Actions 경로 필터](https://docs.github.com/en/actions/reference/workflows-and-actions/workflow-syntax#onpushpull_requestpull_request_targetpathspaths-ignore)

| 대상 | 실행 경로 | 검사 이유 |
| --- | --- | --- |
| 배포와 검사 | `deploy/staging/**`, `.github/workflows/staging-https.yml`, `frontend/test/smoke/staging-environment.mjs`, `frontend/test/smoke/staging-release.mjs`, `frontend/test/smoke/auction.mjs`, `frontend/test/smoke/environment.mjs` | Compose·Nginx·TLS, 검증 스크립트와 공통 헬퍼 |
| Spring 앱과 스키마 | `src/main/java/**`, `src/main/resources/**` | 실제 API와 인증·세션 코드, `application.properties` 및 프로필 설정, `db/migration/**`를 사용하는 기동 |
| 백엔드 빌드 | `build.gradle`, `settings.gradle`, `gradle.properties`, `gradle/**`, `gradlew`, `.gitattributes` | JAR에 들어가는 Spring·Flyway·PostgreSQL 의존성 및 빌드 입력 |
| 프론트 배포물 | `frontend/index.html`, `frontend/src/**`, `frontend/public/**`, `frontend/vite.config.ts`, `frontend/tsconfig.json`, `frontend/.node-version`, `frontend/package.json`, `frontend/package-lock.json` | 브라우저가 받는 HTML·JS·정적 자산과 API 호출, 프론트 빌드 입력 |

대표 경로로 Spring 설정, Flyway 마이그레이션, API 소스, 프론트 소스는 실행 대상이고 설계 문서와 단위 테스트 전용 변경은 실행 대상에서 빠지는지 확인한다. 실제 GitHub 실행 증거는 필터가 반영된 기준 브랜치에서 `application.properties` 또는 마이그레이션 파일만 바꾼 검증 PR로 확보한다. 필터 YAML 변경도 실행 조건을 만족하므로, 필터 개정 PR의 성공과 단독 경로 실행 결과를 각각 기록한다. 실제 실행의 통과 기준은 기존 Compose 격리 검사, `nginx -t`, HTTPS API 라우팅, HTML `no-store`와 조건부 요청, 해시 자산 `immutable`이다.

#### 같은 볼륨에서 이전 릴리스로 복귀

- 이전 릴리스 A는 실제 복귀 대상으로 정한 SHA, 후보 릴리스 B는 배포를 검토하는 SHA로 고정한다. 서로 다른 작업 트리에서 각 SHA의 Spring JAR와 프론트를 함께 빌드한다. 새 Compose 프로젝트와 빈 PostgreSQL 17 볼륨, 같은 이미지 digest와 임시 HTTPS 주소를 사용한다. A와 B의 R2DBC와 Flyway가 모두 같은 프로젝트의 `db`를 가리키는지 확인한다.
- A를 기동해 테스트 계정으로 낙찰·정산 완료 거래 한 건과 최고 입찰·예약 Gold가 남아 있는 `OPEN` 경매 한 건을 만든다. 판매자와 입찰자의 거래·자산 기준값, DB 컨테이너 ID·시작 시각·데이터 볼륨 이름, Flyway 이력을 기록한다. 리허설의 비교 구간에는 검증 외 쓰기를 막고 정산 스케줄러를 멈춰 기준값을 고정한다. 실제 배포에 앞서 쓰기 중단 시점과 체크섬 검증을 마친 전환 전 백업도 기록한다. [기존 백업 절차](#릴리스-전환과-복귀)
- Nginx를 멈춘 다음 같은 Compose 프로젝트에서 `up -d --wait --no-deps --force-recreate app`으로 B를 기동한다. Spring이 새 Flyway 버전을 적용한 뒤 건강 검사와 이력·스키마를 확인한다. 그 뒤 `web`을 B의 정적 파일로 재생성하고 HTTPS에서 재로그인해 거래·자산 조회를 확인한다.
- 같은 순서로 A의 Spring JAR과 정적 파일을 다시 연결한다. DB 컨테이너와 볼륨, B가 적용한 스키마와 Flyway 이력을 보존한다. 전환 중 기동 또는 API 검사가 실패하면 Nginx를 중지하고, 검증용 서비스 정리 전에 실패 단계의 Flyway 이력과 DB 식별 정보, Spring·Nginx 로그를 수집한다. 검증용 PostgreSQL 볼륨을 보존한다. [기존 Compose 전환 코드](../frontend/test/smoke/staging-environment.mjs)

Flyway 모드는 앞 절과 같은 Linux Docker·Node.js·Chromium 환경에서 실행한다. 신규 릴리스가 적용할 버전 SQL을 적용 순서대로 `버전:SQL파일명` 인수에 넣는다. 아래 `V8__rehearsal_add_item_note.sql`은 시험용 후보의 예다. 실제 릴리스에서는 후보 JAR에 들어 있는 버전과 파일명을 사용한다.

```bash
npm --prefix frontend run test:staging-release -- --flyway-rollback \
  "$staging_dir/releases/$previous_sha" "$staging_dir/releases/$next_sha" \
  8:V8__rehearsal_add_item_note.sql
```

마이그레이션만 바뀌어 정적 파일이 같은 경우에도 예상 HTML·JS 내용과 캐시 헤더를 확인한다. 전환은 실제 마운트 경로와 JAR SHA-256으로 판정한다. 서로 다른 JS 해시 사이의 캐시는 기본 `test:staging-release` 모드로 리허설한다.

#### 리허설 통과 기준

| 확인 항목 | 통과 기준 |
| --- | --- |
| 배포물과 DB 연속성 | A → B → A의 실제 JAR SHA-256, 정적 파일과 마운트가 각 단계의 릴리스와 일치한다. PostgreSQL 컨테이너 ID, 시작 시각과 데이터 볼륨이 세 단계에서 일치한다. |
| Flyway 적용과 보존 | A의 기준 이력은 성공 행으로 구성되고 B에서도 같은 순서·버전·스크립트·체크섬을 유지한다. B는 후보의 마이그레이션 계획에 기록한 버전·스크립트만 성공 행으로 추가한다. A로 복귀한 후에는 전체 이력과 `public` 스키마 덤프의 해시가 B 기동 직후와 일치한다. 후보가 바꾸는 열·제약과 데이터 변환은 해당 기능의 검증으로 확인한다. |
| 세션과 HTTPS | 각 전환 후 이전 세션의 본인 API는 `401 AUTH_REQUIRED`를 반환한다. 판매자와 입찰자가 별도 브라우저 세션에서 HTTPS로 재로그인하면 공개 경매와 본인 조회가 정상 응답하고 계정별 정보가 분리된다. |
| 거래와 자산 | 낙찰가·확정 시각·입찰 ID·승인 금액, 두 회원의 가용·예약·총 Gold, 같은 아이템 ID의 보관 상태와 최종 소유자가 A의 기준값과 일치한다. 공개 상세, `/me/auctions`, `/me/bids`, `/me/wallet`, `/me/items`와 DB 조회를 대조한다. 신규 B 응답에는 새 객체 필드를 허용하고 A에서 확인한 필드의 값과 목록 개수·순서를 그대로 비교한다. |
| 쓰기 호환성 | 기준 데이터 대조 후 A로 추가 테스트 경매를 등록하고 잔액·아이템 보관 상태를 확인한다. 마이그레이션이 그 외 쓰기 경로의 열·제약에 영향을 주면 격리 DB에서 해당 요청도 검증한다. B가 새 형식의 데이터를 쓰는 변경이면 B에서 대표 데이터를 생성하고 복귀한 A에서 조회한다. |

이력은 `flyway_schema_history`에서 `installed_rank`, `version`, `type`, `script`, `checksum`, `success`를 순서대로 읽어 비교한다. 실패 행도 조회에 포함한다. Flyway는 새 버전의 이력을 `Future`로 분류할 수 있고 기본 무시 패턴은 `*:future`다. 기동 성공과 함께 이력 전체, 실제 DB 스키마와 API 동작을 확인한다. 두 앱은 각 릴리스의 Flyway 설정으로 기동하고 이력이나 체크섬을 조정하지 않는다. [Flyway 이력 상태](https://documentation.red-gate.com/flyway/flyway-concepts/migrations/flyway-schema-history-table) · [Flyway 검증 패턴](https://documentation.red-gate.com/fd/flyway-ignore-migration-patterns-setting-277579002.html)

합성 후보의 첫 리허설은 기존 데이터와 API가 유지되는 추가 마이그레이션으로 구성한다. 실패 리허설에서는 신규 앱이 동작한 뒤 이전 앱의 기동 또는 SQL 조회가 막히는 스키마 변경을 별도 시험용 후보로 재현한다. 성공 시험은 A → B → A 전 단계를 통과해야 한다. 실패 시험은 B의 정상 기동과 마이그레이션 적용을 먼저 확인한 뒤 A 단계에서 종료 코드 `1`과 `릴리스 판단 배포 보류`를 남겨야 한다. 시험용 마이그레이션은 격리된 릴리스 작업 트리에서만 준비한다. 실행 경로의 `result.log`에는 Flyway 전체 이력과 스키마 해시, DB 컨테이너와 볼륨 정보가 남고 `compose.log`에는 전환과 종료 시점의 서비스 로그가 남는다.

#135 리허설에서는 `item_definitions`에 nullable 열을 추가한 후보가 같은 볼륨에서의 복귀와 이전 앱의 판매 등록을 통과했다. `name` 열을 바꾸고 새 열을 사용하는 별도 후보는 HTTPS 조회까지 통과했다. 이전 앱을 다시 기동하자 기존 열 조회가 SQLSTATE `42703`으로 실패했고, 리허설은 Flyway 이력과 볼륨을 보존한 채 코드 `1`로 배포 보류를 기록했다.

#### 릴리스 판단

- **배포 가능** — 실제 후보와 복귀 대상 SHA로 리허설을 통과했다. 릴리스 기록에 두 SHA, PostgreSQL 이미지·볼륨, 단계별 Flyway 이력, HTTPS·거래·자산 결과와 증거 로그를 남긴다.
- **배포 보류** — 이전 앱의 기동·조회·필요한 쓰기 중 하나라도 실패하거나 스키마·데이터 보존을 확인할 수 없다. 기본 대응은 양쪽 앱이 동작하는 추가형 스키마를 먼저 배포하고, 기존 열·제약 제거는 이전 앱으로 복귀해야 하는 기간을 지난 뒤 별도 릴리스에서 진행하는 것이다.
- 이미 새 스키마가 적용된 뒤 호환 불가가 드러나면 쓰기를 멈추고 현재 볼륨과 로그를 보존한다. 같은 스키마에서 동작하는 수정 릴리스를 검증해 전진 복구하거나, 전환 전 완료 백업을 별도 볼륨에 복원하는 방안을 판단한다. 백업 복원은 백업 이후 거래에 미치는 영향과 허용 복구 시점을 확인하고 승인한 뒤 진행한다. [원본 DB 중단 복구](#원본-db-중단-복구)

## PostgreSQL 백업 복원 리허설

같은 릴리스의 Spring JAR와 프론트 빌드를 사용해 완료 백업을 별도 Compose 프로젝트의 새 PostgreSQL 볼륨에 복원한다. 원본은 둔 채 판매자·낙찰자의 정산 완료 거래 한 건을 고르고, 낙찰가·확정 시각·입찰 내역, 두 계정의 가용·예약·총 Gold, 낙찰 아이템의 ID와 소유자를 기록한다. [이슈 #112](https://github.com/JM-Na/rpg-auction/issues/112)

[첫 실행](#첫-실행)의 릴리스·TLS 경로와 `staging()`을 준비한다. `RPG_STAGING_DB_ENV_FILE`, `source_project`, 완료된 `backup` 경로는 [릴리스 전환과 복귀](#릴리스-전환과-복귀)에서 준비한다. `restore_port`에는 원본과 다른 빈 루프백 포트를 지정한다.

```bash
(
  set -euo pipefail
  : "${source_project:?원본 Compose 프로젝트 이름을 지정하세요}"
  : "${backup:?완료 백업 디렉터리를 지정하세요}"
  restore_project="rpg-auction-restore-$(date -u +%Y%m%d%H%M%S)-$$"
  restore_port="${restore_port:-18444}"
  printf '복원 프로젝트 %s\n' "$restore_project"

  restore_staging() {
    RPG_STAGING_HTTPS_PORT="$restore_port" staging -p "$restore_project" "$@"
  }

  RPG_STAGING_HTTPS_PORT="$restore_port" bash scripts/staging-db-backup.sh restore \
    "$source_project" "$restore_project" "$backup"
  restore_staging up -d --wait
  curl --noproxy localhost --fail --cacert "$RPG_STAGING_TLS_DIR/cert.pem" \
    "https://localhost:$restore_port/auctions?limit=1"
  restore_staging logs --no-color app
)
```

복원 스크립트는 SHA-256과 아카이브 전체를 읽어 검증한 뒤 Docker 엔진에서 대상 프로젝트 이름으로 잠금을 잡는다. 잠금용 컨테이너는 시작하지 않으며 복원이 끝나면 제거한다. 원본과 다른 빈 스키마에 한 트랜잭션으로 복원하고, 앱을 기동하기 전에 읽기 전용 `REPEATABLE READ` 대사 결과를 백업 보고서와 비교한다.

- `outstanding_gold`와 모든 지갑의 가용·예약 Gold 합계가 일치해야 한다. 회원별 예약 잔액은 `OPEN` 경매에서 그 회원의 현재 최고 입찰을 합한 값과 일치해야 한다.
- `OPEN` 경매에 보관된 모든 아이템의 소유자는 해당 판매자여야 한다. 마감 시각이 지났어도 정산이 커밋되기 전에는 예약과 보관을 대사에 포함한다.
- 불일치하면 대사 보고서에 오류를 남기고 0이 아닌 종료 코드로 실패한다. 복원 스크립트가 기동한 대상 서비스만 종료하며 원본 DB·백업과 검증용 볼륨을 보존한다. 이미 복원된 DB에 대사를 다시 실행하려면 `bash scripts/staging-db-backup.sh reconcile "$restore_project"`를 사용한다.

Spring 시작 로그에서 Flyway 검증 결과와 복원된 스키마 버전을 확인한다. 복원 주소를 브라우저에서 열고 판매자와 낙찰자가 각각 기존 계정으로 로그인한다. 판매 목록과 입찰 내역의 거래 결과, 지갑의 세 잔액, 인벤토리의 같은 아이템을 백업 전 기록과 대조한다. 원본의 컨테이너와 볼륨, 기준 거래와 잔액도 다시 확인한다. 검증이 끝났거나 중간에 실패하면 시작할 때 출력된 복원 프로젝트 이름으로 `staging -p <복원 프로젝트 이름> down`을 실행해 대상 서비스만 종료한다. 호스트의 완료된 백업 파일과 검증용 볼륨은 보존한다.

### 복원 검증 기록

2026-11-27 KST에 `d442126bec0d5e2595f0fe790adc499751c1a7b3`의 Spring JAR와 정적 프론트로 격리된 로컬 Linux에서 검증했다. [이슈 #112 결과](https://github.com/JM-Na/rpg-auction/issues/112#issuecomment-7207826413)

- 원본 `rpg-auction-112-source-adf03ff6a7-1997_staging-db`에서 25,661바이트의 `adf03ff6a7-1997.dump`를 생성했다. 복사본의 SHA-256을 확인하고, 대상 `rpg-auction-112-restore-adf03ff6a7-1997_staging-db`의 빈 스키마에 단일 트랜잭션으로 복원했다.
- 복원된 DB로 Spring이 기동했다. Flyway V1~V7의 적용 이력과 체크섬이 원본과 일치했고, HTTPS 경매 API는 200을 반환했다.
- 판매자와 낙찰자로 각각 재로그인한 뒤 판매 목록·입찰 내역·지갑·인벤토리 응답이 백업 전과 일치했다. 낙찰가는 500 Gold였고 가용·예약·총 Gold는 판매자 1,500·0·1,500, 낙찰자 500·0·500이었다. 같은 아이템 ID가 낙찰자 인벤토리에 한 건만 표시됐고 DB 소유자도 일치했다.
- 복원 후 다시 조회한 원본의 컨테이너·볼륨과 거래·지갑·아이템 데이터도 백업 전과 일치했다. 검증 서비스를 종료하고 백업 파일과 두 볼륨을 보존했다.
- 같은 거래 데이터로 당시의 스트리밍 복원 절차를 두 번 실행했다. 정상 경로와 서비스 기동 후 HTTPS 확인을 실패시킨 경로 모두 DB 컨테이너에 덤프가 남지 않았다. 출력된 이름으로 각 복원 서비스만 종료하고 호스트 백업과 볼륨을 보존했다.

### 완료 백업과 대사 검증 기록

격리된 로컬 PostgreSQL 17에서 Flyway V1~V7이 적용된 테스트 DB를 별도 볼륨에 복원했다. 전체 3,000 Gold와 가용 2,500·예약 500 Gold, 회원별 예약, `OPEN` 경매 3건의 보관 아이템 소유자가 일치했다. 정산 전 마감 경매의 최고 입찰 200 Gold는 예약에 포함했고, `CLOSED` 경매의 입찰 기록은 제외했다. [이슈 #121](https://github.com/JM-Na/rpg-auction/issues/121)

- 별도 복제본에서 스냅샷 내보내기 후 10 Gold를 발행했다. 복제본은 3,010 Gold를, 그 시점에 진행 중이던 덤프와 대사 보고서 및 새 복원본은 모두 3,000 Gold를 기록했다.
- 부분 덤프 실패와 끝부분이 잘린 아카이브를 차단했다. 목차를 읽을 수 있고 체크섬을 다시 계산한 잘린 복사본도 전체 읽기 단계에서 거절했다.
- 다른 대사 보고서를 가진 복사본의 복원은 실패하고 대상 서비스가 종료됐다. 테스트 복원본에 Gold 합계·예약·보관 소유권 불일치를 만든 뒤 각각 보고되는 것을 확인했다. 최초 원본의 대사 결과와 완료 백업의 SHA-256은 검증 전후 동일했다.
- 서로 다른 경로의 `db.env`를 사용해 같은 Docker 엔진에서 복원을 겹쳐 실행했다. 첫 실행만 대상 DB를 만들었고, 다른 실행의 실패는 첫 복원에 영향을 주지 않았다. 대사 실패 후에도 대상 서비스와 잠금은 정리됐고 검증용 볼륨은 보존됐다.

## 원본 DB 중단 복구

[이슈 #133](https://github.com/JM-Na/rpg-auction/issues/133)의 복구 절차다. 별도 Linux 호스트나 VM에서 `restore-offline <새 복구 프로젝트> <완료 백업>`으로 백업 시점의 스냅샷을 새 PostgreSQL 볼륨에 복구한다. DB 대사를 통과하면 같은 프로젝트 설정으로 Spring과 Nginx를 기동해 기존 계정과 거래·자산 조회를 확인한다.

### 복구에 필요한 입력

- 서비스 중단 전에 별도 저장소에 보관한 완료 `backup-*` 디렉터리와 `archive.dump`, `gold-and-items.json`, `SHA256SUMS`를 사용한다. 세 파일을 비어 있지 않은 일반 파일로 준비하고 읽기 전용 경로에서 제공한다. 기존 백업 형식을 사용하고, 백업과 릴리스의 대응 정보는 별도 복구 기록에 보관한다.
- 백업 시점에 실행 중이던 전체 릴리스 SHA, 같은 빌드의 `app.jar`와 `web/` 전체, 해당 릴리스의 Compose·Nginx 설정, PostgreSQL 이미지 digest를 확보한다. JAR와 정적 파일의 빌드 SHA가 백업 당시 릴리스와 일치하는지 배포 기록으로 확인한다. 복사 후에도 Nginx가 정적 파일을 읽을 수 있도록 `web/`의 디렉터리는 `755`, 파일은 `644`로 준비한다. 이번 범위에서는 PostgreSQL 17과 백업 당시 앱 릴리스를 사용한다. PostgreSQL 메이저 버전 변경은 별도 검토 대상으로 두고, 앱 릴리스 전환 후 스키마 호환은 [#135](https://github.com/JM-Na/rpg-auction/issues/135)에서 검증한다.
- 원본과 분리된 Linux Docker 엔진, Bash·GNU coreutils·`jq`·Python 3, 신규 `rpg-auction-recovery-<실행 ID>` 프로젝트명, 빈 루프백 HTTPS 포트, 복구 전용 `db.env`와 브라우저가 신뢰하는 TLS 자료를 준비한다. DB 이름과 복원에 필요한 역할은 `rpg_auction_staging`을 사용하고 비밀번호는 복구용으로 새로 지정한다. `pg_dump`는 한 DB를 덤프하므로 DB 외부의 역할은 복구 환경에서 준비한다. [PostgreSQL 17 pg_dump](https://www.postgresql.org/docs/17/app-pgdump.html)
- 직전 HTTPS 연결의 `TIME_WAIT`가 남은 포트를 재사용할 때는 커널과 iproute2의 `ss -B`로 리슨 전 바인딩을 조회할 수 있어야 한다. `127.0.0.1`과 겹치는 주소를 검사하며, IPv6 전용 소켓은 IPv4 검사에서 제외한다. 이 조회를 사용할 수 없으면 바로 바인딩할 수 있는 포트를 지정한다. [iproute2 ss 매뉴얼](https://github.com/iproute2/iproute2/blob/main/man/man8/ss.8)
- 리허설용 기준 거래는 테스트 계정으로 만든다. 이미 정산된 거래 한 건과 예약 Gold·보관 아이템이 남은 `OPEN` 경매 한 건을 준비한다. 거래·자산 쓰기를 멈춘 상태에서 기준 ID·금액·시각·소유자와 Flyway 버전·체크섬을 기록하고 백업을 생성한다. 백업과 함께 이 기록을 옮긴 뒤 복구 엔진에서 원본 DB와 연결할 수 없는 상태로 실행한다.

### 실행 순서와 중단 조건

1. **대상을 확인한다.** Linux의 로컬 Unix 소켓 Docker 컨텍스트를 지정하고 모든 Docker 호출에 동일하게 사용한다. 원격 엔진을 가리키는 환경 설정, 원본 네트워크·볼륨 마운트, 기존 프로젝트 리소스나 사용 중인 HTTPS 포트가 발견되면 중단한다. 렌더링한 Compose에서 R2DBC와 Flyway의 목적지가 모두 복구 프로젝트의 `db`인지, DB와 Spring 포트는 내부에 있고 Nginx의 HTTPS만 루프백에 게시되는지 확인한다. Compose 프로젝트명은 명시적으로 `-p`에 전달한다. [Compose 프로젝트 이름](https://docs.docker.com/compose/how-tos/project-name/)
2. **볼륨을 만들기 전에 백업을 검증한다.** `.partial.*`, 누락·빈 파일, SHA-256 불일치, 잘못된 보고서 형식이나 호환되지 않는 PostgreSQL 버전은 즉시 실패로 처리한다. 같은 고정 이미지의 `pg_restore`를 `--network none`과 데이터 디렉터리 `tmpfs`로 실행한다. 목차에서 덤프된 서버·클라이언트 버전을 확인하고, DB 연결 없이 `pg_restore --exit-on-error --file=/dev/null`로 아카이브 끝까지 읽는다. 검사와 복원에 같은 임시 복사본을 사용한다. [PostgreSQL 17 pg_restore](https://www.postgresql.org/docs/17/app-pgrestore.html)
3. **새 대상에 한 트랜잭션으로 복원한다.** Docker 엔진의 고유한 이름으로 프로젝트 잠금을 확보하고 리소스 충돌을 다시 확인한다. 루프백 HTTPS 포트는 실제로 바인딩해 검사하며 DB 생성 직전에 같은 검사를 한 번 더 실행한다. DB 컨테이너를 생성한 뒤 기동 전 이미지와 마운트가 지정한 이미지 digest 및 `<프로젝트>_staging-db`와 일치하는지 확인한다. DB 준비와 `public` 스키마가 비었음을 확인한 뒤 아카이브를 스트리밍해 `pg_restore --exit-on-error --single-transaction`으로 적용한다. [대상과 잠금 검사](../scripts/staging-db-backup.sh#L160) · [PostgreSQL 17 pg_restore](https://www.postgresql.org/docs/17/app-pgrestore.html)
4. **앱을 기동하기 전에 대사한다.** 기존 읽기 전용 대사 SQL로 전체 Gold, 회원별 가용·예약 Gold, `OPEN` 경매의 아이템 소유자와 최고 입찰을 확인한다. 불변식이 통과하고 생성한 보고서가 `gold-and-items.json`과 일치해야 Spring 기동으로 넘어간다. 이미 마감됐어도 정산 전 상태라면 예약과 보관을 포함한다. [대사 SQL](../scripts/staging-db-reconcile.sql) · [입찰·정산 불변식](bidding-requirements.md)
5. **격리된 HTTPS에서 확인한다.** 복구 설정에서만 `auction.settlement.scheduling.enabled=false`를 적용하고 Spring을 먼저 기동한다. Flyway의 성공 이력, 적용 버전·체크섬이 기준과 일치하고 새 마이그레이션이 적용되지 않았음을 확인한 뒤 Nginx를 기동한다. 신뢰하는 인증서로 실제 HTTPS를 열고 아래 브라우저 검증을 진행한다. 기준 대사를 끝낼 때까지 거래 쓰기와 정산을 멈춰 백업 시점의 잔액·소유권을 유지한다. [정산 스케줄러](../src/main/java/com/example/rpgauction/auction/AuctionSettlementScheduler.java#L13) · [기존 HTTPS 리허설](../frontend/test/smoke/staging-release.mjs)

입력·격리 검사에 실패하면 대상 DB를 만들기 전에 0이 아닌 코드로 종료한다. 복원 SQL 오류는 단일 트랜잭션에서 롤백한다. 대사·Flyway·HTTPS 검증이 실패하면 해당 시도에서 기동한 복구 서비스만 종료하고 백업, 진단 자료, 새 볼륨을 보존한다. 진단이 끝난 뒤 재시도할 때는 새 프로젝트와 빈 볼륨을 사용한다. 프로세스 중단을 재현한 시험에서도 기존 대상 리소스와 원본 백업을 건드리지 않았는지 확인한다.

### 실행 명령

복구 작업 트리의 루트에서 실행한다. `backup`, `flyway_expected`, `recovery_ca`에 별도로 확보한 완료 백업, Flyway 기준 파일, TLS 신뢰 인증서의 절대 경로를 준비한다. Flyway 기준 파일에는 아래 질의의 결과를 백업 시점에 한 줄씩 저장한다. 기존 배포와 같은 형식의 `RPG_STAGING_DB_ENV_FILE`, `RPG_STAGING_RELEASE_DIR`, `RPG_STAGING_TLS_DIR`을 복구용 절대 경로로 지정하고 빈 포트를 `RPG_STAGING_HTTPS_PORT`에 설정한다.

```bash
unset DOCKER_HOST DOCKER_CONTEXT
recovery_context=$(docker context show)
recovery_project="rpg-auction-recovery-$(date -u +%Y%m%d%H%M%S)-$$"

recovery() {
  docker --context "$recovery_context" compose --env-file "$RPG_STAGING_DB_ENV_FILE" \
    -f deploy/staging/compose.yaml -f deploy/staging/compose.recovery.yaml -p "$recovery_project" "$@"
}

(
  set -euo pipefail
  export RPG_STAGING_DB_ENV_FILE RPG_STAGING_RELEASE_DIR RPG_STAGING_TLS_DIR RPG_STAGING_HTTPS_PORT
  bash scripts/staging-db-backup.sh restore-offline "$recovery_project" "$backup"
  trap 'if [ "$?" -ne 0 ]; then recovery down --timeout 10; fi' EXIT
  recovery up -d --wait --wait-timeout 60 --no-deps app
  recovery exec -T db psql -XAtq -v ON_ERROR_STOP=1 -U rpg_auction_staging -d rpg_auction_staging \
    -c "SELECT version || ':' || checksum FROM flyway_schema_history WHERE success ORDER BY installed_rank" \
    | cmp -s -- "$flyway_expected" -
  recovery up -d --wait --wait-timeout 45 --no-deps web
  curl --noproxy localhost --fail --cacert "$recovery_ca" \
    "https://localhost:$RPG_STAGING_HTTPS_PORT/auctions?limit=1"
)
```

브라우저 검증을 마쳤거나 실패하면 `recovery down --timeout 10`으로 해당 프로젝트 서비스를 종료한다. 필요하면 종료 전에 `recovery logs --no-color app`과 대사 보고서 경로를 기록한다.

### HTTPS 재로그인과 데이터 검증

| 항목 | 통과 기준 |
| --- | --- |
| 세션과 HTTPS | 새 브라우저 컨텍스트 두 개에서 인증서가 신뢰되는 같은 HTTPS 출처를 연다. 로그인 전 보호 API는 `401 AUTH_REQUIRED`를 반환한다. 판매자와 낙찰자가 백업에 있던 계정으로 각각 로그인하고 새 CSRF 토큰을 받는다. `/auth/csrf`의 `memberId`, 본인 조회의 `memberId`, `Secure`·`HttpOnly`·`SameSite=Lax` 쿠키를 확인한다. |
| 거래 기록 | 판매자의 `/me/auctions?phase=SOLD`와 공개 상세에서 동일한 경매 ID·낙찰가·확정 시각을 확인한다. 낙찰자의 `/me/bids`와 입찰 상세에서 같은 입찰 ID·경매 ID·입찰 금액·승인 시각을 확인한다. 양쪽 목록을 각자의 세션으로 조회해 상대의 본인 전용 기록이 섞이지 않는지 확인한다. |
| Gold | 두 계정의 `/me/wallet`에서 가용·예약·총 Gold가 각 계정의 기준값과 일치한다. 총 Gold는 가용과 예약의 합이고, 전체 Gold·회원별 예약 대사는 백업 보고서와 일치한다. 대조 시점에 마감된 `OPEN` 경매의 예약도 유지한다. |
| 아이템 소유권 | `/me/items`와 DB를 대조한다. 정산된 아이템은 같은 ID로 낙찰자 인벤토리에 한 건만 있고 `AVAILABLE`이며 판매자 목록에 없다. 미정산 아이템은 같은 ID와 `holdingAuctionId`로 판매자의 인벤토리에 `AUCTION_HELD` 상태로 남는다. |

브라우저의 `/account/auctions`, `/account/bids`, `/account/wallet`, `/account/inventory`에서도 같은 결과가 표시되는지 확인한다. 비교에는 거래·회원·아이템의 문자열 ID, 저장된 값과 확정 시각을 사용한다. [인증 계약](member-auth-design.md#서버-세션과-principal) · [판매 목록](my-auctions-query-api.md) · [입찰 목록](my-bids-query-api.md) · [입찰 상세](bid-detail-query-api.md) · [지갑](wallet-query-api.md) · [인벤토리](inventory-query-api.md)

### 리허설 완료 기준

| 시나리오 | 기대 결과 |
| --- | --- |
| 정상 백업과 원본 DB 연결 불가 | 독립 Linux에서 새 볼륨을 사용해 복원·대사·Flyway·HTTPS 재로그인과 거래·자산 대조가 모두 통과한다. |
| 불완전·손상된 백업 | `.partial.*`, 누락 파일과 체크섬 불일치가 DB 생성 전에 실패한다. 체크섬을 다시 계산하고 목차는 읽을 수 있는 잘린 아카이브도 전체 읽기에서 실패한다. 손상 시험은 별도 복사본에서 실행한다. |
| 잘못된 대상·동시 실행 | 기존 컨테이너·볼륨·네트워크, 사용 중인 포트, 원격 Docker 연결을 거절한다. 같은 프로젝트로 겹쳐 실행하면 잠금을 획득한 실행만 진행하고 다른 실행은 기존 리소스에 쓰지 않는다. |
| 복원·검증 실패 | 복원 SQL 오류 후 부분 적용된 테이블·데이터가 없음을 확인한다. 체크섬은 맞지만 다른 대사 보고서를 넣은 경우 대사 단계에서, 확인한 릴리스와 맞지 않는 Flyway 이력 또는 HTTPS 연결 실패는 해당 단계에서 중단한다. |

결과에 백업 식별자와 전후 체크섬, 릴리스 SHA, PostgreSQL 버전·이미지 digest, Linux 환경, 프로젝트·볼륨과 HTTPS 주소, 단계별 결과와 실패 시 종료 상태를 기록한다. 인증 비밀과 세션 토큰은 결과에 담지 않는다. 정상·실패 시나리오의 CI 반복 실행은 [백업 복원 회귀 CI](#백업-복원-회귀-ci)에서 다룬다.

### 원본 DB 중단 복구 검증 기록

2026-11-30 KST에 릴리스 `883f4b5fce439af8f0fd2e8c87d9613219b0b035`의 Spring JAR와 정적 파일로 리허설했다. Docker Desktop에서 기준 거래와 완료 백업을 만든 뒤 원본 프로젝트를 종료했다. Docker Engine 29.10.1을 실행한 별도 WSL2 Linux 엔진에 원본 볼륨이 없음을 확인하고 `rpg-auction-recovery-rpg-133-run-nbm1tj_staging-db`에 복원했다. PostgreSQL 17 이미지는 [스테이징 Compose에 고정한 digest](../deploy/staging/compose.yaml)를 사용했다.

- 체크섬 불일치, 목차를 읽을 수 있고 체크섬도 다시 계산한 잘린 아카이브, `.partial.*` 경로가 모두 실패했다. 각 실패 전후 Docker 볼륨 목록과 완료 백업 세 파일의 SHA-256이 일치했다.
- 원격 Docker 접속 설정, 사용 중인 루프백 포트, 같은 이름의 기존 DB 볼륨에서도 중단됐으며 새 볼륨은 생기지 않았다. 별도의 테스트 DB를 원본으로 삼은 기존 `restore`도 복원과 대사를 통과했다.
- 최종 리뷰 후 링크로 구성한 백업을 별도로 시험했다. `restore-offline`은 볼륨 생성 전에 거절했고 기존 `restore`는 같은 링크를 따라 복원·대사를 통과했다. 정상 오프라인 복원과 손상 백업 차단도 다시 확인했다.
- Work 리뷰에 따라 루프백 포트를 바인딩한 채 리슨하지 않는 소켓으로 시험했다. 이전 검사는 이 포트를 지나쳐 복구 볼륨을 생성했다. 바인딩 검사로 바꾼 뒤에는 같은 조건에서 중단됐고 Docker 볼륨 목록은 그대로였다.
- 종료된 연결의 `TIME_WAIT`만 남긴 포트에서는 재사용 검사를 통과해 새 볼륨에 복원했다. 같은 `TIME_WAIT`에 리슨 전 소켓을 추가해 바인딩한 경우와 리슨 전 소켓만 있는 경우는 모두 볼륨 생성 전에 중단됐다.
- `127.0.0.1`에 `TIME_WAIT`가 남고 같은 포트의 다른 IPv4 주소, 다른 IPv4 매핑 주소 또는 IPv6 전용 주소에 리슨 전 소켓이 있는 경우에는 복원·대사가 통과했다. 루프백 자체, IPv4 와일드카드, IPv4를 받는 IPv6 와일드카드와 루프백을 가리키는 IPv4 매핑 주소의 점유는 볼륨 생성 전에 차단했다.
- 새 DB의 대사 결과가 백업 보고서와 같았고, Spring 시작 시 Flyway V1~V7의 적용 이력과 체크섬을 검증했다. 새 마이그레이션은 적용되지 않았다.
- 검증용 CA를 신뢰한 Linux Chromium 158에서 기존 계정 세 개로 재로그인했다. 미인증 `401`, 새 CSRF 세션과 쿠키 속성, 낙찰가 500 Gold, 본인 판매·입찰 기록 및 비소유자의 입찰 상세 `404`를 확인했다. 판매자·낙찰자·보관 아이템 판매자의 가용·예약·총 Gold는 각각 `1,100·400·1,500`, `500·0·500`, `1,000·0·1,000`이었다.
- 정산된 아이템은 같은 ID로 낙찰자에게 속했고, 미정산 아이템은 원래 판매자에게 `AUCTION_HELD` 상태로 남았다. HTTPS 확인 후에도 DB 소유자와 대사 결과는 백업과 일치했다. 검증용 컨테이너·네트워크를 종료하고 볼륨을 보존했다.

## 백업 복원 회귀 CI

[#134](https://github.com/JM-Na/rpg-auction/issues/134)는 완료 백업 생성부터 원본 DB 중단 상태의 복원과 대사까지 PostgreSQL 17로 반복 검증한다. 백업 형식과 `backup`, `restore-offline`, `reconcile` 명령을 재사용한다. 복구 후 HTTPS 재로그인과 거래 화면 확인은 [#133 리허설](#원본-db-중단-복구-검증-기록)과 [#137 통합 QA](https://github.com/JM-Na/rpg-auction/issues/137)에서 확인한다.

### 원본과 복구 환경

1. **준비 작업.** 첫 `ubuntu-24.04` 러너에서 현재 커밋의 Spring JAR를 빌드한다. 실행마다 고유한 테스트용 스테이징 Compose에 Flyway를 적용하고, 정산 스케줄을 끈 상태에서 판매자·입찰자의 지갑, 최고 입찰과 예약 Gold가 있는 `OPEN` 경매, 낙찰이 끝난 `CLOSED` 경매를 SQL 시드로 만든다. `backup`으로 정상 묶음을 만들고, 시드에 명시한 ID·금액·소유권과 Flyway 이력을 기대값으로 기록한다. 실패 입력은 정상 묶음의 별도 복사본과 테스트 DB에서 만든다. 준비를 끝내면 원본 프로젝트의 컨테이너와 네트워크를 종료한다.
2. **복구 작업.** 두 번째 `ubuntu-24.04` 러너에서 같은 커밋을 체크아웃하고 합성 백업, 기대값·체크섬을 담은 실행 정보, 같은 실행에서 빌드한 JAR와 검증용 `web/index.html`을 받는다. 두 작업은 [별도로 프로비저닝되는 GitHub 호스팅 러너](https://docs.github.com/en/actions/how-tos/write-workflows/choose-where-workflows-run/choose-the-runner-for-a-job#choosing-github-hosted-runners)를 사용한다. 스테이징에 고정된 PostgreSQL 이미지 digest, 로컬 Linux Docker 소켓, 사례별 새 `rpg-auction-recovery-...` 프로젝트와 DB 볼륨을 사용한다. 각 작업은 테스트용 `db.env`와 임시 TLS 파일을 생성한다.

Docker 엔진 ID와 Linux의 `/proc/sys/kernel/random/boot_id`를 함께 비교한다. 두 값이 모두 같으면 복원을 시작하기 전에 중단한다. 러너 이미지로 인해 Docker ID가 같더라도 Linux 부팅 ID가 다른 환경에서는 원본 프로젝트의 DB 컨테이너·네트워크·볼륨 부재를 확인한 뒤 진행한다. 이 리소스 검사는 호스트가 재부팅된 경우에도 원본 볼륨이 있는 엔진을 차단한다. 준비 작업에서는 원본 서비스 종료 후 같은 엔진에 `verify`를 실행하고 예상한 격리 오류로 중단되는지 확인한다. [이슈 #147](https://github.com/JM-Na/rpg-auction/issues/147)

서버와 테스트용 PostgreSQL을 시작하기 전에 Docker 컨텍스트, 프로젝트·볼륨·네트워크 충돌, 복구용 루프백 포트를 검사한다. 테스트 DB는 Compose 내부 네트워크에 두고 호스트에 게시하지 않는다. 정상 백업의 세 파일은 복구 검증 전후 SHA-256이 같아야 한다.

### 사례별 판정

| 사례 | 입력 | 통과 기준 |
| --- | --- | --- |
| 정상 복원 | `backup`으로 만든 완료 백업 | `restore-offline` 종료 코드 `0`. 대상 DB의 실제 마운트가 새 프로젝트의 볼륨이다. 대사 결과는 백업 보고서와 같고, 별도 SQL 조회에서 시드의 회원별 가용·예약 Gold, `OPEN` 경매의 보관 아이템과 최고 입찰, `CLOSED` 경매의 거래 기록과 같은 아이템 ID의 낙찰자 소유권, Flyway 이력이 기대값과 일치한다. |
| 체크섬 불일치 | 완료 백업 복사본의 아카이브 바이트를 바꾸고 원래 `SHA256SUMS`를 유지 | 체크섬 검사에서 0이 아닌 코드로 중단한다. 대상 DB 컨테이너·네트워크·볼륨이 생기지 않는다. |
| 읽기 중 아카이브 손상 | 별도 복사본의 덤프를 잘라 목차는 읽히고 본문 전체 읽기는 실패하도록 만든 뒤 체크섬 재계산 | 체크섬·목차 검사를 통과한 입력임을 먼저 확인한다. `restore-offline`은 전체 읽기에서 0이 아닌 코드로 중단하고 볼륨 생성으로 넘어가지 않는다. |
| Gold 대사 불일치 | 정상 덤프를 복원한 테스트 DB 복제본에서 `gold_supply.outstanding_gold`만 어긋나게 변경한 뒤 만든 읽을 수 있는 새 덤프 | 새 볼륨에 덤프를 적용한 뒤 대사 SQL에서 0이 아닌 코드로 중단한다. 생성된 보고서의 `mismatches.gold_supply`는 `true`이고 다른 항목은 정상이다. |
| 보관 아이템 대사 불일치 | 다른 테스트 DB 복제본에서 `OPEN` 경매의 아이템 소유자만 다른 유효 회원으로 바꾼 뒤 만든 읽을 수 있는 새 덤프 | 새 볼륨에 덤프를 적용한 뒤 대사 SQL에서 0이 아닌 코드로 중단한다. `mismatches.item_owners`는 `1`이고 다른 항목은 정상이다. |
| 백업 보고서와 복원 DB 불일치 | 정상 덤프와 JSON 형식은 맞지만 기대값과 다른 대사 보고서를 묶고 체크섬 재계산 | 복원 DB 자체의 불변식은 모두 통과하고, 백업 보고서와 생성한 보고서를 비교하는 단계에서 0이 아닌 코드로 중단한다. |

Gold·아이템 불일치 입력은 테스트 DB 복제본에서 `pg_dump --format=custom`으로 만든다. 기존 `backup`은 해당 불일치를 먼저 거절하므로, 새 덤프를 정상 보고서 복사본과 묶고 체크섬을 다시 만든다. 이렇게 하면 검사가 아카이브 검증을 지나 DB 대사까지 도달한다. 사례마다 별도 작업 디렉터리와 프로젝트를 사용한다. [백업·복원 명령](../scripts/staging-db-backup.sh) · [Gold·아이템 대사 SQL](../scripts/staging-db-reconcile.sql)

손상 사례에서는 실행 전후 Docker 볼륨 목록과 실행 구간의 볼륨 `create` 이벤트를 함께 확인한다. 이벤트까지 확인해야 잠시 생겼다가 제거된 볼륨도 감지할 수 있다. 대사 실패 사례에서는 생성된 대사 보고서와 단계별 오류를 확인한다. 해당 프로젝트의 DB 볼륨은 보존하고, 컨테이너·네트워크의 정리와 앱 기동 이력이 없는지도 확인한다. 실패 사례는 예상 단계·증거·종료 코드가 모두 일치할 때 통과한다. 예상과 다른 거절, 뜻밖의 성공, 테스트 준비 실패는 CI 실패로 처리한다.

### CI 실행 조건과 결과 보관

- 전용 워크플로 `Staging DB Recovery`를 `main` 대상 `pull_request`와 `main`의 `push`에 실행한다. 수동 재현용 `workflow_dispatch`도 제공한다. 경로 필터는 백업·대사·검증 스크립트와 `scripts/test-fixtures/staging-db-recovery/**`, `deploy/staging/**`, Flyway 마이그레이션, `application.properties`, Gradle 설정·Wrapper, `.gitattributes`와 워크플로 자체를 포함한다. [실행 설정](../.github/workflows/staging-db-recovery.yml)
- 각 작업에 시간 제한을 두고 단계마다 실행 SHA, PostgreSQL 이미지 digest, Compose 프로젝트·볼륨, 사례별 판정과 종료 코드를 요약한다. 정리 시 이번 실행이 시작한 프로젝트의 컨테이너·네트워크만 종료하고 DB 볼륨은 보존한다. CI 작업이 끝나면 테스트 볼륨은 임시 러너와 함께 폐기된다.
- 같은 실행에서 작업 간에 전달하는 합성 백업·JAR·기대값·검증용 HTML은 1일, 실패 진단 로그는 7일 보관한다. 진단 파일에는 사례별 결과, Docker 이벤트와 필요한 오류 로그를 담는다. 테스트용 DB 환경 파일, TLS 키, Compose 설정 원문은 업로드 대상에서 제외한다. 입력 아티팩트가 만료되면 준비부터 다시 실행한다. [GitHub Actions 아티팩트](https://docs.github.com/en/actions/tutorials/store-and-share-data)
- 첫 PR에서 회귀 경로 변경 시 전용 워크플로가 실행되고 모든 사례가 통과하는지 확인한다. 문서만 변경한 경우는 경로 필터로 건너뛰는지 대조하고, 병합 뒤 `main` 실행 결과까지 기록한다.

### 로컬 재현

소스 준비용과 복구용으로 각각 독립된 로컬 Docker 엔진이 있는 Linux VM 또는 WSL2 환경을 사용한다. 두 환경에서 같은 커밋을 체크아웃하고 Bash, Docker Compose v2, `jq`, Python 3, `iproute2`의 `ss`, OpenSSL을 준비한다. 준비 환경에는 Java 21도 필요하다. 복구 환경에서는 `DOCKER_HOST`, `DOCKER_CONTEXT`를 비우고 현재 컨텍스트가 해당 환경의 로컬 Unix 소켓을 바라보게 한다.

첫 환경에서는 실행마다 새 입력 디렉터리를 지정한다. 준비 명령이 끝나면 입력 디렉터리 전체를 두 번째 환경으로 복사하고, 그 경로를 복구 명령에 전달한다. 두 명령은 CI와 동일한 [검증 스크립트](../scripts/verify-staging-db-recovery.sh)를 실행한다.

```bash
# 준비용 Linux
env -u DOCKER_HOST -u DOCKER_CONTEXT \
  bash scripts/verify-staging-db-recovery.sh prepare "$PWD/build/staging-db-recovery/input"

# 복구용 Linux
env -u DOCKER_HOST -u DOCKER_CONTEXT \
  bash scripts/verify-staging-db-recovery.sh verify "$PWD/build/staging-db-recovery/input"
```

각 실행은 출력한 프로젝트 이름과 기본 `build/staging-db-recovery/logs/` 아래의 로그 경로로 식별한다. `result.log`에서 사례별 종료 코드·통과 여부와 보존한 검증 볼륨을 확인한다. 실패한 사례의 `restore.log`, `volume-create.jsonl`, `reconcile.json`은 해당 사례의 디렉터리에 생성 단계까지 남는다. 볼륨 이벤트는 각 사례의 실행 구간을 기준으로 수집한다.

## V8 강화·옵션 복원 대사

[#158](https://github.com/JM-Na/rpg-auction/issues/158)에서 복원 합격 기준에 현재 아이템 사양과 등록 당시 사양의 보존을 추가했다. 기준 커밋 `a9f98a2`에서 정상 덤프를 복원하면 기준 경매의 `+4·공격력 10`이 남았다. 복원본의 값만 `+7·공격력 20`으로 바꿔도 기존 대사 결과는 원본과 같았다. [대사 SQL](../scripts/staging-db-reconcile.sql) · [#139의 스냅샷 설계](auction-item-spec-design.md#경매에-표시할-값)

### 보고서 형식과 버전 호환

| 선택지 | 트레이드오프 |
| --- | --- |
| 기존 보고서에 버전과 두 사양 목록 추가 | 기존 완료 묶음의 파일명과 체크섬 절차를 재사용한다. DB 스키마에 따라 보고서 형식을 명시적으로 구분해야 한다. |
| V8 전용 사양 보고서 추가 | 기존 보고서의 구조가 단순하게 유지된다. 보고서 하나를 더 묶고 복사·체크섬·아티팩트 규칙을 모두 바꿔야 한다. |
| 사양별 개수와 해시 저장 | 보고서가 작아진다. 어느 ID의 단계나 옵션이 달라졌는지 확인하려면 별도 자료가 필요하다. |

**기존 보고서를 버전 확장한다.** 완료 묶음은 `archive.dump`, `gold-and-items.json`, `SHA256SUMS`로 구성한다. V7 보고서는 버전 필드가 없는 기존 JSON을 그대로 출력하고 기존 완료 묶음을 수정 없이 복원한다. V8은 기존 `gold`, `wallets`, `held_items`, `mismatches`에 `report_version: 2`, `item_specs`, `auction_item_specs`를 추가한다. 두 배열이 비어 있어도 키와 버전은 기록한다. [백업과 체크섬 구현](../scripts/staging-db-backup.sh)

| 백업 보고서 | 앱 기동 전 복원 스키마 | 판정 |
| --- | --- | --- |
| 버전 없는 기존 형식 | V7 | 기존 Gold·아이템 불변식과 기존 보고서 비교를 통과하면 성공 |
| 버전 2와 필수 배열 두 개 | V8 | 기존 불변식과 두 사양 목록을 모두 비교해 일치할 때 성공 |
| 버전 없는 기존 형식 | V8 | 사양 기준 누락으로 대사에서 중단. 복구 볼륨과 원본 묶음은 보존 |
| 버전 2 | V7 | 보고서와 복원 스키마 불일치로 대사에서 중단 |
| 알 수 없는 버전 또는 필수 필드·형식 오류 | 복원 전 판정 | 보고서 사전 검사에서 중단해 대상 볼륨을 만들지 않음 |

백업과 복원 대사는 실제 DB에서 Flyway 이력과 필요한 열·테이블을 확인해 형식을 정한다. V7은 성공한 V7 이력과 V8 전용 열·테이블의 부재를 확인하고, V8은 성공한 V8 이력과 전용 열·테이블을 확인한다. 이력과 스키마가 어긋나면 실패한다. 입력 보고서로 복원본의 비교 범위를 낮출 수 없도록 양쪽 형식을 대조한다. V7 완료 묶음은 Spring 기동 및 V8 적용 전에 대사한다. 검증이 끝난 뒤 필요한 마이그레이션은 릴리스 절차에서 진행한다.

형식 확장 전에 버전 없이 만들어진 V8 백업이 있는지 확인한다. 원본에서 백업할 수 있으면 새 형식으로 완료 묶음을 다시 만든다. 원본이 중단됐다면 복원된 볼륨을 진단용으로 보존하고, 신뢰할 수 있는 사양 기준을 확보한 후에 운영 전환을 판단한다.

### 대사 대상과 실행 순서

| 보고서 키 | 조회 기준 | 행에 기록할 값 |
| --- | --- | --- |
| `item_specs` | 전체 `item_instances`와 해당 `item_instance_options` | `item_id`, 현재 `enhancement_level`, 옵션의 `code`와 `value` |
| `auction_item_specs` | 모든 단계의 `auctions`와 해당 `auction_item_options` | `auction_id`, 등록 대상 `item_id`, 등록 당시 `item_enhancement_level`, 옵션의 `code`와 `value` |

- 각 목록은 백업과 복원본의 같은 ID끼리 비교한다. 낙찰 후 강화·옵션이 바뀐 아이템은 현재 사양과 앞선 경매의 사양이 서로 달라도 정상이다. `OPEN` 보관, 낙찰·유찰, 취소를 모두 포함하고 경매에 등록된 적 없는 아이템도 대사한다.
- 행은 DB의 숫자 ID 오름차순으로 정렬하고 새 필드의 BIGINT ID는 JSON 문자열로 내보낸다. 옵션은 코드의 `C` 정렬 순서로 출력한다. 강화 0을 기록하고 옵션 행이 없으면 `[]`를 기록한다. 옵션 값은 DB의 원래 정수 단위를 쓴다. 이 규칙으로 실제 값이나 행이 바뀔 때만 동일 형식의 결과가 달라지게 한다. [V8 마이그레이션](../src/main/resources/db/migration/V8__add_auction_item_specs.sql)
- `backup`은 보고서와 `pg_dump`에 같은 내보낸 PostgreSQL 스냅샷을 사용한다. 공통 Gold·보관 대사와 V8 사양 조회도 같은 읽기 전용 `REPEATABLE READ` 안에서 수행한다. V7 분기에서는 V8 전용 열이나 테이블을 참조하는 SQL을 실행하지 않는다.
- `restore`와 `restore-offline`은 호스트의 `jq`로 보고서 버전과 필수 구조를 확인한 뒤 새 볼륨에 복원한다. 앱 기동 전에 같은 SQL로 생성한 보고서를 비교한다. Gold·소유권 검사 실패와 별도로 현재 아이템 사양 불일치, 경매 스냅샷 불일치, 보고서와 스키마 버전 불일치를 식별한다. 불일치 시 0이 아닌 코드로 종료하고 결과 보고서와 실패 단계, 검증 볼륨을 보존한다. [공통 복원 경로](../scripts/staging-db-backup.sh)

### 복구 CI 검증 기준

기존 준비 러너와 독립된 복구 러너를 사용한다. 준비 러너에는 V7과 V8 원본을 별도 프로젝트로 두고, 원본 종료 후 두 완료 백업과 기대값·체크섬을 전달한다. 복구 러너에서는 두 원본 프로젝트의 컨테이너·네트워크·볼륨 부재와 기존 동일 엔진 차단을 확인한다. 사례별로 새 이름과 빈 볼륨을 사용한다. [현재 CI 흐름](#원본과-복구-환경)

| 사례 | 입력과 검증 기준 |
| --- | --- |
| V7 완료 백업 정상 복원 | V8 이전 SHA [`15b28d9`](https://github.com/JM-Na/rpg-auction/commit/15b28d97b23b5f113a03ff548ff076d152b615d3)의 별도 작업 트리에서 V1~V7을 적용한 앱과 당시 백업 명령으로 묶음을 만든다. 복구 러너의 현재 `restore-offline`으로 원본 묶음을 그대로 복원한다. 종료 코드 0, 새 볼륨, 앱 기동 전 V1~V7 이력, Gold·거래·소유권과 기존 보고서 일치를 확인한다. |
| V8 완료 백업 정상 복원 | 사양이 있는 `OPEN` 경매, 낙찰 뒤 현재 `+7·치명타 확률 250bp`로 바뀐 아이템과 해당 경매의 당시 `+4·공격력 10`, `+0·옵션 없음`을 준비한다. 종료 코드 0과 V1~V8 이력, 기존 Gold·거래·소유권을 확인한다. 보고서 비교에 더해 독립 SQL 조회에서 두 사양 목록을 시드의 명시적 기대값과 비교한다. |
| 현재 아이템 사양 불일치 | V8 복제본의 현재 강화 단계, 옵션 수치, 옵션 행 누락을 각각 한 건씩 바꾼다. 복원 후 기존 Gold·소유권과 경매 스냅샷 비교는 일치하고 현재 아이템 사양 비교에서 실패해야 한다. |
| 경매 스냅샷 불일치 | V8 복제본의 등록 당시 강화 단계, 옵션 수치, 옵션 행 누락을 각각 한 건씩 바꾼다. 복원 후 기존 Gold·소유권과 현재 아이템 사양 비교는 일치하고 경매 스냅샷 비교에서 실패해야 한다. |
| 보고서 형식과 스키마 불일치 | V8 덤프와 버전 없는 기존 형식 보고서로 복원을 시도하면 사양 기준 누락으로 중단한다. 알 수 없는 버전, 필수 배열 누락, 아이템 행의 강화 단계 누락, 경매 옵션 수치의 잘못된 타입, ID·옵션 코드 끝에 붙은 줄바꿈은 볼륨 생성 전에 차단한다. |

사양 불일치 입력은 제약조건을 만족하는 값만 바꾼 V8 복제본에서 덤프한다. 그 덤프와 정상 백업의 원래 보고서를 복사본에 묶고 체크섬을 다시 생성한다. 체크섬·아카이브 전체 읽기·덤프 복원이 성공하고, 기존 `mismatches`의 값이 정상이며, 각 사례가 의도한 사양 비교 단계에서 실패했는지 확인한다. 실패 시 앱과 웹의 기동 이력이 없고 원본 입력 세 파일의 해시가 같아야 한다. Gold·소유권 실패, 손상 아카이브의 볼륨 생성 전 차단, 기존 보고서 불일치 등 앞 절의 회귀 기준도 계속 적용한다.

실행 진입점은 기존 `prepare <입력 디렉터리 절대 경로>`, `verify <입력 디렉터리 절대 경로>`를 사용한다. 준비 단계는 Git과 `tar`로 V7 코드의 임시 작업 트리를 만들고, 고정 V7 기준 SHA와 V8 후보 SHA, 두 원본 프로젝트 식별자, 기대값을 실행 기록에 남긴다. 로컬 재현도 동일한 두 명령과 독립 Linux 엔진을 사용한다. 얕은 클론에서 준비할 때는 V7 기준 커밋의 이력을 먼저 가져온다. [회귀 검증 스크립트](../scripts/verify-staging-db-recovery.sh) · [로컬 재현 명령](#로컬-재현)

## PostgreSQL 클라이언트 의존성 확인

Spring Boot 4.1.2 BOM이 선택한 R2DBC PostgreSQL `1.1.3.RELEASE`는 배포된 POM에서 SCRAM 3.2를 선언한다. 확인 당시 최신 드라이버 릴리스가 이 버전이어서 `scram-client`와 `scram-common`에 런타임 제약을 걸어 둘 다 3.4로 올렸다. 공급사 권고의 최소 수정 버전은 3.3이며, 3.4에는 후속 호환성 수정도 포함된다. BOM이 선택하는 드라이버가 수정 버전의 두 모듈을 가져오면 제약 제거 후 다시 검증한다. [드라이버 POM](https://repo.maven.apache.org/maven2/org/postgresql/r2dbc-postgresql/1.1.3.RELEASE/r2dbc-postgresql-1.1.3.RELEASE.pom) · [OnGres 권고](https://github.com/ongres/scram/security/advisories/GHSA-p9jg-fcr6-3mhf) · [SCRAM 변경 이력](https://github.com/ongres/scram/blob/main/CHANGELOG.md)

Windows에서 아래 명령으로 런타임 선택 버전을 확인한다. Linux에서는 `bash ./gradlew`를 사용한다. `version`에는 출력에서 선택된 버전을 넣어 두 Maven 모듈을 각각 조회한다. 이 변경에서는 OSV가 3.2의 두 모듈에 `GHSA-p9jg-fcr6-3mhf`를 반환했고, 3.4 조회에서는 해당 권고를 반환하지 않았다. [OSV 권고](https://osv.dev/vulnerability/GHSA-p9jg-fcr6-3mhf) · [이슈 #119](https://github.com/JM-Na/rpg-auction/issues/119)

```powershell
.\gradlew.bat --no-daemon dependencyInsight --configuration runtimeClasspath --dependency com.ongres.scram
$version = '3.4'
foreach ($artifact in @('scram-client', 'scram-common')) {
    $body = @{ version = $version; package = @{ ecosystem = 'Maven'; name = "com.ongres.scram:$artifact" } }
    Invoke-RestMethod -Uri 'https://api.osv.dev/v1/query' -Method Post -ContentType 'application/json' `
      -Body ($body | ConvertTo-Json -Depth 3) | ConvertTo-Json -Depth 8
}
```

`.\gradlew.bat --no-daemon build`에서 SCRAM으로 설정한 PostgreSQL 17에 R2DBC로 연결하고, Flyway가 같은 DB에 마이그레이션을 적용하는지 확인한다. Spring Boot JAR의 `BOOT-INF/lib`에 두 모듈의 3.4 JAR이 포함됐는지 확인한 뒤 `npm --prefix frontend run test:smoke`로 그 JAR을 실제 PostgreSQL과 연결해 검증한다.

현재 스테이징의 HTTPS는 브라우저와 Nginx 사이에 적용된다. Spring과 PostgreSQL은 내부 네트워크를 사용하며, Compose의 R2DBC·Flyway URL에는 DB TLS나 필수 채널 바인딩 설정이 없다. 이 권고의 직접 적용 범위는 엄격한 채널 바인딩을 요구하는 연결이며, 이번 갱신은 스테이징의 의존성 버전에 적용한다. [스테이징 Compose](../deploy/staging/compose.yaml) · [OnGres 적용 범위](https://github.com/ongres/scram/security/advisories/GHSA-p9jg-fcr6-3mhf)
