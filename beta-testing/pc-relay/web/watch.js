const video = document.querySelector('#video');
const overlay = document.querySelector('#overlay');
const overlayTitle = document.querySelector('#overlay-title');
const overlayReason = document.querySelector('#overlay-reason');
const sectionTitle = document.querySelector('#section-title');
const chipState = document.querySelector('#chip-state');
const progressValue = document.querySelector('#progress-value');
const brbBar = document.querySelector('#brb-bar');
const brbQuip = document.querySelector('#brb-quip');
const status = document.querySelector('#status');
const elevatorAudio = document.querySelector('#elevator-audio');
const delayNote = document.querySelector('#delay-note');
const badgeEl = document.querySelector('#badge');
const countdownStage = document.querySelector('#countdown-stage');
const countdownNumber = document.querySelector('#countdown-number');
const countdownRingFill = document.querySelector('#countdown-ring-fill');
const countdownRipple = document.querySelector('#countdown-ripple');
const countdownMeta = document.querySelector('#countdown-meta');
const countdownBar = document.querySelector('#countdown-bar');
const liveCurtain = document.querySelector('#live-curtain');

const params = new URLSearchParams(location.hash.slice(1));
const session = params.get('session');
const token = params.get('token');
const followLatest = params.get('follow') === 'latest';
const requestedDelay = Number(params.get('delay') || 45);
const delay = Number.isFinite(requestedDelay) ? Math.max(5, Math.min(60, requestedDelay)) : 45;
const CLEAR_CACHE_BACKUP = Math.min(20, delay);
const ELEVATOR_VOLUME = 0.18;
const COUNTDOWN_RING_CIRCUMFERENCE = 2 * Math.PI * 158;

let activeTargetDelay = delay;
let recoveringToFullDelay = false;
let hasPlayedOnce = false;
let lastJumpNonce = 0;
let quipIndex = 0;
let quipTimer = null;
let currentScreen = 'idle';
let musicFading = false;
let musicFadeTimer = null;
let countdownActive = false;
let lastCountdownSec = null;

// Smoothed buffer readout so the 45s countdown ticks realistically 1s at a time
// instead of jumping in 2–4s chunks when segments arrive.
let displayAhead = 0;
let lastSmoothTickMs = Date.now();

const STARTING_QUIPS = [
  'wrapping each frame in bubble wrap…',
  'in the USA figuring out how to send data packets to India…',
  'negotiating with a cell tower for 5G…',
  'making sure the stream stays razor sharp…',
  'double-checking the signal before stepping out…',
];

const BRB_QUIPS = [
  'he is in search of Wi-Fi…',
  'he is in the USA figuring out how to send data packets to India…',
  'he is negotiating with a cell tower for 5G…',
  'he is hand-carrying data packets across the Atlantic…',
  'he is climbing a hill to get one extra bar of signal…',
  'he is bribing a router with chai…',
  'he is squeezing 1080p through a potato tower…',
];

let hls = null;
let waiting = true;
let ended = false;
let starting = false;
let retryTimer = null;
let alive = true;
let observedRun = null;
let observedStream = null;
let serverEnded = false;
let loadedRun = null;
let polling = false;
let reportingPlayer = false;

function formatClock(sec) {
  const s = Math.max(0, Math.ceil(sec));
  const mins = Math.floor(s / 60);
  const rem = s % 60;
  return `${String(mins).padStart(2, '0')}:${String(rem).padStart(2, '0')}`;
}

function getCountdownTriggerSec(targetDelay) {
  if (targetDelay >= 35) return 30;
  return Math.max(0, targetDelay - Math.min(15, Math.floor(targetDelay / 2)));
}

function retriggerClass(el, className) {
  if (!el?.classList) return;
  el.classList.remove(className);
  void el.offsetWidth;
  el.classList.add(className);
}

function updateCountdownVisuals(remainingSec, shownAhead, targetDelay, progressPct) {
  const sec = Math.max(1, Math.ceil(remainingSec));
  if (countdownNumber) {
    countdownNumber.textContent = String(sec);
    if (lastCountdownSec !== sec) {
      retriggerClass(countdownNumber, 'tick');
      retriggerClass(countdownRipple, 'pulse-out');
    }
  }
  lastCountdownSec = sec;

  if (countdownStage?.setAttribute) {
    countdownStage.setAttribute('data-urgent', sec <= 5 ? 'true' : 'false');
  }
  if (countdownRingFill?.style) {
    const triggerSec = getCountdownTriggerSec(targetDelay);
    const span = Math.max(1, targetDelay - triggerSec);
    const frac = Math.max(0, Math.min(1, (shownAhead - triggerSec) / span));
    countdownRingFill.style.strokeDashoffset = (COUNTDOWN_RING_CIRCUMFERENCE * (1 - frac)).toFixed(2);
  }
  if (countdownMeta) {
    countdownMeta.innerHTML = `Buffer ready &middot; <strong>${Math.floor(shownAhead)}s</strong> / ${targetDelay}s`;
  }
  if (countdownBar?.style) {
    const pct = Math.max(0, Math.min(100, progressPct ?? 0));
    countdownBar.style.width = `${pct.toFixed(1)}%`;
  }
}

function playLiveTransition() {
  retriggerClass(liveCurtain, 'active');
  retriggerClass(video, 'going-live');
}

function startElevatorMusic() {
  if (!elevatorAudio || hasPlayedOnce || musicFading) return;
  try {
    elevatorAudio.volume = ELEVATOR_VOLUME;
    if (elevatorAudio.paused) {
      const p = elevatorAudio.play?.();
      if (p && typeof p.catch === 'function') p.catch(() => {});
    }
  } catch {}
}

function fadeOutElevatorMusic(durationMs = 1400) {
  if (!elevatorAudio || elevatorAudio.paused || musicFading) return;
  musicFading = true;
  clearInterval(musicFadeTimer);
  const startVol = elevatorAudio.volume ?? ELEVATOR_VOLUME;
  const steps = 28;
  const intervalMs = Math.max(20, Math.round(durationMs / steps));
  let step = 0;
  musicFadeTimer = setInterval(() => {
    step++;
    const nextVol = Math.max(0, startVol * (1 - step / steps));
    try { elevatorAudio.volume = nextVol; } catch {}
    if (step >= steps) {
      clearInterval(musicFadeTimer);
      musicFadeTimer = null;
      musicFading = false;
      try {
        elevatorAudio.pause?.();
        elevatorAudio.currentTime = 0;
      } catch {}
    }
  }, intervalMs);
}

function stopElevatorMusicImmediate() {
  clearInterval(musicFadeTimer);
  musicFadeTimer = null;
  musicFading = false;
  if (!elevatorAudio) return;
  try {
    elevatorAudio.pause?.();
    elevatorAudio.currentTime = 0;
  } catch {}
}

function renderOverlay(mode, statusText, progressPct = null, remainingSec = activeTargetDelay) {
  if (!hasPlayedOnce && (!observedRun || serverEnded)) mode = 'idle';
  const idle = mode === 'idle';
  const countdown = mode === 'countdown';
  const startup = mode === 'starting' || countdown;
  if (idle) {
    countdownActive = false;
    lastCountdownSec = null;
  }
  if (brbQuip && currentScreen !== mode) {
    clearInterval(quipTimer);
    quipTimer = (idle || countdown) ? null : setInterval(cycleQuip, 7500);
    quipIndex = 0;
    brbQuip.textContent = (idle || countdown) ? '' : (startup ? STARTING_QUIPS : BRB_QUIPS)[0];
    brbQuip.classList.remove('sw-out');
  }
  currentScreen = mode;
  overlay.setAttribute?.('data-screen', mode);
  if (status.textContent !== statusText) status.textContent = statusText;
  if (chipState) chipState.textContent = idle ? 'STARTING SOON' : countdown ? 'GOING LIVE' : startup ? 'STARTING SOON' : 'RECONNECTING';
  if (overlayTitle) overlayTitle.textContent = idle ? 'Starting Soon' : startup ? 'Starting Soon' : 'Be Right Back';
  if (sectionTitle) sectionTitle.textContent = idle ? 'Waiting for yashas' : startup ? 'yashas is caching your stream' : 'yashas has disappeared';
  if (overlayReason) {
    overlayReason.textContent = idle ? 'yashas is setting up the IRL camera — hang tight, going live shortly.' : startup
      ? 'OpenStream is building a buffer so the stream can stay sharp when the mobile signal dips.'
      : 'OpenStream is rebuilding the buffer so the camera can come back at full quality.';
  }
  if (startup) startElevatorMusic();
  if (progressValue) {
    progressValue.hidden = idle;
    progressValue.textContent = startup ? formatClock(remainingSec) : `${Math.round(progressPct ?? 0)}%`;
  }
  if (brbBar) {
    brbBar.parentElement.hidden = idle;
    brbBar.classList.toggle('indeterminate', progressPct === null);
    brbBar.style.width = progressPct === null ? '' : `${progressPct.toFixed(1)}%`;
  }
  overlay.hidden = false;
}

function nextBufferedRange() {
  const minAhead = Math.max(0.2, activeTargetDelay - 0.3);
  let best = { start: 0, end: 0, ahead: 0, seekTo: null };
  for (let i = 0; i < video.buffered.length; i++) {
    const start = video.buffered.start(i);
    const end = video.buffered.end(i);
    if (end <= video.currentTime + 0.05) continue;
    const inside = video.currentTime >= start && video.currentTime <= end - 0.05;
    const ahead = inside ? end - video.currentTime : end - start;
    const seekTo = inside ? null : start + 0.05;
    if (ahead >= minAhead) {
      return { start, end, ahead, seekTo };
    }
    if (ahead > best.ahead) {
      best = { start, end, ahead, seekTo };
    }
  }
  return best;
}

function bufferedAhead() {
  return nextBufferedRange().ahead;
}

async function beginPlayback() {
  if (starting) return;
  starting = true;
  try {
    const range = nextBufferedRange();
    if (!recoveringToFullDelay && hls && typeof hls.liveSyncPosition === 'number' && Number.isFinite(hls.liveSyncPosition) &&
        hls.liveSyncPosition > video.currentTime + 2 && hls.liveSyncPosition < range.end) {
      video.currentTime = hls.liveSyncPosition;
    } else if (range.seekTo !== null && range.seekTo < range.end) {
      video.currentTime = range.seekTo;
    }
    video.muted = false;
    try {
      await video.play();
    } catch (error) {
      if (error?.name !== 'NotAllowedError') throw error;
      video.muted = true;
      await video.play();
    }
    const wasOverlayVisible = !overlay.hidden;
    waiting = false;
    hasPlayedOnce = true;
    countdownActive = false;
    lastCountdownSec = null;
    currentScreen = 'live';
    clearInterval(quipTimer);
    quipTimer = null;
    displayAhead = activeTargetDelay;
    fadeOutElevatorMusic(1400);
    overlay.hidden = true;
    if (wasOverlayVisible) playLiveTransition();
  } catch {
    // Stay on current starting/BRB screen and retry on next buffer tick.
  } finally {
    starting = false;
  }
}

function updateSmoothDisplay(actualAhead) {
  const now = Date.now();
  const dtSec = Math.max(0.05, Math.min(0.6, (now - lastSmoothTickMs) / 1000));
  lastSmoothTickMs = now;

  if (actualAhead <= 0.1) {
    displayAhead = 0;
    return 0;
  }
  if (displayAhead > actualAhead) {
    // Never drift backward faster than actual buffer
    displayAhead = actualAhead;
  } else {
    // Glide smoothly toward actualAhead at ~1.25x real-time (max 1.25s/sec) so the
    // countdown ticks realistically 45 -> 44 -> 43 without jumping big chunks.
    const maxStep = dtSec * 1.25;
    displayAhead = Math.min(actualAhead, displayAhead + maxStep);
  }
  return displayAhead;
}

function checkBuffer() {
  if (!alive) return;
  if (!hasPlayedOnce && (!observedRun || serverEnded)) return;
  const ahead = bufferedAhead();

  // While live after Clear Cache (20s backup), gently recover back to 45s without stalling.
  if (!waiting && recoveringToFullDelay) {
    if (ahead >= delay - 0.5) {
      recoveringToFullDelay = false;
      activeTargetDelay = delay;
      if (typeof video.playbackRate === 'number') video.playbackRate = 1.0;
    } else if (typeof video.playbackRate === 'number') {
      if ('preservesPitch' in video) video.preservesPitch = true;
      video.playbackRate = 0.97;
    }
    return;
  }

  if (!waiting) return;

  // Never play an already-ended old stream on initial startup; wait on the Starting screen for a live run.
  if (!hasPlayedOnce && ended) {
    displayAhead = 0;
    renderOverlay('starting', 'Waiting for camera packets…', null, activeTargetDelay);
    return;
  }

  if (ahead >= activeTargetDelay - 0.3 || (hasPlayedOnce && ended && ahead > 0.2)) {
    beginPlayback();
    return;
  }

  const shownAhead = updateSmoothDisplay(ahead);
  const pct = shownAhead > 0 ? Math.min(99, (shownAhead / activeTargetDelay) * 100) : null;
  const remaining = Math.max(1, Math.ceil(activeTargetDelay - shownAhead));

  if (hasPlayedOnce) {
    renderOverlay(
      'brb',
      shownAhead > 0
        ? `Rebuilding cache · ${Math.floor(shownAhead)}s / ${activeTargetDelay}s`
        : 'Waiting for data packets from yashas…',
      pct,
    );
  } else {
    const triggerSec = getCountdownTriggerSec(activeTargetDelay);
    if (shownAhead >= triggerSec && activeTargetDelay > triggerSec) {
      countdownActive = true;
    } else if (shownAhead < Math.max(0, triggerSec - 5)) {
      countdownActive = false;
      lastCountdownSec = null;
    }

    if (countdownActive) {
      renderOverlay(
        'countdown',
        `Going live · ${Math.floor(shownAhead)}s / ${activeTargetDelay}s`,
        pct,
        remaining,
      );
      updateCountdownVisuals(remaining, shownAhead, activeTargetDelay, pct);
    } else {
      renderOverlay(
        'starting',
        shownAhead > 0
          ? `Caching stream · ${Math.floor(shownAhead)}s / ${activeTargetDelay}s`
          : 'Waiting for camera packets…',
        pct,
        remaining,
      );
    }
  }
}

function handleClearCache() {
  if (!alive) return;
  if (!hasPlayedOnce && (!observedRun || serverEnded)) return;
  if (video.buffered.length > 0) {
    const liveEnd = video.buffered.end(video.buffered.length - 1);
    if (liveEnd > 2.5) {
      const backup = liveEnd > CLEAR_CACHE_BACKUP + 0.5 ? CLEAR_CACHE_BACKUP : Math.max(2, liveEnd - 0.5);
      video.currentTime = Math.max(0, liveEnd - backup);
    }
  }
  activeTargetDelay = CLEAR_CACHE_BACKUP;
  recoveringToFullDelay = activeTargetDelay < delay;
  const ahead = bufferedAhead();
  if (ahead >= CLEAR_CACHE_BACKUP - 0.5 || ahead >= 2) {
    beginPlayback();
  } else {
    checkBuffer();
  }
}

function connect() {
  if (!alive) return;
  const url = new URL(`/api/sessions/${session}/index.m3u8`, location.origin);
  url.searchParams.set('token', token);
  if (typeof Hls !== 'undefined' && Hls.isSupported()) {
    hls = new Hls({
      autoStartLoad: true,
      liveSyncDuration: delay,
      liveMaxLatencyDuration: delay + 10,
      liveSyncOnStallIncrease: 0,
      maxLiveSyncPlaybackRate: 1,
      maxBufferLength: Math.max(60, delay + 20),
      maxMaxBufferLength: Math.max(120, delay + 60),
      maxBufferSize: 384 * 1024 * 1024,
      backBufferLength: 10,
      lowLatencyMode: false,
      startFragPrefetch: true,
    });
    hls.on(Hls.Events.LEVEL_LOADED, (_event, data) => {
      ended = !data.details.live;
      if (!ended && observedRun) {
        loadedRun = observedRun;
      }
      if (ended && (video.ended || !hasPlayedOnce || (waiting && bufferedAhead() <= 0.2))) {
        maybeReconnectAfterEnd();
      }
    });
    hls.on(Hls.Events.FRAG_BUFFERED, checkBuffer);
    hls.on(Hls.Events.ERROR, (_event, data) => {
      if (!data.fatal) return;
      if (data.type === Hls.ErrorTypes.NETWORK_ERROR) {
        if (data.response?.code === 401 || data.response?.code === 403) {
          renderOverlay(hasPlayedOnce ? 'brb' : 'starting', 'Receiver link expired — refresh OBS dock to re-pair.', null, activeTargetDelay);
          return;
        }
        renderOverlay(
          hasPlayedOnce ? 'brb' : 'starting',
          'Waiting for data packets — reconnecting automatically…',
          null,
          activeTargetDelay,
        );
        clearTimeout(retryTimer);
        retryTimer = setTimeout(() => {
          if (!hls || !alive) return;
          if (hls.levels.length === 0) hls.loadSource(url.href);
          else hls.startLoad();
        }, 2500);
      } else if (data.type === Hls.ErrorTypes.MEDIA_ERROR) {
        hls.recoverMediaError();
      } else {
        renderOverlay(hasPlayedOnce ? 'brb' : 'starting', 'Recovering stream decoder…', null, activeTargetDelay);
      }
    });
    hls.attachMedia(video);
    hls.loadSource(url.href);
  } else {
    renderOverlay('starting', 'Use OBS Browser Source with H.264 playback support.', null, activeTargetDelay);
  }
}

function maybeReconnectAfterEnd() {
  if (!observedRun) return;
  if (!serverEnded || (loadedRun && observedRun !== loadedRun) || (!loadedRun && observedRun)) {
    reconnectForNewRun();
  }
}

function reconnectForNewRun() {
  hls?.destroy();
  hls = null;
  video.removeAttribute('src');
  video.load();
  waiting = true;
  ended = false;
  displayAhead = 0;
  countdownActive = false;
  lastCountdownSec = null;
  activeTargetDelay = delay;
  recoveringToFullDelay = false;
  if (typeof video.playbackRate === 'number') video.playbackRate = 1.0;
  loadedRun = observedRun;
  connect();
}

function applyJumpNonce(nonce) {
  if (typeof nonce !== 'number' || nonce <= lastJumpNonce) return;
  const shouldJump = lastJumpNonce > 0;
  lastJumpNonce = nonce;
  if (shouldJump) {
    handleClearCache();
  }
}

async function checkRun() {
  if (!alive || polling) return;
  polling = true;
  try {
    if (followLatest) {
      const latestRes = await fetch('/api/dock/state', { cache: 'no-store' });
      if (latestRes.ok) {
        const latest = await latestRes.json();
        if (latest.sessionId && latest.sessionId !== session) {
          location.href = `/obs/latest?delay=${delay}`;
          return;
        }
        applyJumpNonce(latest.jumpLiveNonce);
      }
    }
    const url = new URL(`/api/sessions/${session}/status`, location.origin);
    url.searchParams.set('token', token);
    const response = await fetch(url, { cache: 'no-store' });
    if (!response.ok) return;
    const result = await response.json();
    applyJumpNonce(result.jumpLiveNonce);
    if (typeof result.runId !== 'string') return;
    const freshStream = result.streamId && observedStream && result.streamId !== observedStream;
    const showStartup = !result.ended && (!observedRun || serverEnded || freshStream);
    observedRun = result.runId;
    observedStream = result.streamId ?? null;
    serverEnded = Boolean(result.ended);
    if (showStartup) {
      hasPlayedOnce = false;
      if (loadedRun || ended) reconnectForNewRun();
      else loadedRun = observedRun;
      checkBuffer();
      return;
    }
    if (serverEnded && !hasPlayedOnce) {
      stopElevatorMusicImmediate();
      renderOverlay('idle', 'Waiting for Go Live');
      return;
    }
    if (!ended && !video.ended) {
      if (!loadedRun) loadedRun = result.runId;
      if (loadedRun && result.runId !== loadedRun && !serverEnded) {
        reconnectForNewRun();
      }
      return;
    }
    if (video.ended || !hasPlayedOnce || (waiting && bufferedAhead() <= 0.2)) {
      maybeReconnectAfterEnd();
    }
  } catch {
    // Playlist loading owns the visible connection state and retry policy.
  } finally {
    polling = false;
  }
}

function computeActualDelaySec() {
  if (!waiting && hls && hls.playingDate instanceof Date && !Number.isNaN(hls.playingDate.getTime())) {
    return Math.max(0, Math.round((Date.now() - hls.playingDate.getTime()) / 1000));
  }
  const ahead = bufferedAhead();
  if (ahead > 0.5) return Math.round(ahead);
  return 0;
}

function updateDelayDisplay() {
  if (!delayNote) return;
  const actualSec = computeActualDelaySec() || activeTargetDelay;
  delayNote.innerHTML = `Stream is delayed <strong>${actualSec}s</strong> for better quality`;
}

async function reportPlayerState() {
  if (!alive || reportingPlayer || !session || !token) return;
  reportingPlayer = true;
  try {
    const url = new URL(`/api/sessions/${session}/player-state`, location.origin);
    url.searchParams.set('token', token);
    const res = await fetch(url, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        actualDelaySec: computeActualDelaySec(),
        bufferedAheadSec: Math.round(bufferedAhead()),
        targetDelaySec: activeTargetDelay,
        state: currentScreen === 'countdown' ? 'starting' : currentScreen,
      }),
    });
    if (res.ok) {
      const data = await res.json();
      applyJumpNonce(data.jumpLiveNonce);
    }
  } catch {
    // Best-effort telemetry to phone app.
  } finally {
    reportingPlayer = false;
  }
}

function cycleQuip() {
  if (!brbQuip || overlay.hidden || currentScreen === 'idle') return;
  const pool = currentScreen === 'starting' ? STARTING_QUIPS : BRB_QUIPS;
  quipIndex = (quipIndex + 1) % pool.length;
  const nextText = pool[quipIndex];
  if (brbQuip.classList) {
    brbQuip.classList.add('sw-out');
    const screen = currentScreen;
    setTimeout(() => {
      if (!alive || overlay.hidden || currentScreen !== screen) return;
      brbQuip.textContent = nextText;
      brbQuip.classList.remove('sw-out');
    }, 170);
  } else {
    brbQuip.textContent = nextText;
  }
}

video.addEventListener('waiting', () => {
  if (video.ended) return;
  activeTargetDelay = delay;
  recoveringToFullDelay = false;
  displayAhead = 0;
  countdownActive = false;
  lastCountdownSec = null;
  if (typeof video.playbackRate === 'number') video.playbackRate = 1.0;
  waiting = true;
  video.pause();
  checkBuffer();
});

video.addEventListener('ended', () => {
  ended = true;
  activeTargetDelay = delay;
  recoveringToFullDelay = false;
  displayAhead = 0;
  countdownActive = false;
  lastCountdownSec = null;
  if (typeof video.playbackRate === 'number') video.playbackRate = 1.0;
  if (observedRun && (!serverEnded || (loadedRun && observedRun !== loadedRun))) {
    reconnectForNewRun();
  } else {
    hasPlayedOnce = true;
    waiting = true;
    renderOverlay('brb', 'Waiting for data packets from yashas…', null, null);
  }
});

if (elevatorAudio) {
  elevatorAudio.addEventListener?.('canplaythrough', () => {
    if (currentScreen === 'starting' || currentScreen === 'countdown') startElevatorMusic();
  });
}

window.addEventListener('click', () => {
  if (currentScreen === 'starting' || currentScreen === 'countdown') startElevatorMusic();
  if (video.muted) video.muted = false;
});

window.addEventListener('pagehide', () => {
  alive = false;
  stopElevatorMusicImmediate();
  clearTimeout(retryTimer);
  clearInterval(bufferTimer);
  clearInterval(runTimer);
  clearInterval(quipTimer);
  clearInterval(telemetryTimer);
  hls?.destroy();
});

const bufferTimer = setInterval(() => {
  checkBuffer();
  updateDelayDisplay();
}, 150);
const runTimer = setInterval(checkRun, 2000);
const telemetryTimer = setInterval(reportPlayerState, 1500);

if (badgeEl) badgeEl.textContent = params.get('stats') === '1' ? `${delay}s recovery delay` : '';
updateDelayDisplay();

if (!session || !/^[a-f0-9-]{36}$/i.test(session) || !token || !/^[a-zA-Z0-9_-]{32,128}$/.test(token)) {
  renderOverlay('starting', 'Paste the complete private receiver URL from your OpenStream-IRL pairing page into OBS.', null, delay);
  clearInterval(bufferTimer);
  clearInterval(runTimer);
  clearInterval(quipTimer);
  clearInterval(telemetryTimer);
} else {
  renderOverlay('idle', 'Waiting for Go Live');
  connect();
  checkRun();
}
