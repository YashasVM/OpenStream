import assert from 'node:assert/strict';
import test from 'node:test';
import { mkdtemp, readFile, readdir, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { request } from 'node:http';
import { createRelay } from './server.mjs';

async function fixture(t, options = {}) {
  const dataDir = await mkdtemp(join(tmpdir(), 'openstream-irl-'));
  const f = { dataDir };
  f.start = async () => {
    f.relay = await createRelay({ dataDir, adminToken: 'test-admin', ...options });
    await new Promise(resolve => f.relay.server.listen(0, '127.0.0.1', resolve));
    f.origin = `http://127.0.0.1:${f.relay.server.address().port}`;
  };
  await f.start();
  t.after(async () => { await f.relay.close(); await rm(dataDir, { recursive: true, force: true }); });
  f.call = (path, init) => fetch(f.origin + path, init);
  const created = await f.call('/api/sessions', { method: 'POST', headers: { Authorization: 'Bearer test-admin' } });
  assert.equal(created.status, 201);
  Object.assign(f, await created.json());
  f.path = `/api/sessions/${f.sessionId}`;
  f.auth = { Authorization: `Bearer ${f.publishToken}` };
  f.startRun = async () => {
    const response = await f.call(`${f.path}/start`, { method: 'POST', headers: f.auth });
    assert.equal(response.status, 200);
    f.runId = (await response.json()).runId;
  };
  await f.startRun();
  f.upload = (sequence, label = 'segment', runId = f.runId) => f.call(`${f.path}/runs/${runId}/segments/${sequence}`, {
    method: 'PUT', headers: { ...f.auth, 'Content-Type': 'video/mp2t', 'X-Duration-Ms': '1000', 'X-Capture-Time-Ms': '1700000000000' }, body: ts(label),
  });
  f.status = () => f.call(`${f.path}/status?token=${f.viewToken}`);
  return f;
}
function ts(label) {
  const bytes = Buffer.alloc(376); bytes[0] = 0x47; bytes[188] = 0x47;
  bytes.write(label, 4);
  return bytes;
}
async function raw(origin, path, headers, send) {
  return new Promise((resolve, reject) => {
    let responseStarted = false;
    const req = request(origin + path, { method: 'PUT', headers }, res => {
      responseStarted = true;
      const chunks = [];
      res.on('data', chunk => chunks.push(chunk));
      res.on('end', () => resolve({ status: res.statusCode, body: Buffer.concat(chunks).toString() }));
    });
    req.on('error', error => { if (!responseStarted) reject(error); });
    send(req);
  });
}

test('real HTTP auth separation, static assets and hashed durable credentials', async t => {
  const f = await fixture(t);
  assert.equal((await f.call('/api/sessions', { method: 'POST' })).status, 401);
  assert.equal((await f.call('/api/sessions', { method: 'POST', headers: { Authorization: 'test-admin' } })).status, 401);
  assert.match(f.publishToken, /^[a-f0-9]{64}$/);
  assert.notEqual(f.publishToken, f.viewToken);
  assert.equal((await f.call(`${f.path}/status?token=${f.publishToken}`)).status, 401);
  assert.equal((await f.call(`${f.path}/end`, { method: 'POST', headers: { Authorization: `Bearer ${f.viewToken}` } })).status, 401);
  const status = await f.status();
  assert.equal(status.headers.get('cache-control'), 'private, no-store');
  assert.deepEqual(await status.json(), { segmentCount: 0, lastUploadAt: null, runId: f.runId });
  const stored = await readFile(join(f.dataDir, f.sessionId, 'state.json'), 'utf8');
  assert.ok(!stored.includes(f.publishToken) && !stored.includes(f.viewToken));
  assert.equal((await f.call('/')).status, 200);
  assert.equal((await f.call('/watch.js')).status, 200);
  assert.equal((await f.call('/%2e%2e/package.json')).status, 404);
});

test('ordered concurrent retries, body checksums and process restart recovery', async t => {
  const f = await fixture(t);
  assert.equal((await f.upload(1)).status, 409);
  const responses = await Promise.all([f.upload(0), f.upload(0)]);
  for (const response of responses) { assert.equal(response.status, 200); assert.deepEqual(await response.json(), { nextSequence: 1 }); }
  assert.equal((await f.upload(0, 'different')).status, 409);
  await f.relay.close(); await f.start();
  assert.equal((await f.upload(0)).status, 200);
  const media = await f.call(`${f.path}/media/0.ts?token=${f.viewToken}`);
  assert.deepEqual(Buffer.from(await media.arrayBuffer()), ts('segment'));
  assert.equal((await f.call(`${f.path}/media/0.ts?token=no`)).status, 401);
});

test('new runs retain earlier playlist and mark discontinuity; end retains retry ACKs', async t => {
  const f = await fixture(t);
  assert.equal((await f.upload(0)).status, 200);
  const oldRun = f.runId;
  await f.startRun();
  assert.equal((await f.upload(1, 'old', oldRun)).status, 409);
  assert.equal((await f.upload(0, 'new')).status, 200);
  assert.equal((await f.call(`${f.path}/end`, { method: 'POST', headers: f.auth })).status, 200);
  const playlist = await (await f.call(`${f.path}/index.m3u8?token=${f.viewToken}`)).text();
  assert.ok(playlist.includes('#EXT-X-MEDIA-SEQUENCE:0'));
  assert.ok(playlist.includes('#EXT-X-DISCONTINUITY\n'));
  assert.ok(playlist.includes('/media/1.ts?token='));
  assert.ok(playlist.includes('#EXT-X-ENDLIST'));
  assert.ok(!playlist.includes(f.publishToken));
  assert.equal((await f.upload(0, 'new')).status, 200);
  assert.equal((await f.upload(1)).status, 409);
});

test('120-segment retention bounds disk and receipts; idle cleanup preserves permanent pairing', async t => {
  let clock = Date.now();
  const f = await fixture(t, { now: () => clock });
  for (let i = 0; i < 122; i++) assert.equal((await f.upload(i)).status, 200);
  const dir = join(f.dataDir, f.sessionId);
  assert.equal((await readdir(dir)).filter(name => name.endsWith('.ts')).length, 120);
  assert.equal((await f.upload(0)).status, 410);
  assert.equal((await f.upload(121)).status, 200);
  let stored = JSON.parse(await readFile(join(dir, 'state.json'), 'utf8'));
  assert.equal(stored.segments.length, 120);
  await writeFile(join(dir, '999.ts'), 'orphan');
  clock += 86_400_001;
  assert.equal((await f.status()).status, 200);
  await f.relay.cleanup();
  assert.deepEqual(await readdir(dir), ['state.json']);
  stored = JSON.parse(await readFile(join(dir, 'state.json'), 'utf8'));
  assert.equal(stored.lastActivity, clock - 86_400_001);
  assert.equal(stored.globalNext, 122);
  assert.equal(stored.nextSequence, 122);
  assert.equal(stored.runId, f.runId);
  assert.equal(stored.ended, true);
  assert.equal((await f.status()).status, 200);
  await f.relay.close(); await f.start();
  await f.startRun();
  assert.equal((await f.upload(0, 'next day')).status, 200);
  assert.equal((await f.call(`${f.path}/media/122.ts?token=${f.viewToken}`)).status, 200);
  assert.equal((await f.status()).status, 200);
});

test('validates MPEG-TS, duration and body bounds over chunked HTTP', async t => {
  const f = await fixture(t);
  const path = `${f.path}/runs/${f.runId}/segments/0`;
  const headers = { ...f.auth, 'Content-Type': 'video/mp2t', 'X-Duration-Ms': '1000', 'X-Capture-Time-Ms': '1' };
  assert.equal((await f.call(path, { method: 'PUT', headers, body: 'bad' })).status, 400);
  assert.equal((await f.call(path, { method: 'PUT', headers: { ...headers, 'X-Duration-Ms': '199' }, body: ts('valid') })).status, 400);
  const invalidSync = ts('bad sync'); invalidSync[188] = 0;
  assert.equal((await f.call(path, { method: 'PUT', headers, body: invalidSync })).status, 400);
  const oversized = await raw(f.origin, path, headers, req => {
    const chunk = Buffer.alloc(1024 * 1024);
    let remaining = 32 * 1024 * 1024 + 1;
    const pump = () => {
      while (remaining > 0 && !req.destroyed) {
        const size = Math.min(chunk.length, remaining);
        remaining -= size;
        if (!req.write(size === chunk.length ? chunk : chunk.subarray(0, size))) {
          req.once('drain', pump);
          return;
        }
      }
      if (!req.destroyed) req.end();
    };
    pump();
  });
  assert.equal(oversized.status, 413);
  const declaredOversize = await raw(f.origin, path, { ...headers, 'Content-Length': String(32 * 1024 * 1024 + 1) }, req => { req.flushHeaders(); });
  assert.equal(declaredOversize.status, 413);
});

test('times out stalled bodies and accepts a retry', async t => {
  const f = await fixture(t, { bodyTimeoutMs: 250 });
  const path = `${f.path}/runs/${f.runId}/segments/0`;
  const headers = { ...f.auth, 'Content-Type': 'video/mp2t', 'X-Duration-Ms': '1000', 'X-Capture-Time-Ms': '1' };
  const stalled = await raw(f.origin, path, { ...headers, 'Content-Length': '376' }, req => { req.write(Buffer.from([0x47])); });
  assert.equal(stalled.status, 408);
  assert.equal((await f.upload(0)).status, 200);
});

test('viewers can read committed segments while the next upload is incomplete', async t => {
  const f = await fixture(t, { bodyTimeoutMs: 3000 });
  assert.equal((await f.upload(0)).status, 200);
  const headers = { ...f.auth, 'Content-Type': 'video/mp2t', 'X-Duration-Ms': '1000', 'X-Capture-Time-Ms': '2' };
  const packet = ts('pending');
  let sender;
  const receiving = new Promise(resolve => f.relay.server.once('request', req => req.once('resume', resolve)));
  const pending = raw(f.origin, `${f.path}/runs/${f.runId}/segments/1`, headers, req => {
    sender = req;
    req.write(packet.subarray(0, 188));
  });
  await receiving;
  const playlist = `${f.path}/index.m3u8?token=${f.viewToken}`;
  try {
    const status = await f.status();
    assert.equal(status.status, 200);
    assert.equal((await status.json()).segmentCount, 1);
    assert.equal((await f.call(`${f.path}/status?token=wrong`)).status, 401);
    const manifest = await (await f.call(playlist)).text();
    assert.match(manifest, /media\/0\.ts/);
    assert.doesNotMatch(manifest, /media\/1\.ts/);
    assert.equal((await f.call(`${f.path}/media/0.ts?token=${f.viewToken}`)).status, 200);
  } finally {
    sender.end(packet.subarray(188));
    assert.equal((await pending).status, 200);
  }
  assert.match(await (await f.call(playlist)).text(), /media\/1\.ts/);
});

// Run with RELAY_BENCH=1 and node --test --test-name-pattern=latency self-hosted/server.test.mjs
if (process.env.RELAY_BENCH === '1') test('playlist latency during a 250 ms upload pause', async t => {
  const f = await fixture(t);
  const times = [];
  const playlist = `${f.path}/index.m3u8?token=${f.viewToken}`;
  const headers = { ...f.auth, 'Content-Type': 'video/mp2t', 'X-Duration-Ms': '1000', 'X-Capture-Time-Ms': '1' };
  for (let i = 0; i < 10; i++) {
    const receiving = new Promise(resolve => f.relay.server.once('request', req => req.once('resume', resolve)));
    const pending = raw(f.origin, `${f.path}/runs/${f.runId}/segments/${i}`, headers, req => {
      req.write(ts('first'));
      receiving.then(() => setTimeout(() => req.end(ts('last')), 250));
    });
    await receiving;
    const start = performance.now();
    const response = await f.call(playlist);
    assert.equal(response.status, 200);
    await response.text();
    times.push(performance.now() - start);
    assert.equal((await pending).status, 200);
  }
  times.sort((a, b) => a - b);
  t.diagnostic(`Median playlist latency ${((times[4] + times[5]) / 2).toFixed(2)} ms`);
});
