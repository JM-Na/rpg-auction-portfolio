import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { appendFile, readFile } from 'node:fs/promises';
import { get } from 'node:https';
import { join } from 'node:path';
import { chromium, expect } from '@playwright/test';
import {
  assertWallet, firstBidGold, initialGold, inventoryPath, loginFrom, loginSeller, readInventory,
  registerAuction, requestJson, signUp, timeout, verifyBid, waitForSettlement,
} from './auction.mjs';
import { stagingLogDirectory, startStaging } from './staging-environment.mjs';

const marketPath = '/market';
const salesPath = '/account/auctions?phase=SOLD';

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
  const applied = await environment.query("SELECT version || ':' || checksum FROM flyway_schema_history WHERE success ORDER BY installed_rank");
  assert.notEqual(applied, '', 'Flyway 마이그레이션 이력');
  return applied.split('\n');
}

async function readTrade(environment, seller, bidder, auction) {
  const { auctionId, itemId } = auction;
  const detail = await requestJson(seller.page.request, 'GET', '/auctions/' + auctionId, 200);
  const sales = await requestJson(seller.page.request, 'GET', '/me/auctions?phase=SOLD', 200);
  const bids = await requestJson(bidder.page.request, 'GET', '/me/bids', 200);
  const sellerWallet = await assertWallet(seller.page, seller.memberId, initialGold + firstBidGold, 0);
  const bidderWallet = await assertWallet(bidder.page, bidder.memberId, initialGold - firstBidGold, 0);
  const sellerItems = await readInventory(seller.page, seller.memberId);
  const bidderItems = await readInventory(bidder.page, bidder.memberId);
  assert.equal(await environment.readItemOwner(itemId), bidder.memberId, 'DB 낙찰 아이템 소유자');
  assert.ok(!sellerItems.some(item => item.itemId === itemId), '판매자에게 낙찰 아이템이 남지 않았습니다.');
  const wonItems = bidderItems.filter(item => item.itemId === itemId);
  assert.equal(wonItems.length, 1, '낙찰자의 같은 아이템은 한 건입니다.');
  assert.equal(wonItems[0].status, 'AVAILABLE');
  return { detail, sales, bids, sellerWallet, bidderWallet, sellerItems, bidderItems };
}

async function seedTrade(environment, sellerPage, bidderPage) {
  const seller = { page: sellerPage, ...await signUp(sellerPage, 'release_seller', '전환 검증 판매자') };
  const bidder = { page: bidderPage, ...await signUp(bidderPage, 'release_bidder', '전환 검증 입찰자') };
  await loginSeller(sellerPage, seller);
  const auction = await registerAuction(sellerPage, seller.memberId);
  await environment.openAuction(auction);
  const bid = await verifyBid(bidder, auction, firstBidGold);
  await environment.expireAuction({ ...auction, bidId: bid.bidId, bidderId: bidder.memberId });
  const detail = await waitForSettlement(sellerPage, auction.auctionId, 'SOLD');
  assert.equal(detail.highestBidGold, firstBidGold);
  const trade = await readTrade(environment, seller, bidder, auction);
  assert.equal(trade.sales.memberId, seller.memberId);
  const [sale] = trade.sales.items;
  assert.equal(sale.auctionId, auction.auctionId);
  assert.equal(sale.phase, 'SOLD');
  assert.equal(sale.finalizedAt, detail.finalizedAt);
  assert.equal(trade.bids.memberId, bidder.memberId);
  assert.deepEqual(trade.bids.items, [{
    bidId: bid.bidId, auctionId: auction.auctionId, amount: firstBidGold, acceptedAt: bid.acceptedAt,
  }]);
  return { seller, bidder, auction, trade };
}

async function verifyRollback(environment, { seller, bidder, auction, trade }) {
  for (const [account, path] of [[seller, salesPath], [bidder, inventoryPath]]) {
    const session = await requestJson(account.page.request, 'GET', '/me/wallet', 401);
    assert.equal(session.code, 'AUTH_REQUIRED', '기존 세션은 Spring 재기동으로 종료됩니다.');
    await account.page.goto(path);
    await loginFrom(account.page, account, path);
  }
  const after = await readTrade(environment, seller, bidder, auction);
  assert.deepEqual(after, trade, '롤백 전후의 낙찰 결과·입찰·잔액·아이템 데이터');
  const row = seller.page.getByRole('list', { name: '판매 경매' }).getByRole('listitem');
  await expect(row.getByText('낙찰 완료', { exact: true })).toBeVisible();
  await expect(row.getByText(firstBidGold + ' Gold', { exact: true })).toBeVisible();
  await expect(row.locator('time').last()).toHaveAttribute('datetime', trade.detail.finalizedAt);
  console.log('낙찰 경매 #' + auction.auctionId + ' · ' + firstBidGold + ' Gold · 아이템 #' + auction.itemId
    + ' · 판매자/낙찰자 잔액 ' + after.sellerWallet.availableGold + '/' + after.bidderWallet.availableGold + ' Gold');
}

function failureMessage(error) {
  if (error instanceof globalThis.SuppressedError) {
    return failureMessage(error.suppressed) + '\n임시 서비스 정리 오류: ' + failureMessage(error.error);
  }
  return error.message;
}

const args = process.argv.slice(2);
const checkOnly = args[0] === '--check';
const [firstPath, secondPath, ...extra] = checkOnly ? args.slice(1) : args;
if (!firstPath || (!checkOnly && !secondPath) || extra.length) {
  console.error('사용법 npm --prefix frontend run test:staging-release -- <이전 릴리스 디렉터리> <신규 릴리스 디렉터리>');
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
  const releasePaths = checkOnly ? [firstPath] : [firstPath, secondPath];
  await log('입력 릴리스 ' + releasePaths.join(' → '));
  try {
    await using resources = new globalThis.AsyncDisposableStack();
    const environment = await startStaging(resources, signal, directory, releasePaths, checkOnly ? secondPath : undefined);
    await log('격리 Compose 프로젝트 ' + environment.project + ' · 볼륨 ' + environment.volume);
    const [previous, next] = environment.releases;
    const [previousFiles, nextFiles] = await Promise.all(environment.releases.map(staticFiles));
    if (!checkOnly) {
      assert.notEqual(previousFiles.asset, nextFiles.asset, '서로 다른 해시 JS를 포함한 두 프론트 릴리스를 준비하세요.');
      assert.notEqual(previousFiles.assetHash, nextFiles.assetHash, '두 진입 JS 내용이 달라야 전환을 확인할 수 있습니다.');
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
    let flyway = [];
    for (const [name, release, files] of steps) {
      stage = name + ' ' + release.sha;
      await log('시작 ' + stage);
      await environment.deploy(release);
      const applied = await readFlyway(environment);
      assert.deepEqual(applied.slice(0, flyway.length), flyway, '전환 전 Flyway 이력과 체크섬 보존');
      flyway = applied;
      await verifyRelease(environment, pages, files, Boolean(baseline), signal);
      await log('통과 ' + stage + ' · JAR ' + release.jarHash + ' · JS ' + files.asset);
      if (!checkOnly && !baseline) {
        stage = '기준 거래 자동 정산 ' + release.sha;
        await log('시작 ' + stage);
        baseline = await seedTrade(environment, ...pages);
        await log('통과 ' + stage);
        for (const page of pages) await page.goto(marketPath);
      }
    }
    if (!checkOnly) {
      stage = '롤백 후 재로그인·거래 조회 ' + previous.sha;
      await verifyRollback(environment, baseline);
      await log('통과 ' + stage);
    }
    signal.throwIfAborted();
    stage = '임시 서비스 정리 ' + previous.sha;
  } catch (error) {
    const message = '실패 ' + stage + '\n' + failureMessage(error);
    await appendFile(join(directory, 'result.log'), message + '\n');
    console.error(message);
    process.exitCode = 1;
  } finally {
    process.removeListener('SIGINT', interrupt);
    process.removeListener('SIGTERM', interrupt);
  }
  if (!process.exitCode) {
    const name = checkOnly ? '스테이징 HTTPS' : 'HTTPS 스테이징 릴리스 전환·롤백';
    await log(name + ' 검증 통과 · 임시 서비스 종료');
  }
}
