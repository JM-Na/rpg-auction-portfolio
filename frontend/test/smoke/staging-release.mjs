import assert from 'node:assert/strict';
import { createHash, randomUUID } from 'node:crypto';
import { appendFile, readFile } from 'node:fs/promises';
import { get } from 'node:https';
import { join } from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';
import { chromium, expect } from '@playwright/test';
import {
  assertWallet, durationHours, firstBidGold, initialGold, inventoryPath, loginFrom, loginSeller, readInventory,
  registerAuction, requestJson, signUp, timeout, verifyBid, waitForSettlement,
} from './auction.mjs';
import { stagingLogDirectory, startStaging } from './staging-environment.mjs';

const marketPath = '/market';
const salesPath = '/account/auctions?phase=SOLD';
const heldBidGold = 200;

async function staticFiles(release) {
  const html = await readFile(release.index);
  const entries = [...html.toString('utf8').matchAll(/<script\b[^>]*\bsrc="(\/assets\/[A-Za-z0-9._-]+-[A-Za-z0-9_-]+\.js)"/g)];
  assert.equal(entries.length, 1, release.sha + ' HTML에서 Vite 진입 JS를 식별합니다.');
  const [, asset] = entries[0];
  const assetBytes = await readFile(join(release.directory, 'web', asset.slice(1)));
  const assetHash = createHash('sha256').update(assetBytes).digest('hex');
  return { html, asset, assetHash };
}

function httpsGet(baseURL, ca, path, headers, signal) {
  return new Promise((resolve, reject) => {
    const options = { ca, headers, signal: AbortSignal.any([signal, AbortSignal.timeout(timeout)]) };
    get(new URL(path, baseURL), options, async response => {
      try {
        const chunks = [];
        for await (const chunk of response) chunks.push(chunk);
        resolve({ status: response.statusCode, headers: response.headers, body: Buffer.concat(chunks) });
      } catch (error) {
        reject(error);
      }
    }).on('error', reject);
  });
}

async function verifyRelease(environment, pages, files, reload, signal) {
  const { baseURL, htmlSize, htmlMtime, cert } = environment;
  const ca = await readFile(cert);
  const assetURL = baseURL + files.asset;
  for (const page of pages) {
    const [script, api, document] = await Promise.all([
      page.waitForResponse(response => response.url() === assetURL).catch(error => {
        throw new Error('브라우저에서 현재 릴리스의 진입 JS 응답을 받지 못했습니다. ' + files.asset, { cause: error });
      }),
      page.waitForResponse(response => {
        const url = new URL(response.url());
        return url.origin === baseURL && url.pathname === '/auctions' && response.request().method() === 'GET';
      }).catch(error => {
        throw new Error('브라우저에서 동일 출처 경매 목록 API 응답을 받지 못했습니다.', { cause: error });
      }),
      reload ? page.reload() : page.goto(marketPath),
    ]);
    assert.equal(page.url(), baseURL + marketPath, '같은 HTTPS 출처의 경매 목록');
    assert.equal(document?.status(), 200, '브라우저 HTML 응답');
    assert.ok((await document.body()).equals(files.html), '같은 탭에서 현재 릴리스 HTML을 받습니다.');
    assert.equal(script.status(), 200, '브라우저 진입 JS 응답');
    assert.equal(api.status(), 200, '브라우저의 동일 출처 경매 API 응답');
    assert.ok(Array.isArray((await api.json()).items), '동일 출처 경매 API 목록');
    await expect(page.locator('script[type="module"][src]')).toHaveAttribute('src', files.asset);
    await expect(page.getByRole('heading', { name: '경매 목록', exact: true })).toBeVisible();
  }

  // 수정 전 Nginx는 크기와 mtime에서 같은 ETag를 계산했다. 두 검증자를 각각 보낸다.
  const legacyEtag = '"' + (htmlMtime.getTime() / 1_000).toString(16) + '-' + htmlSize.toString(16) + '"';
  const headers = [{}, { 'If-None-Match': legacyEtag }, { 'If-Modified-Since': htmlMtime.toUTCString() }];
  for (const conditional of headers) {
    const document = await httpsGet(baseURL, ca, marketPath, conditional, signal);
    assert.equal(document.status, 200, '현재 HTML의 HTTPS 응답 ' + JSON.stringify(conditional));
    assert.ok(document.body.equals(files.html), '조건부 요청도 현재 릴리스 HTML을 받습니다.');
    assert.equal(document.headers['cache-control'], 'no-store');
    assert.equal(document.headers.etag, undefined, 'HTML ETag 비활성화');
    assert.equal(document.headers['last-modified'], htmlMtime.toUTCString());
  }
  const asset = await httpsGet(baseURL, ca, files.asset, {}, signal);
  assert.equal(asset.status, 200, '현재 릴리스의 해시 JS 응답');
  assert.equal(asset.headers['cache-control'], 'public, max-age=31536000, immutable');
  assert.equal(createHash('sha256').update(asset.body).digest('hex'), files.assetHash, '배포된 진입 JS 해시');
}

async function readFlyway(environment) {
  const history = await environment.query(`
    SELECT coalesce(json_agg(history ORDER BY installed_rank), '[]'::json)
    FROM (
      SELECT installed_rank, version, type, script, checksum, success
      FROM public.flyway_schema_history
    ) history
  `);
  return JSON.parse(history);
}

async function postAs(account, path, data) {
  const csrf = await requestJson(account.page.request, 'GET', '/auth/csrf', 200);
  assert.equal(csrf.memberId, account.memberId, '검증용 거래를 제출하는 세션 회원');
  return requestJson(account.page.request, 'POST', path, 201, {
    headers: { [csrf.headerName]: csrf.token },
    data: { ...data, requestId: randomUUID() },
  });
}

async function registerItemAs(seller, itemId, startingBidGold) {
  const receipt = await postAs(seller, '/auctions', { itemId, startingBidGold, durationHours });
  assert.equal(receipt.itemId, itemId, '검증용으로 등록한 아이템 ID');
  assert.equal(receipt.startingBidGold, startingBidGold);
  return { auctionId: receipt.auctionId, itemId, sellerId: seller.memberId };
}

async function bidAs(bidder, auctionId, amount) {
  const bid = await postAs(bidder, '/auctions/' + auctionId + '/bids', { amount });
  assert.equal(bid.auctionId, auctionId);
  assert.equal(bid.amount, amount);
  return bid;
}

async function loginFixture({ page, memberId, loginId, password }) {
  const csrf = await requestJson(page.request, 'GET', '/auth/csrf', 200);
  const session = await requestJson(page.request, 'POST', '/auth/login', 200, {
    headers: { [csrf.headerName]: csrf.token }, data: { loginId, password },
  });
  assert.equal(session.memberId, memberId);
}

async function seedHolding(environment, seller, bidder, soldItemId) {
  // 정산된 아이템을 보존하고 낙찰자의 기존 아이템으로 반대 방향의 예약 Gold를 만든다.
  const items = await readInventory(bidder.page, bidder.memberId);
  const item = items.find(entry => entry.itemId !== soldItemId && entry.status === 'AVAILABLE');
  assert.ok(item, '미정산 경매에 사용할 기존 아이템');
  const auction = await registerItemAs(bidder, item.itemId, heldBidGold);
  await environment.openAuction(auction);
  const bid = await bidAs(seller, auction.auctionId, heldBidGold);
  return { ...auction, bidId: bid.bidId, acceptedAt: bid.acceptedAt };
}

function existingTradeFields(response, baseline) {
  // 새 객체 필드는 허용한다. 목록은 응답의 개수와 순서를 유지해 기존 행의 추가·삭제·이동을 감지한다.
  if (Array.isArray(response) && Array.isArray(baseline)) {
    return response.map((entry, index) => existingTradeFields(entry, baseline[index]));
  }
  if (response && baseline && typeof response === 'object' && typeof baseline === 'object'
      && !Array.isArray(response) && !Array.isArray(baseline)) {
    return Object.fromEntries(Object.entries(response)
      .filter(([field]) => Object.hasOwn(baseline, field))
      .map(([field, value]) => [field, existingTradeFields(value, baseline[field])]));
  }
  return response;
}

async function readTrade(environment, seller, bidder, auction, held) {
  const { auctionId, itemId } = auction;
  const detail = await requestJson(seller.page.request, 'GET', '/auctions/' + auctionId, 200);
  const sales = await requestJson(seller.page.request, 'GET', '/me/auctions?phase=SOLD', 200);
  const bids = await requestJson(bidder.page.request, 'GET', '/me/bids', 200);
  const reserved = held ? heldBidGold : 0;
  // 지갑의 원본 응답은 스냅샷에 보관하고 여기서는 회원과 잔액 계약을 검증한다.
  const walletOptions = { allowAdditionalFields: true };
  const sellerWallet = await assertWallet(seller.page, seller.memberId, initialGold + firstBidGold - reserved, reserved, walletOptions);
  const bidderWallet = await assertWallet(bidder.page, bidder.memberId, initialGold - firstBidGold, 0, walletOptions);
  const sellerItems = await readInventory(seller.page, seller.memberId);
  const bidderItems = await readInventory(bidder.page, bidder.memberId);
  assert.equal(await environment.readItemOwner(itemId), bidder.memberId, 'DB 낙찰 아이템 소유자');
  assert.ok(!sellerItems.some(item => item.itemId === itemId), '판매자에게 낙찰 아이템이 남지 않았습니다.');
  const wonItems = bidderItems.filter(item => item.itemId === itemId);
  assert.equal(wonItems.length, 1, '낙찰자의 같은 아이템은 한 건입니다.');
  assert.equal(wonItems[0].status, 'AVAILABLE');
  let pending;
  if (held) {
    const listing = await requestJson(bidder.page.request, 'GET', '/auctions/' + held.auctionId, 200);
    assert.equal(listing.status, 'OPEN');
    assert.equal(listing.phase, 'BIDDING');
    assert.equal(listing.highestBidGold, heldBidGold);
    const history = await requestJson(seller.page.request, 'GET', '/me/bids', 200);
    assert.equal(history.memberId, seller.memberId);
    const expectedBids = [{
      bidId: held.bidId, auctionId: held.auctionId, amount: heldBidGold, acceptedAt: held.acceptedAt,
    }];
    assert.deepEqual(existingTradeFields(history.items, expectedBids), expectedBids, '예약 Gold를 만든 입찰 내역');
    const holding = bidderItems.find(item => item.itemId === held.itemId);
    assert.equal(holding?.status, 'AUCTION_HELD');
    assert.equal(holding.holdingAuctionId, held.auctionId);
    assert.equal(await environment.readItemOwner(held.itemId), bidder.memberId, 'DB 보관 아이템 소유자');
    pending = { listing, history, holding };
  }
  return { detail, sales, bids, sellerWallet, bidderWallet, sellerItems, bidderItems, pending };
}

async function seedTrade(environment, sellerPage, bidderPage, { checkHolding, signal }) {
  const seller = { page: sellerPage, ...await signUp(sellerPage, 'release_seller', '전환 검증 판매자') };
  const bidder = { page: bidderPage, ...await signUp(bidderPage, 'release_bidder', '전환 검증 입찰자') };
  let auction;
  let bid;
  if (checkHolding) {
    // 기준 거래 두 건은 실제 HTTPS API로 준비하고 전환 뒤에는 브라우저 로그인 흐름을 검증한다.
    await loginFixture(seller);
    await loginFixture(bidder);
    const [item] = await readInventory(sellerPage, seller.memberId);
    assert.equal(item?.status, 'AVAILABLE', '정산용 가입 지급 아이템');
    auction = await registerItemAs(seller, item.itemId, firstBidGold);
    await environment.openAuction(auction);
    bid = await bidAs(bidder, auction.auctionId, firstBidGold);
  } else {
    await loginSeller(sellerPage, seller);
    auction = await registerAuction(sellerPage, seller.memberId);
    await environment.openAuction(auction);
    // 브라우저의 등록과 입찰은 Nginx의 동일 출처 CSRF 한도를 공유한다.
    await delay(12_000, undefined, { signal });
    bid = await verifyBid(bidder, auction, firstBidGold);
  }
  await environment.expireAuction({ ...auction, bidId: bid.bidId, bidderId: bidder.memberId });
  const detail = await waitForSettlement(sellerPage, auction.auctionId, 'SOLD');
  assert.equal(detail.highestBidGold, firstBidGold);
  const held = checkHolding ? await seedHolding(environment, seller, bidder, auction.itemId) : undefined;
  const trade = await readTrade(environment, seller, bidder, auction, held);
  assert.equal(trade.sales.memberId, seller.memberId);
  const [sale] = trade.sales.items;
  assert.equal(sale.auctionId, auction.auctionId);
  assert.equal(sale.phase, 'SOLD');
  assert.equal(sale.finalizedAt, detail.finalizedAt);
  assert.equal(trade.bids.memberId, bidder.memberId);
  const expectedBids = [{
    bidId: bid.bidId, auctionId: auction.auctionId, amount: firstBidGold, acceptedAt: bid.acceptedAt,
  }];
  assert.deepEqual(existingTradeFields(trade.bids.items, expectedBids), expectedBids, '정산된 경매의 입찰 내역');
  return { seller, bidder, auction, held, trade };
}

async function verifyTradeAfterRestart(environment, { seller, bidder, auction, held, trade }, { allowAdditionalFields }) {
  for (const [account, path] of [[seller, salesPath], [bidder, inventoryPath]]) {
    const session = await requestJson(account.page.request, 'GET', '/me/wallet', 401);
    assert.equal(session.code, 'AUTH_REQUIRED', '기존 세션은 Spring 재기동으로 종료됩니다.');
    await account.page.goto(path);
    await loginFrom(account.page, account, path);
  }
  const after = await readTrade(environment, seller, bidder, auction, held);
  const comparable = allowAdditionalFields ? existingTradeFields(after, trade) : after;
  assert.deepEqual(comparable, trade, '전환 전후의 낙찰 결과·입찰·잔액·아이템 데이터');
  const row = seller.page.getByRole('list', { name: '판매 경매' }).getByRole('listitem');
  await expect(row.getByText('낙찰 완료', { exact: true })).toBeVisible();
  await expect(row.getByText(firstBidGold + ' Gold', { exact: true })).toBeVisible();
  await expect(row.locator('time[datetime=' + JSON.stringify(trade.detail.finalizedAt) + ']')).toBeVisible();
  return '낙찰 경매 #' + auction.auctionId + ' · ' + firstBidGold + ' Gold · 아이템 #' + auction.itemId
    + ' · 가용/예약/총 Gold ' + [after.sellerWallet, after.bidderWallet].map(wallet =>
      [wallet.availableGold, wallet.reservedGold, wallet.totalGold].join('/')).join(' · ');
}

async function verifyRollbackWrite(environment, { seller, bidder, auction, trade }) {
  // 보존 대조를 끝낸 뒤 새 테스트 경매를 등록해 이전 앱의 기존 쓰기 계약을 확인한다.
  const registered = await registerItemAs(bidder, auction.itemId, firstBidGold);
  assert.notEqual(registered.auctionId, auction.auctionId);
  const item = (await readInventory(bidder.page, bidder.memberId)).find(entry => entry.itemId === auction.itemId);
  assert.equal(item?.status, 'AUCTION_HELD');
  assert.equal(item.holdingAuctionId, registered.auctionId);
  assert.equal(await environment.readItemOwner(auction.itemId), bidder.memberId);
  for (const [account, wallet] of [[seller, trade.sellerWallet], [bidder, trade.bidderWallet]]) {
    const after = await requestJson(account.page.request, 'GET', '/me/wallet', 200);
    assert.deepEqual(after, wallet, '이전 앱의 추가 판매 등록 후 지갑 보존');
  }
}

function failureMessage(error) {
  if (error instanceof globalThis.SuppressedError) {
    return failureMessage(error.suppressed) + '\n임시 서비스 정리 오류: ' + failureMessage(error.error);
  }
  return error.message;
}

async function recordFlywayState(environment, name, log) {
  const state = {
    database: await environment.dbState(),
    history: await readFlyway(environment),
    schemaHash: await environment.schemaHash(),
  };
  await log(name + ' PostgreSQL ' + JSON.stringify(state.database) + ' · 스키마 SHA-256 ' + state.schemaHash);
  await log(name + ' Flyway ' + JSON.stringify(state.history));
  return state;
}

async function runStages(environment, resources, signal, checkOnly, migrationPlan, log, begin) {
  const [previous, next] = environment.releases;
  const [previousFiles, nextFiles] = await Promise.all(environment.releases.map(staticFiles));
  if (!checkOnly && !migrationPlan) {
    assert.notEqual(previousFiles.asset, nextFiles.asset, '서로 다른 해시 JS를 포함한 두 프론트 릴리스를 준비하세요.');
    assert.notEqual(previousFiles.assetHash, nextFiles.assetHash, '두 진입 JS 내용이 달라야 전환을 확인할 수 있습니다.');
  }
  if (migrationPlan) {
    assert.notEqual(previous.jarHash, next.jarHash, '신규 Flyway 계획을 담은 다른 JAR가 필요합니다.');
  }
  const browser = await chromium.launch({ timeout: 15_000 });
  resources.defer(() => browser.close());
  const closeBrowser = () => { void browser.close().catch(() => {}); };
  signal.addEventListener('abort', closeBrowser, { once: true });
  resources.defer(() => signal.removeEventListener('abort', closeBrowser));
  // 임시 인증서만 사용하는 격리 브라우저다. 별도 HTTPS 검증은 생성한 인증서로 신뢰를 확인한다.
  const pages = [];
  for (let i = 0; i < (checkOnly ? 1 : 2); ++i) {
    const context = await browser.newContext({ baseURL: environment.baseURL, ignoreHTTPSErrors: true });
    const page = await context.newPage();
    page.setDefaultTimeout(timeout);
    pages.push(page);
  }

  const steps = checkOnly ? [['스테이징 HTTPS', previous, previousFiles]] : [
    ['이전 릴리스', previous, previousFiles],
    ['신규 릴리스', next, nextFiles],
    ['롤백', previous, previousFiles],
  ];
  let baseline;
  let lastState = { history: [] };
  for (const [index, [name, release, files]] of steps.entries()) {
    const rollback = index === 2;
    await begin(name + ' ' + release.sha);
    await environment.deploy(release, { pauseSettlement: Boolean(migrationPlan) && index > 0 });
    const state = migrationPlan
      ? await recordFlywayState(environment, name, log)
      : { history: await readFlyway(environment) };
    assert.ok(state.history.length > 0 && state.history.every(row => row.success), '성공한 Flyway 이력');
    if (rollback) {
      // 신규 마이그레이션까지 포함한 전체 이력과 적용된 스키마를 복귀 전 상태와 대조한다.
      assert.deepEqual(state, lastState, '롤백 전후의 Flyway 전체 이력·스키마·데이터 볼륨');
    } else {
      assert.deepEqual(state.history.slice(0, lastState.history.length), lastState.history,
        '전환 전 Flyway 이력과 체크섬 보존');
      if (index === 1 && migrationPlan) {
        const applied = state.history.slice(lastState.history.length).map(({ version, script }) => ({ version, script }));
        assert.deepEqual(applied, migrationPlan, '계획한 마이그레이션만 적용합니다.');
      }
    }
    lastState = state;
    await verifyRelease(environment, pages, files, Boolean(baseline), signal);
    await log('통과 ' + name + ' ' + release.sha + ' · JAR ' + release.jarHash + ' · JS ' + files.asset);

    if (!checkOnly && index === 0) {
      await begin('기준 거래 자동 정산 ' + release.sha);
      baseline = await seedTrade(environment, ...pages, { checkHolding: Boolean(migrationPlan), signal });
      await log('통과 기준 거래 자동 정산 ' + release.sha);
      for (const page of pages) await page.goto(marketPath);
    }
    if (rollback || (migrationPlan && index === 1)) {
      const tradeTest = name + ' 후 재로그인·거래 조회 ' + release.sha;
      await begin(tradeTest);
      await log(await verifyTradeAfterRestart(environment, baseline, { allowAdditionalFields: !rollback }));
      await log('통과 ' + tradeTest);
      if (!rollback) {
        for (const page of pages) await page.goto(marketPath);
      }
    }
  }
  if (migrationPlan) {
    await begin('이전 앱의 판매 등록 ' + previous.sha);
    await verifyRollbackWrite(environment, baseline);
    await log('통과 이전 앱의 판매 등록 ' + previous.sha);
  }
  signal.throwIfAborted();
}

const args = process.argv.slice(2);
const checkOnly = args[0] === '--check';
const flywayRollback = args[0] === '--flyway-rollback';
const [firstPath, secondPath, ...extra] = checkOnly || flywayRollback ? args.slice(1) : args;
const entries = flywayRollback ? extra.map(entry => /^(\d+(?:\.\d+)*):(V[^:/\\]+__[^:/\\]+\.sql)$/.exec(entry)) : [];
const invalidPlan = flywayRollback ? entries.length === 0 || entries.includes(null) : extra.length > 0;
if (!firstPath || (!checkOnly && !secondPath) || invalidPlan) {
  console.error('사용법 npm --prefix frontend run test:staging-release -- <이전 릴리스 디렉터리> <신규 릴리스 디렉터리>');
  console.error('Flyway 사용법 npm --prefix frontend run test:staging-release -- --flyway-rollback <이전> <신규> <버전:SQL 파일명> [...]');
  console.error('사용법 npm --prefix frontend run test:staging-https -- <릴리스 디렉터리> [검증용 Compose 파일]');
  process.exitCode = 1;
} else {
  const directory = await stagingLogDirectory(checkOnly);
  const controller = new AbortController();
  const { signal } = controller;
  const interrupt = () => controller.abort(new Error('스테이징 검증 실행을 중단했습니다.'));
  process.once('SIGINT', interrupt);
  process.once('SIGTERM', interrupt);
  console.log('실행 로그 ' + directory);
  let stage = '릴리스·실행 환경 준비';
  async function log(message) {
    await appendFile(join(directory, 'result.log'), message + '\n');
    console.log(message);
  }
  async function begin(name) {
    stage = name;
    await log('시작 ' + stage);
  }
  const migrationPlan = flywayRollback ? entries.map(([, version, script]) => ({ version, script })) : undefined;
  const releasePaths = checkOnly ? [firstPath] : [firstPath, secondPath];
  await log('입력 릴리스 ' + releasePaths.join(' → '));
  if (migrationPlan) await log('계획 Flyway ' + JSON.stringify(migrationPlan));
  try {
    await using resources = new globalThis.AsyncDisposableStack();
    const environment = await startStaging(resources, signal, directory, releasePaths, checkOnly ? secondPath : undefined);
    await log('격리 Compose 프로젝트 ' + environment.project + ' · 볼륨 ' + environment.volume);
    try {
      await runStages(environment, resources, signal, checkOnly, migrationPlan, log, begin);
    } catch (error) {
      if (flywayRollback) {
        // 격리 DB가 내려가기 전에 실패 시점의 Flyway 이력과 볼륨 증거를 남긴다.
        await environment.stopWeb().catch(cause => log('실패 후 HTTPS 중지 확인 오류 · ' + failureMessage(cause)));
        await recordFlywayState(environment, '실패 시점', log)
          .catch(cause => log('실패 시점 DB 증거 수집 오류 · ' + failureMessage(cause)));
      }
      throw error;
    }
    stage = '임시 서비스 정리 ' + environment.releases[0].sha;
  } catch (error) {
    const message = '실패 ' + stage + '\n' + failureMessage(error);
    await appendFile(join(directory, 'result.log'), message + '\n');
    console.error(message);
    if (flywayRollback) await log('릴리스 판단 배포 보류 · ' + stage);
    process.exitCode = 1;
  } finally {
    process.removeListener('SIGINT', interrupt);
    process.removeListener('SIGTERM', interrupt);
  }
  if (!process.exitCode) {
    const name = checkOnly ? '스테이징 HTTPS' : 'HTTPS 스테이징 릴리스 전환·롤백';
    await log(name + ' 검증 통과 · 임시 서비스 종료');
    if (flywayRollback) await log('릴리스 판단 배포 가능 · 이 리허설의 검증 범위 통과');
  }
}
