const STORAGE_KEY = 'openstream_obs_remote_key';

const $ = (id) => document.getElementById(id);

const els = {
  authView: $('auth-view'),
  authForm: $('auth-form'),
  authError: $('auth-error'),
  keyInput: $('key-input'),
  deckView: $('deck-view'),
  connTally: $('conn-tally'),
  streamPill: $('stream-pill'),
  refreshBtn: $('refresh-btn'),
  logoutBtn: $('logout-btn'),
  obsError: $('obs-error'),
  relayStrip: $('relay-strip'),
  relayVal: $('relay-val'),
  jumpLiveBtn: $('jump-live-btn'),
  activeSceneLabel: $('active-scene-label'),
  previewImg: $('preview-img'),
  previewEmpty: $('preview-empty'),
  previewName: $('preview-name'),
  programImg: $('program-img'),
  programEmpty: $('program-empty'),
  programName: $('program-name'),
  transitionBtn: $('transition-btn'),
  scenesGrid: $('scenes-grid'),
  scenePills: $('scene-pills'),
  sourcesCount: $('sources-count'),
  sourcesList: $('sources-list'),
  audioCount: $('audio-count'),
  audioList: $('audio-list'),
  streamToggleBtn: $('stream-toggle-btn'),
  streamToggleLabel: $('stream-toggle-label'),
  recordToggleBtn: $('record-toggle-btn'),
  recordToggleLabel: $('record-toggle-label'),
  toast: $('toast'),
};

let accessKey = '';
let state = null;
let stagedPreviewScene = null;
let selectedScene = null;
let pollTimer = null;
let previewTimer = null;
let fetching = false;
let fetchingPreview = false;
let toastTimer = null;
let draggingInput = null;
const volumeTimers = new Map();
const confirmState = { stream: 0, record: 0 };

function vibrate(ms = 12) {
  try { navigator.vibrate?.(ms); } catch {}
}

function showToast(msg) {
  els.toast.textContent = msg;
  els.toast.hidden = false;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => { els.toast.hidden = true; }, 2200);
}

function extractKeyFromHash() {
  const raw = location.hash.replace(/^#/, '').trim();
  if (!raw) return null;
  if (raw.includes('=')) {
    const params = new URLSearchParams(raw);
    return (params.get('key') || params.get('token') || '').trim() || null;
  }
  return decodeURIComponent(raw);
}

function loadAccessKey() {
  const fromHash = extractKeyFromHash();
  if (fromHash) {
    try { localStorage.setItem(STORAGE_KEY, fromHash); } catch {}
    try { history.replaceState(null, '', location.pathname); } catch {}
    return fromHash;
  }
  try { return localStorage.getItem(STORAGE_KEY) || ''; } catch { return ''; }
}

function showAuth(errorMsg = '') {
  clearInterval(pollTimer);
  clearInterval(previewTimer);
  pollTimer = null;
  previewTimer = null;
  els.deckView.hidden = true;
  els.authView.hidden = false;
  if (errorMsg) {
    els.authError.textContent = errorMsg;
    els.authError.hidden = false;
  } else {
    els.authError.hidden = true;
  }
}

function showDeck() {
  els.authView.hidden = true;
  els.deckView.hidden = false;
  clearInterval(pollTimer);
  clearInterval(previewTimer);
  pollTimer = setInterval(() => { void refreshState(); }, 1500);
  previewTimer = setInterval(() => { void refreshPreviews(); }, 1800);
  void refreshState().then(() => refreshPreviews());
}

async function api(path, options = {}) {
  const headers = { Authorization: `Bearer ${accessKey}`, ...(options.headers || {}) };
  if (options.body && !headers['Content-Type']) {
    headers['Content-Type'] = 'application/json';
  }
  const res = await fetch(path, { ...options, headers, cache: 'no-store' });
  const data = await res.json().catch(() => ({}));
  if (res.status === 401 || res.status === 403) {
    try { localStorage.removeItem(STORAGE_KEY); } catch {}
    accessKey = '';
    showAuth(data.error || 'Access code rejected.');
    throw new Error('Unauthorized');
  }
  if (!res.ok) {
    throw new Error(data.error || `HTTP ${res.status}`);
  }
  return data;
}

// Perceptual cubic fader curve matching OBS Studio's audio mixer
function mulToSlider(mul) {
  const clamped = Math.max(0, Math.min(1, Number(mul) || 0));
  return Math.round(Math.cbrt(clamped) * 100);
}

function sliderToMul(val) {
  const norm = Math.max(0, Math.min(100, Number(val) || 0)) / 100;
  return norm * norm * norm;
}

function mulToDb(mul) {
  if (mul <= 0.0001) return -100;
  return 20 * Math.log10(mul);
}

function formatDb(db) {
  if (typeof db !== 'number' || !Number.isFinite(db) || db <= -96) return '-∞ dB';
  return `${db >= 0 ? '+' : ''}${db.toFixed(1)} dB`;
}

function formatTimecode(tc) {
  if (!tc || typeof tc !== 'string') return '';
  return tc.split('.')[0];
}

function getEffectivePreviewScene() {
  if (!state?.connected) return null;
  const scenes = state.scenes || [];
  if (stagedPreviewScene && scenes.some(s => s.name === stagedPreviewScene)) {
    return stagedPreviewScene;
  }
  if (state.studioModeEnabled && state.previewScene) {
    return state.previewScene;
  }
  return state.currentScene || null;
}

function renderAudioMixer() {
  if (!state) return;
  const connected = Boolean(state.connected);
  const inputs = state.inputs || [];
  els.audioCount.textContent = `${inputs.length} ${inputs.length === 1 ? 'input' : 'inputs'}`;
  els.audioList.innerHTML = '';

  if (inputs.length === 0) {
    const empty = document.createElement('div');
    empty.className = 'empty-msg';
    empty.textContent = connected ? 'No audio inputs' : 'Connect OBS to view audio';
    els.audioList.appendChild(empty);
    return;
  }

  for (const inp of inputs) {
    const sliderVal = mulToSlider(inp.volumeMul);
    const row = document.createElement('div');
    row.className = `audio-row${inp.muted ? ' muted' : ''}`;

    const top = document.createElement('div');
    top.className = 'audio-top';

    const main = document.createElement('div');
    main.className = 'row-main';
    const title = document.createElement('span');
    title.className = 'row-title';
    title.textContent = inp.inputName;
    const sub = document.createElement('span');
    sub.className = 'row-sub';
    sub.textContent = formatDb(inp.volumeDb);
    main.append(title, sub);

    const muteBtn = document.createElement('button');
    muteBtn.type = 'button';
    muteBtn.className = `toggle-pill ${inp.muted ? 'muted' : 'on'}`;
    muteBtn.textContent = inp.muted ? 'MUTED' : 'LIVE';
    muteBtn.addEventListener('click', () => {
      void toggleMute(inp.inputName, !inp.muted);
    });
    top.append(main, muteBtn);

    const sliderWrap = document.createElement('div');
    sliderWrap.className = 'audio-slider-wrap';

    const slider = document.createElement('input');
    slider.type = 'range';
    slider.min = '0';
    slider.max = '100';
    slider.step = '1';
    slider.value = String(sliderVal);
    slider.className = 'audio-slider';
    slider.style.setProperty('--pct', `${sliderVal}%`);
    slider.setAttribute('aria-label', `${inp.inputName} volume`);

    const pctLabel = document.createElement('span');
    pctLabel.className = 'audio-pct';
    pctLabel.textContent = `${sliderVal}%`;

    slider.addEventListener('pointerdown', () => { draggingInput = inp.inputName; });
    slider.addEventListener('touchstart', () => { draggingInput = inp.inputName; }, { passive: true });
    const endDrag = () => {
      if (draggingInput === inp.inputName) draggingInput = null;
    };
    slider.addEventListener('pointerup', endDrag);
    slider.addEventListener('pointercancel', endDrag);
    slider.addEventListener('touchend', endDrag);

    slider.addEventListener('input', () => {
      draggingInput = inp.inputName;
      const val = Number(slider.value);
      const mul = sliderToMul(val);
      slider.style.setProperty('--pct', `${val}%`);
      pctLabel.textContent = `${val}%`;
      sub.textContent = formatDb(mulToDb(mul));
      inp.volumeMul = mul;
      inp.volumeDb = mulToDb(mul);
      scheduleVolumeUpdate(inp.inputName, mul, false);
    });

    slider.addEventListener('change', () => {
      const val = Number(slider.value);
      const mul = sliderToMul(val);
      endDrag();
      scheduleVolumeUpdate(inp.inputName, mul, true);
    });

    sliderWrap.append(slider, pctLabel);
    row.append(top, sliderWrap);
    els.audioList.appendChild(row);
  }
}

function render() {
  if (!state) return;

  const connected = Boolean(state.connected);
  const streamActive = Boolean(state.stream?.active);
  const recordActive = Boolean(state.record?.active);
  const previewScene = getEffectivePreviewScene();
  const canTransition = Boolean(connected && previewScene && previewScene !== state.currentScene);

  els.connTally.className = `tally${streamActive ? ' live' : connected ? ' connected' : ''}`;
  if (!connected) {
    els.streamPill.textContent = 'OBS OFFLINE';
    els.streamPill.className = 'status-pill offline';
  } else if (streamActive) {
    const tc = formatTimecode(state.stream?.timecode);
    els.streamPill.textContent = tc ? `LIVE · ${tc}` : 'LIVE';
    els.streamPill.className = 'status-pill live';
  } else if (recordActive) {
    const tc = formatTimecode(state.record?.timecode);
    els.streamPill.textContent = tc ? `REC · ${tc}` : 'REC';
    els.streamPill.className = 'status-pill live';
  } else {
    els.streamPill.textContent = 'OBS READY';
    els.streamPill.className = 'status-pill';
  }

  if (!connected && state.error) {
    els.obsError.textContent = state.error;
    els.obsError.hidden = false;
  } else {
    els.obsError.hidden = true;
  }

  // IRL Relay buffer strip
  const player = state.relay?.player;
  if (player) {
    const stateLabel = String(player.state || 'idle').toUpperCase();
    els.relayVal.innerHTML = `<strong>${player.bufferedAheadSec ?? 0}s</strong> / ${player.targetDelaySec ?? 45}s &middot; ${stateLabel}`;
    els.relayStrip.hidden = false;
  } else {
    els.relayStrip.hidden = true;
  }

  // Monitors & Transition button
  els.activeSceneLabel.textContent = state.currentScene ? `LIVE: ${state.currentScene}` : '—';
  els.previewName.textContent = previewScene || '—';
  els.programName.textContent = state.currentScene || '—';
  els.transitionBtn.disabled = !canTransition;
  els.transitionBtn.textContent = canTransition
    ? `Transition to Live → ${previewScene}`
    : state.currentScene
      ? `Already Live · ${state.currentScene}`
      : 'Waiting for OBS…';

  // Scenes Grid (tap stages into Preview — never cuts live by accident!)
  els.scenesGrid.innerHTML = '';
  const scenes = state.scenes || [];
  if (scenes.length === 0) {
    const empty = document.createElement('div');
    empty.className = 'empty-msg';
    empty.style.gridColumn = '1 / -1';
    empty.textContent = connected ? 'No scenes found in OBS' : 'Waiting for OBS Studio…';
    els.scenesGrid.appendChild(empty);
  } else {
    for (const s of scenes) {
      const isLive = s.name === state.currentScene;
      const isPreview = s.name === previewScene && !isLive;
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = `scene-btn${isLive ? ' active' : isPreview ? ' preview' : ''}`;
      btn.innerHTML = `
        <span class="scene-top">
          <span class="scene-badge">${isLive ? 'LIVE' : isPreview ? 'PREVIEW' : 'TAP TO PREVIEW'}</span>
          <span class="scene-dot"></span>
        </span>
        <span class="scene-name"></span>
      `;
      btn.querySelector('.scene-name').textContent = s.name;
      btn.addEventListener('click', () => { void stagePreviewScene(s.name); });
      els.scenesGrid.appendChild(btn);
    }
  }

  // Scene selector pills for Sources
  const inspected = state.inspectedScene || previewScene || state.currentScene;
  els.scenePills.innerHTML = '';
  if (scenes.length > 1) {
    for (const s of scenes) {
      const pill = document.createElement('button');
      pill.type = 'button';
      pill.className = `scene-pill${s.name === inspected ? ' selected' : ''}`;
      pill.textContent = s.name === state.currentScene ? `● ${s.name}` : s.name;
      pill.addEventListener('click', () => {
        selectedScene = s.name;
        void refreshState();
      });
      els.scenePills.appendChild(pill);
    }
  }

  // Sources list
  const items = state.sceneItems || [];
  els.sourcesCount.textContent = `${items.length} ${items.length === 1 ? 'item' : 'items'}`;
  els.sourcesList.innerHTML = '';
  if (items.length === 0) {
    const empty = document.createElement('div');
    empty.className = 'empty-msg';
    empty.textContent = connected ? 'No sources in this scene' : 'Connect OBS to view sources';
    els.sourcesList.appendChild(empty);
  } else {
    for (const item of items) {
      const row = document.createElement('button');
      row.type = 'button';
      row.className = `list-row${item.enabled ? '' : ' off'}`;
      row.innerHTML = `
        <span class="row-main">
          <span class="row-title"></span>
          <span class="row-sub"></span>
        </span>
        <span class="toggle-pill ${item.enabled ? 'on' : ''}">${item.enabled ? 'ON' : 'OFF'}</span>
      `;
      row.querySelector('.row-title').textContent = item.sourceName;
      row.querySelector('.row-sub').textContent = item.sourceType.replace(/_/g, ' ');
      row.addEventListener('click', () => {
        void toggleSource(inspected, item.sceneItemId, !item.enabled, item.sourceName);
      });
      els.sourcesList.appendChild(row);
    }
  }

  // Audio Mixer (skip full DOM rebuild while user is actively dragging a slider)
  if (!draggingInput) {
    renderAudioMixer();
  }

  // Broadcast buttons
  const now = Date.now();
  const streamConfirming = confirmState.stream > now;
  els.streamToggleBtn.className = `ctrl-btn${streamConfirming ? ' confirm' : streamActive ? ' active' : ''}`;
  els.streamToggleLabel.textContent = streamConfirming
    ? (streamActive ? 'Tap again to STOP' : 'Tap again to GO LIVE')
    : (streamActive ? 'Stop Stream' : 'Start Stream');

  const recordConfirming = confirmState.record > now;
  els.recordToggleBtn.className = `ctrl-btn${recordConfirming ? ' confirm' : recordActive ? ' active' : ''}`;
  els.recordToggleLabel.textContent = recordConfirming
    ? (recordActive ? 'Tap again to STOP' : 'Tap again to REC')
    : (recordActive ? 'Stop Rec' : 'Start Rec');
}

async function refreshPreviews() {
  if (!accessKey || !state?.connected || fetchingPreview || document.hidden) return;
  const previewScene = getEffectivePreviewScene();
  const programScene = state.currentScene;
  if (!previewScene && !programScene) return;

  fetchingPreview = true;
  try {
    if (previewScene && programScene && previewScene === programScene) {
      const res = await api(`/api/obs/screenshot?source=${encodeURIComponent(programScene)}&width=540`);
      if (res.imageData) {
        els.previewImg.src = res.imageData;
        els.programImg.src = res.imageData;
        els.previewEmpty.hidden = true;
        els.programEmpty.hidden = true;
      }
    } else {
      const [prevRes, progRes] = await Promise.all([
        previewScene ? api(`/api/obs/screenshot?source=${encodeURIComponent(previewScene)}&width=540`).catch(() => null) : null,
        programScene ? api(`/api/obs/screenshot?source=${encodeURIComponent(programScene)}&width=540`).catch(() => null) : null,
      ]);
      if (prevRes?.imageData) {
        els.previewImg.src = prevRes.imageData;
        els.previewEmpty.hidden = true;
      }
      if (progRes?.imageData) {
        els.programImg.src = progRes.imageData;
        els.programEmpty.hidden = true;
      }
    }
  } catch {
    // Ignore transient screenshot errors
  } finally {
    fetchingPreview = false;
  }
}

async function refreshState() {
  if (!accessKey || fetching) return;
  fetching = true;
  try {
    const inspect = selectedScene || stagedPreviewScene;
    const query = inspect ? `?scene=${encodeURIComponent(inspect)}` : '';
    state = await api(`/api/obs/state${query}`);
    render();
  } catch (err) {
    if (err.message !== 'Unauthorized') {
      els.obsError.textContent = err.message || 'Could not reach PC Relay';
      els.obsError.hidden = false;
    }
  } finally {
    fetching = false;
  }
}

async function stagePreviewScene(sceneName) {
  vibrate(10);
  stagedPreviewScene = sceneName;
  selectedScene = sceneName;
  render();
  try {
    await api('/api/obs/preview', { method: 'POST', body: JSON.stringify({ sceneName }) });
    await refreshState();
    await refreshPreviews();
  } catch (err) {
    showToast(`Preview error: ${err.message}`);
  }
}

async function transitionLive() {
  const target = getEffectivePreviewScene();
  if (!target || target === state?.currentScene) return;
  vibrate(22);
  try {
    await api('/api/obs/transition', { method: 'POST', body: JSON.stringify({ sceneName: target }) });
    if (state) state.currentScene = target;
    showToast(`Live: ${target}`);
    render();
    await refreshState();
    await refreshPreviews();
  } catch (err) {
    showToast(`Transition failed: ${err.message}`);
    await refreshState();
  }
}

async function toggleSource(sceneName, sceneItemId, enabled, sourceName) {
  vibrate(10);
  if (state?.sceneItems) {
    const target = state.sceneItems.find(i => i.sceneItemId === sceneItemId);
    if (target) target.enabled = enabled;
    render();
  }
  try {
    await api('/api/obs/source', {
      method: 'POST',
      body: JSON.stringify({ sceneName, sceneItemId, enabled }),
    });
    showToast(`${sourceName}: ${enabled ? 'ON' : 'OFF'}`);
    await refreshState();
    await refreshPreviews();
  } catch (err) {
    showToast(`Failed: ${err.message}`);
    await refreshState();
  }
}

async function toggleMute(inputName, muted) {
  vibrate(10);
  if (state?.inputs) {
    const target = state.inputs.find(i => i.inputName === inputName);
    if (target) target.muted = muted;
    renderAudioMixer();
  }
  try {
    await api('/api/obs/mute', {
      method: 'POST',
      body: JSON.stringify({ inputName, muted }),
    });
    showToast(`${inputName}: ${muted ? 'Muted' : 'Unmuted'}`);
    await refreshState();
  } catch (err) {
    showToast(`Failed: ${err.message}`);
    await refreshState();
  }
}

function scheduleVolumeUpdate(inputName, volumeMul, immediate) {
  const send = () => {
    volumeTimers.delete(inputName);
    void api('/api/obs/volume', {
      method: 'POST',
      body: JSON.stringify({ inputName, volumeMul }),
    }).catch(() => {});
  };
  if (immediate) {
    clearTimeout(volumeTimers.get(inputName));
    send();
    return;
  }
  if (!volumeTimers.has(inputName)) {
    volumeTimers.set(inputName, setTimeout(send, 110));
  }
}

async function handleTwoTapBroadcast(kind) {
  const now = Date.now();
  if (confirmState[kind] <= now) {
    vibrate(8);
    confirmState[kind] = now + 4000;
    render();
    setTimeout(() => { if (confirmState[kind] <= Date.now()) render(); }, 4100);
    return;
  }
  confirmState[kind] = 0;
  vibrate(25);
  const currentlyActive = Boolean(state?.[kind]?.active);
  const nextActive = !currentlyActive;
  try {
    await api(`/api/obs/${kind}`, { method: 'POST', body: JSON.stringify({ active: nextActive }) });
    showToast(`${kind === 'stream' ? 'Stream' : 'Recording'} ${nextActive ? 'started' : 'stopped'}`);
    await refreshState();
  } catch (err) {
    showToast(`Failed: ${err.message}`);
  }
}

els.authForm.addEventListener('submit', (e) => {
  e.preventDefault();
  const val = els.keyInput.value.trim();
  if (!val) return;
  accessKey = val;
  try { localStorage.setItem(STORAGE_KEY, accessKey); } catch {}
  els.keyInput.value = '';
  showDeck();
});

els.transitionBtn.addEventListener('click', () => { void transitionLive(); });

els.refreshBtn.addEventListener('click', () => {
  vibrate(8);
  void refreshState().then(() => refreshPreviews());
  showToast('Refreshed');
});

els.logoutBtn.addEventListener('click', () => {
  try { localStorage.removeItem(STORAGE_KEY); } catch {}
  accessKey = '';
  state = null;
  stagedPreviewScene = null;
  showAuth();
});

els.jumpLiveBtn.addEventListener('click', async () => {
  vibrate(14);
  try {
    await api('/api/obs/jump-live', { method: 'POST', body: '{}' });
    showToast('Jumped to 20s backup');
  } catch (err) {
    showToast(`Failed: ${err.message}`);
  }
});

els.streamToggleBtn.addEventListener('click', () => { void handleTwoTapBroadcast('stream'); });
els.recordToggleBtn.addEventListener('click', () => { void handleTwoTapBroadcast('record'); });

document.addEventListener('visibilitychange', () => {
  if (!document.hidden && accessKey) {
    void refreshState().then(() => refreshPreviews());
  }
});

accessKey = loadAccessKey();
if (accessKey) {
  showDeck();
} else {
  showAuth();
}
