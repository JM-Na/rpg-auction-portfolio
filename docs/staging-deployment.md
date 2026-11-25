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

## 릴리스 전환과 복귀

전환 전에 현재 릴리스 경로를 기록하고 스테이징 DB를 별도 파일에 백업한다. 새 버전의 `app.jar`와 `web/index.html`을 준비하고, 이전 앱이 새 스키마에서도 동작하는지 확인한다.

```bash
backup=$(mktemp "$staging_dir/pre-release.XXXXXX.dump")
staging exec -T db pg_dump -U rpg_auction_staging -d rpg_auction_staging -Fc > "$backup"
```

백업이 성공하면 새 릴리스를 지정하고 전환한다.

```bash
export RPG_STAGING_RELEASE_DIR="$staging_dir/releases/<다음-릴리스-SHA>"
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
