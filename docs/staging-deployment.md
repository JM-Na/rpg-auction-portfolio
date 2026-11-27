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

백업이 성공하면 새 릴리스를 지정하고 전환한다.

```bash
export RPG_STAGING_RELEASE_DIR="$staging_dir/releases/<다음-릴리스-SHA>"
test -n "${backup:-}" &&
  (cd -- "$backup" && sha256sum --check SHA256SUMS) &&
  test -s "$RPG_STAGING_RELEASE_DIR/app.jar" &&
  test -s "$RPG_STAGING_RELEASE_DIR/web/index.html" &&
  staging config --quiet &&
  staging stop web &&
  staging up -d --wait app &&
  staging up -d --wait --no-deps --force-recreate web &&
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
