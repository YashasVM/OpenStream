import React, { useEffect, useRef } from "react";
import { reducedMotion } from "./hooks.js";
import { markPath } from "./mark.js";

const ROWS = 32;
const COLS = 47;
const PX = 12;
const LENS = (23 / 160) * ROWS; // radius of the lens in mark.js, in cells
const mix = (a, b, t) => a.map((v, i) => v + (b[i] - v) * t);
const noise = (x, y, t) => { const s = Math.sin(x * 12.99 + y * 78.23 + t * 37.7) * 43758.5; return s - Math.floor(s); };

/* Reads the brand mark into cells: 1 = ring, 2 and 3 = the frames behind it, 9 = the live lens. */
function readCells() {
  const k = 8;
  const c = document.createElement("canvas");
  c.width = COLS * k;
  c.height = ROWS * k;
  const g = c.getContext("2d", { willReadFrequently: true });
  g.scale((ROWS * k) / 160, (ROWS * k) / 160);
  g.fillStyle = "#fff";
  g.fill(new Path2D(markPath), "evenodd");
  const cells = [];
  for (let y = 0; y < ROWS; y++) {
    let frame = 1;
    let gap = false;
    for (let x = 0; x < COLS; x++) {
      const alpha = g.getImageData(x * k + k / 2, y * k + k / 2, 1, 1).data[3];
      const d = Math.hypot(x + 0.5 - ROWS / 2, y + 0.5 - ROWS / 2);
      if (d < LENS) { cells.push({ x, y, d, part: 9 }); continue; }
      if (alpha < 128) { gap = true; continue; }
      if (d > ROWS / 2 && (gap || frame === 1)) frame++;
      gap = false;
      cells.push({ x, y, d, part: Math.min(frame, 3) });
    }
  }
  return cells;
}

const PAD = 9; // empty cells around the mark, so particles have room to scatter
const REACH = 9; // how close the pointer gets, in cells, before particles move

/* The brand mark in pixels. They scatter from the pointer and reassemble when it leaves.
   Clicking takes a picture, which bursts the whole mark. */
export function HeroMark() {
  const ref = useRef(null);
  const burst = useRef(() => {});

  useEffect(() => {
    const el = ref.current;
    const g = el.getContext("2d");
    const still = reducedMotion();
    const cells = readCells().map((c) => ({ ...c, dx: 0, dy: 0, vx: 0, vy: 0, swirl: noise(c.x, c.y, 1) - 0.5 }));
    const light = { x: -0.7, y: -0.7, tx: -0.7, ty: -0.7 };
    const pointer = { x: -999, y: -999 };
    const began = performance.now();
    let raf = 0;
    let visible = true;
    let last = began;
    el.width = (COLS + PAD * 2) * PX;
    el.height = (ROWS + PAD * 2) * PX;

    const move = (k) => {
      for (const c of cells) {
        const ax = c.x + 0.5 + c.dx - pointer.x;
        const ay = c.y + 0.5 + c.dy - pointer.y;
        const d = Math.hypot(ax, ay) || 0.01;
        if (d < REACH) {
          const push = (1 - d / REACH) ** 2 * 0.95 * k;
          c.vx += (ax / d - (ay / d) * c.swirl * 1.6) * push;
          c.vy += (ay / d + (ax / d) * c.swirl * 1.6) * push;
        }
        c.vx = (c.vx - c.dx * 0.022 * k) * 0.88 ** k;
        c.vy = (c.vy - c.dy * 0.022 * k) * 0.88 ** k;
        c.dx += c.vx * k;
        c.dy += c.vy * k;
      }
    };
    const draw = (now) => {
      const t = now - began;
      const beat = Math.floor(now / 180);
      g.clearRect(0, 0, el.width, el.height);
      for (const { x, y, d, part, dx, dy } of cells) {
        if (!still && t < d * 22) continue;
        const fresh = still ? 0 : Math.max(0, 1 - (t - d * 22) / 260);
        const heat = Math.min(0.75, Math.hypot(dx, dy) / 9);
        const lit = Math.min(1, Math.max(0, 0.5 + ((x - ROWS / 2) * light.x + (y - ROWS / 2) * light.y) / ROWS));
        let c = part === 9
          ? mix([222, 78, 0], [255, 138, 61], lit)
          : mix([84, 56, 40], [242, 225, 208], lit ** 1.2).map((v) => v * [1, 1, 0.86, 0.7][part]);
        if (!still) c = c.map((v) => v * (0.94 + noise(x, y, beat) * 0.1));
        c = mix(c, [255, 122, 40], heat);
        c = mix(c, [255, 190, 145], fresh);
        g.fillStyle = `rgb(${c.map(Math.round)})`;
        g.fillRect((x + PAD + dx) * PX, (y + PAD + dy) * PX, PX - 2, PX - 2);
      }
    };
    const loop = (now) => {
      raf = 0;
      const k = Math.min(2.5, (now - last) / 16.7);
      last = now;
      light.x += (light.tx - light.x) * 0.1;
      light.y += (light.ty - light.y) * 0.1;
      move(k);
      draw(now);
      if (visible) raf = requestAnimationFrame(loop);
    };
    const track = (e) => {
      const r = el.parentElement.getBoundingClientRect();
      const cell = r.width / COLS;
      pointer.x = (e.clientX - r.left) / cell;
      pointer.y = (e.clientY - r.top) / cell;
      const dx = pointer.x - ROWS / 2;
      const dy = pointer.y - ROWS / 2;
      const d = Math.max(ROWS / 2, Math.hypot(dx, dy));
      light.tx = dx / d;
      light.ty = dy / d;
    };
    const release = () => { pointer.x = pointer.y = -999; };
    const lift = (e) => { if (e.pointerType !== "mouse") release(); };

    if (still) { draw(0); return; }
    burst.current = () => {
      for (const c of cells) {
        const a = Math.atan2(c.y + 0.5 - ROWS / 2, c.x + 0.5 - ROWS / 2) + c.swirl;
        const f = 0.7 + noise(c.x, c.y, 2) * 1.1;
        c.vx += Math.cos(a) * f;
        c.vy += Math.sin(a) * f;
      }
    };
    window.addEventListener("pointermove", track, { passive: true });
    window.addEventListener("pointerup", lift);
    window.addEventListener("pointercancel", release);
    document.documentElement.addEventListener("pointerleave", release);
    const io = new IntersectionObserver(([e]) => {
      visible = e.isIntersecting;
      if (visible && !raf) { last = performance.now(); raf = requestAnimationFrame(loop); }
    });
    io.observe(el);
    return () => {
      cancelAnimationFrame(raf);
      io.disconnect();
      window.removeEventListener("pointermove", track);
      window.removeEventListener("pointerup", lift);
      window.removeEventListener("pointercancel", release);
      document.documentElement.removeEventListener("pointerleave", release);
    };
  }, []);

  return (
    <button type="button" className="hero-mark" aria-label="Take a picture" data-snd="shutter" onClick={() => burst.current()}>
      <canvas ref={ref} aria-hidden="true" />
    </button>
  );
}
