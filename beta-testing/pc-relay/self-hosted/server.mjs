import { createServer } from 'node:http';
import { createHash, randomBytes, randomUUID, timingSafeEqual } from 'node:crypto';
import { mkdir, open, readFile, readdir, rename, rm, realpath } from 'node:fs/promises';
import { pipeline } from 'node:stream/promises';
import { homedir } from 'node:os';
import { dirname, join, resolve, extname } from 'node:path';
import { fileURLToPath } from 'node:url';
import QRCode from 'qrcode';
import { createObsClient } from './obs-client.mjs';

const UUID = '[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}';
const SHORT_CODE = /^[a-z0-9]{6,16}$/;
const ROUTE = new RegExp(`^/api/sessions/(${UUID})(/.*)$`);
const UPLOAD = new RegExp(`^/runs/(${UUID})/segments/(0|[1-9][0-9]*)$`);
const RUN_ID = new RegExp(`^${UUID}$`);
function randomShortCode() {
  const alphabet = 'abcdefghjkmnpqrstuvwxyz23456789';
  const buf = randomBytes(8);
  let out = '';
  for (let i = 0; i < 8; i++) out += alphabet[buf[i] % alphabet.length];
  return out;
}
const IDLE = 86_400_000;
const LIMIT = 32 * 1024 * 1024;
const PRIVATE = { 'Cache-Control': 'private, no-store', 'Referrer-Policy': 'no-referrer', 'X-Content-Type-Options': 'nosniff' };
const WEB = fileURLToPath(new URL('../web/', import.meta.url));
const STATIC = new Set(['/index.html', '/watch.html', '/dock.html', '/remote.html', '/pair.js', '/watch.js', '/remote.js', '/style.css', '/vendor/hls.min.js', '/vendor/hls.LICENSE.txt', '/fonts/geist-pixel.woff2', '/fonts/geist-sans.woff2', '/fonts/geist-mono.woff2', '/audio/elevator.mp3']);
const MIME = { '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8', '.css': 'text/css; charset=utf-8', '.txt': 'text/plain; charset=utf-8', '.woff2': 'font/woff2', '.mp3': 'audio/mpeg' };
class HttpError extends Error {
  constructor(status, message, nextSequence) { super(message); this.status = status; this.nextSequence = nextSequence; }
}
const hash = value => createHash('sha256').update(value).digest();
const bearer = req => req.headers.authorization?.startsWith('Bearer ') ? req.headers.authorization.slice(7) : '';
const authorized = (provided, storedHash) => timingSafeEqual(hash(provided), Buffer.from(storedHash, 'hex'));
function integer(value, min, max) {
  if (typeof value !== 'string' || !/^(0|[1-9][0-9]*)$/.test(value)) throw new HttpError(400, 'Expected unsigned integer');
  const result = Number(value);
  if (!Number.isSafeInteger(result) || result < min || result > max) throw new HttpError(400, 'Integer out of range');
  return result;
}
async function syncDirectory(path) {
  if (process.platform === 'win32') return;
  const directory = await open(path, 'r');
  try { await directory.sync(); } finally { await directory.close(); }
}
async function atomicWrite(path, body) {
  const temp = `${path}.${randomUUID()}.tmp`;
  try {
    const file = await open(temp, 'wx', 0o600);
    try { await file.writeFile(body); await file.sync(); } finally { await file.close(); }
    await rename(temp, path);
    await syncDirectory(dirname(path));
  } finally { await rm(temp, { force: true }); }
}
function body(req, timeoutMs) {
  const declared = req.headers['content-length'];
  if (declared !== undefined && integer(declared, 0, Number.MAX_SAFE_INTEGER) > LIMIT) throw new HttpError(413, 'Segment exceeds 32 MiB');
  return new Promise((resolveBody, reject) => {
    let total = 0;
    const chunks = [];
    const finish = error => {
      clearTimeout(timer);
      req.off('data', data); req.off('end', end); req.off('error', errorEvent); req.off('aborted', aborted);
      req.pause();
      if (error) reject(error);
      else resolveBody(Buffer.concat(chunks, total));
    };
    const data = chunk => {
      total += chunk.length;
      if (total > LIMIT) return finish(new HttpError(413, 'Segment exceeds 32 MiB'));
      chunks.push(chunk);
    };
    const end = () => finish(!total || (declared !== undefined && Number(declared) !== total) ? new HttpError(400, 'Invalid segment length') : null);
    const errorEvent = () => finish(new HttpError(400, 'Upload interrupted'));
    const aborted = () => finish(new HttpError(400, 'Upload interrupted'));
    const timer = setTimeout(() => finish(new HttpError(408, 'Upload body timed out')), timeoutMs);
    req.on('data', data); req.once('end', end); req.once('error', errorEvent); req.once('aborted', aborted);
    if (req.destroyed || req.readableEnded) finish(new HttpError(400, 'Upload interrupted'));
    else req.resume();
  });
}
function json(value, status = 200) { return { status, headers: { ...PRIVATE, 'Content-Type': 'application/json' }, body: JSON.stringify(value) }; }

// One server process owns a data directory; session queues coordinate all its requests and cleanup.
export async function createRelay({ dataDir, adminToken = '', remoteCode = 'yvm', webDir = WEB, now = Date.now, bodyTimeoutMs = 45_000, cleanupIntervalMs = 60_000, obsClient = null }) {
  dataDir = resolve(dataDir);
  webDir = resolve(webDir);
  await mkdir(dataDir, { recursive: true, mode: 0o700 });
  const obs = obsClient ?? createObsClient();
  const queues = new Map();
  const inFlightUploads = new Map();
  const playerStates = new Map();
  let jumpLiveNonce = 1;
  function requireRemoteAuth(req) {
    const provided = bearer(req);
    if (!provided) throw new HttpError(401, 'Unauthorized');
    const matchesRemote = Boolean(remoteCode) && timingSafeEqual(hash(provided), hash(remoteCode));
    const matchesAdmin = Boolean(adminToken) && timingSafeEqual(hash(provided), hash(adminToken));
    if (!matchesRemote && !matchesAdmin) throw new HttpError(401, 'Unauthorized');
  }
  async function readJsonBody(req) {
    const raw = await body(req, 5000);
    try {
      const parsed = JSON.parse(raw.toString('utf8'));
      if (!parsed || typeof parsed !== 'object') throw new Error('Expected object');
      return parsed;
    } catch {
      throw new HttpError(400, 'Invalid JSON body');
    }
  }
  function getPlayerState(id) {
    const entry = playerStates.get(id);
    if (!entry || now() - entry.updatedAt > 12_000) return null;
    return {
      actualDelaySec: entry.actualDelaySec,
      bufferedAheadSec: entry.bufferedAheadSec,
      targetDelaySec: entry.targetDelaySec,
      state: entry.state,
    };
  }
  async function serial(id, action) {
    let queue = queues.get(id);
    if (!queue) { queue = { tail: Promise.resolve(), count: 0 }; queues.set(id, queue); }
    if (queue.count >= 32) throw new HttpError(429, 'Session busy; retry');
    queue.count++;
    const previous = queue.tail;
    let release;
    queue.tail = new Promise(resolveQueue => { release = resolveQueue; });
    await previous;
    try { return await action(); }
    finally { queue.count--; release(); if (!queue.count) queues.delete(id); }
  }
  const statePath = id => join(dataDir, id, 'state.json');
  const segmentPath = (id, sequence) => join(dataDir, id, `${sequence}.ts`);
  const pairsDir = join(dataDir, 'pairs');
  const pairPath = code => join(pairsDir, `${code}.json`);
  const latestPairPath = join(pairsDir, 'latest.json');
  async function loadPair(code) {
    if (code === 'latest') {
      try { return JSON.parse(await readFile(latestPairPath, 'utf8')); }
      catch (error) { if (error.code === 'ENOENT') throw new HttpError(404, 'No active pairing link yet'); throw error; }
    }
    if (!SHORT_CODE.test(code)) throw new HttpError(404, 'Pairing link not found');
    try { return JSON.parse(await readFile(pairPath(code), 'utf8')); }
    catch (error) { if (error.code === 'ENOENT') throw new HttpError(404, 'Pairing link not found'); throw error; }
  }
  async function load(id) {
    try { return JSON.parse(await readFile(statePath(id), 'utf8')); }
    catch (error) { if (error.code === 'ENOENT') throw new HttpError(404, 'Session not found'); throw error; }
  }
  const save = state => atomicWrite(statePath(state.sessionId), JSON.stringify(state));
  async function prune(state) {
    const keep = new Set(['state.json', ...state.segments.map(s => `${s.global}.ts`)]);
    for (const name of await readdir(join(dataDir, state.sessionId))) {
      if (!keep.has(name) && (/^[0-9]+\.ts$/.test(name) || name.endsWith('.tmp'))) await rm(join(dataDir, state.sessionId, name), { force: true });
    }
  }
  async function cleanup() {
    for (const entry of await readdir(dataDir, { withFileTypes: true })) {
      if (!entry.isDirectory() || !new RegExp(`^${UUID}$`).test(entry.name)) continue;
      await serial(entry.name, async () => {
        let state;
        try { state = await load(entry.name); }
        catch (error) {
          if (error.status !== 404) throw error;
          // A crash before initial metadata commit can leave an empty session directory.
          for (const name of await readdir(join(dataDir, entry.name))) {
            if (!name.endsWith('.tmp')) throw new Error('Session metadata missing');
          }
          await rm(join(dataDir, entry.name), { recursive: true, force: true });
          return;
        }
        if (state.lastActivity + IDLE <= now() && state.segments.length) {
          state.discontinuities += state.segments.filter(segment => segment.discontinuity).length;
          state.segments = [];
          state.ended = true;
          await save(state);
        }
        await prune(state);
      });
    }
  }
  async function session(req, url, id, path, preloadedBody = null) {
    const state = await load(id);
    if (req.method === 'GET') {
      const view = url.searchParams.get('token') ?? '';
      const pub = bearer(req);
      const isViewer = view.length > 0 && authorized(view, state.viewHash);
      const isPublisher = pub.length > 0 && authorized(pub, state.publishHash);
      if (path === '/status') {
        if (!isViewer && !isPublisher) throw new HttpError(401, 'Unauthorized');
        return json({
          segmentCount: state.segments.length,
          lastUploadAt: state.lastUploadAt,
          runId: state.runId,
          ...(isPublisher ? { nextSequence: state.nextSequence } : {}),
          streamId: state.streamId ?? null,
          ended: state.ended,
          jumpLiveNonce,
          player: getPlayerState(id),
        });
      }
      if (!isViewer) throw new HttpError(401, 'Unauthorized');
      if (path === '/index.m3u8') {
        const lines = ['#EXTM3U', '#EXT-X-VERSION:3', '#EXT-X-TARGETDURATION:6', '#EXT-X-INDEPENDENT-SEGMENTS',
          `#EXT-X-MEDIA-SEQUENCE:${state.segments[0]?.global ?? state.globalNext}`, `#EXT-X-DISCONTINUITY-SEQUENCE:${state.discontinuities}`];
        for (const segment of state.segments) {
          if (segment.discontinuity) lines.push('#EXT-X-DISCONTINUITY');
          lines.push(`#EXT-X-PROGRAM-DATE-TIME:${new Date(segment.capture).toISOString()}`, `#EXTINF:${(segment.duration / 1000).toFixed(3)},`, `/api/sessions/${id}/media/${segment.global}.ts?token=${encodeURIComponent(view)}`);
        }
        if (state.ended) lines.push('#EXT-X-ENDLIST');
        return { status: 200, headers: { ...PRIVATE, 'Content-Type': 'application/vnd.apple.mpegurl' }, body: lines.join('\n') + '\n' };
      }
      const media = /^\/media\/(0|[1-9][0-9]*)\.ts$/.exec(path);
      if (!media || !state.segments.some(s => s.global === Number(media[1]))) throw new HttpError(404, 'Segment not retained');
      const file = await open(segmentPath(id, media[1]), 'r');
      return { status: 200, headers: { ...PRIVATE, 'Content-Type': 'video/mp2t', 'Content-Length': String((await file.stat()).size) }, stream: file.createReadStream() };
    }
    if (req.method === 'POST' && path === '/player-state') {
      const view = url.searchParams.get('token') ?? '';
      if (!authorized(view, state.viewHash)) throw new HttpError(401, 'Unauthorized');
      const raw = await body(req, 5_000);
      let payload;
      try { payload = JSON.parse(raw.toString('utf8')); }
      catch { throw new HttpError(400, 'Invalid JSON'); }
      const actualDelaySec = Number.isFinite(Number(payload.actualDelaySec)) ? Math.max(0, Math.min(300, Math.round(Number(payload.actualDelaySec)))) : 0;
      const bufferedAheadSec = Number.isFinite(Number(payload.bufferedAheadSec)) ? Math.max(0, Math.min(300, Math.round(Number(payload.bufferedAheadSec)))) : 0;
      const targetDelaySec = Number.isFinite(Number(payload.targetDelaySec)) ? Math.max(5, Math.min(120, Math.round(Number(payload.targetDelaySec)))) : 45;
      const stateName = typeof payload.state === 'string' && ['starting', 'live', 'brb'].includes(payload.state) ? payload.state : 'starting';
      playerStates.set(id, { actualDelaySec, bufferedAheadSec, targetDelaySec, state: stateName, updatedAt: now() });
      return json({ ok: true, jumpLiveNonce });
    }
    if (!authorized(bearer(req), state.publishHash)) throw new HttpError(401, 'Unauthorized');
    if (req.method === 'POST' && path === '/clear-cache') {
      jumpLiveNonce++;
      return json({ ok: true, jumpLiveNonce, backupSec: 20 });
    }
    if (req.method === 'POST' && (path === '/start' || path === '/end')) {
      if (path === '/start') {
        const requestedRunId = url.searchParams.get('runId');
        const previousRunId = url.searchParams.get('previousRunId');
        if ((requestedRunId !== null && !RUN_ID.test(requestedRunId)) ||
            (previousRunId !== null && (!RUN_ID.test(previousRunId) || !requestedRunId))) {
          throw new HttpError(400, 'Invalid run ID');
        }
        if (requestedRunId && requestedRunId === state.runId) {
          if (state.ended) throw new HttpError(409, 'Run ended', state.nextSequence);
          return json({ runId: state.runId, nextSequence: state.nextSequence });
        }
        if (previousRunId && state.runId && previousRunId !== state.runId) {
          throw new HttpError(409, 'Run replaced', state.nextSequence);
        }
        const wasEnded = state.ended;
        const staleGap = state.lastUploadAt !== null && (now() - state.lastUploadAt > 120_000);
        const freshStream = wasEnded || staleGap || (requestedRunId && !previousRunId);
        // A fresh broadcast starts with an empty buffer. An in-stream rebase keeps its footage.
        if (freshStream && state.segments.length > 0) {
          state.discontinuities += state.segments.filter(segment => segment.discontinuity).length;
          state.segments = [];
        }
        state.runId = requestedRunId || randomUUID();
        if (!state.streamId || freshStream) state.streamId = state.runId;
        state.nextSequence = 0;
        state.ended = false;
        if (freshStream) {
          state.lastUploadAt = null;
          playerStates.delete(id);
        }
      } else {
        const expectedRunId = url.searchParams.get('runId');
        if (expectedRunId && expectedRunId !== state.runId) {
          return json({ ended: false, stale: true });
        }
        state.ended = true;
      }
      state.lastActivity = now();
      await save(state);
      if (path === '/start' && !url.searchParams.has('previousRunId')) {
        // OBS follows the paired session after its new broadcast is committed.
        try {
          for (const name of await readdir(pairsDir)) {
            if (!name.endsWith('.json') || name === 'latest.json') continue;
            const candidate = JSON.parse(await readFile(join(pairsDir, name), 'utf8'));
            if (candidate.sessionId === id) {
              await atomicWrite(latestPairPath, JSON.stringify(candidate));
              break;
            }
          }
        } catch {}
      }
      await prune(state);
      return json(path === '/start' ? { runId: state.runId, nextSequence: state.nextSequence } : { ended: true });
    }
    const upload = UPLOAD.exec(path);
    if (!upload || req.method !== 'PUT') throw new HttpError(404, 'Not found');
    if (upload[1] !== state.runId) throw new HttpError(409, 'Stale run', state.nextSequence);
    const sequence = integer(upload[2], 0, Number.MAX_SAFE_INTEGER - 1);
    if (sequence > state.nextSequence) throw new HttpError(409, 'Sequence gap', state.nextSequence);
    if (req.headers['content-type']?.split(';')[0].trim().toLowerCase() !== 'video/mp2t') throw new HttpError(415, 'Expected video/mp2t');
    const duration = integer(req.headers['x-duration-ms'], 200, 6000);
    const capture = integer(req.headers['x-capture-time-ms'], 0, 8_640_000_000_000_000);
    const bytes = preloadedBody ?? await body(req, bodyTimeoutMs);
    if (bytes.length % 188) throw new HttpError(400, 'Expected 188-byte MPEG-TS packets');
    for (let offset = 0; offset < bytes.length; offset += 188) if (bytes[offset] !== 0x47) throw new HttpError(400, 'Invalid MPEG-TS sync byte');
    const checksum = hash(bytes).toString('hex');
    if (sequence < state.nextSequence) {
      const receipt = state.segments.find(s => s.runId === state.runId && s.sequence === sequence);
      if (!receipt) throw new HttpError(410, 'Retry is outside the retained window', state.nextSequence);
      if (receipt.checksum !== checksum || receipt.duration !== duration || receipt.capture !== capture) throw new HttpError(409, 'Duplicate differs from committed segment', state.nextSequence);
      await prune(state);
      return json({ nextSequence: state.nextSequence });
    }
    if (state.ended) throw new HttpError(409, 'Run ended', state.nextSequence);
    const global = state.globalNext;
    await atomicWrite(segmentPath(id, global), bytes);
    state.segments.push({ global, duration, capture, discontinuity: sequence === 0 && global > 0, runId: state.runId, sequence, checksum });
    state.globalNext++; state.nextSequence++;
    state.lastUploadAt = now(); state.lastActivity = now();
    while (state.segments.length > 120) { if (state.segments.shift().discontinuity) state.discontinuities++; }
    await save(state);
    await prune(state);
    const player = getPlayerState(id);
    return json(player ? { nextSequence: state.nextSequence, player } : { nextSequence: state.nextSequence });
  }
  async function route(req) {
    const url = new URL(req.url, 'http://localhost');
    if (url.pathname === '/api/sessions' && req.method === 'POST') {
      if (!adminToken) throw new HttpError(503, 'Session creation is not configured');
      if (!timingSafeEqual(hash(bearer(req)), hash(adminToken))) throw new HttpError(401, 'Unauthorized');
      const sessionId = randomUUID();
      const publishToken = randomBytes(32).toString('hex');
      const viewToken = randomBytes(32).toString('hex');
      const shortCode = randomShortCode();
      await serial(sessionId, async () => {
        await mkdir(join(dataDir, sessionId), { mode: 0o700 });
        await mkdir(pairsDir, { recursive: true, mode: 0o700 });
        await save({ sessionId, publishHash: hash(publishToken).toString('hex'), viewHash: hash(viewToken).toString('hex'), runId: null, nextSequence: 0, globalNext: 0, discontinuities: 0, segments: [], ended: false, lastUploadAt: null, lastActivity: now() });
        const pairRecord = JSON.stringify({ shortCode, sessionId, publishToken, viewToken });
        await atomicWrite(pairPath(shortCode), pairRecord);
        await atomicWrite(latestPairPath, pairRecord);
        await syncDirectory(dataDir);
      });
      return json({ sessionId, publishToken, viewToken, shortCode }, 201);
    }
    if (req.method === 'GET' && url.pathname === '/api/health') {
      return json({ app: 'openstream-irl-relay', ok: true });
    }
    if (url.pathname.startsWith('/api/obs/')) {
      requireRemoteAuth(req);
      try {
        if (req.method === 'GET' && url.pathname === '/api/obs/state') {
          const requestedScene = url.searchParams.get('scene') || null;
          const obsState = await obs.getState(requestedScene);
          let player = null;
          try {
            const pair = await loadPair('latest');
            player = getPlayerState(pair.sessionId);
          } catch {}
          return json({ ...obsState, relay: { player, jumpLiveNonce } });
        }
        if (req.method === 'POST' && url.pathname === '/api/obs/scene') {
          const payload = await readJsonBody(req);
          if (typeof payload.sceneName !== 'string' || !payload.sceneName.trim()) {
            throw new HttpError(400, 'sceneName required');
          }
          await obs.setScene(payload.sceneName);
          return json({ ok: true, sceneName: payload.sceneName });
        }
        if (req.method === 'POST' && url.pathname === '/api/obs/preview') {
          const payload = await readJsonBody(req);
          if (typeof payload.sceneName !== 'string' || !payload.sceneName.trim()) {
            throw new HttpError(400, 'sceneName required');
          }
          await obs.setPreviewScene?.(payload.sceneName);
          return json({ ok: true, sceneName: payload.sceneName });
        }
        if (req.method === 'POST' && url.pathname === '/api/obs/transition') {
          const payload = await readJsonBody(req);
          if (typeof payload.sceneName !== 'string' || !payload.sceneName.trim()) {
            throw new HttpError(400, 'sceneName required');
          }
          await (obs.transitionToScene ? obs.transitionToScene(payload.sceneName) : obs.setScene(payload.sceneName));
          return json({ ok: true, sceneName: payload.sceneName });
        }
        if (req.method === 'GET' && url.pathname === '/api/obs/screenshot') {
          const source = url.searchParams.get('source') || '';
          if (!source.trim()) throw new HttpError(400, 'source required');
          const width = Math.max(160, Math.min(960, Number(url.searchParams.get('width')) || 640));
          const imageData = await obs.getSourceScreenshot?.(source, width, 62);
          return json({ ok: true, source, imageData: imageData ?? null });
        }
        if (req.method === 'POST' && url.pathname === '/api/obs/source') {
          const payload = await readJsonBody(req);
          if (typeof payload.sceneName !== 'string' || !payload.sceneName.trim()) {
            throw new HttpError(400, 'sceneName required');
          }
          if (typeof payload.sceneItemId !== 'number' || !Number.isInteger(payload.sceneItemId)) {
            throw new HttpError(400, 'sceneItemId required');
          }
          await obs.setSceneItemEnabled(payload.sceneName, payload.sceneItemId, Boolean(payload.enabled));
          return json({ ok: true, sceneName: payload.sceneName, sceneItemId: payload.sceneItemId, enabled: Boolean(payload.enabled) });
        }
        if (req.method === 'POST' && url.pathname === '/api/obs/mute') {
          const payload = await readJsonBody(req);
          if (typeof payload.inputName !== 'string' || !payload.inputName.trim()) {
            throw new HttpError(400, 'inputName required');
          }
          await obs.setInputMute(payload.inputName, Boolean(payload.muted));
          return json({ ok: true, inputName: payload.inputName, muted: Boolean(payload.muted) });
        }
        if (req.method === 'POST' && url.pathname === '/api/obs/volume') {
          const payload = await readJsonBody(req);
          if (typeof payload.inputName !== 'string' || !payload.inputName.trim()) {
            throw new HttpError(400, 'inputName required');
          }
          if (typeof payload.volumeMul !== 'number' || !Number.isFinite(payload.volumeMul)) {
            throw new HttpError(400, 'volumeMul required');
          }
          const clamped = Math.max(0, Math.min(2, payload.volumeMul));
          await obs.setInputVolume?.(payload.inputName, clamped);
          return json({ ok: true, inputName: payload.inputName, volumeMul: clamped });
        }
        if (req.method === 'POST' && url.pathname === '/api/obs/stream') {
          const payload = await readJsonBody(req);
          await obs.setStreamActive(Boolean(payload.active));
          return json({ ok: true, active: Boolean(payload.active) });
        }
        if (req.method === 'POST' && url.pathname === '/api/obs/record') {
          const payload = await readJsonBody(req);
          await obs.setRecordActive(Boolean(payload.active));
          return json({ ok: true, active: Boolean(payload.active) });
        }
        if (req.method === 'POST' && url.pathname === '/api/obs/jump-live') {
          jumpLiveNonce++;
          return json({ ok: true, jumpLiveNonce });
        }
        throw new HttpError(404, 'Not found');
      } catch (err) {
        if (err instanceof HttpError) throw err;
        throw new HttpError(502, err?.message || 'OBS command failed');
      }
    }
    const isLocalRequest = ['127.0.0.1', '::1', '::ffff:127.0.0.1'].includes(req.socket?.remoteAddress || '');
    if (req.method === 'GET' && url.pathname === '/dock') {
      if (!isLocalRequest) throw new HttpError(403, 'Localhost only');
      return { status: 302, headers: { ...PRIVATE, Location: '/dock.html' }, body: '' };
    }
    if (req.method === 'GET' && url.pathname === '/api/dock/state') {
      if (!isLocalRequest) throw new HttpError(403, 'Localhost only');
      const origin = (process.env.PUBLIC_RELAY_ORIGIN || 'https://irl.yash0.in').replace(/\/$/, '');
      let pair = null;
      try { pair = await loadPair('latest'); } catch {}
      if (!pair) return json({ phoneUrl: null, shortCode: null, segmentCount: 0, ageSeconds: null });
      let segmentCount = 0;
      let ageSeconds = null;
      try {
        const st = await load(pair.sessionId);
        segmentCount = st.segments.length;
        ageSeconds = st.lastUploadAt ? Math.max(0, Math.round((now() - st.lastUploadAt) / 1000)) : null;
      } catch {}
      return json({ shortCode: pair.shortCode, sessionId: pair.sessionId, phoneUrl: `${origin}/p/${pair.shortCode}`, segmentCount, ageSeconds, jumpLiveNonce, player: getPlayerState(pair.sessionId) });
    }
    if (req.method === 'POST' && url.pathname === '/api/dock/jump-live') {
      if (!isLocalRequest) throw new HttpError(403, 'Localhost only');
      jumpLiveNonce++;
      return json({ ok: true, jumpLiveNonce });
    }
    if (req.method === 'POST' && url.pathname === '/api/dock/new') {
      if (!isLocalRequest) throw new HttpError(403, 'Localhost only');
      const sessionId = randomUUID();
      const publishToken = randomBytes(32).toString('hex');
      const viewToken = randomBytes(32).toString('hex');
      const shortCode = randomShortCode();
      await serial(sessionId, async () => {
        await mkdir(join(dataDir, sessionId), { mode: 0o700 });
        await mkdir(pairsDir, { recursive: true, mode: 0o700 });
        await save({ sessionId, publishHash: hash(publishToken).toString('hex'), viewHash: hash(viewToken).toString('hex'), runId: null, nextSequence: 0, globalNext: 0, discontinuities: 0, segments: [], ended: false, lastUploadAt: null, lastActivity: now() });
        const pairRecord = JSON.stringify({ shortCode, sessionId, publishToken, viewToken });
        await atomicWrite(pairPath(shortCode), pairRecord);
        await atomicWrite(latestPairPath, pairRecord);
        await syncDirectory(dataDir);
      });
      return json({ shortCode }, 201);
    }
    if (req.method === 'GET' && url.pathname.startsWith('/api/qr/')) {
      const code = url.pathname.slice('/api/qr/'.length);
      await loadPair(code);
      const origin = (process.env.PUBLIC_RELAY_ORIGIN || 'https://irl.yash0.in').replace(/\/$/, '');
      const svg = await QRCode.toString(`${origin}/p/${code}`, { type: 'svg', margin: 2, width: 220, color: { dark: '#0a0c10', light: '#ffffff' } });
      return { status: 200, headers: { ...PRIVATE, 'Content-Type': 'image/svg+xml' }, body: svg };
    }
    if (req.method === 'GET' && url.pathname.startsWith('/api/pair/')) {
      const code = url.pathname.slice('/api/pair/'.length);
      const pair = await loadPair(code);
      return json({ sessionId: pair.sessionId, publishToken: pair.publishToken });
    }
    if (req.method === 'GET' && url.pathname.startsWith('/p/')) {
      const code = url.pathname.slice('/p/'.length);
      const pair = await loadPair(code);
      if (url.searchParams.get('json') === '1' || req.headers.accept?.includes('application/json')) {
        return json({ sessionId: pair.sessionId, publishToken: pair.publishToken });
      }
      const proto = req.headers['x-forwarded-proto'] || 'https';
      const host = req.headers.host || 'irl.yash0.in';
      const deepLink = `openstreamirl://pair?relay=${encodeURIComponent(`${proto}://${host}`)}&session=${pair.sessionId}&token=${pair.publishToken}`;
      const shortUrl = `${proto}://${host}/p/${code}`;
      const html = `<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>OpenStream Beta</title><style>body{margin:0;min-height:100vh;display:grid;place-content:center;background:#0a0c10;color:#eef2f6;font-family:system-ui,sans-serif;text-align:center;padding:24px}a{display:inline-block;margin-top:16px;padding:14px 24px;background:#38bdf8;color:#081018;border-radius:10px;font-weight:700;text-decoration:none}code{display:block;margin-top:14px;color:#94a3b8;font-size:13px}</style></head><body><div><h2>Pair OpenStream Beta</h2><a href="${deepLink}">Open in OpenStream Beta</a><code>${shortUrl}</code></div><script>location.href=${JSON.stringify(deepLink)};</script></body></html>`;
      return { status: 200, headers: { ...PRIVATE, 'Content-Type': 'text/html; charset=utf-8' }, body: html };
    }
    if (req.method === 'GET' && url.pathname.startsWith('/obs/')) {
      const code = url.pathname.slice('/obs/'.length);
      const pair = await loadPair(code);
      const delay = url.searchParams.get('delay') || '45';
      const hashObj = { session: pair.sessionId, token: pair.viewToken, delay };
      if (code === 'latest') hashObj.follow = 'latest';
      const hashParams = new URLSearchParams(hashObj).toString();
      return { status: 302, headers: { ...PRIVATE, Location: `/watch.html#${hashParams}` }, body: '' };
    }
    if (url.pathname.startsWith('/api/')) {
      const match = ROUTE.exec(url.pathname);
      if (!match) throw new HttpError(404, 'Not found');
      const [, id, subPath] = match;
      // Read slow cellular PUT segment bodies outside the per-session lock so OBS
      // GET /index.m3u8, /media/*.ts, and /status are never blocked behind an upload.
      if (req.method === 'PUT' && UPLOAD.test(subPath)) {
        const activeCount = inFlightUploads.get(id) ?? 0;
        if (activeCount >= 2) throw new HttpError(429, 'Too many concurrent uploads');
        inFlightUploads.set(id, activeCount + 1);
        try {
          const snapshot = await load(id);
          if (!authorized(bearer(req), snapshot.publishHash)) throw new HttpError(401, 'Unauthorized');
          const upload = UPLOAD.exec(subPath);
          if (upload[1] !== snapshot.runId) throw new HttpError(409, 'Stale run', snapshot.nextSequence);
          const seq = integer(upload[2], 0, Number.MAX_SAFE_INTEGER - 1);
          if (seq > snapshot.nextSequence) throw new HttpError(409, 'Sequence gap', snapshot.nextSequence);
          if (req.headers['content-type']?.split(';')[0].trim().toLowerCase() !== 'video/mp2t') throw new HttpError(415, 'Expected video/mp2t');
          integer(req.headers['x-duration-ms'], 200, 6000);
          integer(req.headers['x-capture-time-ms'], 0, 8_640_000_000_000_000);
          const preloaded = await body(req, bodyTimeoutMs);
          return await serial(id, () => session(req, url, id, subPath, preloaded));
        } finally {
          const nextCount = (inFlightUploads.get(id) ?? 1) - 1;
          if (nextCount <= 0) inFlightUploads.delete(id);
          else inFlightUploads.set(id, nextCount);
        }
      }
      return serial(id, () => session(req, url, id, subPath, null));
    }
    if (req.method !== 'GET' && req.method !== 'HEAD') throw new HttpError(405, 'Method not allowed');
    const path = url.pathname === '/' ? '/index.html' : url.pathname === '/remote' ? '/remote.html' : url.pathname;
    if (!STATIC.has(path)) throw new HttpError(404, 'Not found');
    let file;
    try {
      const actual = await realpath(join(webDir, path));
      const root = await realpath(webDir);
      if (!actual.startsWith(root + '/') && !actual.startsWith(root + '\\')) throw new HttpError(404, 'Not found');
      file = await open(actual, 'r');
    } catch (error) { if (error.code === 'ENOENT') throw new HttpError(404, 'Not found'); throw error; }
    const size = (await file.stat()).size;
    if (req.method === 'HEAD') { await file.close(); return { status: 200, headers: { ...PRIVATE, 'Content-Type': MIME[extname(path)], 'Content-Length': String(size) }, body: '' }; }
    return { status: 200, headers: { ...PRIVATE, 'Content-Type': MIME[extname(path)], 'Content-Length': String(size) }, stream: file.createReadStream() };
  }
  const server = createServer(async (req, res) => {
    req.on('error', () => {});
    try {
      const result = await route(req);
      // Close on unread request bodies so rejected/slow uploads cannot poison a keep-alive connection.
      res.writeHead(result.status, { ...result.headers, ...(!req.complete ? { Connection: 'close' } : {}) });
      if (result.stream) await pipeline(result.stream, res);
      else res.end(result.body);
    } catch (error) {
      if (res.headersSent) { res.destroy(); return; }
      const result = error instanceof HttpError ? json({ error: error.message, ...(error.nextSequence === undefined ? {} : { nextSequence: error.nextSequence }) }, error.status) : json({ error: 'Relay temporarily unavailable; retry the same request' }, 503);
      if (!(error instanceof HttpError)) console.error(JSON.stringify({ event: 'relay_request_failed' }));
      res.writeHead(result.status, { ...result.headers, Connection: 'close' }); res.end(result.body);
    }
  });
  server.requestTimeout = 60_000; server.headersTimeout = 20_000;
  await cleanup();
  const timer = setInterval(() => { void cleanup().catch(() => console.error(JSON.stringify({ event: 'relay_cleanup_failed' }))); }, cleanupIntervalMs);
  timer.unref();
  return { server, cleanup, async close() { clearInterval(timer); obs.close?.(); server.closeIdleConnections(); await new Promise((resolveClose, reject) => server.close(error => error ? reject(error) : resolveClose())); } };
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  try {
    const adminToken = process.env.CREATE_SESSION_TOKEN_FILE ? (await readFile(process.env.CREATE_SESSION_TOKEN_FILE, 'utf8')).trim() : process.env.CREATE_SESSION_TOKEN ?? '';
    const remoteCode = (process.env.OBS_REMOTE_CODE || 'yvm').trim();
    const relay = await createRelay({ dataDir: process.env.IRL_DATA_DIR ?? join(homedir(), '.local/share/openstream-irl'), adminToken, remoteCode });
    const port = integer(process.env.PORT ?? '8790', 1, 65535);
    relay.server.listen(port, process.env.HOST ?? '127.0.0.1', () => console.info(`OpenStream-IRL relay listening on port ${port}`));
    relay.server.on('error', () => { console.error('Relay listener failed'); process.exitCode = 1; void relay.close().catch(() => {}); });
    for (const signal of ['SIGINT', 'SIGTERM']) process.once(signal, () => { void relay.close().then(() => { process.exitCode = 0; }); });
  } catch { console.error('Relay startup failed; check configuration and storage permissions'); process.exitCode = 1; }
}
