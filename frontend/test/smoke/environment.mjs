import { execFile, spawn } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import { access } from 'node:fs/promises';
import { join } from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';
import { promisify } from 'node:util';
import { fileURLToPath } from 'node:url';
import { createServer } from 'vite';

const frontendRoot = fileURLToPath(new URL('../../', import.meta.url));
const jar = fileURLToPath(new URL('../../../build/libs/rpg-auction-0.0.1-SNAPSHOT.jar', import.meta.url));
const loopback = '127.0.0.1';
const database = 'rpg_auction_smoke';
const run = promisify(execFile);

export async function resolveLocalDocker() {
  let endpoint = process.env.DOCKER_CONTEXT ? '' : process.env.DOCKER_HOST?.trim();
  if (!endpoint) {
    try {
      const { stdout: context } = await run('docker', ['context', 'show'], { timeout: 10_000 });
      const { stdout } = await run('docker', ['context', 'inspect', context.trim(), '--format',
        '{{.Endpoints.docker.Host}}'], { timeout: 10_000 });
      endpoint = stdout.trim();
    } catch (error) {
      const message = error.code === 'ENOENT' ? 'Docker CLI를 찾지 못했습니다.' : '현재 Docker 컨텍스트를 확인하지 못했습니다.';
      throw new Error(message, { cause: error });
    }
  }
  if (!/^unix:\/\/\/[^\r\n]+$/.test(endpoint) && !/^npipe:\/\/\/\/\.\/pipe\/[^/\r\n]+$/.test(endpoint)) {
    throw new Error('스모크는 로컬 Docker 소켓 또는 Windows 명명된 파이프에서 실행해야 합니다.');
  }

  const environment = { ...process.env };
  delete environment.DOCKER_CONTEXT;
  delete environment.DOCKER_HOST;
  // 실행과 정리는 검증한 엔진 주소를 사용한다. 실행 중 활성 컨텍스트가 바뀔 수 있다.
  const docker = (args, { timeout = 10_000, env } = {}) => run('docker', ['--host', endpoint, ...args], {
    timeout, env: { ...environment, ...env },
  });
  try {
    await docker(['version', '--format', '{{.Server.Version}}']);
  } catch (error) {
    const message = error.code === 'ENOENT' ? 'Docker CLI를 찾지 못했습니다.' : '로컬 Docker 데몬에 연결하지 못했습니다.';
    throw new Error(message, { cause: error });
  }
  return docker;
}

async function waitFor(description, seconds, signal, read, interval = 250) {
  const end = performance.now() + seconds * 1_000;
  while (performance.now() < end) {
    signal.throwIfAborted();
    const value = await read();
    if (value) return value;
    await delay(interval, undefined, { signal });
  }
  throw new Error(`${description} 준비 시간 ${seconds}초를 초과했습니다.`);
}

function assertTestIds(...ids) {
  for (const id of ids) {
    if (typeof id !== 'string' || !/^[1-9]\d{0,18}$/.test(id)) throw new Error('테스트 데이터의 ID를 확인할 수 없습니다.');
  }
}

async function startPostgres(resources, signal, docker, name, password) {
  const label = `com.example.rpgauction.smoke=${name}`;
  resources.defer(async () => {
    try {
      // 실행 응답을 받기 전에 실패해도 이 실행의 컨테이너만 찾을 수 있다.
      const { stdout } = await docker(['ps', '--all', '--quiet', '--no-trunc', '--filter', `label=${label}`]);
      const container = stdout.trim();
      if (!container) return;
      if (!/^[a-f0-9]{64}$/.test(container)) throw new Error('정리할 스모크 컨테이너 한 개를 식별하지 못했습니다.');
      await docker(['rm', '-f', container]);
    } catch (error) {
      if (!error.stderr?.includes('No such container:')) {
        throw new Error(`임시 PostgreSQL 컨테이너 ${name}을 정리하지 못했습니다.`, { cause: error });
      }
    }
  });
  try {
    await docker(['run', '--detach', '--rm', '--name', name,
      '--label', label,
      '--tmpfs', '/var/lib/postgresql/data', '--publish', `${loopback}::5432`,
      '--env', `POSTGRES_DB=${database}`, '--env', `POSTGRES_USER=${database}`, '--env', 'POSTGRES_PASSWORD', 'postgres:17',
    ], { timeout: 120_000, env: { POSTGRES_PASSWORD: password } });
  } catch (error) {
    throw new Error(`임시 PostgreSQL 컨테이너 시작에 실패했습니다 (Docker run: ${error.code ?? error.signal ?? '실패'}).`, { cause: error });
  }
  signal.throwIfAborted();

  const { stdout } = await docker(['port', name, '5432/tcp']);
  const binding = /^127\.0\.0\.1:(\d+)$/.exec(stdout.trim());
  if (!binding) throw new Error('임시 PostgreSQL의 루프백 포트를 확인할 수 없습니다.');
  await waitFor('임시 PostgreSQL', 30, signal, async () => {
    try {
      await docker(['exec', name, 'pg_isready', '-h', loopback, '-U', database, '-d', database], { timeout: 2_000 });
      return true;
    } catch (error) {
      // PostgreSQL이 초기화 중이면 pg_isready가 연결을 거절한다.
      if (error.code === 1 || error.code === 2) return false;
      throw error;
    }
  });
  return binding[1];
}

async function startSpring(resources, signal, databasePort, password) {
  const java = process.env.JAVA_HOME
    ? join(process.env.JAVA_HOME, 'bin', process.platform === 'win32' ? 'java.exe' : 'java') : 'java';
  const app = spawn(java, ['-jar', jar,
    '--spring.config.location=classpath:/application.properties',
    `--server.address=${loopback}`, '--server.port=0',
    `--spring.r2dbc.url=r2dbc:postgresql://${loopback}:${databasePort}/${database}`,
    `--spring.r2dbc.username=${database}`, '--spring.r2dbc.password=${SMOKE_DB_PASSWORD}',
    `--spring.flyway.url=jdbc:postgresql://${loopback}:${databasePort}/${database}`,
    `--spring.flyway.user=${database}`, '--spring.flyway.password=${SMOKE_DB_PASSWORD}',
    '--spring.flyway.enabled=true',
    '--auction.settlement.scheduling.enabled=true',
  ], { env: { ...process.env, SMOKE_DB_PASSWORD: password }, stdio: ['ignore', 'pipe', 'pipe'] });

  let startupError;
  let backendPort;
  let started = false;
  let logTail = '';
  const closed = new Promise(resolve => app.once('close', resolve));
  app.once('error', error => { startupError = error; });
  function readLog(chunk) {
    logTail = (logTail + chunk).slice(-4_000);
    backendPort ??= /Netty started on port (\d+)/.exec(logTail)?.[1];
    started ||= logTail.includes('Started RpgAuctionApplication in ');
  }
  app.stdout.on('data', readLog);
  app.stderr.on('data', readLog);
  resources.defer(async () => {
    if (app.pid && app.exitCode === null && app.signalCode === null) {
      app.kill();
      const stopped = await Promise.race([closed.then(() => true), delay(4_000, false, { ref: false })]);
      if (!stopped) app.kill('SIGKILL');
    }
    await closed;
  });

  try {
    return await waitFor('Spring API', 45, signal, () => {
      if (startupError) throw startupError;
      if (app.exitCode !== null || app.signalCode !== null) throw new Error('Spring API가 시작 중 종료됐습니다.');
      return started && backendPort;
    });
  } catch (error) {
    const logs = logTail.trim().replaceAll(password, '[가림]');
    throw new Error(`${error.message}${logs ? `\nSpring 시작 로그:\n${logs}` : ''}`, { cause: error });
  }
}

export function auctionFixtures(query) {
  return {
    async prepareItemSpecSearch({ sellerId, itemId }) {
      assertTestIds(sellerId, itemId);
      // 이 실행에서 가입한 판매자의 아이템에만 사양을 준비한다. 경매와 스냅샷은 실제 등록 API가 만든다.
      const sql = `WITH first_item AS (
          UPDATE item_instances SET enhancement_level = 4
          WHERE id = ${itemId} AND owner_member_id = ${sellerId} AND enhancement_level = 0
            AND NOT EXISTS (SELECT 1 FROM auctions WHERE item_id = ${itemId})
          RETURNING id, item_definition_id, owner_member_id, enhancement_level
        ), other_items AS (
          INSERT INTO item_instances (item_definition_id, owner_member_id, enhancement_level)
          SELECT item_definition_id, owner_member_id, CASE WHEN n <= 20 THEN 5 WHEN n = 21 THEN 4 ELSE 0 END
          FROM first_item CROSS JOIN generate_series(1, 22) AS n
          ORDER BY n
          RETURNING id, enhancement_level
        ), items AS (
          SELECT id, enhancement_level, true AS first FROM first_item
          UNION ALL SELECT id, enhancement_level, false FROM other_items
        ), add_options AS (
          INSERT INTO item_instance_options (item_id, option_code, value)
          SELECT id, 'ATTACK_POWER', CASE WHEN enhancement_level = 4 THEN 10 ELSE 20 END
          FROM items WHERE enhancement_level > 0
          UNION ALL
          SELECT id, 'CRITICAL_RATE', CASE WHEN first THEN 250 ELSE 300 END
          FROM items WHERE first OR enhancement_level = 5
        )
        SELECT COALESCE(json_agg(id::text ORDER BY id), '[]'::json) FROM items`;
      return JSON.parse(await query(sql));
    },
    async openAuction({ auctionId, sellerId, itemId }) {
      assertTestIds(auctionId, sellerId, itemId);
      // 등록 유예 5분을 기다리는 대신 이 실행에서 등록한 경매의 시각만 조정한다.
      const sql = `UPDATE auctions SET listed_at = statement_timestamp() - interval '6 minutes',
        starts_at = statement_timestamp() - interval '1 minute',
        ends_at = statement_timestamp() - interval '1 minute' + interval '12 hours'
        WHERE id = ${auctionId} AND seller_id = ${sellerId} AND item_id = ${itemId}
          AND status = 'OPEN' AND current_bid_id IS NULL AND starts_at > statement_timestamp()
        RETURNING id`;
      if (await query(sql) !== auctionId) throw new Error('테스트 경매 한 건의 입찰 시작 시각을 조정하지 못했습니다.');
    },
    async expireAuction({ auctionId, sellerId, itemId, bidId, bidderId }) {
      assertTestIds(auctionId, sellerId, itemId, bidId, bidderId);
      // 승인된 입찰을 유효 기간 안에 두고, 마감 시각만 당겨 실제 정산 배치가 처리하게 한다.
      const sql = `UPDATE auctions a SET ends_at = b.accepted_at + interval '1 microsecond'
        FROM bids b
        WHERE a.id = ${auctionId} AND a.seller_id = ${sellerId} AND a.item_id = ${itemId}
          AND a.status = 'OPEN' AND a.ends_at > statement_timestamp()
          AND a.current_bid_id = b.id AND b.auction_id = a.id AND b.id = ${bidId} AND b.bidder_id = ${bidderId}
          AND a.starts_at <= b.accepted_at AND b.accepted_at + interval '1 microsecond' <= statement_timestamp()
        RETURNING a.id`;
      if (await query(sql) !== auctionId) throw new Error('테스트 경매 한 건의 마감 시각을 조정하지 못했습니다.');
    },
    async readItemOwner(itemId) {
      assertTestIds(itemId);
      return query(`SELECT owner_member_id FROM item_instances WHERE id = ${itemId}`);
    },
  };
}

export async function startEnvironment(resources, signal) {
  try {
    await access(jar);
  } catch (error) {
    throw new Error('Spring Boot JAR가 없습니다. 저장소 루트에서 Gradle Wrapper로 bootJar를 먼저 실행하세요.', { cause: error });
  }
  const docker = await resolveLocalDocker();
  signal.throwIfAborted();
  const name = `rpg-auction-smoke-${randomUUID()}`;
  const password = randomUUID();
  console.log(`임시 PostgreSQL 시작 (${name})`);
  const databasePort = await startPostgres(resources, signal, docker, name, password);
  console.log('Spring API 시작');
  const backendPort = await startSpring(resources, signal, databasePort, password);
  signal.throwIfAborted();

  process.env.RPG_AUCTION_API_TARGET = `http://${loopback}:${backendPort}`;
  const vite = await createServer({ root: frontendRoot, server: { host: loopback, port: 0 }, logLevel: 'silent' });
  resources.defer(() => vite.close());
  await vite.listen();
  const baseURL = `http://${loopback}:${vite.httpServer.address().port}`;

  const psql = ['psql', '-XAtq', '--set=ON_ERROR_STOP=1', '--username', database, '--dbname', database];

  async function query(sql, timeout) {
    signal.throwIfAborted();
    const { stdout } = await docker(['exec', name, ...psql, '--command', sql], { timeout });
    return stdout.trim();
  }

  return {
    baseURL,
    async setStartingGold(memberId, availableGold) {
      assertTestIds(memberId);
      if (!Number.isSafeInteger(availableGold) || availableGold < 0 || availableGold >= 1_000) {
        throw new Error('테스트 지갑의 가용 Gold는 0~999여야 합니다.');
      }
      // 격리 DB에서 이 실행의 신규 회원 지갑과 전체 보유량을 같은 문장으로 조정한다.
      const sql = `WITH adjusted AS (
          UPDATE wallets SET available_gold = ${availableGold}
          WHERE member_id = ${memberId} AND available_gold = 1000 AND reserved_gold = 0
          RETURNING member_id
        )
        UPDATE gold_supply SET outstanding_gold = outstanding_gold - (1000 - ${availableGold})
        WHERE id = 1 AND EXISTS (SELECT 1 FROM adjusted)
        RETURNING (SELECT member_id FROM adjusted)`;
      if (await query(sql) !== memberId) throw new Error('신규 테스트 회원의 지갑을 조정하지 못했습니다.');
    },
    async withWalletLock(memberId, submitBids) {
      assertTestIds(memberId);
      signal.throwIfAborted();
      const lockerName = 'smoke-wallet-' + randomUUID();
      const locker = docker(['exec', '-i', '--env', `PGAPPNAME=${lockerName}`, name, ...psql]);
      // 관찰 중 연결이 먼저 종료돼도 오류를 보관하고, 락 범위를 벗어날 때 종료 결과를 확인한다.
      const finished = locker.then(({ stdout }) => ({ memberId: stdout.trim() }), error => ({ error }));
      const input = locker.child.stdin;
      input.on('error', () => {});
      await using lockCleanup = new globalThis.AsyncDisposableStack();
      lockCleanup.defer(async () => {
        input.end('ROLLBACK;\n');
        const result = await finished;
        if (result.memberId !== memberId) {
          throw new Error('테스트 지갑 락 연결이 정상 종료되지 않았습니다.', { cause: result.error });
        }
      });
      input.write(`BEGIN;
        SET LOCAL transaction_timeout = '7s';
        SELECT member_id FROM wallets WHERE member_id = ${memberId} FOR NO KEY UPDATE;\n`);

      const lockerPid = await waitFor('테스트 지갑 락', 3, signal, () => query(`SELECT pid FROM pg_stat_activity
        WHERE datname = current_database() AND application_name = '${lockerName}'
          AND state = 'idle in transaction' AND query LIKE 'SELECT member_id FROM wallets%FOR NO KEY UPDATE%'`, 1_000), 40);
      assertTestIds(lockerPid);

      return await submitBids(async () => {
        // 두 번째 입찰은 첫 번째 대기자의 튜플 락을 기다릴 수 있어 차단 관계를 따라간다.
        const sql = `WITH RECURSIVE wallet_waiters(pid) AS (
          SELECT ${lockerPid}::integer
          UNION
          SELECT activity.pid FROM wallet_waiters blocker
          JOIN pg_stat_activity activity ON blocker.pid = ANY(pg_blocking_pids(activity.pid))
          WHERE activity.datname = current_database() AND activity.wait_event_type = 'Lock'
            AND EXISTS (SELECT FROM pg_locks l WHERE l.pid = activity.pid AND l.granted
                        AND l.relation = 'wallets'::regclass AND l.mode = 'RowShareLock')
        )
        SELECT pid FROM wallet_waiters WHERE pid <> ${lockerPid} ORDER BY pid`;
        return waitFor('같은 지갑을 기다리는 두 입찰', 1.5, signal, async () => {
          const waitingPids = (await query(sql, 700)).split('\n');
          return waitingPids.length === 2 ? waitingPids : null;
        }, 30);
      });
    },
    ...auctionFixtures(query),
    async expireAuctionWithoutBids({ auctionId, sellerId, itemId }) {
      assertTestIds(auctionId, sellerId, itemId);
      // 유예와 입찰 기간을 보존한 채 시각을 앞당긴다. 상태 변경은 실제 배치가 수행한다.
      const sql = `WITH cutoff AS (SELECT statement_timestamp() - interval '1 second' AS ends_at)
        UPDATE auctions a
        SET listed_at = cutoff.ends_at - (a.ends_at - a.listed_at),
            starts_at = cutoff.ends_at - (a.ends_at - a.starts_at),
            ends_at = cutoff.ends_at
        FROM cutoff
        WHERE a.id = ${auctionId} AND a.seller_id = ${sellerId} AND a.item_id = ${itemId}
          AND a.status = 'OPEN' AND a.starts_at > statement_timestamp() AND a.current_bid_id IS NULL
          AND NOT EXISTS (SELECT 1 FROM bids b WHERE b.auction_id = a.id)
        RETURNING a.id`;
      if (await query(sql) !== auctionId) throw new Error(`입찰 없는 테스트 경매 #${auctionId}의 마감 시각을 조정하지 못했습니다.`);
    },
  };
}
