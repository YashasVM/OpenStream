/* Every sound is synthesised here; there are no audio files. Nothing plays before a click. */
import { useSyncExternalStore } from "react";

const KEY = "openstream-sound";
let on = true;
try {
  on = localStorage.getItem(KEY) !== "off";
} catch {
  /* storage blocked: keep the default */
}
const listeners = new Set();
let ctx = null;
let master = null;

function audio() {
  if (!on) return null;
  const Ctx = window.AudioContext || window.webkitAudioContext;
  if (!Ctx) return null;
  if (!ctx) {
    ctx = new Ctx();
    master = ctx.createGain();
    master.gain.value = 0.5;
    master.connect(ctx.destination);
  }
  if (ctx.state === "suspended") ctx.resume().catch(() => {});
  return ctx;
}

function tone(freq, { at = 0, dur = 0.06, vol = 0.12, type = "square", to } = {}) {
  const c = audio();
  if (!c) return;
  const t = c.currentTime + at;
  const osc = c.createOscillator();
  const gain = c.createGain();
  osc.type = type;
  osc.frequency.setValueAtTime(freq, t);
  if (to) osc.frequency.exponentialRampToValueAtTime(to, t + dur);
  gain.gain.setValueAtTime(vol, t);
  gain.gain.exponentialRampToValueAtTime(0.0005, t + dur);
  osc.connect(gain).connect(master);
  osc.start(t);
  osc.stop(t + dur + 0.02);
}

function noise({ at = 0, dur = 0.03, vol = 0.3, freq = 2400 } = {}) {
  const c = audio();
  if (!c) return;
  const t = c.currentTime + at;
  const buf = c.createBuffer(1, Math.ceil(c.sampleRate * dur), c.sampleRate);
  const data = buf.getChannelData(0);
  for (let i = 0; i < data.length; i++) data[i] = (Math.random() * 2 - 1) * (1 - i / data.length) ** 3;
  const src = c.createBufferSource();
  src.buffer = buf;
  const filter = c.createBiquadFilter();
  filter.type = "bandpass";
  filter.frequency.value = freq;
  const gain = c.createGain();
  gain.gain.value = vol;
  src.connect(filter).connect(gain).connect(master);
  src.start(t);
}

const sounds = {
  tap: () => tone(520, { dur: 0.035, vol: 0.06 }),
  switch: () => { tone(420, { dur: 0.035, vol: 0.07 }); tone(630, { at: 0.045, dur: 0.045, vol: 0.07 }); },
  open: () => tone(300, { dur: 0.09, vol: 0.07, to: 600, type: "triangle" }),
  shutter: () => { noise({ vol: 0.6 }); noise({ at: 0.075, vol: 0.45, freq: 1500, dur: 0.045 }); },
  download: () => [523, 659, 784, 1047].forEach((f, i) => tone(f, { at: i * 0.07, dur: 0.1, vol: 0.07 })),
  arrive: () => { tone(784, { dur: 0.09, vol: 0.08 }); tone(1175, { at: 0.08, dur: 0.18, vol: 0.08 }); },
  second: () => tone(220, { dur: 0.05, vol: 0.07 }),
  glitch: () => noise({ dur: 0.016, vol: 0.5, freq: 1200 + Math.random() * 2600 }),
};

export const play = (name) => sounds[name]?.();

/* Lets the music step back while a chart plays its sounds. */
const demoListeners = new Set();
export const onDemo = (fn) => { demoListeners.add(fn); return () => demoListeners.delete(fn); };
export const startDemo = (ms) => demoListeners.forEach((fn) => fn(ms));

export function setSound(next) {
  if (next === on) return;
  on = next;
  try {
    localStorage.setItem(KEY, on ? "on" : "off");
  } catch {
    /* storage blocked */
  }
  if (on) play("switch");
  listeners.forEach((fn) => fn());
}

export const useSound = () =>
  useSyncExternalStore((fn) => { listeners.add(fn); return () => listeners.delete(fn); }, () => on);

/** One listener gives every link and button a sound. Override with data-snd. */
export function installClickSounds() {
  const onClick = (e) => {
    const el = e.target.closest("a, button, summary, [role='button']");
    if (!el || el.disabled) return;
    const own = el.dataset.snd;
    if (own === "none") return;
    play(own || (/\/releases\/download\//.test(el.href || "") ? "download" : el.hasAttribute("aria-expanded") ? "open" : el.getAttribute("role") === "tab" ? "switch" : "tap"));
  };
  document.addEventListener("click", onClick);
  return () => document.removeEventListener("click", onClick);
}
