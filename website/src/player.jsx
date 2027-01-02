import React, { useEffect, useRef, useState } from "react";
import { useSound, setSound, onDemo } from "./sound.js";

/* CC0 tracks. Sources and licence are in public/music/CREDITS.txt. */
const tracks = [
  { file: "a-cup-of-tea", title: "A Cup of Tea", artist: "TAD", url: "https://opengameart.org/content/lofi-compilation", length: 168 },
  { file: "chill-lofi", title: "Chill Lofi Inspired", artist: "omfgdude", url: "https://opengameart.org/content/chill-lofi-inspired", length: 120 },
  { file: "morning-rain", title: "Morning Rain", artist: "TAD", url: "https://opengameart.org/content/lofi-compilation", length: 64 },
];

const store = {
  get: (k) => { try { return localStorage.getItem(`openstream-music-${k}`); } catch { return null; } },
  set: (k, v) => { try { localStorage.setItem(`openstream-music-${k}`, v); } catch { /* storage blocked */ } },
};
const clock = (s) => `${Math.floor(s / 60)}:${String(Math.floor(s % 60)).padStart(2, "0")}`;
const VOLUME = 0.4;

const icons = {
  play: "M3 1h2v1h2v1h2v1h2v1h2v2h-2v1H9v1H7v1H5v1H3z",
  pause: "M2 1h3v10H2zM7 1h3v10H7z",
  next: "M1 1h2v1h2v1h2v2h1V1h3v10H8V7H7v2H5v1H3v1H1z",
  prev: "M11 1H9v1H7v1H5v2H4V1H1v10h3V7h1v2h2v1h2v1h2z",
};
const Icon = ({ name }) => <svg width="10" height="10" viewBox="0 0 12 12" fill="currentColor" aria-hidden="true"><path d={icons[name]} /></svg>;

export function Player() {
  const audio = useRef(null);
  const wanted = useRef(false);
  const fade = useRef(0);
  const [i, setI] = useState(0);
  const [playing, setPlaying] = useState(false);
  const [time, setTime] = useState(0);
  const [length, setLength] = useState(tracks[0].length);
  const sound = useSound();
  const track = tracks[i];

  const fadeTo = (target, ms) => {
    cancelAnimationFrame(fade.current);
    const el = audio.current;
    const from = el.volume;
    const start = performance.now();
    const step = (now) => {
      const p = Math.min(1, (now - start) / ms);
      el.volume = Math.min(1, Math.max(0, from + (target - from) * p));
      if (p < 1) fade.current = requestAnimationFrame(step);
    };
    fade.current = requestAnimationFrame(step);
  };

  const start = async () => {
    const el = audio.current;
    wanted.current = true;
    if (el.paused) el.volume = 0;
    try {
      await el.play();
      fadeTo(VOLUME, 1200);
      return true;
    } catch {
      wanted.current = false;
      return false;
    }
  };
  const pause = () => { wanted.current = false; audio.current.pause(); };

  const toggle = () => {
    if (playing) { store.set("state", "paused"); pause(); return; }
    store.set("state", "playing");
    if (!sound) setSound(true);
    start();
  };
  const go = (step) => {
    const el = audio.current;
    if (step < 0 && el.currentTime > 4) { el.currentTime = 0; return; }
    setI((n) => (n + step + tracks.length) % tracks.length);
  };

  /* A new track keeps playing if the last one was. */
  const first = useRef(true);
  useEffect(() => {
    setTime(0);
    setLength(track.length);
    if (first.current) { first.current = false; return; }
    audio.current.load();
    if (wanted.current) start();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [i]);

  /* Browsers block sound until the visitor interacts, so the music starts with their first click or key. */
  useEffect(() => {
    if (store.get("state") === "paused") return;
    const events = ["click", "keydown"];
    const off = () => events.forEach((e) => document.removeEventListener(e, begin));
    const begin = (e) => {
      if (e.target.closest?.(".player, [aria-label='Sound']")) { off(); return; }
      if (store.get("state") === "paused" || store.get("muted")) return;
      start().then((ok) => ok && off());
    };
    events.forEach((e) => document.addEventListener(e, begin));
    return off;
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  /* The mute button in the top bar silences the music too. */
  const resume = useRef(false);
  useEffect(() => {
    if (!sound) {
      store.set("muted", "yes");
      resume.current = wanted.current;
      pause();
    } else {
      store.set("muted", "");
      if (resume.current) { resume.current = false; start(); }
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [sound]);

  /* Step back while "Hear it" plays its glitches. */
  useEffect(() => {
    let back = 0;
    const off = onDemo((ms) => {
      clearTimeout(back);
      fadeTo(VOLUME * 0.12, 200);
      back = setTimeout(() => fadeTo(VOLUME, 900), ms);
    });
    return () => { off(); clearTimeout(back); cancelAnimationFrame(fade.current); };
  }, []);

  /* Keyboard media keys and the system's now-playing panel. */
  useEffect(() => {
    const ms = navigator.mediaSession;
    if (!ms || !window.MediaMetadata) return;
    ms.metadata = new MediaMetadata({
      title: track.title,
      artist: track.artist,
      album: "OpenStream",
      artwork: [{ src: "/apple-touch-icon.png", sizes: "180x180", type: "image/png" }],
    });
    ms.playbackState = playing ? "playing" : "paused";
    const set = (action, fn) => { try { ms.setActionHandler(action, fn); } catch { /* not supported here */ } };
    set("play", toggle);
    set("pause", toggle);
    set("nexttrack", () => go(1));
    set("previoustrack", () => go(-1));
  });

  const control = (name, label, onClick) => (
    <button type="button" aria-label={label} title={label} data-snd="none" onClick={onClick}><Icon name={name} /></button>
  );

  return (
    <aside className="player" aria-label="Music player">
      <audio
        ref={audio}
        src={`/music/${track.file}.mp3`}
        preload="none"
        onPlay={() => setPlaying(true)}
        onPause={() => setPlaying(false)}
        onTimeUpdate={(e) => setTime(e.currentTarget.currentTime)}
        onLoadedMetadata={(e) => setLength(e.currentTarget.duration)}
        onEnded={() => { wanted.current = true; setI((n) => (n + 1) % tracks.length); }}
      />
      {control("prev", "Previous track", () => go(-1))}
      {control(playing ? "pause" : "play", playing ? "Pause music" : "Play music", toggle)}
      {control("next", "Next track", () => go(1))}
      <p>
        {track.title} <a href={track.url} target="_blank" rel="noreferrer" data-snd="none" title="Public domain (CC0). Open the source.">{track.artist}</a>
      </p>
      <input
        type="range" min="0" max={length} step="1" value={Math.min(time, length)}
        style={{ "--p": `${(Math.min(time, length) / length) * 100}%` }}
        aria-label="Seek" aria-valuetext={`${clock(time)} of ${clock(length)}`}
        onChange={(e) => { const t = Number(e.target.value); audio.current.currentTime = t; setTime(t); }}
      />
    </aside>
  );
}
