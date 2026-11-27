#!/usr/bin/env bash
set -euo pipefail
umask 077

script_dir=$(CDPATH='' cd -- "$(dirname -- "$0")" && pwd)
compose_file="$script_dir/../deploy/staging/compose.yaml"
database=rpg_auction_staging
report_name=gold-and-items.json
draft=''
snapshot_input=''
snapshot_pid=''
restore_started=''
restore_lock=''

fail() {
  printf '%s\n' "$1" >&2
  exit 1
}

compose() {
  local project=$1
  shift
  docker compose --env-file "$RPG_STAGING_DB_ENV_FILE" -f "$compose_file" -p "$project" "$@"
}

require_project() {
  [[ $1 =~ ^[a-z0-9][a-z0-9_-]*$ ]] || fail "잘못된 Compose 프로젝트 이름입니다. $1"
}

volume_name() {
  docker inspect --format '{{range .Mounts}}{{if eq .Destination "/var/lib/postgresql/data"}}{{.Name}}{{end}}{{end}}' "$1"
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
  if [[ $status -ne 0 && -n $restore_started ]]; then
    compose "$restore_started" down --timeout 10 >&2 ||
      printf '복원 프로젝트를 종료하지 못했습니다. %s\n' "$restore_started" >&2
  fi
  if [[ -n $restore_lock ]]; then
    docker rm "$restore_lock" >&2 || printf '복원 잠금을 해제하지 못했습니다. %s\n' "$restore_lock" >&2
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

verify_backup() {
  local project=$1 bundle=$2
  [[ ${bundle##*/} == backup-* ]] || fail '완료된 backup-* 디렉터리를 지정하세요.'
  [[ -s $bundle/archive.dump && -s $bundle/$report_name && -s $bundle/SHA256SUMS ]] ||
    fail '백업 아카이브·보고서·체크섬이 필요합니다.'
  (cd -- "$bundle" && sha256sum -- archive.dump "$report_name" | cmp -s -- SHA256SUMS -) ||
    fail '백업 체크섬이 일치하지 않습니다.'
  read_archive "$project" "$bundle/archive.dump" ||
    fail '백업 아카이브를 끝까지 읽지 못했습니다.'
}

restore() {
  local source=$1 target=$2 bundle=${3%/}
  local source_db source_volume source_image target_db target_volume resource output
  [[ $source != "$target" ]] || fail '원본과 다른 복원 프로젝트를 지정하세요.'
  verify_backup "$source" "$bundle"

  source_db=$(compose "$source" ps -q db)
  [[ -n $source_db ]] || fail '원본 DB 컨테이너를 확인할 수 없습니다.'
  source_volume=$(volume_name "$source_db")
  [[ -n $source_volume && $source_volume != "${target}_staging-db" ]] ||
    fail '원본과 복원 DB의 볼륨을 구분할 수 없습니다.'
  source_image=$(docker inspect --format '{{.Image}}' "$source_db")
  # Docker 엔진이 이름의 고유성을 보장한다. 잠금 컨테이너는 시작하지 않고 DB 볼륨도 만들지 않는다.
  restore_lock=$(docker create --name "rpg-auction-restore-lock-$target" --network none \
    --tmpfs=/var/lib/postgresql/data --entrypoint=/bin/true "$source_image") ||
    fail "복원 프로젝트 잠금을 확보할 수 없습니다. $target"

  resource=$(docker ps -aq --filter "label=com.docker.compose.project=$target")
  [[ -z $resource ]] || fail '복원 프로젝트에 기존 컨테이너가 있습니다.'
  resource=$(docker network ls -q --filter "label=com.docker.compose.project=$target")
  [[ -z $resource ]] || fail '복원 프로젝트에 기존 네트워크가 있습니다.'
  resource=$(docker volume ls -q --filter "name=^${target}_staging-db$")
  [[ -z $resource ]] || fail '복원 프로젝트에 기존 DB 볼륨이 있습니다.'

  restore_started=$target
  # DB를 시작하기 전에 대상 컨테이너의 실제 마운트를 확인한다.
  compose "$target" create db
  target_db=$(compose "$target" ps --all --quiet db)
  [[ -n $target_db && $target_db != "$source_db" ]] || fail '원본과 다른 복원 DB가 필요합니다.'
  target_volume=$(volume_name "$target_db")
  [[ $target_volume == "${target}_staging-db" && $target_volume != "$source_volume" ]] ||
    fail '복원 DB가 대상 프로젝트의 볼륨을 사용하지 않습니다.'
  compose "$target" up -d --wait --no-recreate db
  resource=$(compose "$target" exec -T db psql -XAtq -v ON_ERROR_STOP=1 \
    -U "$database" -d "$database" -c "SELECT count(*) FROM pg_tables WHERE schemaname = 'public'")
  [[ $resource == 0 ]] || fail '복원 대상 DB의 public 스키마가 비어 있지 않습니다.'

  compose "$target" exec -T db pg_restore --exit-on-error --single-transaction \
    -U "$database" -d "$database" < "$bundle/archive.dump"
  output=$(mktemp -- "${TMPDIR:-/tmp}/rpg-auction-reconciliation.XXXXXXXX")
  printf '복원 대사 보고서 %s\n' "$output" >&2
  reconcile "$target" > "$output"
  cmp -s -- "$bundle/$report_name" "$output" || fail '백업과 복원 DB의 Gold·아이템 대사 결과가 다릅니다.'
  printf '복원 대사 통과 %s\n' "$target"
  restore_started=''
}

if [[ $# -lt 2 ]]; then
  fail '사용법 staging-db-backup.sh backup <원본 프로젝트> <백업 상위 경로> | restore <원본 프로젝트> <새 복원 프로젝트> <백업> | reconcile <프로젝트>'
fi
: "${RPG_STAGING_DB_ENV_FILE:?스테이징 db.env 경로를 지정하세요}"
require_project "$2"
case $1:$# in
  backup:3) backup "$2" "$3" ;;
  restore:4) require_project "$3"; restore "$2" "$3" "$4" ;;
  reconcile:2) reconcile "$2" ;;
  *) fail 'backup, restore 또는 reconcile의 인자를 확인하세요.' ;;
esac
