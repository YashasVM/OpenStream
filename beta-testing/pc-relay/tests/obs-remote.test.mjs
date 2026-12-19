import assert from 'node:assert/strict';
import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import test from 'node:test';
import { computeObsAuth, createObsClient } from '../self-hosted/obs-client.mjs';
import { createRelay } from '../self-hosted/server.mjs';

test('computeObsAuth matches OBS WebSocket v5 SHA-256 auth spec and client exchanges requests', async () => {
  const expectedAuth = computeObsAuth('secret-pw', 'test-salt', 'test-challenge');
  assert.equal(typeof expectedAuth, 'string');
  assert.equal(expectedAuth.length, 44);

  const sent = [];
  class FakeWebSocket {
    readyState = 1;
    listeners = new Map();
    constructor(url) {
      this.url = url;
      queueMicrotask(() => {
        this.emit('message', {
          data: JSON.stringify({
            op: 0,
            d: {
              obsWebSocketVersion: '5.5.0',
              rpcVersion: 1,
              authentication: { challenge: 'test-challenge', salt: 'test-salt' },
            },
          }),
        });
      });
    }
    addEventListener(type, fn) {
      const list = this.listeners.get(type) ?? [];
      list.push(fn);
      this.listeners.set(type, list);
    }
    emit(type, ev) {
      for (const fn of this.listeners.get(type) ?? []) fn(ev);
    }
    send(raw) {
      const msg = JSON.parse(raw);
      sent.push(msg);
      if (msg.op === 1) {
        assert.equal(msg.d.authentication, expectedAuth);
        queueMicrotask(() => this.emit('message', { data: JSON.stringify({ op: 2, d: { negotiatedRpcVersion: 1 } }) }));
      } else if (msg.op === 6) {
        queueMicrotask(() => {
          this.emit('message', {
            data: JSON.stringify({
              op: 7,
              d: {
                requestType: msg.d.requestType,
                requestId: msg.d.requestId,
                requestStatus: { result: true, code: 100 },
                responseData: { ok: true, echoed: msg.d.requestData },
              },
            }),
          });
        });
      }
    }
    close() { this.readyState = 3; }
  }

  const client = createObsClient({
    getConfig: () => ({ url: 'ws://127.0.0.1:4455', password: 'secret-pw' }),
    WebSocketImpl: FakeWebSocket,
  });

  const res = await client.setScene('BRB Screen');
  assert.deepEqual(res, { ok: true, echoed: { sceneName: 'BRB Screen' } });
  assert.equal(sent[0].op, 1);
  assert.equal(sent[1].op, 6);
  assert.equal(sent[1].d.requestType, 'SetCurrentProgramScene');
  client.close();
});

test('OBS remote routes enforce Bearer auth and dispatch scene, source, mute, and jump-live actions', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'openstream-remote-test-'));
  const calls = [];
  const fakeObs = {
    async getState(scene) {
      calls.push(['getState', scene]);
      return {
        connected: true,
        error: null,
        currentScene: 'IRL Camera',
        scenes: [{ name: 'IRL Camera', index: 1 }, { name: 'Starting Soon', index: 0 }],
        inspectedScene: scene || 'IRL Camera',
        sceneItems: [{ sceneItemId: 7, sourceName: 'OpenStream IRL Camera', sourceType: 'browser_source', enabled: true, isGroup: false }],
        inputs: [{ inputName: 'Mic/Aux', inputKind: 'wasapi_input_capture', muted: false, volumeMul: 1, volumeDb: 0 }],
        stream: { active: true, reconnecting: false, durationMs: 12000, timecode: '00:00:12.000' },
        record: { active: false, paused: false, durationMs: 0, timecode: '00:00:00.000' },
      };
    },
    async setScene(name) { calls.push(['setScene', name]); },
    async setPreviewScene(name) { calls.push(['setPreviewScene', name]); },
    async transitionToScene(name) { calls.push(['transitionToScene', name]); },
    async getSourceScreenshot(source, width) {
      calls.push(['getSourceScreenshot', source, width]);
      return 'data:image/jpeg;base64,abc';
    },
    async setSceneItemEnabled(scene, id, enabled) { calls.push(['setSceneItemEnabled', scene, id, enabled]); },
    async setInputMute(name, muted) { calls.push(['setInputMute', name, muted]); },
    async setInputVolume(name, mul) { calls.push(['setInputVolume', name, mul]); },
    async setStreamActive(active) { calls.push(['setStreamActive', active]); },
    async setRecordActive(active) { calls.push(['setRecordActive', active]); },
    close() {},
  };

  const relay = await createRelay({ dataDir: dir, adminToken: 'super-secret-key', obsClient: fakeObs });
  await new Promise(resolve => relay.server.listen(0, '127.0.0.1', resolve));
  const { port } = relay.server.address();
  const base = `http://127.0.0.1:${port}`;
  const auth = { Authorization: 'Bearer super-secret-key', 'Content-Type': 'application/json' };

  try {
    const page = await fetch(`${base}/remote`);
    assert.equal(page.status, 200);
    const html = await page.text();
    assert.ok(html.includes('OBS Remote'));

    const unauth = await fetch(`${base}/api/obs/state`);
    assert.equal(unauth.status, 401);

    const wrongCode = await fetch(`${base}/api/obs/state`, { headers: { Authorization: 'Bearer nope' } });
    assert.equal(wrongCode.status, 401);

    const codeRes = await fetch(`${base}/api/obs/state`, { headers: { Authorization: 'Bearer yvm' } });
    assert.equal(codeRes.status, 200);

    const stateRes = await fetch(`${base}/api/obs/state?scene=IRL%20Camera`, { headers: auth });
    assert.equal(stateRes.status, 200);
    const state = await stateRes.json();
    assert.equal(state.connected, true);
    assert.equal(state.currentScene, 'IRL Camera');
    assert.equal(state.sceneItems.length, 1);

    const sceneRes = await fetch(`${base}/api/obs/scene`, { method: 'POST', headers: auth, body: JSON.stringify({ sceneName: 'Starting Soon' }) });
    assert.equal(sceneRes.status, 200);

    const prevRes = await fetch(`${base}/api/obs/preview`, { method: 'POST', headers: auth, body: JSON.stringify({ sceneName: 'Starting Soon' }) });
    assert.equal(prevRes.status, 200);

    const transRes = await fetch(`${base}/api/obs/transition`, { method: 'POST', headers: auth, body: JSON.stringify({ sceneName: 'Starting Soon' }) });
    assert.equal(transRes.status, 200);

    const shotRes = await fetch(`${base}/api/obs/screenshot?source=IRL%20Camera&width=540`, { headers: auth });
    assert.equal(shotRes.status, 200);
    assert.equal((await shotRes.json()).imageData, 'data:image/jpeg;base64,abc');

    const srcRes = await fetch(`${base}/api/obs/source`, { method: 'POST', headers: auth, body: JSON.stringify({ sceneName: 'IRL Camera', sceneItemId: 7, enabled: false }) });
    assert.equal(srcRes.status, 200);

    const muteRes = await fetch(`${base}/api/obs/mute`, { method: 'POST', headers: auth, body: JSON.stringify({ inputName: 'Mic/Aux', muted: true }) });
    assert.equal(muteRes.status, 200);

    const volRes = await fetch(`${base}/api/obs/volume`, { method: 'POST', headers: auth, body: JSON.stringify({ inputName: 'Desktop Audio', volumeMul: 0.5 }) });
    assert.equal(volRes.status, 200);

    const jumpRes = await fetch(`${base}/api/obs/jump-live`, { method: 'POST', headers: auth, body: '{}' });
    assert.equal(jumpRes.status, 200);
    assert.equal((await jumpRes.json()).jumpLiveNonce, 2);

    assert.deepEqual(calls, [
      ['getState', null],
      ['getState', 'IRL Camera'],
      ['setScene', 'Starting Soon'],
      ['setPreviewScene', 'Starting Soon'],
      ['transitionToScene', 'Starting Soon'],
      ['getSourceScreenshot', 'IRL Camera', 540],
      ['setSceneItemEnabled', 'IRL Camera', 7, false],
      ['setInputMute', 'Mic/Aux', true],
      ['setInputVolume', 'Desktop Audio', 0.5],
    ]);
  } finally {
    await relay.close();
    rmSync(dir, { recursive: true, force: true });
  }
});
