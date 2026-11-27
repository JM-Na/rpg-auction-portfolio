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
const composeFile = fileURLToPath(new URL('../../../deploy/staging/compose.yaml', import.meta.url));
const logsRoot = fileURLToPath(new URL('../../../.gradle/staging-release-rehearsals/', import.meta.url));

// 같은 초의 mtime과 같은 크기로 기존 Nginx의 ETag 충돌 조건을 만든다.
const htmlMtime = new Date('2025-01-01T00:00:00Z');

async function sha256(file) {
  const hash = createHash('sha256');
  for await (const bytes of createReadStream(file)) hash.update(bytes);
  return hash.digest('hex');
}

async function prepareReleases(previousPath, nextPath, scratch) {
  assert.notEqual(basename(resolve(previousPath)), basename(resolve(nextPath)), '서로 다른 두 릴리스 SHA가 필요합니다.');
  const releases = [];
  for (const path of [previousPath, nextPath]) {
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
  const [previous, next] = releases;
  const size = Math.max(previous.htmlSize, next.htmlSize);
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

export async function rehearsalDirectory() {
  await mkdir(logsRoot, { recursive: true });
  return realpath(await mkdtemp(join(logsRoot, 'run-')));
}

export async function startStaging(resources, signal, logDirectory, previousPath, nextPath) {
  const scratch = await realpath(await mkdtemp(join(logDirectory, 'runtime-')));
  assert.equal(dirname(scratch), logDirectory, '이 실행에서 만든 임시 경로만 정리합니다.');
  let retainScratch = false;
  resources.defer(async () => {
    if (!retainScratch) await rm(scratch, { recursive: true, force: true });
  });

  const { releases, htmlSize, htmlMtime } = await prepareReleases(previousPath, nextPath, scratch);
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
  let active = releases[0];
  const compose = (args, timeout) => docker(['compose', '-f', composeFile, '-p', project, ...args], {
    timeout,
    env: {
      RPG_STAGING_RELEASE_DIR: active.directory, RPG_STAGING_TLS_DIR: tls,
      RPG_STAGING_HTTPS_PORT: String(port), RPG_STAGING_DB_PASSWORD: password,
    },
  });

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
  async function deploy(release) {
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
          retainScratch = false;
        }
      });
      await compose(['up', '-d', '--wait', '--wait-timeout', '60', 'db'], 90_000);
      databaseState = await dbState();
      assert.equal(await query("SELECT count(*) FROM pg_tables WHERE schemaname = 'public'"), '0', '스키마가 비어 있는 리허설 DB');
      await compose(['up', '-d', '--wait', '--wait-timeout', '90'], 120_000);
    } else {
      await collectLogs('전환 직전');
      await compose(['stop', 'web'], 25_000);
      active = release;
      await compose(['up', '-d', '--wait', '--wait-timeout', '60', '--no-deps', '--force-recreate', 'app'], 90_000);
      await compose(['up', '-d', '--wait', '--wait-timeout', '45', '--no-deps', '--force-recreate', 'web'], 75_000);
    }
    assert.deepEqual(await dbState(), databaseState, '전환 전후 PostgreSQL 컨테이너·시작 시각·볼륨');
    await verifyMounts();
    console.log('JAR SHA-256 ' + active.jarHash + ' · PostgreSQL ' + databaseState.id + ' · nginx -t 통과');
  }

  return {
    baseURL: 'https://127.0.0.1:' + port, project, volume, cert, releases, htmlSize, htmlMtime, deploy, query,
    ...auctionFixtures(query),
  };
}
