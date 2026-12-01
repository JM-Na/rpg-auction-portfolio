#!/usr/bin/env bash
set -euo pipefail
umask 077

repo_dir=$(CDPATH='' cd -- "$(dirname -- "$0")/.." && pwd)
backup_script="$repo_dir/scripts/staging-db-backup.sh"
fixture_dir="$repo_dir/scripts/test-fixtures/staging-db-recovery"
database=rpg_auction_staging
report_name=gold-and-items.json
legacy_revision=15b28d97b23b5f113a03ff548ff076d152b615d3
recovery_cases=(good good-v7 checksum truncated gold item report
  item-level item-value item-option auction-level auction-value auction-option
  legacy-report format-version format-fields format-item-row format-auction-option format-id-lf format-option-code-lf)
boot_id_pattern='^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
active_projects=()
settings_dir=''
log_dir=''

fail() {
  local message="실패: $*"
  printf '%s\n' "$message" >&2
  if [[ -n $log_dir ]]; then
    printf '%s\n' "$message" >> "$log_dir/result.log"
  fi
  exit 1
}

log() {
  printf '%s\n' "$*" | tee -a "$log_dir/result.log"
}

docker_engine() {
  docker --context "$docker_context" "$@"
}

compose() {
  local project=$1
  shift
  docker_engine compose --env-file "$RPG_STAGING_DB_ENV_FILE" \
    -f "$repo_dir/deploy/staging/compose.yaml" -f "$repo_dir/deploy/staging/compose.recovery.yaml" \
    -p "$project" "$@"
}

psql_in() {
  local project=$1 db=$2
  shift 2
  compose "$project" exec -T db psql -XAtq -v ON_ERROR_STOP=1 -U "$database" -d "$db" "$@"
}

cleanup() {
  local status=$? project
  trap - EXIT
  # 검증에 사용한 컨테이너와 네트워크만 종료한다. DB 볼륨은 다음 진단을 위해 보존한다.
  for project in "${active_projects[@]}"; do
    if ! compose "$project" down --timeout 10; then
      log "정리 실패: $project"
      status=1
    fi
    if docker_engine volume inspect "${project}_staging-db" >/dev/null 2>&1; then
      log "보존된 볼륨: ${project}_staging-db"
    fi
  done
  if [[ -n $settings_dir ]]; then
    # 이 실행에서 만든 과거 코드의 임시 체크아웃만 정리한다.
    if [[ -d $settings_dir/v7 ]]; then
      rm -rf -- "$settings_dir/v7"
    fi
    rm -f -- "$settings_dir/db.env" "$settings_dir/cert.pem" "$settings_dir/key.pem" \
      "$settings_dir/web/index.html"
    rmdir -- "$settings_dir/web" "$settings_dir"
  fi
  exit "$status"
}

require_local_engine() {
  local command endpoint
  [[ $(uname -s) == Linux && ! ${DOCKER_HOST+x} && ! ${DOCKER_CONTEXT+x} ]] ||
    fail 'DOCKER_HOST와 DOCKER_CONTEXT를 해제한 Linux에서 실행하세요.'
  for command in docker git jq openssl python3 ss tar; do
    command -v "$command" >/dev/null || fail "필수 명령을 찾을 수 없습니다. $command"
  done
  docker_context=$(docker context show)
  endpoint=$(docker context inspect --format '{{.Endpoints.docker.Host}}' "$docker_context")
  [[ $endpoint == unix:///* && -S ${endpoint#unix://} &&
     $(docker_engine version --format '{{.Server.Os}}') == linux ]] ||
    fail '로컬 Unix 소켓의 Linux Docker 엔진이 필요합니다.'
  docker_engine compose version >/dev/null
  engine_id=$(docker_engine info --format '{{.ID}}')
  [[ -n $engine_id ]] || fail 'Docker 엔진 ID를 확인할 수 없습니다.'
  boot_id=$(< /proc/sys/kernel/random/boot_id) || fail 'Linux 부팅 ID를 읽을 수 없습니다.'
  [[ $boot_id =~ $boot_id_pattern ]] || fail 'Linux 부팅 ID의 형식이 올바르지 않습니다.'
}

configure_compose() {
  settings_dir=$(mktemp -d)
  mkdir -- "$settings_dir/web"
  printf '%s\n' '<!doctype html><title>DB recovery test</title>' > "$settings_dir/web/index.html"
  openssl req -x509 -newkey rsa:2048 -nodes -days 1 -sha256 -subj /CN=localhost \
    -keyout "$settings_dir/key.pem" -out "$settings_dir/cert.pem" 2>"$log_dir/tls-setup.log"
  printf 'RPG_STAGING_DB_PASSWORD=%s\n' "$(openssl rand -hex 24)" > "$settings_dir/db.env"
  # 호출자의 스테이징 자격 증명 대신 이 실행에서 만든 임시 파일을 사용한다.
  unset RPG_STAGING_DB_PASSWORD
  export RPG_STAGING_DB_ENV_FILE="$settings_dir/db.env" RPG_STAGING_TLS_DIR="$settings_dir"
  export RPG_STAGING_RELEASE_DIR="$input_dir"
  export RPG_STAGING_HTTPS_PORT
  RPG_STAGING_HTTPS_PORT=$(python3 -I - <<'PY'
import socket

with socket.socket() as probe:
    probe.bind(("127.0.0.1", 0))
    print(probe.getsockname()[1])
PY
  )
}

assert_no_project_services() {
  local project=$1 containers networks exact_containers exact_networks
  containers=$(docker_engine ps -aq --filter "label=com.docker.compose.project=$project")
  networks=$(docker_engine network ls -q --filter "label=com.docker.compose.project=$project")
  exact_containers=$(docker_engine ps -aq --filter "name=^/$project-(db|app|web)-[0-9]+$")
  exact_networks=$(docker_engine network ls -q --filter "name=^${project}_(data|edge)$")
  [[ -z $containers && -z $networks && -z $exact_containers && -z $exact_networks ]] ||
    fail "프로젝트 컨테이너 또는 네트워크가 남아 있습니다. $project"
}

assert_unused_project() {
  local project=$1 volumes
  assert_no_project_services "$project"
  volumes=$(docker_engine volume ls -q --filter "name=^${project}_staging-db$")
  [[ -z $volumes ]] || fail "프로젝트 DB 볼륨을 이미 사용하고 있습니다. $project"
}

compose_db_image() {
  local project=$1
  # 준비 작업에서도 기존 볼륨과 외부 DB에 연결하는 Compose 변경을 기동 전에 거절한다.
  compose "$project" config --format json | jq -er --arg project "$project" --arg db "$database" '
    select(.name == $project and
      (.volumes["staging-db"] | .name == ($project + "_staging-db") and .external != true) and
      (.networks.data | .name == ($project + "_data") and .internal == true and .external != true) and
      (.services.db.volumes | length == 1 and
        (.[0] | .type == "volume" and .source == "staging-db" and .target == "/var/lib/postgresql/data")) and
      (.services.db.networks | keys == ["data"]) and
      ((.services.db.ports // []) | length == 0) and
      ((.services.app.ports // []) | length == 0) and
      (.services.app.environment |
        .R2DBC_URL == ("r2dbc:postgresql://db:5432/" + $db) and
        .FLYWAY_URL == ("jdbc:postgresql://db:5432/" + $db) and
        .AUCTION_SETTLEMENT_SCHEDULING_ENABLED == "false")
    ) | .services.db.image | select(test("^postgres:17@sha256:[a-f0-9]{64}$"))
  ' || fail "검증용 Compose의 DB·볼륨·네트워크 격리를 확인하지 못했습니다. $project"
}

read_state() {
  local include_specs=false
  if [[ $2 == 8 ]]; then include_specs=true; fi
  psql_in "$1" "$database" --set="include_specs=$include_specs" < "$fixture_dir/state.sql" | jq -Se .
}

assert_seed_state() {
  jq -e --argjson version "$2" '
    .gold == 2000 and
    .wallets == [[101,1500,0],[102,200,300]] and
    .items == (if $version == 8 then [[201,101],[202,102],[203,101]] else [[201,101],[202,102]] end) and
    .auctions == ([[301,101,201,"OPEN",401,null],[302,101,202,"CLOSED",402,"2026-01-01T12:05:00+00:00"]] +
      (if $version == 8 then [[303,101,201,"CANCELLED",null,"2025-12-31T00:02:00+00:00"]] else [] end)) and
    .bids == [[401,301,102,300,"2026-01-02T00:10:00+00:00"],[402,302,102,500,"2026-01-01T00:10:00+00:00"]] and
    ([.flyway[].version] == [range(1; $version + 1) | tostring]) and
    all(.flyway[]; .success == true) and
    (if $version == 8 then
      .item_specs == [["201",4,[["ATTACK_POWER",10],["CRITICAL_RATE",250]]],
                      ["202",7,[["CRITICAL_RATE",250]]],["203",0,[]]] and
      .auction_specs == [["301","201",4,[["ATTACK_POWER",10],["CRITICAL_RATE",250]]],
                         ["302","202",4,[["ATTACK_POWER",10]]],["303","201",0,[]]]
     else ((has("item_specs") or has("auction_specs")) | not) end)
  ' "$1" >/dev/null || fail '시드의 거래·자산·사양·Flyway 이력이 기대값과 다릅니다.'
}

write_checksums() {
  (cd -- "$1" && sha256sum -- archive.dump "$report_name" > SHA256SUMS)
}

archive_probe() {
  local archive=$1
  shift
  docker_engine run --rm -i --network none --tmpfs /var/lib/postgresql/data \
    --env LC_ALL=C --entrypoint pg_restore "$db_image" "$@" < "$archive"
}

make_truncated_archive() {
  local original=$1 truncated=$2 size removed status
  size=$(stat -c '%s' -- "$original")
  # pg_dump 버전별 크기 차이가 있어, 목차와 본문의 판정이 갈리는 절단 위치를 찾는다.
  for removed in 1 32 128 512 2048 8192; do
    ((removed < size)) || continue
    head -c "$((size - removed))" -- "$original" > "$truncated"
    archive_probe "$truncated" --list >/dev/null 2>"$log_dir/archive-probe.log" || continue
    status=0
    archive_probe "$truncated" --exit-on-error --file=/dev/null \
      >/dev/null 2>"$log_dir/archive-probe.log" || status=$?
    if [[ $status == 1 ]] && grep -q '^pg_restore: error:' "$log_dir/archive-probe.log"; then
      return
    fi
  done
  fail '목차는 읽히고 본문 전체 읽기가 실패하는 덤프를 만들지 못했습니다.'
}

make_bad_data_archive() {
  local project=$1 name=$2 update=$3 clone="recovery_$2"
  # 정상 DB와 완료 백업을 그대로 보존하고, 별도 테스트 DB의 한 불변식만 깨뜨린다.
  compose "$project" exec -T db createdb -U "$database" "$clone"
  compose "$project" exec -T db pg_restore --exit-on-error --single-transaction \
    -U "$database" -d "$clone" < "$input_dir/backup-good/archive.dump"
  psql_in "$project" "$clone" -c "$update"
  compose "$project" exec -T db pg_dump --format=custom -U "$database" -d "$clone" \
    > "$input_dir/backup-$name/archive.dump"
  write_checksums "$input_dir/backup-$name"
}

prepare_legacy_backup() (
  local project=$1 legacy="$settings_dir/v7" bundle
  mkdir -- "$legacy"
  git -C "$repo_dir" archive "$legacy_revision" | tar -xf - -C "$legacy"
  (cd -- "$legacy" && bash ./gradlew --no-daemon bootJar)
  export RPG_STAGING_RELEASE_DIR="$legacy/release"
  mkdir -p -- "$RPG_STAGING_RELEASE_DIR/web"
  cp -- "$legacy/build/libs/rpg-auction-0.0.1-SNAPSHOT.jar" "$RPG_STAGING_RELEASE_DIR/app.jar"
  cp -- "$settings_dir/web/index.html" "$RPG_STAGING_RELEASE_DIR/web/index.html"
  [[ $(compose_db_image "$project") == "$db_image" ]] || fail 'V7과 V8 준비용 PostgreSQL 이미지가 다릅니다.'
  log "V7 준비: SHA=$legacy_revision, 프로젝트=$project"
  compose "$project" up -d --wait app
  psql_in "$project" "$database" < "$fixture_dir/seed.sql"
  read_state "$project" 7 > "$input_dir/expected-state-v7.json"
  assert_seed_state "$input_dir/expected-state-v7.json" 7
  # 현재 보고서 SQL이 아닌 V7 당시 명령으로 완료 묶음을 만든다.
  bundle=$(bash "$legacy/scripts/staging-db-backup.sh" backup "$project" "$input_dir")
  mv -- "$bundle" "$input_dir/backup-good-v7"
)

prepare() {
  local source="rpg-auction-recovery-seed-$run_suffix" legacy_source="rpg-auction-recovery-seed-v7-$run_suffix"
  local bundle name
  assert_unused_project "$source"
  assert_unused_project "$legacy_source"
  mkdir -p -- "$(dirname -- "$input_dir")"
  mkdir -- "$input_dir" || fail "준비 결과를 저장할 새 디렉터리를 지정하세요. $input_dir"
  (cd -- "$repo_dir" && bash ./gradlew --no-daemon bootJar)
  cp -- "$repo_dir/build/libs/rpg-auction-0.0.1-SNAPSHOT.jar" "$input_dir/app.jar"
  # 운영 복원 명령의 릴리스 파일 검사를 충족한다. 복구 작업에서 웹 서비스는 기동하지 않는다.
  mkdir -- "$input_dir/web"
  cp -- "$settings_dir/web/index.html" "$input_dir/web/index.html"
  db_image=$(compose_db_image "$source")
  log "준비: SHA=$revision, 프로젝트=$source, PostgreSQL=$db_image"
  active_projects+=("$source" "$legacy_source")
  compose "$source" up -d --wait app
  psql_in "$source" "$database" < "$fixture_dir/seed.sql"
  psql_in "$source" "$database" < "$fixture_dir/seed-v8.sql"
  read_state "$source" 8 > "$input_dir/expected-state.json"
  assert_seed_state "$input_dir/expected-state.json" 8
  bundle=$(bash "$backup_script" backup "$source" "$input_dir")
  mv -- "$bundle" "$input_dir/backup-good"
  prepare_legacy_backup "$legacy_source"
  for name in "${recovery_cases[@]}"; do
    if [[ $name != good && $name != good-v7 ]]; then
      cp -R -- "$input_dir/backup-good" "$input_dir/backup-$name"
    fi
  done
  printf '\n' >> "$input_dir/backup-checksum/archive.dump"
  make_truncated_archive "$input_dir/backup-good/archive.dump" "$input_dir/backup-truncated/archive.dump"
  write_checksums "$input_dir/backup-truncated"
  make_bad_data_archive "$source" gold 'UPDATE public.gold_supply SET outstanding_gold = 2001 WHERE id = 1'
  make_bad_data_archive "$source" item 'UPDATE public.item_instances SET owner_member_id = 102 WHERE id = 201'
  jq -c '.wallets[0].available_gold += 1' "$input_dir/backup-good/$report_name" \
    > "$input_dir/backup-report/$report_name"
  write_checksums "$input_dir/backup-report"
  make_bad_data_archive "$source" item-level 'UPDATE public.item_instances SET enhancement_level = 8 WHERE id = 202'
  make_bad_data_archive "$source" item-value "UPDATE public.item_instance_options SET value = 11 WHERE item_id = 201 AND option_code = 'ATTACK_POWER'"
  make_bad_data_archive "$source" item-option "DELETE FROM public.item_instance_options WHERE item_id = 202 AND option_code = 'CRITICAL_RATE'"
  make_bad_data_archive "$source" auction-level 'UPDATE public.auctions SET item_enhancement_level = 6 WHERE id = 302'
  make_bad_data_archive "$source" auction-value "UPDATE public.auction_item_options SET value = 11 WHERE auction_id = 302 AND option_code = 'ATTACK_POWER'"
  make_bad_data_archive "$source" auction-option "DELETE FROM public.auction_item_options WHERE auction_id = 302 AND option_code = 'ATTACK_POWER'"
  jq -c 'del(.report_version, .item_specs, .auction_item_specs)' "$input_dir/backup-good/$report_name" \
    > "$input_dir/backup-legacy-report/$report_name"
  jq -c '.report_version = 999' "$input_dir/backup-good/$report_name" > "$input_dir/backup-format-version/$report_name"
  jq -c 'del(.item_specs)' "$input_dir/backup-good/$report_name" > "$input_dir/backup-format-fields/$report_name"
  jq -c 'del(.item_specs[0].enhancement_level)' "$input_dir/backup-good/$report_name" \
    > "$input_dir/backup-format-item-row/$report_name"
  jq -c '.auction_item_specs[0].options[0].value |= tostring' "$input_dir/backup-good/$report_name" \
    > "$input_dir/backup-format-auction-option/$report_name"
  jq -c '.item_specs[0].item_id += "\n"' "$input_dir/backup-good/$report_name" \
    > "$input_dir/backup-format-id-lf/$report_name"
  jq -c '.auction_item_specs[0].options[0].code += "\n"' "$input_dir/backup-good/$report_name" \
    > "$input_dir/backup-format-option-code-lf/$report_name"
  for name in legacy-report format-version format-fields format-item-row format-auction-option \
    format-id-lf format-option-code-lf; do
    write_checksums "$input_dir/backup-$name"
  done
  jq -n --arg revision "$revision" --arg legacyRevision "$legacy_revision" \
    --arg source "$source" --arg legacySource "$legacy_source" --arg engine "$engine_id" \
    --arg boot "$boot_id" --arg image "$db_image" \
    '{revision: $revision, legacyRevision: $legacyRevision, sourceProjects: [$source, $legacySource],
      sourceEngine: $engine, sourceBootId: $boot, postgresImage: $image}' \
    > "$input_dir/run-info.json"
  (cd -- "$input_dir" && sha256sum -- app.jar web/index.html expected-state.json expected-state-v7.json run-info.json \
    backup-*/{archive.dump,gold-and-items.json,SHA256SUMS} > INPUT-SHA256SUMS)
  log "준비 완료: $input_dir"
}

events_between() {
  local started=$1 finished=$2
  shift 2
  timeout 10s docker --context "$docker_context" events --since "$started" --until "$finished" \
    --format '{{json .}}' "$@"
}

check_restore() {
  local name=$1 project="rpg-auction-recovery-$run_suffix-$1"
  local bundle="$input_dir/backup-$name" case_dir="$log_dir/$name"
  local started finished status=0 db mount expected error reports version expected_state changed_key=''
  assert_unused_project "$project"
  mkdir -- "$case_dir"
  active_projects+=("$project")
  docker_engine volume ls -q | LC_ALL=C sort > "$case_dir/volumes-before.txt"
  started=$(date -u '+%Y-%m-%dT%H:%M:%S.%NZ')
  TMPDIR="$case_dir" bash "$backup_script" restore-offline "$project" "$bundle" \
    > "$case_dir/restore.log" 2>&1 || status=$?
  finished=$(date -u '+%Y-%m-%dT%H:%M:%S.%NZ')
  log "복원 결과: 사례=$name, 프로젝트=$project, 종료=$status"
  events_between "$started" "$finished" --filter type=volume --filter event=create > "$case_dir/volume-create.jsonl"
  events_between "$started" "$finished" --filter type=container --filter event=start \
    --filter "label=com.docker.compose.project=$project" > "$case_dir/container-start.jsonl"
  jq -es 'all(.[]; .Actor.Attributes["com.docker.compose.service"] as $service |
    $service != "app" and $service != "web")' "$case_dir/container-start.jsonl" >/dev/null ||
    fail "복구 검사에서 앱 또는 웹 컨테이너가 시작됐습니다. $project"

  if [[ $name == checksum || $name == truncated || $name == format-* ]]; then
    case "$name" in
      checksum) error='백업 체크섬이 일치하지 않습니다.' ;;
      truncated) error='백업 아카이브를 끝까지 읽지 못했습니다.' ;;
      format-*) error='백업 대사 보고서 형식이 올바르지 않습니다.' ;;
    esac
    if [[ $status == 0 ]] || ! grep -Fxq -- "$error" "$case_dir/restore.log"; then
      fail "예상한 아카이브 검증 단계에서 중단하지 않았습니다. $name"
    fi
    assert_unused_project "$project"
    docker_engine volume ls -q | LC_ALL=C sort > "$case_dir/volumes-after.txt"
    cmp -s -- "$case_dir/volumes-before.txt" "$case_dir/volumes-after.txt" &&
      [[ ! -s $case_dir/volume-create.jsonl ]] || fail "손상 백업 검사 중 Docker 볼륨이 변경됐습니다. $name"
    log "통과: $name, 볼륨 생성 없음"
    return
  fi

  # 정상과 대사 실패 모두 생성 이벤트를 기대하므로 이벤트 수집이 실제 생성도 감지하는지 확인한다.
  jq -es --arg volume "${project}_staging-db" \
    'any(.[]; .Action == "create" and .Actor.ID == $volume)' "$case_dir/volume-create.jsonl" >/dev/null ||
    fail "복원 DB 볼륨 생성 이벤트를 확인할 수 없습니다. $name"
  docker_engine volume inspect "${project}_staging-db" >/dev/null
  reports=("$case_dir"/rpg-auction-reconciliation.*)
  [[ ${#reports[@]} == 1 && -s ${reports[0]} ]] || fail "복원 DB 대사 보고서가 없습니다. $name"
  mv -- "${reports[0]}" "$case_dir/reconcile.json"

  if [[ $name == good || $name == good-v7 ]]; then
    version=8
    expected_state="$input_dir/expected-state.json"
    if [[ $name == good-v7 ]]; then
      version=7
      expected_state="$input_dir/expected-state-v7.json"
    fi
    [[ $status == 0 ]] || fail '정상 백업을 복원하지 못했습니다.'
    db=$(compose "$project" ps -q db)
    [[ -n $db ]] || fail '복원 DB가 실행 중이어야 합니다.'
    mount=$(docker_engine inspect --format \
      '{{range .Mounts}}{{if eq .Destination "/var/lib/postgresql/data"}}{{.Name}}{{end}}{{end}}' "$db")
    [[ $mount == "${project}_staging-db" ]] || fail '복원 DB가 새 대상 볼륨을 사용하지 않습니다.'
    cmp -s -- "$bundle/$report_name" "$case_dir/reconcile.json" || fail '정상 백업과 복원 대사가 다릅니다.'
    read_state "$project" "$version" > "$case_dir/restored-state.json"
    assert_seed_state "$case_dir/restored-state.json" "$version"
    cmp -s -- "$expected_state" "$case_dir/restored-state.json" ||
      fail '복원한 거래·자산·사양·Flyway 이력이 원본과 다릅니다.'
    if [[ $version == 8 ]]; then
      jq -e --slurpfile state "$expected_state" '
        .report_version == 2 and
        [.item_specs[] | [.item_id, .enhancement_level, [.options[] | [.code, .value]]]] == $state[0].item_specs and
        [.auction_item_specs[] | [.auction_id, .item_id, .item_enhancement_level, [.options[] | [.code, .value]]]]
          == $state[0].auction_specs
      ' "$case_dir/reconcile.json" >/dev/null || fail 'V8 보고서의 사양이 시드와 다릅니다.'
    else
      jq -e '((has("report_version") or has("item_specs") or has("auction_item_specs")) | not)' \
        "$case_dir/reconcile.json" >/dev/null || fail 'V7 보고서에 V8 필드가 포함됐습니다.'
    fi
    compose "$project" down --timeout 10
    assert_no_project_services "$project"
  else
    expected='{"gold_supply":false,"wallets":0,"item_owners":0,"current_bids":0}'
    error='Gold or held-item reconciliation failed'
    case "$name" in
      gold) expected='{"gold_supply":true,"wallets":0,"item_owners":0,"current_bids":0}' ;;
      item) expected='{"gold_supply":false,"wallets":0,"item_owners":1,"current_bids":0}' ;;
      report) error='백업과 복원 DB의 Gold·아이템 대사 결과가 다릅니다.' ;;
      legacy-report) error='V8 사양 대사 기준이 없는 기존 형식의 백업입니다.' ;;
      item-*)
        error='현재 아이템 사양 대사 불일치'
        changed_key=item_specs
        ;;
      auction-*)
        error='경매 등록 스냅샷 대사 불일치'
        changed_key=auction_item_specs
        ;;
      *) fail "정의되지 않은 복원 검증 사례입니다. $name" ;;
    esac
    if [[ $name == report || $name == legacy-report ]]; then
      cmp -s -- "$input_dir/backup-good/$report_name" "$case_dir/reconcile.json" ||
        fail '보고서 비교 사례의 실제 대사 결과가 정상 백업과 다릅니다.'
    fi
    if [[ -n $changed_key ]]; then
      jq -es --arg key "$changed_key" '
        length == 2 and .[0][$key] != .[1][$key] and (.[0] | del(.[$key])) == (.[1] | del(.[$key]))
      ' "$input_dir/backup-good/$report_name" "$case_dir/reconcile.json" >/dev/null ||
        fail "예상한 사양 목록만 바뀌어야 합니다. $name"
    fi
    if [[ $status == 0 ]] || ! grep -Fq -- "$error" "$case_dir/restore.log" ||
      ! jq -e --argjson expected "$expected" '.mismatches == $expected' "$case_dir/reconcile.json" >/dev/null; then
      fail "예상한 대사 오류를 확인하지 못했습니다. $name"
    fi
    assert_no_project_services "$project"
  fi
  log "통과: $name, 복원과 대사 결과 확인"
}

verify() {
  local sources source source_engine source_boot_id name
  (cd -- "$input_dir" && sha256sum --check --strict --quiet INPUT-SHA256SUMS)
  jq -e --arg revision "$revision" '.revision == $revision' "$input_dir/run-info.json" >/dev/null ||
    fail '준비와 복구 작업의 Git 커밋이 다릅니다.'
  jq -e --arg revision "$legacy_revision" '.legacyRevision == $revision' "$input_dir/run-info.json" >/dev/null ||
    fail 'V7 완료 백업의 기준 커밋이 다릅니다.'
  sources=$(jq -er '.sourceProjects | select(type == "array" and length == 2 and (unique | length == 2)
    and all(.[]; type == "string" and test("^rpg-auction-recovery-seed-(v7-)?[a-z0-9]+$"))) | .[]' \
    "$input_dir/run-info.json") || fail 'V7 및 V8 원본 프로젝트를 확인하지 못했습니다.'
  source_engine=$(jq -er '.sourceEngine | strings | select(length > 0)' "$input_dir/run-info.json") ||
    fail '입력 묶음에 원본 Docker 엔진 ID가 없습니다.'
  source_boot_id=$(jq -er --arg pattern "$boot_id_pattern" \
    '.sourceBootId | strings | select(test($pattern))' "$input_dir/run-info.json") ||
    fail '원본 Linux 부팅 ID가 없습니다. 현재 스크립트로 입력 묶음을 다시 준비하세요.'
  # 러너 이미지에서 Docker 엔진 ID를 공유할 수 있어 실행 중인 Linux의 부팅 ID도 비교한다.
  if [[ $engine_id == "$source_engine" ]]; then
    [[ $boot_id != "$source_boot_id" ]] || fail '백업을 준비한 엔진과 독립된 Docker 엔진을 사용하세요.'
    log 'Docker 엔진 ID는 같고 Linux 부팅 ID는 다릅니다.'
  fi
  # 호스트가 재부팅돼 부팅 ID가 바뀌어도 원본 리소스가 있는 엔진에서는 복구하지 않는다.
  while IFS= read -r source; do assert_unused_project "$source"; done <<< "$sources"
  db_image=$(compose_db_image "rpg-auction-recovery-$run_suffix-good")
  jq -e --arg image "$db_image" '.postgresImage == $image' "$input_dir/run-info.json" >/dev/null ||
    fail '준비와 복구 작업의 PostgreSQL 이미지가 다릅니다.'
  log "복구: SHA=$revision, PostgreSQL=$db_image, 원본 프로젝트·볼륨 없음"
  for name in "${recovery_cases[@]}"; do
    check_restore "$name"
  done
  (cd -- "$input_dir" && sha256sum --check --strict --quiet INPUT-SHA256SUMS)
  log "백업·복원 회귀 검증 ${#recovery_cases[@]}건 통과. 입력 체크섬 유지."
}

[[ $# == 2 && ( $1 == prepare || $1 == verify ) && $2 == /* ]] ||
  fail '사용법: verify-staging-db-recovery.sh {prepare|verify} <입력 디렉터리 절대 경로>'
mode=$1
input_dir=${2%/}
[[ -n $input_dir ]] || fail '루트 디렉터리는 입력으로 사용할 수 없습니다.'
require_local_engine
revision=$(git -C "$repo_dir" rev-parse HEAD)
log_root=${RPG_RECOVERY_TEST_LOG_DIR:-"$repo_dir/build/staging-db-recovery/logs"}
mkdir -p -- "$log_root"
log_dir=$(mktemp -d -- "$log_root/$mode.XXXXXXXX")
run_suffix=${log_dir##*.}
run_suffix=${run_suffix,,}
printf '진단 경로: %s\n' "$log_dir"
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
configure_compose
"$mode"
