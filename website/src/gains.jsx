import React, { useEffect, useRef, useState } from "react";
import { reducedMotion } from "./hooks.js";
import { play, setSound, startDemo } from "./sound.js";
import { scenarios, metrics, race, dock, torn, reply, reconnects, sources, mean } from "./gains-data.js";

const BEFORE = "#ef5a00";
const NOW = "#f2f1ec";
const TOTAL = 1000;

function useInView(threshold = 0.3) {
  const ref = useRef(null);
  const [seen, setSeen] = useState(false);
  useEffect(() => {
    const io = new IntersectionObserver(([e]) => {
      if (e.isIntersecting) { setSeen(true); io.disconnect(); }
    }, { threshold });
    io.observe(ref.current);
    return () => io.disconnect();
  }, [threshold]);
  return [ref, seen];
}

/* A fixed shuffle, so a scenario always lights the same cells. */
const order = (() => {
  const a = Array.from({ length: TOTAL }, (_, i) => i);
  let s = 7;
  for (let i = TOTAL - 1; i > 0; i--) {
    s = (s * 16807) % 2147483647;
    const j = s % (i + 1);
    [a[i], a[j]] = [a[j], a[i]];
  }
  return a;
})();

/* One pixel per frame. A new `run` restarts the scan; with `sound`, each bad frame clicks. */
function FrameStrip({ value, color, run }) {
  const canvas = useRef(null);

  useEffect(() => {
    const el = canvas.current;
    const g = el.getContext("2d");
    const bad = new Set(order.slice(0, Math.round(value)));
    let head = -1;
    let raf = 0;

    const draw = () => {
      const w = el.clientWidth;
      const cols = w < 480 ? 50 : 125;
      const dpr = window.devicePixelRatio || 1;
      const cell = w / cols;
      const h = cell * (TOTAL / cols);
      if (el.width !== Math.round(w * dpr)) {
        el.width = Math.round(w * dpr);
        el.height = Math.round(h * dpr);
        el.style.height = `${h}px`;
      }
      g.setTransform(dpr, 0, 0, dpr, 0, 0);
      g.clearRect(0, 0, w, h);
      for (let i = 0; i < TOTAL; i++) {
        const age = head - i;
        g.fillStyle = age < 0 ? "#f2f1ec0f" : bad.has(i) ? color : age < 14 ? "#f2f1ec66" : "#f2f1ec21";
        g.fillRect((i % cols) * cell, Math.floor(i / cols) * cell, cell - 1, cell - 1);
      }
    };

    const resize = new ResizeObserver(draw);
    resize.observe(el);
    if (run && reducedMotion() && !run.sound) head = TOTAL + 14;
    else if (run) {
      const start = performance.now() + (run.wait || 0);
      let last = 0;
      const tick = (now) => {
        const p = Math.min(1, Math.max(0, (now - start) / (run.sound ? 2400 : 1200)));
        head = p * (TOTAL + 14);
        if (run.sound) for (let i = last; i < Math.min(TOTAL, head); i++) if (bad.has(i)) { play("glitch"); break; }
        last = Math.floor(head);
        draw();
        if (p < 1) raf = requestAnimationFrame(tick);
        else if (run.last) play("arrive");
      };
      raf = requestAnimationFrame(tick);
    }
    draw();
    return () => { cancelAnimationFrame(raf); resize.disconnect(); };
  }, [value, color, run]);

  return <canvas ref={canvas} aria-hidden="true" />;
}

const PlayIcon = () => <svg width="10" height="10" viewBox="0 0 10 10" fill="currentColor" aria-hidden="true"><path d="M1 0h2v1h2v1h2v1h2v4H7v1H5v1H3v1H1z" /></svg>;

function Row({ title, body, before, after, label, action, children }) {
  return (
    <div className="g-row" role="group" aria-label={label}>
      <div className="g-what">
        <h3>{title}</h3>
        <p>{body}</p>
        {action}
      </div>
      <div className="g-plot">{children}</div>
      <p className="g-result" aria-hidden="true"><s>{before}</s> <b>{after}</b></p>
    </div>
  );
}

const Bar = ({ width, color }) => <span className="g-track"><i style={{ width: `${width}%`, background: color }} /></span>;

const frames = scenarios.clean.frames.map(mean);
const cpu = scenarios.clean.cpu.map(mean);
const delay = [mean(race[0].before), mean(race[0].after)];

/* The bars fill in real time, so a six-second delay takes six seconds to arrive. */
function DelayRow({ seen }) {
  const [clock, setClock] = useState(0);
  const [replay, setReplay] = useState(0);
  useEffect(() => {
    if (!seen) return;
    if (reducedMotion()) { setClock(delay[0]); return; }
    let raf = 0;
    let arrived = false;
    const start = performance.now();
    const tick = (now) => {
      const t = now - start;
      if (replay && !arrived && t >= delay[1]) { arrived = true; play("arrive"); }
      setClock(Math.min(t, delay[0]));
      if (t < delay[0]) raf = requestAnimationFrame(tick);
      else if (replay) play("second");
    };
    raf = requestAnimationFrame(tick);
    return () => cancelAnimationFrame(raf);
  }, [seen, replay]);
  return (
    <Row
      title="Delay behind live"
      body="These bars fill in real time."
      before={`${(delay[0] / 1000).toFixed(1)} s`}
      after={`${(delay[1] / 1000).toFixed(1)} s`}
      label="Delay behind live: 6.3 seconds before, 0.3 seconds in v1.7.0"
      action={<button type="button" className="g-play" onClick={() => setReplay((n) => n + 1)}><PlayIcon /> Replay</button>}
    >
      {delay.map((d, i) => <Bar key={d} width={(Math.min(clock, d) / delay[0]) * 100} color={i ? NOW : BEFORE} />)}
    </Row>
  );
}

const show = (runs) => runs.map((r) => r.toLocaleString("en")).join(" / ");

function Numbers() {
  const rows = [
    ...Object.values(scenarios).flatMap((s) => [
      [`Bad frames per 1,000, ${s.label}`, show(s.frames[0]), show(s.frames[1]), sources.frames],
      ...metrics.map((m) => [`${m.label} (${m.unit}), ${s.label}`, show(s[m.key][0]), show(s[m.key][1]), sources.frames]),
    ]),
    ...race.map((r) => [`Typical delay (ms), 60 fps phone, ${r.label}`, show(r.before), show(r.after), sources.live]),
    ...dock.map((d) => [`200 dock updates (ms), ${d.label}`, d.before, d.after, sources.dock]),
    ...torn.map((t) => [`Torn frames after a lost packet, ${t.label}`, t.before, t.after, sources.torn]),
    ["Reply to next command (ms)", reply.before, reply.after, sources.reply],
    ["Bad frames in 60 reconnects", "not measured", 0, sources.frames],
  ];
  return (
    <details className="g-numbers">
      <summary data-snd="open">See every result, and how it was measured</summary>
      <p>
        The phone and Wi-Fi were simulated, using packet timing recorded from a real phone. OBS ran on Linux on a two-core
        AMD A4-9125, except the torn-frame test, which is a separate benchmark. The frame and delay results are three runs
        each. Smoother Linux video hasn't been tested on Intel or NVIDIA graphics, or with two cameras at once. Windows
        keeps its existing video path.
      </p>
      <div className="table-wrap" tabIndex={0} role="region" aria-label="All measurements">
        <table>
          <thead><tr><th scope="col">Measurement</th><th scope="col">Before</th><th scope="col">After</th><th scope="col">Source</th></tr></thead>
          <tbody>
            {rows.map(([name, before, after, url]) => (
              <tr key={name}><th scope="row">{name}</th><td>{before}</td><td>{after}</td><td><a href={url} target="_blank" rel="noreferrer">#{url.split("/").pop()}</a></td></tr>
            ))}
          </tbody>
        </table>
      </div>
    </details>
  );
}

export function GainCharts() {
  const [ref, seen] = useInView();
  const [runs, setRuns] = useState([null, null]);
  useEffect(() => { if (seen) setRuns([{}, {}]); }, [seen]);
  const hear = () => { setSound(true); startDemo(5200); setRuns([{ sound: true }, { sound: true, wait: 2600, last: true }]); };

  return (
    <div className="g-panel" ref={ref} data-reveal>
      <div className="g-legend">
        <span className="g-key"><i style={{ background: BEFORE }} />Before</span>
        <span className="g-key"><i style={{ background: NOW }} />v1.7.0</span>
      </div>
      <Row
        title="Bad frames in 1,000"
        body="One pixel per frame. Lit ones went wrong."
        before={Math.round(frames[0])}
        after={frames[1].toFixed(1)}
        label="Repeated or skipped frames in 1,000: 74 before, 0.7 in v1.7.0"
        action={<button type="button" className="g-play" data-snd="none" onClick={hear}><PlayIcon /> Hear it</button>}
      >
        <FrameStrip value={frames[0]} color={BEFORE} run={runs[0]} />
        <FrameStrip value={frames[1]} color={NOW} run={runs[1]} />
      </Row>
      <DelayRow seen={seen} />
      <Row
        title="OBS processor use"
        body="Share of one processor core."
        before={`${Math.round(cpu[0])}%`}
        after={`${Math.round(cpu[1])}%`}
        label="OBS processor use: 57% of one core before, 30% in v1.7.0"
      >
        {cpu.map((v, i) => <Bar key={v} width={seen ? v : 0} color={i ? NOW : BEFORE} />)}
      </Row>
      <p className="g-note">
        Three-run averages on good Wi-Fi with a simulated phone and a two-core Linux PC. Lit pixels are placed for
        illustration. Bad Wi-Fi improved less, from 318 to 203 bad frames, and its longest freeze grew from about 0.14 to
        1.6 seconds because OBS now skips ahead to live.
      </p>
      <Numbers />
    </div>
  );
}
