import React, { useEffect, useRef, useState } from "react";
import { createRoot } from "react-dom/client";
import "@fontsource-variable/geist-mono";
import "./styles.css";
import { markViewBox, markPath, lensPath } from "./mark.js";
import {
  releaseVersion,
  links,
  ticker,
  specs,
  cameras,
  features,
  transports,
  pipeline,
  ports,
  competitors,
  comparison,
  disadvantages,
  platforms,
  golive,
  roadmap,
  faq,
} from "./content.js";
import {
  useSmoothScroll,
  useReveal,
  useActiveSection,
  useScrolled,
  usePlatform,
  useCopy,
  usePullEmoji,
} from "./hooks.js";

/* Smooth fade-out then fade-in wrapper for tab / mode switches */
function SmoothSwitch({ activeKey, render, className = "" }) {
  const [shownKey, setShownKey] = useState(activeKey);
  const [phase, setPhase] = useState("in");
  const timer = useRef(0);

  useEffect(() => {
    if (activeKey === shownKey) return;
    clearTimeout(timer.current);
    setPhase("out");
    timer.current = setTimeout(() => {
      setShownKey(activeKey);
      setPhase("in");
    }, 150);
    return () => clearTimeout(timer.current);
  }, [activeKey, shownKey]);

  return <div className={`sw sw-${phase} ${className}`}>{render(shownKey)}</div>;
}

const pullEmojis = [
  { src: "/emoji/camera-flash.png", label: "caught in 4k" },
  { src: "/emoji/camera.png", label: "say cheese" },
  { src: "/emoji/clapper.png", label: "action" },
  { src: "/emoji/movie.png", label: "rolling" },
  { src: "/emoji/camcorder.png", label: "live feed" },
  { src: "/emoji/eyes.png", label: "peeking" },
  { src: "/emoji/dish.png", label: "signal lock" },
  { src: "/emoji/zap.png", label: "low latency" },
  { src: "/emoji/fire.png", label: "4k30 hdr" },
  { src: "/emoji/alien.png", label: "open source" },
  { src: "/emoji/sparkles.png", label: "10-bit color" },
];

/* Pull-down random HQ iOS emoji easter egg (no screen flash) */
function PullEmoji() {
  const { pull, popped, idx } = usePullEmoji(pullEmojis.length);
  const item = pullEmojis[idx] || pullEmojis[0];
  const visible = pull > 8 || popped;
  const progress = Math.min(1, pull / 70);
  const scale = popped ? 1.18 : 0.72 + progress * 0.3;
  const tilt = popped ? -6 : (progress - 0.5) * 6;

  return (
    <div className={`pull-cam${visible ? " on" : ""}${popped ? " snapped" : ""}`} aria-hidden="true">
      <div
        className="pull-cam-icon"
        style={{ transform: `scale(${scale.toFixed(3)}) rotate(${tilt.toFixed(1)}deg)` }}
      >
        <img src={item.src} alt="" width="54" height="54" decoding="async" />
      </div>
      <span className="pull-cam-label">{popped ? item.label : "pull down"}</span>
    </div>
  );
}

/* ───────── Brand ───────── */

function Tally({ size = "md" }) {
  return <i className={`tally tally-${size}`} aria-hidden="true" />;
}

function Mark({ height, live = false, className = "" }) {
  return (
    <svg className={`mark ${className}`} height={height} viewBox={markViewBox} fill="currentColor" aria-hidden="true">
      <path fillRule="evenodd" d={markPath} />
      {live && <path className="mark-lens" d={lensPath} />}
    </svg>
  );
}

function Wordmark({ version = false }) {
  return (
    <span className="wordmark">
      <Mark height={20} live />
      <span className="wordmark-text">OpenStream</span>
      {version && <span className="wordmark-ver">{releaseVersion}</span>}
    </span>
  );
}

function GitHubIcon({ size = 15 }) {
  return (
    <svg width={size} height={size} viewBox="0 0 24 24" fill="currentColor" aria-hidden="true">
      <path d="M12 .5a12 12 0 0 0-3.79 23.39c.6.11.82-.26.82-.58v-2.03c-3.34.73-4.04-1.61-4.04-1.61-.55-1.39-1.33-1.76-1.33-1.76-1.09-.74.08-.73.08-.73 1.2.09 1.84 1.24 1.84 1.24 1.07 1.83 2.81 1.3 3.5 1 .11-.78.42-1.3.76-1.6-2.66-.3-5.47-1.33-5.47-5.93 0-1.31.47-2.38 1.24-3.22-.12-.3-.54-1.52.12-3.18 0 0 1.01-.32 3.3 1.23a11.5 11.5 0 0 1 6 0c2.29-1.55 3.3-1.23 3.3-1.23.66 1.66.24 2.88.12 3.18.77.84 1.24 1.91 1.24 3.22 0 4.61-2.81 5.62-5.49 5.92.43.37.81 1.1.81 2.22v3.29c0 .32.22.7.83.58A12 12 0 0 0 12 .5Z" />
    </svg>
  );
}

function WindowsIcon({ size = 20 }) {
  return (
    <svg width={size} height={size} viewBox="0 0 24 24" fill="currentColor" aria-hidden="true">
      <rect x="2.5" y="2.5" width="8.7" height="8.7" rx="1.2" />
      <rect x="12.8" y="2.5" width="8.7" height="8.7" rx="1.2" />
      <rect x="2.5" y="12.8" width="8.7" height="8.7" rx="1.2" />
      <rect x="12.8" y="12.8" width="8.7" height="8.7" rx="1.2" />
    </svg>
  );
}

function LinuxIcon({ size = 20 }) {
  return (
    <svg width={size} height={size} viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.9" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
      <rect x="2.5" y="4" width="19" height="16" rx="3" />
      <path d="m7 9.5 3 2.5-3 2.5" />
      <path d="M12.5 14.5H17" />
    </svg>
  );
}

function AndroidIcon({ size = 22 }) {
  return (
    <svg width={size} height={size} viewBox="0 0 24 24" fill="currentColor" aria-hidden="true">
      <path d="M17.523 15.341a.85.85 0 1 1 0-1.7.85.85 0 0 1 0 1.7m-11.046 0a.85.85 0 1 1 0-1.7.85.85 0 0 1 0 1.7m11.405-6.02 1.9-3.29a.4.4 0 1 0-.692-.4l-1.925 3.333a11.77 11.77 0 0 0-10.33 0L4.91 5.63a.4.4 0 1 0-.692.4l1.9 3.29C2.853 11.094.644 14.374.33 18.25h23.34c-.314-3.876-2.523-7.156-5.788-8.929" />
    </svg>
  );
}

function SectionHead({ index, label, title, sub, children }) {
  return (
    <div className="sec-head" data-reveal>
      <div className="sec-label">
        <span className="sec-index">{index}</span>
        <span>{label}</span>
      </div>
      <h2 className="sec-title">{title}</h2>
      {sub && <p className="sec-sub">{sub}</p>}
      {children}
    </div>
  );
}

/* ───────── Nav ───────── */

const navItems = [
  ["features", "Features"],
  ["connect", "Wi-Fi / USB"],
  ["compare", "Compare"],
  ["download", "Download"],
  ["faq", "FAQ"],
];

function Nav() {
  const scrolled = useScrolled();
  const active = useActiveSection(navItems.map(([id]) => id));
  return (
    <header className={`nav-wrap${scrolled ? " scrolled" : ""}`}>
      <nav className="nav" aria-label="Primary">
        <a href="#top" className="nav-brand" aria-label="OpenStream home">
          <Wordmark version />
        </a>
        <div className="nav-links">
          {navItems.map(([id, label]) => (
            <a key={id} href={`#${id}`} className={active === id ? "on" : ""}>
              {label}
            </a>
          ))}
        </div>
        <div className="nav-actions">
          <a href={links.repo} target="_blank" rel="noreferrer" className="btn btn-icon" aria-label="Source on GitHub">
            <GitHubIcon />
          </a>
          <a href="#download" className="btn btn-primary btn-sm">
            Download
          </a>
        </div>
      </nav>
    </header>
  );
}

/* ───────── Hero ───────── */

function Hero({ platform }) {
  const [camCue, setCamCue] = useState(false);

  useEffect(() => {
    let off = 0;
    const on = setTimeout(() => {
      setCamCue(true);
      off = setTimeout(() => setCamCue(false), 2200);
    }, 5000);
    return () => {
      clearTimeout(on);
      clearTimeout(off);
    };
  }, []);

  return (
    <section className="hero" id="top">
      <Mark className="hero-mark" />

      <div className="container hero-inner">
        <div className="hero-chip rise" style={{ "--d": "0ms" }}>
          <Tally size="sm" />
          <span>{releaseVersion}</span>
          <span className="sep" />
          <span>mit open source</span>
          <span className="sep" />
          <span>android → obs</span>
        </div>

        <h1 className="hero-title">
          <span className="line rise" style={{ "--d": "40ms" }}>Your phone is</span>
          <span className="line rise" style={{ "--d": "90ms" }}>
            already a{" "}
            <span className={`cam-word${camCue ? " cam-cue" : ""}`}>
              <i className="cam-c tl" aria-hidden="true" />
              <i className="cam-c tr" aria-hidden="true" />
              <i className="cam-c bl" aria-hidden="true" />
              <i className="cam-c br" aria-hidden="true" />
              <span className="cam-text">camera</span>
              <span className="cam-dot">.</span>
            </span>
          </span>
        </h1>
        <p className="hero-kicker rise" style={{ "--d": "130ms" }}>
          <span className="kicker-name">OpenStream</span> gets <span className="hl">OBS</span> to admit it.
        </p>

        <div className="hero-foot rise" style={{ "--d": "190ms" }}>
          <p className="hero-lead">
            Multi-cam Android streaming directly into OBS on Windows and Linux, with{" "}
            <strong>4K30 10-bit HDR</strong> over USB and full Camera2 controls.
          </p>
          <div className="hero-cta">
            <a href="#download" className="btn btn-primary">
              Download for {platforms[platform].label}
              <span className="btn-arrow" aria-hidden="true">↓</span>
            </a>
            <a href={links.repo} target="_blank" rel="noreferrer" className="btn btn-ghost">
              <GitHubIcon /> Source on GitHub
            </a>
          </div>
        </div>

        <div className="specs-grid hero-specs rise" style={{ "--d": "240ms" }} aria-label="Key specifications">
          {specs.map((s) => (
            <div key={s.value} className={`spec${s.accent ? " accent" : ""}`}>
              <strong>{s.value}</strong>
              <span>{s.label}</span>
            </div>
          ))}
        </div>
      </div>
    </section>
  );
}

/* ───────── Ticker ───────── */

function Ticker() {
  const row = ticker.map((t, i) => (
    <span key={i} className="tick">
      {t}
      <Tally size="sm" />
    </span>
  ));
  return (
    <div className="ticker" aria-label={ticker.join(", ")}>
      <div className="ticker-track" aria-hidden="true">
        {row}
        {row}
      </div>
    </div>
  );
}

/* ───────── Features ───────── */

function Readout({ kind }) {
  switch (kind) {
    case "multicam":
      return (
        <div className="ro ro-table">
          {cameras.map((c) => (
            <div key={c.id} className="ro-row">
              <span className="ro-k">{c.name}</span>
              <span>{c.device}</span>
              <span className="ro-dim">{c.transport}</span>
              <span className="ro-ok"><i />live</span>
            </div>
          ))}
          <div className="ro-row ro-ghost">
            <span className="ro-k">Cam D</span>
            <span>Discovered on LAN</span>
            <span className="ro-dim">Wi-Fi</span>
            <span className="ro-link">bind →</span>
          </div>
        </div>
      );
    case "hdr":
      return (
        <div className="ro ro-hdr">
          <div className="hdr-row">
            <span className="ro-k">8-bit</span>
            <span className="hdr-bar banded" />
            <span className="ro-dim">256 steps</span>
          </div>
          <div className="hdr-row">
            <span className="ro-k hl">10-bit</span>
            <span className="hdr-bar smooth" />
            <span className="hl">1,024 steps</span>
          </div>
          <div className="ro-foot">HLG10 → HEVC Main10 → I010 / P010 · BT.2020</div>
        </div>
      );
    case "pro":
      return (
        <div className="ro ro-kv">
          {[["ISO", "400"], ["Shutter", "1/60"], ["EV", "+0.3"], ["WB", "5600K"], ["Focus", "0.42 m"], ["Lock", "AE/AWB/AF"]].map(([k, v]) => (
            <div key={k}><span className="ro-dim">{k}</span><span className="ro-v">{v}</span></div>
          ))}
        </div>
      );
    case "abr":
      return (
        <div className="ro ro-log">
          <div><span><span className="ro-dim">21:04:12 </span>rtt 9 ms · loss 0.0%</span><span className="ro-v">12.0 Mbps</span></div>
          <div><span><span className="ro-dim">21:04:15 </span>rtt 41 ms · loss 2.3%</span><span className="warn">↓ 8.4 Mbps</span></div>
          <div><span><span className="ro-dim">21:04:19 </span>rtt 14 ms · loss 0.1%</span><span className="ro-v">↑ 10.6 Mbps</span></div>
          <div><span><span className="ro-dim">21:04:24 </span>rtt 9 ms · loss 0.0%</span><span className="ok">↑ 12.0 Mbps</span></div>
          <div className="ro-foot">encoder untouched · timestamps intact</div>
        </div>
      );
    case "audio":
      return (
        <div className="ro ro-meter">
          <div className="meter-head"><span className="ro-k">Cam A · AAC</span><span className="ro-v">-12 dB</span></div>
          <div className="meter" aria-hidden="true">
            {Array.from({ length: 28 }, (_, i) => <i key={i} style={{ "--i": i }} />)}
          </div>
          <div className="meter-head"><span className="ro-dim">Desktop audio</span><span className="ro-dim">separate</span></div>
        </div>
      );
    case "smooth":
      return (
        <div className="ro ro-log">
          <div><span>repeated or skipped, before</span><span className="warn">74 / 1,000</span></div>
          <div><span>repeated or skipped, now</span><span className="ok">0.7 / 1,000</span></div>
          <div><span>OBS CPU, one core</span><span className="ro-v">57% → 30%</span></div>
          <div className="ro-foot">simulated phone · good Wi-Fi · AMD A4-9125</div>
        </div>
      );
    case "iso":
      return (
        <div className="ro ro-log">
          <div><span>Cam A</span><span className="ro-v">video + sound</span></div>
          <div><span>Cam B</span><span className="ro-v">video + sound</span></div>
          <div><span>Timeline</span><span className="ok">FCPXML</span></div>
          <div className="ro-foot">MKV or MP4 · one file per phone</div>
        </div>
      );
    case "background":
      return (
        <div className="ro ro-log">
          <div><span>Screen</span><span className="ro-v">locked</span></div>
          <div><span>Camera</span><span className="ok">live</span></div>
          <div><span>Tally</span><span className="warn">program</span></div>
          <div className="ro-foot">Stop button in the notification</div>
        </div>
      );
    case "screen":
      return (
        <div className="ro ro-screen">
          <div className="screen-bar">
            <span className="screen-word">SCREEN DIM</span>
            <span className="screen-meta">
              <span>MediaProjection</span>
              <span>scrcpy per-app</span>
            </span>
          </div>
          <div className="ro-foot">display off · stream on · cooler phone on long shoots</div>
        </div>
      );
    case "irl":
      return (
        <div className="ro ro-irl">
          <div className="ro-dest">
            {["Twitch", "YouTube", "Kick", "Facebook", "custom SRT"].map((d) => (
              <span key={d}>{d}</span>
            ))}
          </div>
          <div className="ro-foot">RTMP · RTMPS · SRT · locked-screen capture · Tailscale HLS relay</div>
        </div>
      );
    default:
      return null;
  }
}

function Features() {
  const onMove = (e) => {
    const r = e.currentTarget.getBoundingClientRect();
    e.currentTarget.style.setProperty("--mx", `${e.clientX - r.left}px`);
    e.currentTarget.style.setProperty("--my", `${e.clientY - r.top}px`);
  };
  return (
    <section className="section" id="features">
      <div className="container">
        <SectionHead
          index="01"
          label="Features"
          title={<>Built directly<br /><span className="dim">for OBS Studio.</span></>}
          sub="Native source plugin, Qt6 control dock, and direct hardware encoding on Android."
        />
        <div className="bento">
          {features.map((f, i) => (
            <article
              key={f.key}
              className={`card${f.span ? ` ${f.span}` : ""}`}
              data-reveal
              style={{ "--d": `${(i % 3) * 60}ms` }}
              onMouseMove={onMove}
            >
              <div className="card-copy">
                <span className="card-tag">{f.tag}</span>
                <h3>{f.title}</h3>
                <p>{f.body}</p>
              </div>
              <Readout kind={f.key} />
            </article>
          ))}
        </div>
      </div>
    </section>
  );
}

/* ───────── Wi-Fi / USB ───────── */

function Connect() {
  const [mode, setMode] = useState("usb");
  const keys = Object.keys(transports);
  return (
    <section className="section" id="connect">
      <div className="container">
        <SectionHead
          index="02"
          label="Wi-Fi or USB"
          title={<>Choose the transport<br /><span className="dim">per source in the dock.</span></>}
        />
        <div className="connect" data-reveal>
          <div className="connect-copy">
            <div className="seg seg-lg" role="tablist" aria-label="Connection">
              <span className="seg-ink" style={{ "--i": keys.indexOf(mode), "--n": keys.length }} aria-hidden="true" />
              {keys.map((k) => (
                <button key={k} type="button" role="tab" aria-selected={mode === k} className={mode === k ? "on" : ""} onClick={() => setMode(k)}>
                  {transports[k].label}
                </button>
              ))}
            </div>
            <SmoothSwitch
              activeKey={mode}
              className="connect-body"
              render={(k) => {
                const t = transports[k];
                return (
                  <>
                    <h3>{t.title}</h3>
                    <p>{t.body}</p>
                    <div className="pills">
                      {t.modes.map((m) => <span key={m} className={/4K|HLG/.test(m) ? "hot" : ""}>{m}</span>)}
                    </div>
                    <dl className="connect-stats">
                      {t.stats.map(([label, val]) => (
                        <div key={label}><dt>{label}</dt><dd>{val}</dd></div>
                      ))}
                    </dl>
                  </>
                );
              }}
            />
          </div>
          <div className="connect-art" aria-hidden="true">
            <SmoothSwitch
              activeKey={mode}
              className="connect-art-in"
              render={(k) => {
                const t = transports[k];
                return (
                  <>
                    <span className="connect-word">{t.label}</span>
                    <div className="route">
                      <span>phone</span>
                      <i className={`route-line ${k}`} />
                      <span>obs</span>
                    </div>
                  </>
                );
              }}
            />
          </div>
        </div>
      </div>
    </section>
  );
}

/* ───────── Pipeline ───────── */

function Pipeline() {
  return (
    <section className="section" id="how">
      <div className="container">
        <SectionHead
          index="03"
          label="How it works"
          title={<>From Camera2<br /><span className="dim">straight into OBS.</span></>}
          sub="Hardware video and audio go over SRT 1.5.7 on your LAN or USB cable, straight into FFmpeg inside OBS."
        />
        <ol className="pipe">
          <i className="pipe-signal" aria-hidden="true" />
          {pipeline.map((p, i) => (
            <li key={p.step} data-reveal style={{ "--d": `${i * 70}ms` }}>
              <span className="pipe-num">{p.step}</span>
              <h3>{p.title}</h3>
              <span className="pipe-proto">{p.proto}</span>
              <p>{p.body}</p>
            </li>
          ))}
        </ol>
        <div className="ports" data-reveal>
          {ports.map((p) => (
            <span key={p.name}><span className="ro-dim">{p.name}</span><code>{p.value}</code></span>
          ))}
          <span><span className="ro-dim">Audio</span><code>AAC · own mixer channel</code></span>
        </div>
      </div>
    </section>
  );
}

/* ───────── Compare ───────── */

const mark = { yes: "✓", part: "~", no: "✕" };

const decryptGlyphs = "abcdefghijklmnopqrstuvwxyz0123456789.:/+*";

function TradeoffCard({ item, open, onToggle }) {
  const [display, setDisplay] = useState(item.note);

  useEffect(() => {
    if (!open) return;
    const reduced = window.matchMedia("(prefers-reduced-motion: reduce)").matches;
    if (reduced) {
      setDisplay(item.note);
      return;
    }
    const target = item.note;
    const duration = 460;
    const start = performance.now();
    let raf = 0;

    const tick = (now) => {
      const p = Math.min(1, (now - start) / duration);
      const locked = Math.floor(p * target.length);
      let out = "";
      for (let i = 0; i < target.length; i++) {
        const ch = target[i];
        if (ch === " " || ch === "\n" || i < locked) {
          out += ch;
        } else if (i < locked + 10) {
          out += decryptGlyphs[Math.floor(Math.random() * decryptGlyphs.length)];
        } else {
          out += "·";
        }
      }
      setDisplay(out);
      if (p < 1) raf = requestAnimationFrame(tick);
      else setDisplay(target);
    };

    raf = requestAnimationFrame(tick);
    return () => cancelAnimationFrame(raf);
  }, [open, item.note]);

  return (
    <article
      className={`tradeoff-card${open ? " open" : ""}`}
      tabIndex={0}
      role="button"
      aria-expanded={open}
      onClick={onToggle}
      onKeyDown={(e) => {
        if (e.key === "Enter" || e.key === " ") {
          e.preventDefault();
          onToggle();
        }
      }}
    >
      <div className="tradeoff-top">
        <span className="tradeoff-mark" aria-hidden="true">{open ? "i" : "✕"}</span>
        <span className="tradeoff-cue">{open ? "← back" : "click for why →"}</span>
      </div>
      <h4>{item.title}</h4>
      <div className="tradeoff-swap">
        <p className="tradeoff-body">{item.body}</p>
        <p className="tradeoff-note" aria-live="polite">
          <span className="note-by">yashas:</span> {display}
        </p>
      </div>
    </article>
  );
}

function Compare() {
  const [openSet, setOpenSet] = useState({});
  const toggleCard = (title) => setOpenSet((s) => ({ ...s, [title]: !s[title] }));

  return (
    <section className="section" id="compare">
      <div className="container">
        <SectionHead
          index="04"
          label="Compare"
          title={<>How it<br /><span className="dim">compares.</span></>}
          sub="Side by side against the main phone-camera tools, including the parts where OpenStream falls short."
        />
        <div className="table-wrap" data-reveal>
          <table className="cmp">
            <thead>
              <tr>
                <th scope="col"><span className="sr-only">Capability</span></th>
                {competitors.map((c, i) => (
                  <th key={c} scope="col" className={i === 0 ? "os" : ""}>
                    {i === 0 ? <Wordmark /> : c}
                  </th>
                ))}
              </tr>
            </thead>
            <tbody>
              {comparison.map(([feature, ...cells]) => (
                <tr key={feature}>
                  <th scope="row">{feature}</th>
                  {cells.map(([state, text], i) => (
                    <td key={i} className={`${i === 0 ? "os " : ""}st-${state}`}>
                      <span className="mk" aria-label={state === "yes" ? "Yes" : state === "part" ? "Partly" : "No"}>{mark[state]}</span>
                      {text}
                    </td>
                  ))}
                </tr>
              ))}
            </tbody>
          </table>
        </div>

        <div className="tradeoffs" data-reveal>
          <div className="tradeoffs-head">
            <span className="tradeoffs-tag">Honest trade-offs</span>
            <h3>Where OpenStream falls short today</h3>
            <p>Click any card to read yashas&apos;s note on why.</p>
          </div>
          <div className="tradeoffs-grid">
            {disadvantages.map((d) => (
              <TradeoffCard
                key={d.title}
                item={d}
                open={Boolean(openSet[d.title])}
                onToggle={() => toggleCard(d.title)}
              />
            ))}
          </div>
        </div>
      </div>
    </section>
  );
}

/* ───────── Download Hub (clean OS cards + unified 4-step setup) ───────── */

function Download({ detectedPlatform }) {
  const [hostOs, setHostOs] = useState(detectedPlatform === "linux" ? "linux" : "windows");
  const [copied, copy] = useCopy();

  const linuxCmd = platforms.linux.steps[1].cmd;
  const phone = platforms.android;
  const phonePrimary = phone.files[0];
  const phoneSha = phone.files[1];

  const onMove = (e) => {
    const r = e.currentTarget.getBoundingClientRect();
    e.currentTarget.style.setProperty("--mx", `${e.clientX - r.left}px`);
    e.currentTarget.style.setProperty("--my", `${e.clientY - r.top}px`);
  };

  return (
    <section className="section" id="download">
      <div className="container">
        <SectionHead
          index="05"
          label={`Download · ${releaseVersion}`}
          title={<>Install both sides.<br /><span className="dim">Start streaming.</span></>}
          sub="Get the native OBS plugin for your computer and the signed APK for your Android phone."
        />

        <div className="dl-hub" data-reveal>
          {/* Side 1: OBS Computer */}
          <article className="dl-card dl-host" onMouseMove={onMove}>
            <div className="dl-head">
              <SmoothSwitch
                activeKey={hostOs}
                className="dl-brand"
                render={(os) => (
                  <>
                    <span className="dl-logo dl-logo-accent">
                      {os === "windows" ? <WindowsIcon size={26} /> : <LinuxIcon size={26} />}
                    </span>
                    <div>
                      <h3>OBS Studio Plugin</h3>
                      <span className="dl-sub">{platforms[os].need}</span>
                    </div>
                  </>
                )}
              />
              <div className="seg seg-sm" role="tablist" aria-label="Computer OS">
                <span className="seg-ink" style={{ "--i": hostOs === "windows" ? 0 : 1, "--n": 2 }} aria-hidden="true" />
                <button type="button" role="tab" aria-selected={hostOs === "windows"} className={hostOs === "windows" ? "on" : ""} onClick={() => setHostOs("windows")}>
                  <WindowsIcon size={13} /> Windows
                </button>
                <button type="button" role="tab" aria-selected={hostOs === "linux"} className={hostOs === "linux" ? "on" : ""} onClick={() => setHostOs("linux")}>
                  <LinuxIcon size={13} /> Linux
                </button>
              </div>
            </div>

            <SmoothSwitch
              activeKey={hostOs}
              className="dl-body"
              render={(os) => {
                const cur = platforms[os];
                const primary = cur.files[0];
                const alt = cur.files[1];
                return (
                  <>
                    <p className="dl-desc">
                      {os === "windows"
                        ? "Standard Windows installer that detects your OBS Studio folder and sets up the native source and Qt6 dock."
                        : "Prebuilt Linux x86_64 archive with a user-level install script for native OBS Studio."}
                    </p>

                    <div className="dl-actions">
                      <a href={primary.href} className="btn btn-accent dl-btn-main">
                        Download {cur.label} ({`.${primary.ext}`})
                        <span className="btn-arrow" aria-hidden="true">↓</span>
                      </a>
                      <a href={alt.href} className="btn btn-ghost">
                        {alt.name}
                      </a>
                    </div>

                    {os === "linux" ? (
                      <button type="button" className="cmd" onClick={() => copy(linuxCmd)}>
                        <code>$ {linuxCmd}</code>
                        <span>{copied === linuxCmd ? "copied" : "copy"}</span>
                      </button>
                    ) : (
                      <p className="dl-note">{cur.note}</p>
                    )}
                  </>
                );
              }}
            />
          </article>

          {/* Side 2: Android Phone */}
          <article className="dl-card dl-phone" onMouseMove={onMove}>
            <div className="dl-head">
              <div className="dl-brand">
                <span className="dl-logo">
                  <AndroidIcon size={28} />
                </span>
                <div>
                  <h3>Android App</h3>
                  <span className="dl-sub">{phone.need}</span>
                </div>
              </div>
              <span className="dl-pill">16 KB aligned</span>
            </div>

            <div className="dl-body">
              <p className="dl-desc">
                Signed release APK with Camera2 Pro controls, live ABR, Screen Share, Screen Dim, and direct IRL Live streaming.
              </p>

              <div className="dl-actions">
                <a href={phonePrimary.href} className="btn btn-primary dl-btn-main">
                  Download Android (.apk)
                  <span className="btn-arrow" aria-hidden="true">↓</span>
                </a>
                <a href={phoneSha.href} className="btn btn-ghost">
                  SHA-256
                </a>
              </div>

              <p className="dl-note">
                On your computer? Open <code>os.yash0.in</code> on your phone to download the APK directly.
              </p>
            </div>
          </article>
        </div>

        <div className="dl-bar" data-reveal>
          <div className="dl-bar-info">
            <Tally size="sm" />
            <span><strong>{releaseVersion}</strong> · MIT License · SHA-256 checksums included</span>
          </div>
          <div className="dl-bar-links">
            <a href={links.release} target="_blank" rel="noreferrer">Release notes &amp; assets ↗</a>
            <a href={`${links.repo}#building-from-source`} target="_blank" rel="noreferrer">Build from source ↗</a>
          </div>
        </div>

        <ol className="golive" data-reveal>
          {golive.map((g, i) => (
            <li key={g.title}>
              <span className="golive-n">0{i + 1}</span>
              <h4>{g.title}</h4>
              <p>{g.body}</p>
            </li>
          ))}
        </ol>
      </div>
    </section>
  );
}

/* ───────── Roadmap ───────── */

function Roadmap() {
  return (
    <section className="section" id="next">
      <div className="container narrow-split">
        <SectionHead
          index="06"
          label="Roadmap"
          title={<>What's next.</>}
          sub="Active work and upcoming releases on GitHub."
        >
          <a className="text-link" href={links.repo} target="_blank" rel="noreferrer">View repository ↗</a>
        </SectionHead>
        <ul className="road">
          {roadmap.map((r, i) => (
            <li key={r.title} data-reveal style={{ "--d": `${i * 50}ms` }}>
              <div>
                <h3>{r.title}</h3>
                <p>{r.body}</p>
              </div>
              <span className={`status ${r.status}`}><i />{r.status}</span>
            </li>
          ))}
        </ul>
      </div>
    </section>
  );
}

/* ───────── FAQ ───────── */

function Faq() {
  const [open, setOpen] = useState(0);
  return (
    <section className="section" id="faq">
      <div className="container narrow-split">
        <SectionHead index="07" label="FAQ" title={<>Common<br /><span className="dim">questions.</span></>}>
          <p className="sec-sub">
            Hit a bug? <a className="text-link" href={links.issues} target="_blank" rel="noreferrer">Open an issue ↗</a>
          </p>
        </SectionHead>
        <div className="faq" data-reveal>
          {faq.map((item, i) => (
            <div key={item.q} className={`fq${open === i ? " open" : ""}`}>
              <button type="button" aria-expanded={open === i} onClick={() => setOpen(open === i ? -1 : i)}>
                <span>{item.q}</span>
                <span className="fq-icon" aria-hidden="true" />
              </button>
              <div className="fq-body">
                <div><p>{item.a}</p></div>
              </div>
            </div>
          ))}
        </div>
      </div>
    </section>
  );
}

/* ───────── Footer ───────── */

function Footer() {
  const footerRef = useRef(null);
  const [litIdx, setLitIdx] = useState(null);

  const onEnterLetter = (e, idx) => {
    setLitIdx(idx);
    const foot = footerRef.current;
    if (!foot) return;
    const fr = foot.getBoundingClientRect();
    const lr = e.currentTarget.getBoundingClientRect();
    const xPct = (((lr.left + lr.width / 2 - fr.left) / fr.width) * 100).toFixed(1);
    foot.style.setProperty("--fx", `${xPct}%`);
    foot.style.setProperty("--fon", "1");
  };

  const onLeaveWord = () => {
    setLitIdx(null);
    footerRef.current?.style.setProperty("--fon", "0");
  };

  return (
    <footer className="footer" ref={footerRef}>
      <div className="footer-ambient" aria-hidden="true" />
      <div className="container">
        <div className="footer-cta" data-reveal>
          <h2>
            Use the camera<br />
            <span className="hl">you already have.</span>
          </h2>
          <div className="hero-cta">
            <a href="#download" className="btn btn-primary">Download {releaseVersion} <span className="btn-arrow" aria-hidden="true">↓</span></a>
            <a href={links.repo} target="_blank" rel="noreferrer" className="btn btn-ghost"><GitHubIcon /> Star on GitHub</a>
          </div>
        </div>

        <div className="footer-giant" aria-hidden="true" onMouseLeave={onLeaveWord}>
          {"OpenStream".split("").map((ch, i) => (
            <span
              key={i}
              data-ch={ch}
              className={`fg-ch fg-${i}${litIdx === i ? " is-lit" : ""}`}
              onMouseEnter={(e) => onEnterLetter(e, i)}
            >
              {ch}
            </span>
          ))}
        </div>

        <div className="footer-row">
          <span className="footer-by">
            <Tally size="sm" /> built by{" "}
            <a href={links.author} target="_blank" rel="noreferrer">yashas</a>
            <span className="ro-dim"> · surely this can be simpler</span>
          </span>
          <nav aria-label="Footer">
            <a href={links.repo} target="_blank" rel="noreferrer">Source</a>
            <a href={links.license} target="_blank" rel="noreferrer">MIT License</a>
            <a href={links.release} target="_blank" rel="noreferrer">Releases</a>
            <a href={links.issues} target="_blank" rel="noreferrer">Issues</a>
          </nav>
        </div>
      </div>
    </footer>
  );
}

/* ───────── App ───────── */

function App() {
  useSmoothScroll();
  useReveal();
  const [platform] = usePlatform();
  return (
    <>
      <PullEmoji />
      <a className="skip" href="#features">Skip to content</a>
      <Nav />
      <div className="page-shell">
        <main>
          <Hero platform={platform} />
          <Ticker />
          <Features />
          <Connect />
          <Pipeline />
          <Compare />
          <Download detectedPlatform={platform} />
          <Roadmap />
          <Faq />
        </main>
        <Footer />
      </div>
    </>
  );
}

createRoot(document.getElementById("root")).render(<App />);
