import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { DatabaseSync } from 'node:sqlite';
import test from 'node:test';
import worker, { page, parse, starts, totals } from './worker.js';

// Just enough of D1 on top of real SQLite.
function setup({ allowed = true } = {}) {
  const sql = new DatabaseSync(':memory:');
  sql.exec(readFileSync(new URL('./schema.sql', import.meta.url), 'utf8'));
  const statement = (text, values = []) => ({
    bind: (...next) => statement(text, next),
    run: () => ({ results: sql.prepare(text).all(...values) }),
  });
  const DB = { prepare: text => statement(text), batch: async list => list.map(item => item.run()) };
  return { sql, env: { DB, LIMIT: { limit: async () => ({ success: allowed }) } } };
}

const good = { app: 'obs', version: '1.7.0', os: 'windows', first: ['day', 'week', 'month', 'ever'] };
const send = (env, body, headers = {}) => {
  const text = typeof body === 'string' ? body : JSON.stringify(body);
  return worker.fetch(new Request('https://count.test/v1/count', {
    method: 'POST', body: text, headers: { 'Content-Length': String(Buffer.byteLength(text)), ...headers },
  }), env);
};

test('weeks start on Monday and months on the 1st', () => {
  assert.deepEqual(starts(new Date('2027-01-03T23:59:59Z')),
    { day: '2027-01-03', week: '2026-12-28', month: '2027-01-01', ever: '2027-01-03' });
  assert.equal(starts(new Date('2027-01-04T00:00:00Z')).week, '2027-01-04');
});

test('only the documented message is accepted', () => {
  assert.deepEqual(parse(JSON.stringify(good)), good);
  for (const bad of [
    { ...good, id: 'abc' }, { ...good, app: 'toString' }, { ...good, os: 'android' }, { ...good, version: '1.7.0-dev' },
    { ...good, version: '<b>' }, { ...good, first: [] }, { ...good, first: ['week'] }, { ...good, first: ['day', 'day'] },
    { ...good, first: ['day', 'year'] }, { ...good, first: 'day' }, null, [], 3,
  ]) assert.equal(parse(JSON.stringify(bad)), null, JSON.stringify(bad));
  assert.equal(parse('{'), null);
});

test('messages add up and the page shows them', async () => {
  const { sql, env } = setup();
  assert.equal((await send(env, good)).status, 204);
  assert.equal((await send(env, { ...good, first: ['day'] })).status, 204);
  assert.equal((await send(env, { ...good, app: 'android', os: 'android' })).status, 204);
  assert.equal(sql.prepare('SELECT COUNT(*) AS n FROM counts').get().n, 8);
  const now = await totals(env.DB, new Date());
  assert.equal(now.obs.day[0], 2);
  assert.equal(now.obs.week[0], 1);
  assert.equal(now.obs.ever, 1);
  assert.equal(now.android.month[0], 1);
  assert.equal(now.obs.days.at(-1).n, 2);
  const response = await worker.fetch(new Request('https://count.test/'), env);
  assert.equal(response.status, 200);
  assert.match(await response.text(), /OBS on Windows 1\.7\.0<\/span>.*<b>1<\/b>/);
});

test('previous periods are kept apart', async () => {
  const { sql, env } = setup();
  const add = sql.prepare("INSERT INTO counts VALUES (?, ?, 'obs', '1.7.0', 'linux', ?)");
  for (const row of [['day', '2027-02-28', 4], ['week', '2027-02-22', 5], ['month', '2027-02-01', 6],
    ['day', '2027-03-01', 1], ['week', '2027-03-01', 2], ['month', '2027-03-01', 3], ['ever', '2026-12-01', 9]]) add.run(...row);
  const { obs } = await totals(env.DB, new Date('2027-03-01T12:00:00Z'));
  assert.deepEqual([obs.day, obs.week, obs.month, obs.ever], [[1, 4], [2, 5], [3, 6], 9]);
  assert.equal(obs.days.length, 30);
});

test('an empty counter still renders', async () => {
  assert.doesNotMatch(page(await totals(setup().env.DB, new Date())), /NaN|undefined/);
});

test('spam, browsers, oversized and unknown requests are refused', async () => {
  const { sql, env } = setup();
  assert.equal((await send(setup({ allowed: false }).env, good)).status, 429);
  assert.equal((await send(env, good, { Origin: 'https://evil.test' })).status, 403);
  assert.equal((await send(env, ' '.repeat(201))).status, 400);
  assert.equal((await send(env, { ...good, id: 1 })).status, 400);
  assert.equal((await worker.fetch(new Request('https://count.test/v1/count'), env)).status, 404);
  assert.equal((await worker.fetch(new Request('https://count.test/', { method: 'POST' }), env)).status, 404);
  assert.equal(sql.prepare('SELECT COUNT(*) AS n FROM counts').get().n, 0);
});

test('request logging stays off, as the page promises', () => {
  assert.match(readFileSync(new URL('./wrangler.jsonc', import.meta.url), 'utf8'), /"observability": \{ "enabled": false \}/);
});
