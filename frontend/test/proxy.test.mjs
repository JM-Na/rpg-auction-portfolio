import assert from 'node:assert/strict';
import { once } from 'node:events';
import { createServer as createHttpServer } from 'node:http';
import { after, before, test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { createServer as createViteServer } from 'vite';

const appRoot = fileURLToPath(new URL('../', import.meta.url));
const loopback = '127.0.0.1';
const browserHeaders = { Accept: 'text/html' };
const sessionCookie = 'SESSION=local-test; Path=/; HttpOnly; SameSite=Lax';
const backend = createHttpServer(async (request, response) => {
  response.setHeader('Cache-Control', 'no-store');
  response.setHeader('Content-Type', 'application/json');

  if (request.url === '/auctions/not-found') {
    response.writeHead(404, { 'Content-Type': 'application/problem+json' });
    response.end(JSON.stringify({ code: 'AUCTION_NOT_FOUND' }));
    return;
  }

  if (request.url === '/auctions/unavailable') {
    response.writeHead(503, { 'Content-Type': 'application/problem+json', 'Retry-After': '1' });
    response.end(JSON.stringify({ code: 'AUCTION_QUERY_PROCESSING_TIMEOUT' }));
    return;
  }

  if (request.method === 'POST' && request.url === '/auctions') {
    let body = '';
    request.setEncoding('utf8');
    for await (const chunk of request) {
      body += chunk;
    }
    response.writeHead(201, { Location: '/auctions/42' });
    response.end(JSON.stringify({
      body,
      cookie: request.headers.cookie,
      csrfToken: request.headers['x-csrf-token'],
    }));
    return;
  }

  if (request.url === '/auth/login') {
    response.setHeader('Set-Cookie', sessionCookie);
  }
  response.end(JSON.stringify({ path: request.url }));
});

let vite;
let origin;

before(async () => {
  backend.listen(0, loopback);
  await once(backend, 'listening');

  const envKey = 'RPG_AUCTION_API_TARGET';
  const previousTarget = process.env[envKey];
  process.env[envKey] = `http://${loopback}:${backend.address().port}`;
  try {
    // 실제 개발 설정을 로드하고 임시 포트에서 시작한다.
    vite = await createViteServer({ root: appRoot, server: { port: 0 }, logLevel: 'silent' });
    await vite.listen();
    origin = `http://${loopback}:${vite.httpServer.address().port}`;
  } finally {
    if (previousTarget === undefined) {
      delete process.env[envKey];
    } else {
      process.env[envKey] = previousTarget;
    }
  }
});

after(async () => {
  try {
    await vite?.close();
  } finally {
    if (backend.listening) {
      const closed = once(backend, 'close');
      backend.close();
      await closed;
    }
  }
});

function localFetch(path, options) {
  return fetch(new URL(path, origin), { signal: AbortSignal.timeout(5000), ...options });
}

test('지정된 화면 경로에서 React 진입점을 제공한다', async () => {
  for (const path of ['/', '/market?q=sword&phase=WAITING', '/market/42', '/account', '/account/bids',
    '/account/inventory', '/account/wallet', '/login', '/signup']) {
    const response = await localFetch(path, { headers: browserHeaders });
    assert.equal(response.status, 200, path);
    assert.match(response.headers.get('content-type'), /^text\/html/);
    assert.match(await response.text(), /<div id="root"><\/div>/);
  }
});

test('화면과 API 이름이 비슷한 다른 경로는 404를 유지한다', async () => {
  for (const path of ['/marketplace', '/auctions-old', '/unmapped']) {
    const response = await localFetch(path, { headers: browserHeaders });
    assert.equal(response.status, 404, path);
    await response.text();
  }
});

test('API 접두사와 검색 쿼리를 원래 경로로 백엔드에 전달한다', async () => {
  for (const path of ['/auctions?q=%EA%B2%80%20%25&phase=BIDDING', '/auth/csrf', '/me/bids', '/me/items?cursor=abc', '/members']) {
    const response = await localFetch(path);
    assert.equal(response.status, 200, path);
    assert.deepEqual(await response.json(), { path });
  }
});

test('HTML을 요청해도 API 404와 Problem Details를 그대로 반환한다', async () => {
  const response = await localFetch('/auctions/not-found', { headers: browserHeaders });
  assert.equal(response.status, 404);
  assert.equal(response.headers.get('content-type'), 'application/problem+json');
  assert.deepEqual(await response.json(), { code: 'AUCTION_NOT_FOUND' });
});

test('요청 본문과 세션·CSRF 헤더 및 응답 헤더를 보존한다', async () => {
  const body = JSON.stringify({ itemId: '42' });
  const response = await localFetch('/auctions', {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      Cookie: 'SESSION=local-test',
      'X-CSRF-TOKEN': 'test-csrf',
    },
    body,
  });
  assert.equal(response.status, 201);
  assert.equal(response.headers.get('location'), '/auctions/42');
  assert.equal(response.headers.get('cache-control'), 'no-store');
  assert.deepEqual(await response.json(), { body, cookie: 'SESSION=local-test', csrfToken: 'test-csrf' });

  const login = await localFetch('/auth/login', { method: 'POST' });
  assert.deepEqual(login.headers.getSetCookie(), [sessionCookie]);
  await login.json();
});

test('일시적 API 오류의 상태와 Retry-After를 보존한다', async () => {
  const response = await localFetch('/auctions/unavailable');
  assert.equal(response.status, 503);
  assert.equal(response.headers.get('content-type'), 'application/problem+json');
  assert.equal(response.headers.get('retry-after'), '1');
  assert.equal(response.headers.get('cache-control'), 'no-store');
  assert.deepEqual(await response.json(), { code: 'AUCTION_QUERY_PROCESSING_TIMEOUT' });
});
