import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';
import vm from 'node:vm';

const source = readFileSync(new URL('../web/watch.js', import.meta.url), 'utf8');

function receiver(delayParam = '10') {
  const intervals = [];
  const timeouts = [];
  const elements = new Map();
  let bufferedEnd = 0;
  let played = 0;
  let now = 0;
  for (const selector of ['#video', '#overlay', '#status', '#play', '#badge', '#progress-value']) {
    elements.set(selector, {
      textContent: '', hidden: selector === '#play', currentTime: 0,
      buffered: { length: 1, start: () => 0, end: () => bufferedEnd },
      addEventListener() {}, play: async () => { played++; }, pause() {},
    });
  }
  class Player {
    static Events = { LEVEL_LOADED: 'level', FRAG_BUFFERED: 'buffer', ERROR: 'error' };
    static ErrorTypes = { NETWORK_ERROR: 'network', MEDIA_ERROR: 'media' };
    static isSupported() { return true; }
    static instance;
    levels = [];
    loads = [];
    starts = 0;
    handlers = new Map();
    constructor(config) { this.config = config; Player.instance = this; }
    on(event, handler) { this.handlers.set(event, handler); }
    attachMedia() {}
    loadSource(url) { this.loads.push(url); }
    startLoad() { this.starts++; }
    destroy() {}
  }
  vm.runInNewContext(source, {
    document: { querySelector: selector => elements.get(selector) },
    window: { addEventListener() {} },
    location: { origin: 'https://relay.example', hash: `#session=123e4567-e89b-42d3-a456-426614174000&token=${'a'.repeat(64)}&delay=${delayParam}` },
    URL, URLSearchParams, Hls: Player,
    Date: { now: () => now },
    setInterval: callback => { intervals.push(callback); return intervals.length; },
    setTimeout: callback => { timeouts.push(callback); return timeouts.length; },
    clearInterval() {}, clearTimeout() {},
    fetch: async () => ({ ok: true, json: async () => ({ runId: 'run-1' }) }),
  });
  return { player: Player.instance, Player, timeouts, intervals, elements,
    tick: () => { now += 150; intervals[0](); },
    setBuffered: value => { bufferedEnd = value; }, played: () => played };
}

test('startup countdown stays hidden until Go Live and smooths segment arrivals', async () => {
  const app = receiver('45');
  const countdown = app.elements.get('#progress-value');
  assert.equal(countdown.hidden, true);
  await new Promise(setImmediate);
  assert.equal(countdown.hidden, false);
  assert.equal(countdown.textContent, '00:45');
  app.tick();
  assert.equal(countdown.textContent, '00:45');
  app.setBuffered(4);
  app.tick();
  assert.equal(countdown.textContent, '00:45');
  for (let i = 0; i < 5; i++) app.tick();
  assert.equal(countdown.textContent, '00:44');
});

test('an initial manifest failure requests the manifest again', () => {
  const { player, Player, timeouts } = receiver();
  assert.equal(player.loads.length, 1);
  player.handlers.get(Player.Events.ERROR)(null, { fatal: true, type: Player.ErrorTypes.NETWORK_ERROR });
  timeouts.at(-1)();
  assert.equal(player.loads.length, 2);
  assert.equal(player.loads[1], player.loads[0]);
  assert.equal(player.starts, 0);
});

test('a failure after manifest discovery resumes fragment loading', () => {
  const { player, Player, timeouts } = receiver();
  player.levels = [{}];
  player.handlers.get(Player.Events.ERROR)(null, { fatal: true, type: Player.ErrorTypes.NETWORK_ERROR });
  timeouts.at(-1)();
  assert.equal(player.loads.length, 1);
  assert.equal(player.starts, 1);
});

test('playback waits for the requested recovery buffer', async () => {
  const app = receiver('10');
  await new Promise(setImmediate);
  app.setBuffered(5);
  app.intervals[0]();
  assert.equal(app.played(), 0);
  app.setBuffered(10);
  app.intervals[0]();
  await new Promise(setImmediate);
  assert.equal(app.played(), 1);
  assert.equal(app.elements.get('#overlay').hidden, true);
});

test('recording cache delay clamps to 5-60 seconds (default 45s) with 384 MiB buffer', () => {
  const low = receiver('2');
  assert.equal(low.player.config.liveSyncDuration, 5);
  assert.equal(low.player.config.maxBufferSize, 384 * 1024 * 1024);
  const mid = receiver('45');
  assert.equal(mid.player.config.liveSyncDuration, 45);
  const high = receiver('90');
  assert.equal(high.player.config.liveSyncDuration, 60);
});

test('clear cache jumps to 20s backup, recovers progressively, and restores 45s BRB on stall', async () => {
  const intervals = [];
  const listeners = new Map();
  let bufferedEnd = 45;
  let played = 0;
  let nonce = 1;
  const videoEl = {
    currentTime: 0,
    playbackRate: 1,
    preservesPitch: true,
    muted: false,
    ended: false,
    buffered: { length: 1, start: () => 0, end: () => bufferedEnd },
    addEventListener(ev, fn) { listeners.set(ev, fn); },
    play: async () => { played++; },
    pause() {},
  };
  const overlayEl = { hidden: false };
  const overlayTitleEl = { textContent: '' };
  const sectionTitleEl = { textContent: '' };
  const statusEl = { textContent: '' };
  const elements = new Map([
    ['#video', videoEl],
    ['#overlay', overlayEl],
    ['#overlay-title', overlayTitleEl],
    ['#section-title', sectionTitleEl],
    ['#status', statusEl],
    ['#badge', { textContent: '' }],
  ]);
  class Player {
    static Events = { LEVEL_LOADED: 'level', FRAG_BUFFERED: 'buffer', ERROR: 'error' };
    static ErrorTypes = { NETWORK_ERROR: 'network', MEDIA_ERROR: 'media' };
    static isSupported() { return true; }
    levels = [];
    on() {}
    attachMedia() {}
    loadSource() {}
    destroy() {}
  }
  vm.runInNewContext(source, {
    document: { querySelector: selector => elements.get(selector) },
    window: { addEventListener() {} },
    location: { origin: 'https://relay.example', hash: `#session=123e4567-e89b-42d3-a456-426614174000&token=${'a'.repeat(64)}&delay=45` },
    URL, URLSearchParams, Hls: Player,
    setInterval: callback => { intervals.push(callback); return intervals.length; },
    setTimeout: () => 1,
    clearInterval() {}, clearTimeout() {},
    fetch: async () => ({ ok: true, json: async () => ({ runId: 'run-1', jumpLiveNonce: nonce }) }),
  });
  await new Promise(setImmediate);
  // 1. Reaches 45s initial buffer -> starts playing
  intervals[0]();
  await new Promise(setImmediate);
  assert.equal(played, 1);
  assert.equal(overlayEl.hidden, true);

  // 2. Clear Cache triggered (nonce 1 -> 2) -> seeks to 20s backup (45 - 20 = 25)
  nonce = 2;
  await intervals[1]();
  await new Promise(setImmediate);
  assert.equal(videoEl.currentTime, 25);

  // 3. Progressive recovery slows playbackRate gently to 0.97 while ahead < 45s
  intervals[0]();
  assert.equal(videoEl.playbackRate, 0.97);

  // 4. If 20s backup drains dry (waiting event), restores full 45s target & shows BRB screen
  bufferedEnd = 25;
  listeners.get('waiting')();
  assert.equal(videoEl.playbackRate, 1.0);
  assert.equal(overlayEl.hidden, false);
  assert.equal(overlayTitleEl.textContent, 'Be Right Back');
  assert.equal(sectionTitleEl.textContent, 'yashas has disappeared');
});

test('starting soon backdrop transitions to fullscreen animated countdown at 30s of 45s cache and goes live smoothly', async () => {
  const intervals = [];
  const attrs = new Map();
  let bufferedEnd = 0;
  let played = 0;
  let now = 0;
  let curtainTriggers = 0;
  let tickTriggers = 0;

  function makeEl(selector) {
    const classes = new Set();
    return {
      textContent: '',
      innerHTML: '',
      hidden: false,
      currentTime: 0,
      offsetWidth: 100,
      style: {},
      buffered: { length: 1, start: () => 0, end: () => bufferedEnd },
      setAttribute(name, value) { attrs.set(`${selector}:${name}`, value); },
      classList: {
        add(c) {
          classes.add(c);
          if (selector === '#live-curtain' && c === 'active') curtainTriggers++;
          if (selector === '#countdown-number' && c === 'tick') tickTriggers++;
        },
        remove(c) { classes.delete(c); },
        toggle(c, on) { if (on) classes.add(c); else classes.delete(c); },
      },
      addEventListener() {},
      play: async () => { played++; },
      pause() {},
    };
  }

  const elements = new Map();
  for (const sel of [
    '#video', '#overlay', '#overlay-title', '#chip-state', '#status', '#badge',
    '#progress-value', '#countdown-stage', '#countdown-number', '#countdown-ring-fill',
    '#countdown-ripple', '#countdown-meta', '#countdown-bar', '#live-curtain',
  ]) {
    elements.set(sel, makeEl(sel));
  }

  class Player {
    static Events = { LEVEL_LOADED: 'level', FRAG_BUFFERED: 'buffer', ERROR: 'error' };
    static ErrorTypes = { NETWORK_ERROR: 'network', MEDIA_ERROR: 'media' };
    static isSupported() { return true; }
    levels = [];
    on() {}
    attachMedia() {}
    loadSource() {}
    destroy() {}
  }

  vm.runInNewContext(source, {
    document: { querySelector: selector => elements.get(selector) },
    window: { addEventListener() {} },
    location: { origin: 'https://relay.example', hash: `#session=123e4567-e89b-42d3-a456-426614174000&token=${'a'.repeat(64)}&delay=45` },
    URL, URLSearchParams, Hls: Player,
    Date: { now: () => now },
    setInterval: callback => { intervals.push(callback); return intervals.length; },
    setTimeout: () => 1,
    clearInterval() {}, clearTimeout() {},
    fetch: async () => ({ ok: true, json: async () => ({ runId: 'run-1' }) }),
  });

  // Initial state before Go Live is Starting Soon backdrop
  assert.equal(attrs.get('#overlay:data-screen'), 'idle');
  assert.equal(elements.get('#overlay-title').textContent, 'Starting Soon');
  assert.equal(elements.get('#chip-state').textContent, 'STARTING SOON');

  await new Promise(setImmediate);
  assert.equal(attrs.get('#overlay:data-screen'), 'starting');

  // Fill buffer to 29s: stays on Starting Soon caching backdrop
  bufferedEnd = 29;
  for (let i = 0; i < 160; i++) { now += 150; intervals[0](); }
  assert.equal(attrs.get('#overlay:data-screen'), 'starting');

  // Fill buffer to 30s: triggers fullscreen animated countdown (15s remaining)
  bufferedEnd = 30;
  for (let i = 0; i < 12; i++) { now += 150; intervals[0](); }
  assert.equal(attrs.get('#overlay:data-screen'), 'countdown');
  assert.equal(elements.get('#countdown-number').textContent, '15');
  assert.equal(attrs.get('#countdown-stage:data-urgent'), 'false');
  assert.ok(tickTriggers >= 1);

  // Fill buffer to 41s: countdown enters urgent final 5 seconds
  bufferedEnd = 41;
  for (let i = 0; i < 80; i++) { now += 150; intervals[0](); }
  assert.equal(attrs.get('#overlay:data-screen'), 'countdown');
  assert.equal(elements.get('#countdown-number').textContent, '4');
  assert.equal(attrs.get('#countdown-stage:data-urgent'), 'true');

  // Reach 45s cache: transitions smoothly to live with curtain animation
  bufferedEnd = 45;
  now += 150;
  intervals[0]();
  await new Promise(setImmediate);
  assert.equal(played, 1);
  assert.equal(elements.get('#overlay').hidden, true);
  assert.equal(curtainTriggers, 1);
});
