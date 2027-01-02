import React, { useEffect, useRef, useState } from "react";
import { createRoot } from "react-dom/client";
import "@fontsource-variable/geist";
import "@fontsource-variable/geist-mono";
import "./styles.css";
import {
  releaseVersion,
  links,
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
import { installClickSounds, setSound, useSound } from "./sound.js";
import { GainCharts } from "./gains.jsx";
import { qrPath, qrSize } from "./qr.js";
import { Player } from "./player.jsx";
import { HeroMark } from "./hero-mark.jsx";
import logo from "../../brand/logo/openstream-live-on-dark.svg";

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

function Tally() {
  return <i className="tally" aria-hidden="true" />;
}

const Logo = ({ className = "" }) => <img className={`logo ${className}`} src={logo} alt="OpenStream" width="1026" height="160" />;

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

function SectionHead({ title, sub, children }) {
  return (
    <div className="sec-head" data-reveal>
      <h2 className="sec-title">{title}</h2>
      {(sub || children) && (
        <div className="sec-side">
          {sub && <p className="sec-sub">{sub}</p>}
          {children}
        </div>
      )}
    </div>
  );
}

/* ───────── Nav ───────── */

const navItems = [
  ["compare", "Compare"],
  ["gains", "Gains"],
  ["features", "Features"],
  ["connect", "Wi-Fi / USB"],
  ["download", "Download"],
  ["faq", "FAQ"],
];

function SoundToggle() {
  const on = useSound();
  return (
    <button type="button" className="btn btn-icon" aria-pressed={on} aria-label="Sound" title={on ? "Sound on" : "Sound off"} data-snd="none" onClick={() => setSound(!on)}>
      <svg width="16" height="16" viewBox="0 0 16 16" fill="currentColor" aria-hidden="true">
        <path d="M1 5h3V4h1V3h1V2h2v12H6v-1H5v-1H4v-1H1z" />
        {on ? <path d="M10 6h1v4h-1zM12 4h1v8h-1zM14 2h1v12h-1z" /> : <path d="M10 5h1v1h1v1h1V6h1V5h1v1h-1v1h-1v2h1v1h1v1h-1v-1h-1V9h-1v1h-1v1h-1v-1h1V9h1V7h-1V6h-1z" />}
      </svg>
    </button>
  );
}

function Nav() {
  const scrolled = useScrolled();
  const active = useActiveSection(navItems.map(([id]) => id));
  return (
    <header className={`nav-wrap${scrolled ? " scrolled" : ""}`}>
      <nav className="nav" aria-label="Primary">
        <a href="#top" className="nav-brand" aria-label="OpenStream home">
          <Logo />
        </a>
        <div className="nav-links">
          {navItems.map(([id, label]) => (
            <a key={id} href={`#${id}`} className={active === id ? "on" : ""}>
              {label}
            </a>
          ))}
        </div>
        <div className="nav-actions">
          <SoundToggle />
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
      <div className="glass" aria-hidden="true">
        <div className="glass-glow" />
        <div className="glass-ribs" />
        <div className="glass-fade" />
      </div>

      <div className="container hero-inner">
        <HeroMark />
        <div className="hero-copy">
          <h1 className="hero-title">
            <span className="line rise" style={{ "--d": "40ms" }}>Your phone</span>
            <span className="line rise" style={{ "--d": "90ms" }}>is already</span>
            <span className="line rise" style={{ "--d": "140ms" }}>
              a{" "}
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
          <p className="hero-lead rise" style={{ "--d": "190ms" }}>
            OpenStream gets OBS to admit it. Put your Android phones straight into OBS on Windows and Linux, over Wi-Fi
            or USB. Free and open source.
          </p>
          <div className="hero-cta rise" style={{ "--d": "230ms" }}>
            <a href="#download" className="btn btn-accent">
              Download for {platforms[platform].label}
              <span className="btn-arrow" aria-hidden="true">↓</span>
            </a>
            <a href={links.repo} target="_blank" rel="noreferrer" className="btn btn-ghost">
              <GitHubIcon /> Source on GitHub
            </a>
          </div>
        </div>
        <div className="specs-grid hero-specs rise" style={{ "--d": "280ms" }} aria-label="Key specifications">
          {specs.map((s) => (
            <div key={s.value} className="spec">
              <strong>{s.value}</strong>
              <span>{s.label}</span>
            </div>
          ))}
        </div>
      </div>
    </section>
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
          title={<>Built for <span className="dim">OBS Studio.</span></>}
          sub="Native source plugin, Qt6 control dock, and direct hardware encoding on Android."
        />
        <div className="bento">
          {features.filter((f) => f.key !== "smooth").map((f, i) => (
            <article
              key={f.key}
              className={`card card-${f.key}`}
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

/* ───────── Gains ───────── */

function Gains() {
  return (
    <section className="section" id="gains">
      <div className="container">
        <SectionHead
          title={<>Fewer glitches. <span className="dim">Less waiting.</span></>}
          sub="What v1.7.0 improved, measured on a small Linux PC."
        />
        <GainCharts />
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
          title={<>Phone to OBS, <span className="dim">no detours.</span></>}
          sub="Pick Wi-Fi, USB, or Auto for each camera in the dock. Video goes straight to OBS over your own network or cable."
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
        <Pipeline />
      </div>
    </section>
  );
}

/* ───────── Pipeline ───────── */

function Pipeline() {
  return (
    <>
      <ol className="pipe" data-reveal>
        {pipeline.map((p) => (
          <li key={p.step}>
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
    </>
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
  return (
    <section className="section" id="compare">
      <div className="container">
        <SectionHead
          title={<>Why <span className="dim">OpenStream.</span></>}
          sub="Of these seven tools, it's the only one that sends 10-bit HDR into OBS. Every feature is free."
        >
          <a className="text-link" href="#limits">See where it falls short ↓</a>
        </SectionHead>
        <div className="table-wrap" data-reveal>
          <table className="cmp">
            <thead>
              <tr>
                <th scope="col"><span className="sr-only">Capability</span></th>
                {competitors.map((c, i) => (
                  <th key={c} scope="col" className={i === 0 ? "os" : ""}>
                    {i === 0 ? <Logo /> : c}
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
      </div>
    </section>
  );
}

/* ───────── Limits ───────── */

function Limits() {
  const [openSet, setOpenSet] = useState({});
  const toggleCard = (title) => setOpenSet((s) => ({ ...s, [title]: !s[title] }));

  return (
    <section className="section" id="limits">
      <div className="container">
        <SectionHead title={<>Where it <span className="dim">falls short.</span></>} sub="Click any card to read yashas's note on why." />
        <div data-reveal>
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

/* ───────── Download ───────── */

function Download({ detectedPlatform }) {
  const [hostOs, setHostOs] = useState(detectedPlatform === "linux" ? "linux" : "windows");
  const [copied, copy] = useCopy();
  const linux = hostOs === "linux";
  const linuxCmd = platforms.linux.steps[1].cmd;

  return (
    <section className="section get" id="download">
      <div className="glass" aria-hidden="true">
        <div className="glass-glow" />
        <div className="glass-ribs" />
        <div className="glass-fade" />
      </div>
      <div className="container">
        <SectionHead
          title={<>Get both halves.</>}
          sub={`${releaseVersion}, free and MIT licensed. Put the plugin on your computer and the app on your phone.`}
        />
        <div className={`get-hub dl-hub${detectedPlatform === "android" ? " phone-first" : ""}`} data-reveal>
          <article className="get-card">
            <div className="get-top">
              <h3>Computer</h3>
              <div className="seg" role="tablist" aria-label="Computer OS">
                <span className="seg-ink" style={{ "--i": linux ? 1 : 0, "--n": 2 }} aria-hidden="true" />
                <button type="button" role="tab" aria-selected={!linux} className={linux ? "" : "on"} onClick={() => setHostOs("windows")}>
                  <WindowsIcon size={13} /> Windows
                </button>
                <button type="button" role="tab" aria-selected={linux} className={linux ? "on" : ""} onClick={() => setHostOs("linux")}>
                  <LinuxIcon size={13} /> Linux
                </button>
              </div>
            </div>
            <p>{linux ? "The OBS plugin for Linux x86_64. Pick the build that matches your system." : "The OBS plugin for Windows x64. The installer finds your OBS folder for you."}</p>
            <div className="get-actions">
              {linux ? (
                <>
                  <a href={links.linux} className="get-btn"><span>Ubuntu 24.04<small>FFmpeg 6 · .tar.gz</small></span><i aria-hidden="true">↓</i></a>
                  <a href={links.linuxFfmpeg8} className="get-btn"><span>Ubuntu 26.04<small>FFmpeg 8 · .tar.gz</small></span><i aria-hidden="true">↓</i></a>
                  <button type="button" className="cmd" onClick={() => copy(linuxCmd)}>
                    <code>$ {linuxCmd}</code>
                    <span>{copied === linuxCmd ? "copied" : "copy"}</span>
                  </button>
                </>
              ) : (
                <>
                  <a href={links.installer} className="get-btn"><span>Download for Windows<small>Installer · .exe</small></span><i aria-hidden="true">↓</i></a>
                  <a href={links.zip} className="get-alt">Or get the manual ZIP</a>
                </>
              )}
            </div>
          </article>

          <article className="get-card get-phone">
            <div>
              <div className="get-top"><h3>Phone</h3></div>
              <p>The Android app, for Android 10 and newer. HDR needs Android 13.</p>
              <div className="get-actions">
                <a href={links.apk} className="get-btn"><span>Download the app<small>Signed · .apk</small></span><i aria-hidden="true">↓</i></a>
                <a href={links.apkSha} className="get-alt">SHA-256 checksum</a>
              </div>
            </div>
            <figure className="get-qr">
              <svg viewBox={`-2 -2 ${qrSize + 4} ${qrSize + 4}`} role="img" aria-label="QR code that opens this page on your phone" shapeRendering="crispEdges"><path d={qrPath} /></svg>
              <figcaption>Scan with your phone</figcaption>
            </figure>
          </article>
        </div>

        <ol className="get-steps" data-reveal>
          {golive.map((g, i) => (
            <li key={g.title}>
              <span aria-hidden="true">{i + 1}</span>
              <h4>{g.title}</h4>
              <p>{g.body}</p>
            </li>
          ))}
        </ol>
        <p className="get-links">
          <a href={links.release} target="_blank" rel="noreferrer">Release notes and all files ↗</a>
          <a href={`${links.repo}#building-from-source`} target="_blank" rel="noreferrer">Build from source ↗</a>
        </p>
      </div>
    </section>
  );
}

/* ───────── FAQ and roadmap ───────── */

function Faq() {
  const [open, setOpen] = useState(0);
  return (
    <section className="section" id="faq">
      <div className="container faq-split">
        <div>
          <SectionHead title="Questions." />
          <div className="faq" data-reveal>
            {faq.map((item, i) => (
              <div key={item.q} className={`fq${open === i ? " open" : ""}`}>
                <button type="button" aria-expanded={open === i} onClick={() => setOpen(open === i ? -1 : i)}>
                  <span>{item.q}</span>
                  <span className="fq-icon" aria-hidden="true" />
                </button>
                <div className="fq-body" inert={open !== i}>
                  <div><p>{item.a}</p></div>
                </div>
              </div>
            ))}
          </div>
        </div>
        <aside>
          <SectionHead title="Next." />
          <ul className="road" data-reveal>
            {roadmap.map((r) => (
              <li key={r.title}>
                <span className={`status ${r.status}`}><i />{r.status}</span>
                <h3>{r.title}</h3>
                <p>{r.body}</p>
              </li>
            ))}
          </ul>
          <a className="text-link" href={links.issues} target="_blank" rel="noreferrer">Found a bug? Open an issue ↗</a>
        </aside>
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
          {"openstream".split("").map((ch, i) => (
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
            <Tally /> built by{" "}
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
  useEffect(installClickSounds, []);
  const [platform] = usePlatform();
  return (
    <>
      <PullEmoji />
      <a className="skip" href="#features">Skip to content</a>
      <Nav />
      <div className="page-shell">
        <main>
          <Hero platform={platform} />
          <Compare />
          <Gains />
          <Features />
          <Connect />
          <Download detectedPlatform={platform} />
          <Limits />
          <Faq />
        </main>
        <Footer />
      </div>
      <Player />
    </>
  );
}

createRoot(document.getElementById("root")).render(<App />);
