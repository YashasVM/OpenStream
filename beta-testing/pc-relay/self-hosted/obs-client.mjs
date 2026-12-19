import { createHash, randomUUID } from 'node:crypto';
import { existsSync, readFileSync } from 'node:fs';
import { join } from 'node:path';

export function computeObsAuth(password, salt, challenge) {
  const secret = createHash('sha256').update(`${password}${salt}`).digest('base64');
  return createHash('sha256').update(`${secret}${challenge}`).digest('base64');
}

export function readObsWebSocketConfig(appDataDir = process.env.APPDATA || '') {
  const envUrl = process.env.OBS_WS_URL?.trim();
  const envPassword = process.env.OBS_WS_PASSWORD;
  if (envUrl) {
    return { url: envUrl, password: envPassword ?? '' };
  }
  if (appDataDir) {
    const cfgPath = join(appDataDir, 'obs-studio', 'plugin_config', 'obs-websocket', 'config.json');
    if (existsSync(cfgPath)) {
      try {
        const cfg = JSON.parse(readFileSync(cfgPath, 'utf8'));
        const port = Number(cfg.server_port) || 4455;
        return {
          url: `ws://127.0.0.1:${port}`,
          password: cfg.auth_required === false ? '' : String(cfg.server_password ?? ''),
        };
      } catch {
        // Fall through to defaults
      }
    }
  }
  return { url: 'ws://127.0.0.1:4455', password: '' };
}

export function createObsClient({ getConfig = readObsWebSocketConfig, WebSocketImpl = globalThis.WebSocket, requestTimeoutMs = 4000 } = {}) {
  let ws = null;
  let identified = false;
  let connecting = null;
  let lastError = null;
  const pending = new Map();

  function rejectAllPending(err) {
    for (const entry of pending.values()) {
      clearTimeout(entry.timer);
      entry.reject(err);
    }
    pending.clear();
  }

  function closeSocket() {
    identified = false;
    if (ws) {
      try { ws.close(); } catch {}
      ws = null;
    }
    rejectAllPending(new Error('OBS connection closed'));
  }

  async function ensureConnected() {
    if (ws && identified && ws.readyState === 1) return;
    if (connecting) return connecting;

    connecting = new Promise((resolve, reject) => {
      const { url, password } = getConfig();
      if (typeof WebSocketImpl !== 'function') {
        const err = new Error('WebSocket client unavailable in this Node runtime');
        lastError = err.message;
        reject(err);
        return;
      }

      closeSocket();
      let settled = false;
      const done = (fn, val) => {
        if (settled) return;
        settled = true;
        clearTimeout(connectTimer);
        fn(val);
      };

      const connectTimer = setTimeout(() => {
        lastError = 'OBS WebSocket timed out (is OBS open with WebSocket enabled?)';
        closeSocket();
        done(reject, new Error(lastError));
      }, requestTimeoutMs);

      let socket;
      try {
        socket = new WebSocketImpl(url);
      } catch (err) {
        lastError = `Cannot connect to OBS (${err.message})`;
        done(reject, new Error(lastError));
        return;
      }
      ws = socket;

      socket.addEventListener('message', (event) => {
        let msg;
        try {
          msg = JSON.parse(typeof event.data === 'string' ? event.data : Buffer.from(event.data).toString('utf8'));
        } catch {
          return;
        }
        const { op, d } = msg;

        // Hello (op 0)
        if (op === 0) {
          const identifyData = { rpcVersion: 1, eventSubscriptions: 0 };
          if (d?.authentication) {
            identifyData.authentication = computeObsAuth(password, d.authentication.salt, d.authentication.challenge);
          }
          try {
            socket.send(JSON.stringify({ op: 1, d: identifyData }));
          } catch (err) {
            lastError = `OBS auth send failed: ${err.message}`;
            done(reject, new Error(lastError));
          }
          return;
        }

        // Identified (op 2)
        if (op === 2) {
          identified = true;
          lastError = null;
          done(resolve);
          return;
        }

        // RequestResponse (op 7)
        if (op === 7 && d?.requestId) {
          const entry = pending.get(d.requestId);
          if (!entry) return;
          pending.delete(d.requestId);
          clearTimeout(entry.timer);
          if (d.requestStatus?.result) {
            entry.resolve(d.responseData ?? {});
          } else {
            const comment = d.requestStatus?.comment || `OBS error code ${d.requestStatus?.code ?? 'unknown'}`;
            entry.reject(new Error(comment));
          }
        }
      });

      socket.addEventListener('error', () => {
        lastError = 'OBS WebSocket unreachable (is OBS running?)';
        done(reject, new Error(lastError));
      });

      socket.addEventListener('close', (ev) => {
        const code = ev?.code;
        if (!settled) {
          lastError = code === 4009 ? 'OBS WebSocket authentication failed' : 'OBS WebSocket closed';
          done(reject, new Error(lastError));
        }
        if (ws === socket) {
          ws = null;
          identified = false;
          rejectAllPending(new Error('OBS connection closed'));
        }
      });
    }).finally(() => {
      connecting = null;
    });

    return connecting;
  }

  async function call(requestType, requestData = {}) {
    await ensureConnected();
    const requestId = randomUUID();
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        pending.delete(requestId);
        reject(new Error(`OBS request timed out: ${requestType}`));
      }, requestTimeoutMs);
      pending.set(requestId, { resolve, reject, timer });
      try {
        ws.send(JSON.stringify({ op: 6, d: { requestType, requestId, requestData } }));
      } catch (err) {
        clearTimeout(timer);
        pending.delete(requestId);
        reject(err);
      }
    });
  }

  async function getState(requestedScene = null) {
    try {
      await ensureConnected();
    } catch (err) {
      return {
        connected: false,
        error: err.message || lastError || 'OBS is not connected',
        currentScene: null,
        scenes: [],
        inspectedScene: null,
        sceneItems: [],
        inputs: [],
        stream: null,
        record: null,
      };
    }

    const [sceneList, streamStatus, recordStatus, inputList, studioMode] = await Promise.all([
      call('GetSceneList'),
      call('GetStreamStatus').catch(() => null),
      call('GetRecordStatus').catch(() => null),
      call('GetInputList').catch(() => ({ inputs: [] })),
      call('GetStudioModeEnabled').catch(() => ({ studioModeEnabled: false })),
    ]);

    const currentScene = sceneList.currentProgramSceneName ?? null;
    const previewScene = sceneList.currentPreviewSceneName ?? null;
    const studioModeEnabled = Boolean(studioMode?.studioModeEnabled);
    const scenes = (sceneList.scenes ?? [])
      .map(s => ({ name: s.sceneName, index: s.sceneIndex }))
      .reverse();

    const targetScene = requestedScene && scenes.some(s => s.name === requestedScene)
      ? requestedScene
      : currentScene;

    let sceneItems = [];
    if (targetScene) {
      const itemRes = await call('GetSceneItemList', { sceneName: targetScene }).catch(() => ({ sceneItems: [] }));
      sceneItems = (itemRes.sceneItems ?? [])
        .map(item => ({
          sceneItemId: item.sceneItemId,
          sourceName: item.sourceName,
          sourceType: item.inputKind || item.sourceType || 'source',
          enabled: Boolean(item.sceneItemEnabled),
          isGroup: Boolean(item.isGroup),
        }))
        .reverse();
    }

    const audioInputs = [];
    for (const inp of inputList.inputs ?? []) {
      const muteRes = await call('GetInputMute', { inputName: inp.inputName }).catch(() => null);
      if (muteRes === null) continue;
      const volRes = await call('GetInputVolume', { inputName: inp.inputName }).catch(() => null);
      audioInputs.push({
        inputName: inp.inputName,
        inputKind: inp.inputKind,
        muted: Boolean(muteRes.inputMuted),
        volumeMul: typeof volRes?.inputVolumeMul === 'number' ? volRes.inputVolumeMul : 1,
        volumeDb: typeof volRes?.inputVolumeDb === 'number' ? volRes.inputVolumeDb : 0,
      });
    }

    return {
      connected: true,
      error: null,
      currentScene,
      previewScene,
      studioModeEnabled,
      scenes,
      inspectedScene: targetScene,
      sceneItems,
      inputs: audioInputs,
      stream: streamStatus ? {
        active: Boolean(streamStatus.outputActive),
        reconnecting: Boolean(streamStatus.outputReconnecting),
        durationMs: Number(streamStatus.outputDuration) || 0,
        timecode: streamStatus.outputTimecode || '00:00:00',
      } : null,
      record: recordStatus ? {
        active: Boolean(recordStatus.outputActive),
        paused: Boolean(recordStatus.outputPaused),
        durationMs: Number(recordStatus.outputDuration) || 0,
        timecode: recordStatus.outputTimecode || '00:00:00',
      } : null,
    };
  }

  async function getSourceScreenshot(sourceName, width = 640, quality = 65) {
    const res = await call('GetSourceScreenshot', {
      sourceName,
      imageFormat: 'jpeg',
      imageWidth: width,
      imageCompressionQuality: quality,
    });
    return res.imageData ?? null;
  }

  async function transitionToScene(sceneName) {
    const studio = await call('GetStudioModeEnabled').catch(() => ({ studioModeEnabled: false }));
    if (studio?.studioModeEnabled) {
      if (sceneName) {
        await call('SetCurrentPreviewScene', { sceneName });
      }
      await call('TriggerStudioModeTransition');
      return;
    }
    if (sceneName) {
      await call('SetCurrentProgramScene', { sceneName });
    }
  }

  return {
    call,
    getState,
    setScene: (sceneName) => call('SetCurrentProgramScene', { sceneName }),
    setPreviewScene: async (sceneName) => {
      const studio = await call('GetStudioModeEnabled').catch(() => ({ studioModeEnabled: false }));
      if (studio?.studioModeEnabled) {
        await call('SetCurrentPreviewScene', { sceneName });
      }
    },
    transitionToScene,
    getSourceScreenshot,
    setSceneItemEnabled: (sceneName, sceneItemId, sceneItemEnabled) =>
      call('SetSceneItemEnabled', { sceneName, sceneItemId, sceneItemEnabled: Boolean(sceneItemEnabled) }),
    setInputMute: (inputName, inputMuted) =>
      call('SetInputMute', { inputName, inputMuted: Boolean(inputMuted) }),
    setInputVolume: (inputName, inputVolumeMul) =>
      call('SetInputVolume', { inputName, inputVolumeMul: Math.max(0, Math.min(2, Number(inputVolumeMul) || 0)) }),
    setStreamActive: (active) => call(active ? 'StartStream' : 'StopStream'),
    setRecordActive: (active) => call(active ? 'StartRecord' : 'StopRecord'),
    close: closeSocket,
  };
}
