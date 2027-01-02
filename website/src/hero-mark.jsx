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

/* The brand mark in pixels. Light follows the pointer, and clicking it takes a picture. */
export function HeroMark() {
  const ref = useRef(null);
  const began = useRef(0);

  useEffect(() => {
    const el = ref.current;
    const g = el.getContext("2d");
    const cells = readCells();
    const still = reducedMotion();
    const light = { x: -0.7, y: -0.7, tx: -0.7, ty: -0.7 };
    let raf = 0;
    let visible = true;
    let last = 0;
    el.width = COLS * PX;
    el.height = ROWS * PX;

    const draw = (now) => {
      const t = now - began.current;
      const beat = Math.floor(now / 180);
      g.clearRect(0, 0, el.width, el.height);
      for (const { x, y, d, part } of cells) {
        if (!still && t < d * 22) continue;
        const fresh = still ? 0 : Math.max(0, 1 - (t - d * 22) / 260);
        const lit = Math.min(1, Math.max(0, 0.5 + ((x - ROWS / 2) * light.x + (y - ROWS / 2) * light.y) / ROWS));
        let c = part === 9
          ? mix([222, 78, 0], [255, 138, 61], lit)
          : mix([84, 56, 40], [242, 225, 208], lit ** 1.2).map((v) => v * [1, 1, 0.86, 0.7][part]);
        if (!still) c = c.map((v) => v * (0.94 + noise(x, y, beat) * 0.1));
        c = mix(c, [255, 190, 145], fresh);
        g.fillStyle = `rgb(${c.map(Math.round)})`;
        g.fillRect(x * PX, y * PX, PX - 2, PX - 2);
      }
    };
    const loop = (now) => {
      raf = 0;
      light.x += (light.tx - light.x) * 0.1;
      light.y += (light.ty - light.y) * 0.1;
      if (now - last > 32) { draw(now); last = now; }
      if (visible) raf = requestAnimationFrame(loop);
    };
    const move = (e) => {
      const r = el.getBoundingClientRect();
      const dx = e.clientX - r.left - r.width / 3;
      const dy = e.clientY - r.top - r.height / 2;
      const d = Math.max(140, Math.hypot(dx, dy));
      light.tx = dx / d;
      light.ty = dy / d;
    };
    began.current = performance.now();
    if (still) { draw(0); return; }
    window.addEventListener("pointermove", move, { passive: true });
    const io = new IntersectionObserver(([e]) => {
      visible = e.isIntersecting;
      if (visible && !raf) raf = requestAnimationFrame(loop);
    });
    io.observe(el);
    return () => { cancelAnimationFrame(raf); io.disconnect(); window.removeEventListener("pointermove", move); };
  }, []);

  return (
    <button type="button" className="hero-mark" aria-label="Take a picture" data-snd="shutter" onClick={() => { if (!reducedMotion()) began.current = performance.now() + 70; }}>
      <canvas ref={ref} aria-hidden="true" />
    </button>
  );
}
