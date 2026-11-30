import assert from 'node:assert/strict';
import { execFile } from 'node:child_process';
import { createHash, randomUUID } from 'node:crypto';
import { createReadStream } from 'node:fs';
import { appendFile, copyFile, cp, lstat, mkdir, mkdtemp, realpath, rm, stat, utimes } from 'node:fs/promises';
import { createServer } from 'node:net';
import { basename, dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { promisify } from 'node:util';
import { auctionFixtures, resolveLocalDocker } from './environment.mjs';

const run = promisify(execFile);
const database = 'rpg_auction_staging';
const defaultComposeFile = fileURLToPath(new URL('../../../deploy/staging/compose.yaml', import.meta.url));
const recoveryComposeFile = fileURLToPath(new URL('../../../deploy/staging/compose.recovery.yaml', import.meta.url));
const gradleDirectory = fileURLToPath(new URL('../../../.gradle/', import.meta.url));

// 같은 초의 mtime과 같은 크기로 기존 Nginx의 ETag 충돌 조건을 만든다.
const htmlMtime = new Date('2025-01-01T00:00:00Z');

async function sha256(file) {
  const hash = createHash('sha256');
  for await (const bytes of createReadStream(file)) hash.update(bytes);
  return hash.digest('hex');
}

async function prepareReleases(paths, scratch) {
  assert.equal(new Set(paths.map(path => basename(resolve(path)))).size, paths.length,
    '서로 다른 릴리스 SHA가 필요합니다.');
  const releases = [];
  for (const path of paths) {
    const source = resolve(path);
    const sha = basename(source);
    assert.match(sha, /^[a-f0-9]{40}$/, '릴리스 디렉터리 이름은 전체 커밋 SHA여야 합니다.');
    const directory = join(scratch, sha);
    await mkdir(directory);
    const jar = join(directory, 'app.jar');
    await copyFile(join(source, 'app.jar'), jar);
    // HTML 정규화가 링크가 가리키는 원본 빌드에 적용되지 않도록 실제 파일을 복사한다.
    await cp(join(source, 'web'), join(directory, 'web'), { recursive: true, dereference: true });
    const index = join(directory, 'web', 'index.html');
    const file = await lstat(index);
    assert.ok(file.isFile() && file.size > 0, '릴리스의 web/index.html이 비어 있거나 일반 파일이 아닙니다.');
    releases.push({ sha, directory, jarHash: await sha256(jar), index, htmlSize: file.size });
  }
  const size = Math.max(...releases.map(release => release.htmlSize));
  for (const release of releases) {
    if (release.htmlSize < size) await appendFile(release.index, Buffer.alloc(size - release.htmlSize, 32));
    await utimes(release.index, htmlMtime, htmlMtime);
    const file = await stat(release.index);
    assert.equal(file.size, size, release.sha + ' HTML 파일 크기');
    assert.equal(file.mtimeMs, htmlMtime.getTime(), release.sha + ' HTML 수정 시각');
  }
  return { releases, htmlSize: size, htmlMtime };
}

async function chooseLoopbackPort() {
  const server = createServer();
  await new Promise((resolve, reject) => server.once('error', reject).listen(0, '127.0.0.1', resolve));
  const { port } = server.address();
  await new Promise((resolve, reject) => server.close(error => error ? reject(error) : resolve()));
  return port;
}

function readInlineSettings(raw) {
  try {
    const settings = JSON.parse(raw);
    if (settings && typeof settings === 'object' && !Array.isArray(settings)) return settings;
  } catch {
    // 설정 원문에 비밀번호가 포함될 수 있어 파서의 오류 메시지를 사용하지 않는다.
  }
  throw new Error('SPRING_APPLICATION_JSON은 JSON 객체여야 합니다.');
}

function flattenInlineSettings(settings, prefix = '') {
  return Object.entries(settings).flatMap(([key, value]) => {
    const name = prefix + key;
    if (value && typeof value === 'object' && !Array.isArray(value)) {
      return flattenInlineSettings(value, name + '.');
    }
    return [[name, value]];
  });
}

// Spring의 완화된 바인딩에서 같은 속성으로 해석될 수 있는 키는 모두 확인한다.
function springSettingKey(name) {
  return name.toLowerCase().replace(/[._-]/g, '');
}

function verifyDatabaseUrls(app, project) {
  const environment = app.environment ?? {};
  const environmentEntries = Object.entries(environment);
  const inlineSettings = environmentEntries
    .filter(([name, value]) => springSettingKey(name) === 'springapplicationjson' && value?.trim())
    .flatMap(([, value]) => flattenInlineSettings(readInlineSettings(value)));
  const launchOptions = [...(app.entrypoint ?? []), ...(app.command ?? []),
    environment.JAVA_TOOL_OPTIONS, environment.JDK_JAVA_OPTIONS, environment._JAVA_OPTIONS];
  // 검증하는 Compose의 DB 연결 설정은 환경 변수와 그 안의 Spring JSON으로 받는다.
  const directKeys = launchOptions.flatMap(option =>
    [...(option ?? '').matchAll(/(?:--|-D)([a-z0-9._-]+)(?=[=\s]|$)/gi)].map(match => springSettingKey(match[1])));
  assert.ok(!directKeys.some(key => ['springapplicationjson', 'springr2dbcurl', 'springflywayurl'].includes(key)),
    `${project}의 검사에서는 DB 주소·Spring JSON을 Compose 환경 변수에 지정해야 합니다.`);

  for (const [group, scheme] of [['r2dbc', 'r2dbc:postgresql'], ['flyway', 'jdbc:postgresql']]) {
    const name = `${group.toUpperCase()}_URL`;
    const url = `${scheme}://db:5432/${database}`;
    const overrides = environmentEntries.filter(([key]) => springSettingKey(key) === `spring${group}url`);
    assert.ok(environment[name] === url && overrides.every(([, value]) => value == null || value === url),
      `${name} 또는 SPRING_${name}의 연결 대상은 ${project}의 검증용 db 서비스여야 합니다.`);

    const jsonOverrides = inlineSettings.filter(([key]) => springSettingKey(key) === `spring${group}url`);
    assert.ok(jsonOverrides.every(([, value]) => value == null || value === url),
      `SPRING_APPLICATION_JSON의 spring.${group}.url 연결 대상은 ${project}의 검증용 db 서비스여야 합니다.`);
  }
}

export async function stagingLogDirectory(checkOnly) {
  const logsRoot = join(gradleDirectory, checkOnly ? 'staging-https-checks' : 'staging-release-rehearsals');
  await mkdir(logsRoot, { recursive: true });
  return realpath(await mkdtemp(join(logsRoot, 'run-')));
}

export async function startStaging(resources, signal, logDirectory, releasePaths, composeFile = defaultComposeFile) {
  const scratch = await realpath(await mkdtemp(join(logDirectory, 'runtime-')));
  assert.equal(dirname(scratch), logDirectory, '이 실행에서 만든 임시 경로만 정리합니다.');
  let retainScratch = false;
  resources.defer(async () => {
    if (!retainScratch) await rm(scratch, { recursive: true, force: true });
  });

  const { releases, htmlSize, htmlMtime } = await prepareReleases(releasePaths, scratch);
  const docker = await resolveLocalDocker();
  assert.equal((await docker(['version', '--format', '{{.Server.Os}}'])).stdout.trim(), 'linux', 'Linux Docker 엔진이 필요합니다.');
  const port = await chooseLoopbackPort();
  const tls = join(scratch, 'tls');
  await mkdir(tls, { mode: 0o700 });
  const cert = join(tls, 'cert.pem');
  await run('openssl', ['req', '-x509', '-newkey', 'rsa:2048', '-sha256', '-nodes', '-days', '1',
    '-subj', '/CN=localhost', '-addext', 'subjectAltName=DNS:localhost,IP:127.0.0.1',
    '-keyout', join(tls, 'key.pem'), '-out', cert], { timeout: 15_000 });

  const project = 'rpg-auction-release-' + randomUUID();
  const volume = project + '_staging-db';
  const password = randomUUID();
  const file = resolve(composeFile);
  let active = releases[0];
  let settlementPaused = false;
  const compose = (args, timeout) => docker(['compose', '-f', file,
    ...(settlementPaused ? ['-f', recoveryComposeFile] : []), '-p', project, ...args], {
    timeout,
    env: {
      RPG_STAGING_RELEASE_DIR: active.directory, RPG_STAGING_TLS_DIR: tls,
      RPG_STAGING_HTTPS_PORT: String(port), RPG_STAGING_DB_PASSWORD: password,
    },
  });

  // 서비스를 시작하기 전에 Compose 구문과 검증 프로젝트의 DB·포트 격리를 확인한다.
  async function verifyConfiguration() {
    const { stdout: configuration } = await compose(['config', '--format', 'json']);
    const config = JSON.parse(configuration);
    assert.equal(config.name, project, '격리 Compose 프로젝트 이름');
    const dbMount = config.services.db.volumes?.find(mount => mount.target === '/var/lib/postgresql/data');
    assert.ok(dbMount?.type === 'volume' && dbMount.source === 'staging-db', '검증용 PostgreSQL 데이터 마운트');
    assert.equal(config.volumes['staging-db'].name, volume, '검증용 PostgreSQL 볼륨 이름');
    assert.ok(!config.volumes['staging-db'].external, '검증용 PostgreSQL 볼륨은 프로젝트에서 생성합니다.');
    const dataNetwork = config.networks?.data;
    assert.ok(dataNetwork?.name === project + '_data' && dataNetwork.internal && !dataNetwork.external
      && Object.hasOwn(config.services.db.networks ?? {}, 'data')
      && Object.hasOwn(config.services.app.networks ?? {}, 'data'), '검증 프로젝트의 내부 DB 네트워크');

    verifyDatabaseUrls(config.services.app, project);
    if (settlementPaused) {
      assert.equal(config.services.app.environment.AUCTION_SETTLEMENT_SCHEDULING_ENABLED, 'false',
        'Flyway 전환 중 정산 스케줄러 중지');
    }

    const webPorts = config.services.web.ports ?? [];
    const [webPort] = webPorts;
    assert.ok(webPorts.length === 1 && webPort.host_ip === '127.0.0.1'
      && Number(webPort.published) === port && webPort.target === 443
      && !config.services.db.ports?.length && !config.services.app.ports?.length,
    'HTTPS만 격리된 루프백 포트에 공개합니다.');
    console.log('docker compose config 통과');
  }
  await verifyConfiguration();

  const composeLog = join(logDirectory, 'compose.log');
  async function collectLogs(phase) {
    let log;
    try {
      const { stdout, stderr } = await compose(['logs', '--no-color', '--tail', '150']);
      log = stdout + stderr;
    } catch (error) {
      log = 'Compose 로그를 읽지 못했습니다. ' + (error.stderr ?? error.message);
    }
    await appendFile(composeLog, '\n' + phase + ' ' + active.sha + '\n' + log.replaceAll(password, '[가림]'));
  }

  async function query(sql) {
    signal.throwIfAborted();
    const { stdout } = await compose(['exec', '-T', 'db', 'psql', '-XAtq', '-v', 'ON_ERROR_STOP=1',
      '-U', database, '-d', database, '-c', sql]);
    return stdout.trim();
  }

  async function dbState() {
    const id = (await compose(['ps', '-q', 'db'])).stdout.trim();
    assert.match(id, /^[a-f0-9]{64}$/, '전환 전후 PostgreSQL 컨테이너 식별');
    const { stdout } = await docker(['inspect', '--format', '{{json .State.StartedAt}} {{json .Mounts}}', id]);
    const separator = stdout.indexOf(' ');
    const startedAt = JSON.parse(stdout.slice(0, separator));
    const mounts = JSON.parse(stdout.slice(separator + 1));
    const data = mounts.find(mount => mount.Destination === '/var/lib/postgresql/data');
    assert.equal(data?.Name, volume, '이 리허설에서 만든 PostgreSQL 볼륨');
    return { id, startedAt, volume };
  }

  async function schemaHash() {
    signal.throwIfAborted();
    const { stdout } = await compose(['exec', '-T', 'db', 'pg_dump', '-U', database, '-d', database,
      '--schema=public', '--schema-only', '--no-owner', '--no-privileges', '--restrict-key=RehearsalSchema'], 30_000);
    return createHash('sha256').update(stdout).digest('hex');
  }

  async function stopWeb() {
    if (databaseState) await compose(['stop', 'web'], 25_000);
  }

  async function verifyMounts() {
    for (const [service, destination, file] of [
      ['app', '/release/app.jar', 'app.jar'], ['web', '/usr/share/nginx/html', 'web'],
    ]) {
      const id = (await compose(['ps', '-q', service])).stdout.trim();
      assert.match(id, /^[a-f0-9]{64}$/, service + ' 컨테이너 식별');
      const { stdout } = await docker(['inspect', '--format', '{{json .Mounts}}', id]);
      const mount = JSON.parse(stdout).find(entry => entry.Destination === destination);
      const suffix = '/' + basename(scratch) + '/' + active.sha + '/' + file;
      assert.ok(mount?.Type === 'bind' && !mount.RW && mount.Source.replaceAll('\\', '/').endsWith(suffix),
        service + '의 읽기 전용 릴리스 마운트 ' + active.sha);
    }
    const { stdout: jar } = await compose(['exec', '-T', 'app', 'sha256sum', '/release/app.jar']);
    assert.equal(jar.split(/\s+/u)[0], active.jarHash, active.sha + ' 컨테이너 JAR 해시');
    const { stdout: html } = await compose(['exec', '-T', 'web', 'stat', '-c', '%s %Y', '/usr/share/nginx/html/index.html']);
    assert.equal(html.trim(), htmlSize + ' ' + htmlMtime.getTime() / 1_000, active.sha + ' 컨테이너 HTML 크기·mtime');
    await compose(['exec', '-T', 'web', 'nginx', '-t']);
  }

  let databaseState;
  async function deploy(release, { pauseSettlement = false } = {}) {
    signal.throwIfAborted();
    if (!databaseState) {
      // 마운트가 올바른 새 DB에서만 회원·경매 준비를 허용한다.
      const { stdout } = await docker(['volume', 'ls', '--format', '{{.Name}}', '--filter', 'name=^' + volume + '$']);
      assert.equal(stdout.trim(), '', '리허설 PostgreSQL 볼륨이 이미 존재합니다.');
      retainScratch = true;
      resources.defer(async () => {
        try {
          await collectLogs('종료');
        } finally {
          await compose(['down', '--timeout', '10'], 60_000);
          const label = 'label=com.docker.compose.project=' + project;
          const { stdout: containers } = await docker(['ps', '-aq', '--filter', label]);
          const { stdout: networks } = await docker(['network', 'ls', '-q', '--filter', label]);
          assert.equal(containers.trim(), '', '검증용 Compose 컨테이너 정리');
          assert.equal(networks.trim(), '', '검증용 Compose 네트워크 정리');
          retainScratch = false;
          console.log('임시 Compose 컨테이너·네트워크 종료 ' + project);
        }
      });
      await compose(['up', '-d', '--wait', '--wait-timeout', '60', 'db'], 90_000);
      databaseState = await dbState();
      assert.equal(await query("SELECT count(*) FROM pg_tables WHERE schemaname = 'public'"), '0', '스키마가 비어 있는 리허설 DB');
      await compose(['up', '-d', '--wait', '--wait-timeout', '60', 'app'], 90_000);
      // app을 먼저 시작해 nginx -t에서 upstream 이름을 검증할 수 있게 한다.
      await compose(['run', '--rm', '-T', '--no-deps', '--entrypoint', 'nginx', 'web', '-t'], 45_000);
      await compose(['up', '-d', '--wait', '--wait-timeout', '45', 'web'], 75_000);
    } else {
      await collectLogs('전환 직전');
      await stopWeb();
      active = release;
      if (pauseSettlement) {
        // 첫 거래 정산 뒤부터 기존 예약과 아이템 상태를 각 릴리스에서 그대로 대조한다.
        settlementPaused = true;
        await verifyConfiguration();
      }
      await compose(['up', '-d', '--wait', '--wait-timeout', '60', '--no-deps', '--force-recreate', 'app'], 90_000);
      await compose(['up', '-d', '--wait', '--wait-timeout', '45', '--no-deps', '--force-recreate', 'web'], 75_000);
    }
    assert.deepEqual(await dbState(), databaseState, '전환 전후 PostgreSQL 컨테이너·시작 시각·볼륨');
    await verifyMounts();
    console.log('JAR SHA-256 ' + active.jarHash + ' · PostgreSQL ' + databaseState.id + ' · nginx -t 통과');
  }

  return {
    baseURL: 'https://127.0.0.1:' + port, project, volume, cert, releases, htmlSize, htmlMtime,
    deploy, query, dbState, schemaHash, stopWeb,
    ...auctionFixtures(query),
  };
}
