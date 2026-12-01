#!/usr/bin/env bash
set -euo pipefail
umask 077

script_dir=$(CDPATH='' cd -- "$(dirname -- "$0")" && pwd)
compose_file="$script_dir/../deploy/staging/compose.yaml"
recovery_compose_file="$script_dir/../deploy/staging/compose.recovery.yaml"
database=rpg_auction_staging
report_name=gold-and-items.json
draft=''
recovery_input=''
docker_context=''
snapshot_input=''
snapshot_pid=''
restore_started=''
restore_lock=''

fail() {
  printf '%s\n' "$1" >&2
  exit 1
}

docker_cli() {
  if [[ -n $docker_context ]]; then
    docker --context "$docker_context" "$@"
  else
    docker "$@"
  fi
}

compose() {
  local project=$1
  shift
  local files=(-f "$compose_file")
  if [[ -n $docker_context ]]; then
    files+=(-f "$recovery_compose_file")
  fi
  docker_cli compose --env-file "$RPG_STAGING_DB_ENV_FILE" "${files[@]}" -p "$project" "$@"
}

require_project() {
  [[ $1 =~ ^[a-z0-9][a-z0-9_-]*$ ]] || fail "잘못된 Compose 프로젝트 이름입니다. $1"
}

volume_name() {
  docker_cli inspect --format '{{range .Mounts}}{{if eq .Destination "/var/lib/postgresql/data"}}{{.Name}}{{end}}{{end}}' "$1"
}

reconcile() {
  local project=$1
  shift
  compose "$project" exec -T db psql -XAtq -v ON_ERROR_STOP=1 -U "$database" -d "$database" "$@" \
    < "$script_dir/staging-db-reconcile.sql"
}

close_snapshot() {
  if [[ -n $snapshot_input ]]; then
    # 입력을 닫으면 psql이 종료되고 내보낸 읽기 트랜잭션도 끝난다.
    exec {snapshot_input}>&-
    snapshot_input=''
  fi
  if [[ -n $snapshot_pid ]]; then
    wait "$snapshot_pid" || true
    snapshot_pid=''
  fi
}

cleanup() {
  local status=$?
  close_snapshot
  if [[ -n $draft ]]; then
    rm -f -- "$draft/archive.dump" "$draft/$report_name" "$draft/SHA256SUMS" || true
    rmdir -- "$draft" || true
  fi
  if [[ -n $recovery_input ]]; then
    rm -f -- "$recovery_input/archive.dump" "$recovery_input/$report_name" "$recovery_input/SHA256SUMS" || true
    rmdir -- "$recovery_input" || true
  fi
  if [[ $status -ne 0 && -n $restore_started ]]; then
    compose "$restore_started" down --timeout 10 >&2 ||
      printf '복원 프로젝트를 종료하지 못했습니다. %s\n' "$restore_started" >&2
  fi
  if [[ -n $restore_lock ]]; then
    docker_cli rm "$restore_lock" >&2 || printf '복원 잠금을 해제하지 못했습니다. %s\n' "$restore_lock" >&2
  fi
}

trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

read_archive() {
  compose "$1" exec -T db pg_restore --exit-on-error --file=/dev/null < "$2"
}

backup() {
  local project=$1 parent=$2 snapshot snapshot_output destination
  mkdir -p -- "$parent"
  parent=$(cd -- "$parent" && pwd -P)
  draft=$(mktemp -d -- "$parent/.partial.XXXXXXXX")
  destination="$parent/backup-${draft##*.}"

  coproc SNAPSHOT_SESSION {
    compose "$project" exec -T db psql -XAtq -v ON_ERROR_STOP=1 -U "$database" -d "$database"
  }
  snapshot_pid=$SNAPSHOT_SESSION_PID
  snapshot_input=${SNAPSHOT_SESSION[1]}
  snapshot_output=${SNAPSHOT_SESSION[0]}
  printf '%s\n' 'BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;' 'SELECT pg_export_snapshot();' >&"$snapshot_input"
  IFS= read -r -t 20 -u "$snapshot_output" snapshot || fail '원본 DB 스냅샷을 받지 못했습니다.'
  [[ $snapshot =~ ^[[:xdigit:]]+-[[:xdigit:]]+-[[:digit:]]+$ ]] || fail '원본 DB 스냅샷 ID가 올바르지 않습니다.'

  if ! reconcile "$project" --set="snapshot=$snapshot" > "$draft/$report_name"; then
    cat -- "$draft/$report_name" >&2
    fail '백업 스냅샷의 Gold·아이템 대사가 실패했습니다.'
  fi
  compose "$project" exec -T db pg_dump --format=custom --snapshot="$snapshot" \
    -U "$database" -d "$database" > "$draft/archive.dump"
  close_snapshot
  [[ -s $draft/archive.dump ]] || fail '백업 아카이브가 비어 있습니다.'
  read_archive "$project" "$draft/archive.dump"
  (cd -- "$draft" && sha256sum -- archive.dump "$report_name" > SHA256SUMS)
  mv -T -n -- "$draft" "$destination"
  [[ ! -d $draft ]] || fail '완료 백업 경로가 이미 존재합니다.'
  draft=''
  printf '%s\n' "$destination"
}

require_complete_bundle() {
  local bundle=$1 file
  [[ ${bundle##*/} == backup-* ]] || fail '완료된 backup-* 디렉터리를 지정하세요.'
  for file in archive.dump "$report_name" SHA256SUMS; do
    [[ -s $bundle/$file ]] || fail '백업 아카이브·보고서·체크섬이 필요합니다.'
  done
}

verify_checksum() {
  local bundle=$1
  (cd -- "$bundle" && sha256sum -- archive.dump "$report_name" | cmp -s -- SHA256SUMS -) ||
    fail '백업 체크섬이 일치하지 않습니다.'
}

validate_report() {
  # 사양 행의 필수 값까지 확인한 뒤 볼륨을 만든다. 빈 옵션 배열은 정상이다.
  jq -es '
    def integer_between($min; $max): type == "number" and floor == . and . >= $min and . <= $max;
    def bigint_magnitude($max): length < 19 or (length == 19 and . <= $max);
    def id_text: type == "string" and test("\\A(0|-?[1-9][0-9]*)\\z") and
      (if startswith("-") then .[1:] | bigint_magnitude("9223372036854775808")
       else bigint_magnitude("9223372036854775807") end);
    def options: type == "array" and all(.[];
      type == "object" and (.code | type == "string" and test("\\A[A-Z][A-Z0-9_]{0,31}\\z")) and
      (.value | integer_between(1; 10000)));
    length == 1 and (.[0] | type == "object" and (.gold | type == "object") and
    (.wallets | type == "array") and (.held_items | type == "array") and (.mismatches | type == "object") and
    (if has("report_version") then
       .report_version == 2 and
       (.item_specs | type == "array" and all(.[];
         type == "object" and (.item_id | id_text) and (.enhancement_level | integer_between(0; 15)) and
         (.options | options))) and
       (.auction_item_specs | type == "array" and all(.[];
         type == "object" and (.auction_id | id_text) and (.item_id | id_text) and
         (.item_enhancement_level | integer_between(0; 15)) and (.options | options)))
     else
       ((has("item_specs") or has("auction_item_specs")) | not)
     end))' "$1" >/dev/null || fail '백업 대사 보고서 형식이 올바르지 않습니다.'
}

compare_reports() {
  local expected=$1 restored=$2 expected_version restored_version differences
  cmp -s -- "$expected" "$restored" && return
  expected_version=$(jq -er 'if has("report_version") then 2 else 1 end' "$expected")
  restored_version=$(jq -er '.report_version // 1' "$restored")
  if [[ $expected_version != "$restored_version" ]]; then
    if [[ $restored_version == 2 ]]; then
      fail 'V8 사양 대사 기준이 없는 기존 형식의 백업입니다.'
    fi
    fail '백업 보고서 형식과 복원 스키마가 일치하지 않습니다.'
  fi
  if [[ $restored_version == 2 ]]; then
    differences=$(jq -er --slurpfile restored "$restored" '
      [if .item_specs != $restored[0].item_specs then "현재 아이템 사양 대사 불일치" else empty end,
       if .auction_item_specs != $restored[0].auction_item_specs then "경매 등록 스냅샷 대사 불일치" else empty end]
      | join("\n")' "$expected")
    [[ -z $differences ]] || fail "$differences"
  fi
  fail '백업과 복원 DB의 Gold·아이템 대사 결과가 다릅니다.'
}

restore() {
  local source=$1 target=$2 bundle=${3%/}
  local source_db source_volume source_image
  [[ $source != "$target" ]] || fail '원본과 다른 복원 프로젝트를 지정하세요.'
  command -v jq >/dev/null || fail '복원에는 jq가 필요합니다.'
  require_complete_bundle "$bundle"
  verify_checksum "$bundle"
  validate_report "$bundle/$report_name"
  read_archive "$source" "$bundle/archive.dump" || fail '백업 아카이브를 끝까지 읽지 못했습니다.'

  source_db=$(compose "$source" ps -q db)
  [[ -n $source_db ]] || fail '원본 DB 컨테이너를 확인할 수 없습니다.'
  source_volume=$(volume_name "$source_db")
  [[ -n $source_volume && $source_volume != "${target}_staging-db" ]] ||
    fail '원본과 복원 DB의 볼륨을 구분할 수 없습니다.'
  source_image=$(docker_cli inspect --format '{{.Image}}' "$source_db")
  restore_target "$target" "$bundle" "$source_image" "$source_db" "$source_volume"
}

restore_target() {
  local target=$1 bundle=$2 image=$3 source_db=$4 source_volume=$5 https_port=${6:-}
  local target_db target_volume target_image resource output
  # Docker 엔진이 이름의 고유성을 보장한다. 잠금 컨테이너는 시작하지 않고 DB 볼륨도 만들지 않는다.
  restore_lock=$(docker_cli create --name "rpg-auction-restore-lock-$target" --network none \
    --tmpfs=/var/lib/postgresql/data --entrypoint=/bin/true "$image") ||
    fail "복원 프로젝트 잠금을 확보할 수 없습니다. $target"

  resource=$(docker_cli ps -aq --filter "label=com.docker.compose.project=$target")
  [[ -z $resource ]] || fail '복원 프로젝트에 기존 컨테이너가 있습니다.'
  resource=$(docker_cli network ls -q --filter "label=com.docker.compose.project=$target")
  [[ -z $resource ]] || fail '복원 프로젝트에 기존 네트워크가 있습니다.'
  if [[ -n $docker_context ]]; then
    # 다른 도구가 같은 이름으로 만든 리소스에는 Compose 프로젝트 레이블이 없을 수 있다.
    resource=$(docker_cli ps -aq --filter "name=^/${target}-(app|db|web)-[0-9]+$")
    [[ -z $resource ]] || fail '복구 프로젝트의 컨테이너 이름을 이미 사용하고 있습니다.'
    resource=$(docker_cli network ls -q --filter "name=^${target}_(data|edge)$")
    [[ -z $resource ]] || fail '복구 프로젝트의 네트워크 이름을 이미 사용하고 있습니다.'
  fi
  resource=$(docker_cli volume ls -q --filter "name=^${target}_staging-db$")
  [[ -z $resource ]] || fail '복원 프로젝트에 기존 DB 볼륨이 있습니다.'

  # 아카이브를 확인하는 동안 포트가 점유될 수 있으므로 DB 생성 직전에 한 번 더 검사한다.
  if [[ -n $https_port ]]; then
    check_recovery_port "$https_port" || return 1
  fi
  restore_started=$target
  # DB를 시작하기 전에 대상 컨테이너의 실제 마운트를 확인한다.
  compose "$target" create db
  target_db=$(compose "$target" ps --all --quiet db)
  [[ -n $target_db && $target_db != "$source_db" ]] || fail '원본과 다른 복원 DB가 필요합니다.'
  target_volume=$(volume_name "$target_db")
  [[ $target_volume == "${target}_staging-db" && $target_volume != "$source_volume" ]] ||
    fail '복원 DB가 대상 프로젝트의 볼륨을 사용하지 않습니다.'
  if [[ -n $docker_context ]]; then
    target_image=$(docker_cli inspect --format '{{.Image}}' "$target_db")
    [[ $target_image == "$(docker_cli image inspect --format '{{.Id}}' "$image")" ]] ||
      fail '복구 DB가 검증에 사용한 PostgreSQL 이미지와 일치하지 않습니다.'
  fi
  compose "$target" up -d --wait --no-recreate db
  resource=$(compose "$target" exec -T db psql -XAtq -v ON_ERROR_STOP=1 \
    -U "$database" -d "$database" -c "SELECT count(*) FROM pg_tables WHERE schemaname = 'public'")
  [[ $resource == 0 ]] || fail '복원 대상 DB의 public 스키마가 비어 있지 않습니다.'

  compose "$target" exec -T db pg_restore --exit-on-error --single-transaction \
    -U "$database" -d "$database" < "$bundle/archive.dump"
  output=$(mktemp -- "${TMPDIR:-/tmp}/rpg-auction-reconciliation.XXXXXXXX")
  printf '복원 대사 보고서 %s\n' "$output" >&2
  reconcile "$target" > "$output"
  compare_reports "$bundle/$report_name" "$output"
  printf '복원 대사 통과 %s\n' "$target"
  restore_started=''
}

require_local_linux_engine() {
  local endpoint
  [[ $(uname -s) == Linux && ! ${DOCKER_HOST+x} && ! ${DOCKER_CONTEXT+x} ]] ||
    fail '원본 중단 복구는 Docker 접속 환경 변수를 비운 Linux 로컬 엔진에서 실행하세요.'
  docker_context=$(docker context show) || fail '복구 Docker 컨텍스트를 확인하지 못했습니다.'
  [[ -n $docker_context ]] || fail '복구 Docker 컨텍스트가 비어 있습니다.'
  endpoint=$(docker context inspect --format '{{.Endpoints.docker.Host}}' "$docker_context") ||
    fail '복구 Docker 엔진의 접속 경로를 확인하지 못했습니다.'
  [[ $endpoint == unix:///* && -S ${endpoint#unix://} && $(docker_cli version --format '{{.Server.Os}}') == linux ]] ||
    fail '원본 중단 복구에는 로컬 Unix 소켓의 Linux Docker 엔진이 필요합니다.'
}

check_recovery_port() {
  # Nginx가 사용할 주소에 바인딩해 LISTEN 전 단계의 포트 점유도 감지한다.
  python3 -I - "$1" <<'PY'
import errno
import socket
import subprocess
import sys

def tcp_sockets(port, *flags, sources):
    source_filter = " or ".join(f"src {source}" for source in sources)
    result = subprocess.run(
        ["ss", "-Htn", *flags, f"sport = :{port} and ( {source_filter} )"],
        stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, check=True, timeout=2,
    )
    return result.stdout.splitlines()


def has_conflicting_binding(host, port):
    if tcp_sockets(port, "-4", "-B", sources=(f"{host}/32", "0.0.0.0/32")):
        return True
    # IPv6 와일드카드나 IPv4 매핑 주소는 IPv4를 함께 받는 소켓일 때만 충돌한다.
    dual_stack = tcp_sockets(
        port, "-6", "-B", "-e", "-O",
        sources=("::/128", f"::ffff:{host}/128", "::ffff:0.0.0.0/128"),
    )
    return any(b"v6only:1" not in row.split() for row in dual_stack)


def can_reuse_time_wait(address):
    host, port = address
    local_source = (f"{host}/32",)
    try:
        time_wait = tcp_sockets(port, "-4", "state", "time-wait", sources=local_source)
        if not time_wait and not tcp_sockets(port, "-6", "state", "time-wait", sources=(f"::ffff:{host}/128",)):
            return False
        # 커널이 비활성 바인딩을 실제로 보고하는지 확인한 뒤 빈 조회 결과를 신뢰한다.
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as witness:
            witness.bind((host, 0))
            if not tcp_sockets(witness.getsockname()[1], "-4", "-B", sources=local_source):
                return False
        if has_conflicting_binding(host, port):
            return False
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as probe:
            probe.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            probe.bind(address)
            probe.listen(1)
    except (OSError, subprocess.SubprocessError):
        return False
    return True


port = int(sys.argv[1])
address = ("127.0.0.1", port)
try:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as probe:
        probe.bind(address)
except OSError as error:
    if error.errno != errno.EADDRINUSE:
        sys.exit(f"복구 HTTPS 포트 사용 여부를 확인하지 못했습니다. {port} ({error.strerror})")
    if not can_reuse_time_wait(address):
        sys.exit(f"복구 HTTPS 포트가 이미 사용 중입니다. {port}")
PY
}

recovery_database_settings() {
  local target=$1 config image port
  # 실제 Compose 설정으로 DB 접속·볼륨·HTTPS 게시 범위를 확인하고 설정 원문은 출력하지 않는다.
  config=$(compose "$target" config --format json) || fail '복구 Compose 설정을 읽지 못했습니다.'
  jq -e --arg target "$target" --arg db "$database" '
    .name == $target and
    (.services.db.image | test("^postgres:17@sha256:[a-f0-9]{64}$")) and
    (.services.db.volumes | length == 1 and
      .[0].type == "volume" and .[0].source == "staging-db" and
      .[0].target == "/var/lib/postgresql/data") and
    (.volumes["staging-db"] | .name == ($target + "_staging-db") and .external != true) and
    (.networks.data | .name == ($target + "_data") and .internal == true and .external != true) and
    (.networks.edge | .name == ($target + "_edge") and .external != true) and
    (.services.db.networks | keys == ["data"]) and
    (.services.app.networks | keys == ["data", "edge"]) and
    (.services.web.networks | keys == ["edge"]) and
    ((.services.db.ports // []) | length == 0) and
    ((.services.app.ports // []) | length == 0) and
    (.services.app.environment |
      .R2DBC_URL == ("r2dbc:postgresql://db:5432/" + $db) and
      .FLYWAY_URL == ("jdbc:postgresql://db:5432/" + $db) and
      .AUCTION_SETTLEMENT_SCHEDULING_ENABLED == "false") and
    (.services.web.ports | length == 1 and
      .[0].host_ip == "127.0.0.1" and .[0].target == 443 and .[0].protocol == "tcp")
  ' >/dev/null <<< "$config" || fail '복구 Compose의 DB·볼륨·HTTPS 격리 설정이 올바르지 않습니다.'
  port=$(jq -r '.services.web.ports[0].published' <<< "$config")
  [[ $port =~ ^[1-9][0-9]{0,4}$ ]] && ((port <= 65535)) || fail '복구 HTTPS 포트가 올바르지 않습니다.'
  check_recovery_port "$port" || return 1
  image=$(jq -er '.services.db.image' <<< "$config") || return 1
  printf '%s %s\n' "$image" "$port"
}

read_recovery_archive() {
  local image=$1 archive=$2
  shift 2
  # VOLUME 선언을 tmpfs로 덮고, 클라이언트만 실행해 아카이브 검증에는 DB나 볼륨이 필요 없다.
  docker_cli run --rm -i --network none --tmpfs /var/lib/postgresql/data \
    --env LC_ALL=C --entrypoint pg_restore "$image" "$@" < "$archive"
}

restore_offline() {
  local target=$1 bundle=${2%/} settings image https_port header file
  local server_major='Dumped from database version: ([0-9]+)([.[:space:]]|$)'
  local dump_major='Dumped by pg_dump version: ([0-9]+)([.[:space:]]|$)'
  [[ $target =~ ^rpg-auction-recovery-[a-z0-9][a-z0-9_-]*$ ]] ||
    fail 'rpg-auction-recovery- 접두사의 새 복구 프로젝트를 지정하세요.'
  require_local_linux_engine
  command -v jq >/dev/null && command -v python3 >/dev/null || fail '원본 중단 복구에는 jq와 Python 3가 필요합니다.'
  require_complete_bundle "$bundle"
  for file in archive.dump "$report_name" SHA256SUMS; do
    [[ -f $bundle/$file && ! -L $bundle/$file ]] || fail '원본 중단 복구에는 백업 일반 파일이 필요합니다.'
  done
  [[ ${RPG_STAGING_RELEASE_DIR:-} == /* && ${RPG_STAGING_TLS_DIR:-} == /* &&
     -s $RPG_STAGING_RELEASE_DIR/app.jar && -s $RPG_STAGING_RELEASE_DIR/web/index.html &&
     -s $RPG_STAGING_TLS_DIR/cert.pem && -s $RPG_STAGING_TLS_DIR/key.pem ]] ||
    fail '복구 릴리스와 TLS 파일을 준비하세요.'
  settings=$(recovery_database_settings "$target")
  read -r image https_port <<< "$settings"

  # 같은 복사본을 검증하고 복원해 두 단계 사이의 백업 파일 교체가 반영되지 않게 한다.
  recovery_input=$(mktemp -d -- "${TMPDIR:-/tmp}/rpg-auction-recovery-input.XXXXXXXX")
  cp -- "$bundle/archive.dump" "$bundle/$report_name" "$bundle/SHA256SUMS" "$recovery_input/"
  verify_checksum "$recovery_input"
  validate_report "$recovery_input/$report_name"
  header=$(read_recovery_archive "$image" "$recovery_input/archive.dump" --list) ||
    fail '백업 아카이브 목차를 읽지 못했습니다.'
  [[ $header =~ $server_major && ${BASH_REMATCH[1]} == 17 &&
     $header =~ $dump_major && ${BASH_REMATCH[1]} == 17 ]] ||
    fail 'PostgreSQL 17에서 생성한 백업이 필요합니다.'
  read_recovery_archive "$image" "$recovery_input/archive.dump" --exit-on-error --file=/dev/null ||
    fail '백업 아카이브를 끝까지 읽지 못했습니다.'
  restore_target "$target" "$recovery_input" "$image" '' '' "$https_port"
}

if [[ $# -lt 2 ]]; then
  fail '사용법 staging-db-backup.sh backup <원본 프로젝트> <백업 상위 경로> | restore <원본 프로젝트> <새 복원 프로젝트> <백업> | restore-offline <새 복구 프로젝트> <백업> | reconcile <프로젝트>'
fi
: "${RPG_STAGING_DB_ENV_FILE:?스테이징 db.env 경로를 지정하세요}"
require_project "$2"
case $1:$# in
  backup:3) backup "$2" "$3" ;;
  restore:4) require_project "$3"; restore "$2" "$3" "$4" ;;
  restore-offline:3) restore_offline "$2" "$3" ;;
  reconcile:2) reconcile "$2" ;;
  *) fail 'backup, restore, restore-offline 또는 reconcile의 인자를 확인하세요.' ;;
esac
