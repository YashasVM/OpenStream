import React, { useState } from "react";
import { createRoot } from "react-dom/client";
import { motion, AnimatePresence } from "motion/react";
import {
  releaseVersion,
  links,
  specs,
  dockModes,
  features,
  pipeline,
  ports,
  qualityModes,
  comparisonRows,
  platforms,
  golive,
  faq,
} from "./shared/content.js";
import { useSmoothScroll, usePlatform, useCopy } from "./shared/hooks.js";
import "./styles.css";

const ease = [0.16, 1, 0.3, 1];

/* ───────── Icons ───────── */

function BrandMark() {
  const [imgErr, setImgErr] = useState(false);
  return (
    <span className="brand-mark" aria-hidden="true">
      {!imgErr ? (
        <img
          src="/logo-mark.png"
          alt=""
          width="28"
          height="28"
          onError={() => setImgErr(true)}
        />
      ) : (
        <img src="/favicon.svg" alt="" width="28" height="28" />
      )}
    </span>
  );
}

function GitHubIcon({ size = 16 }) {
  return (
    <svg width={size} height={size} viewBox="0 0 24 24" fill="currentColor" aria-hidden="true">
      <path d="M12 .5a12 12 0 0 0-3.79 23.39c.6.11.82-.26.82-.58v-2.03c-3.34.73-4.04-1.61-4.04-1.61-.55-1.39-1.33-1.76-1.33-1.76-1.09-.74.08-.73.08-.73 1.2.09 1.84 1.24 1.84 1.24 1.07 1.83 2.81 1.3 3.5 1 .11-.78.42-1.3.76-1.6-2.66-.3-5.47-1.33-5.47-5.93 0-1.31.47-2.38 1.24-3.22-.12-.3-.54-1.52.12-3.18 0 0 1.01-.32 3.3 1.23a11.5 11.5 0 0 1 6 0c2.29-1.55 3.3-1.23 3.3-1.23.66 1.66.24 2.88.12 3.18.77.84 1.24 1.91 1.24 3.22 0 4.61-2.81 5.62-5.49 5.92.43.37.81 1.1.81 2.22v3.29c0 .32.22.7.83.58A12 12 0 0 0 12 .5Z" />
    </svg>
  );
}

function FeatureIcon({ kind }) {
  const props = { width: 18, height: 18, viewBox: "0 0 24 24", fill: "none", stroke: "currentColor", strokeWidth: 1.8, strokeLinecap: "round", strokeLinejoin: "round", "aria-hidden": true };
  switch (kind) {
    case "multicam":
      return (
        <svg {...props}>
          <rect x="2" y="5" width="14" height="14" rx="2.5" />
          <path d="m16 10 6-3v10l-6-3" />
        </svg>
      );
    case "hdr":
      return (
        <svg {...props}>
          <circle cx="12" cy="12" r="9" />
          <path d="M12 3v18M12 8l6.5 4M12 16l6.5-4" />
        </svg>
      );
    case "pro":
      return (
        <svg {...props}>
          <path d="M4 21v-7M4 10V3M12 21v-9M12 8V3M20 21v-5M20 12V3" />
          <path d="M1 14h6M9 8h6M17 16h6" />
        </svg>
      );
    case "abr":
      return (
        <svg {...props}>
          <path d="M2 12h4l3-7 4 14 3-7h6" />
        </svg>
      );
    case "screen":
      return (
        <svg {...props}>
          <rect x="5" y="2" width="14" height="20" rx="2.5" />
          <path d="M12 18h.01" />
        </svg>
      );
    case "audio":
      return (
        <svg {...props}>
          <rect x="9" y="2" width="6" height="11" rx="3" />
          <path d="M5 10a7 7 0 0 0 14 0M12 17v4M8 21h8" />
        </svg>
      );
    case "irl":
    default:
      return (
        <svg {...props}>
          <path d="M4.9 19.1C1 15.2 1 8.8 4.9 4.9M7.8 16.2c-2.3-2.3-2.3-6.1 0-8.5" />
          <circle cx="12" cy="12" r="2" />
          <path d="M16.2 7.8c2.3 2.3 2.3 6.1 0 8.5M19.1 4.9C23 8.8 23 15.2 19.1 19.1" />
        </svg>
      );
  }
}

function Reveal({ children, delay = 0, className }) {
  return (
    <motion.div
      className={className}
      initial={{ opacity: 0, y: 18 }}
      whileInView={{ opacity: 1, y: 0 }}
      viewport={{ once: true, margin: "-60px" }}
      transition={{ duration: 0.65, delay, ease }}
    >
      {children}
    </motion.div>
  );
}

/* ───────── Navbar ───────── */

function Navbar() {
  return (
    <div className="nav-wrap">
      <nav className="nav" aria-label="Primary">
        <a href="#" className="brand">
          <BrandMark />
          <span>OpenStream</span>
          <span className="brand-ver">{releaseVersion}</span>
        </a>

        <div className="nav-links">
          <a href="#features">Features</a>
          <a href="#pipeline">Pipeline</a>
          <a href="#compare">Compare</a>
          <a href="#install">Install</a>
          <a href="#faq">FAQ</a>
        </div>

        <div className="nav-actions">
          <a
            href={links.repo}
            target="_blank"
            rel="noreferrer"
            className="btn btn-icon"
            aria-label="OpenStream on GitHub"
            title="View source on GitHub"
          >
            <GitHubIcon size={16} />
          </a>
          <a href="#install" className="btn btn-primary btn-sm">
            Download
          </a>
        </div>
      </nav>
    </div>
  );
}

/* ───────── Interactive OBS Dock & Viewfinder ───────── */

function StudioPreview() {
  const [modeId, setModeId] = useState("usb-hdr");
  const [lens, setLens] = useState("1×");
  const [zoom, setZoom] = useState(1.2);
  const [torch, setTorch] = useState(false);
  const [dim, setDim] = useState(false);
  const [imgFailed, setImgFailed] = useState(false);

  const mode = dockModes.find((m) => m.id === modeId) || dockModes[0];
  const lensScale = lens === "0.6×" ? 0.94 : lens === "3×" ? 1.24 : 1.0;
  const totalScale = (lensScale * (0.9 + zoom * 0.14)).toFixed(3);
  const liveBitrate = (mode.bitrate * (modeId === "screen" ? 1 : 0.96 + zoom * 0.03)).toFixed(1);

  return (
    <motion.div
      className="studio-card"
      initial={{ opacity: 0, y: 22 }}
      animate={{ opacity: 1, y: 0 }}
      transition={{ duration: 0.75, delay: 0.15, ease }}
    >
      <div className="studio-bar">
        <div className="studio-bar-left">
          <span className="win-dots" aria-hidden="true">
            <i />
            <i />
            <i />
          </span>
          <span className="studio-bar-title">OBS Dock · OpenStream Camera Control</span>
        </div>
        <span className="live-pill">
          <i />
          LIVE · {mode.transport}
        </span>
      </div>

      <div className="mode-tabs" role="tablist" aria-label="Preview stream profile">
        {dockModes.map((m) => (
          <button
            key={m.id}
            type="button"
            role="tab"
            aria-selected={modeId === m.id}
            className={`mode-tab${modeId === m.id ? " active" : ""}`}
            onClick={() => setModeId(m.id)}
          >
            {modeId === m.id && (
              <motion.span
                layoutId="studio-mode-pill"
                className="mode-tab-bg"
                transition={{ duration: 0.35, ease }}
              />
            )}
            <span>{m.label}</span>
          </button>
        ))}
      </div>

      <div className="viewfinder">
        <div className="vf-fallback" aria-hidden="true" />
        {!imgFailed && (
          <img
            src="/hero-studio.png"
            alt="Android phone mounted on a dark studio desk rig streaming via USB-C to OBS"
            className="vf-img"
            style={{
              transform: `scale(${totalScale})`,
              filter: `brightness(${torch ? 1.18 : 1}) contrast(${modeId === "usb-hdr" ? 1.08 : 1.02})`,
            }}
            onError={() => setImgFailed(true)}
          />
        )}
        <div className="vf-scrim" />
        <div className="vf-grid" />

        {!dim && (
          <div
            className="vf-focus"
            style={{ transform: `scale(${Math.max(0.72, 1.15 - zoom * 0.12)})` }}
          />
        )}

        <div className="vf-hud-top">
          <span className={`vf-chip ${modeId === "usb-hdr" ? "hdr" : "orange"}`}>
            {mode.badge}
          </span>
          <span className="vf-chip tnum">
            {mode.resolution} · {mode.fps}
          </span>
        </div>

        <AnimatePresence>
          {dim && (
            <motion.div
              className="vf-dim-overlay"
              initial={{ opacity: 0 }}
              animate={{ opacity: 1 }}
              exit={{ opacity: 0 }}
              transition={{ duration: 0.2 }}
            >
              <span>SCREEN DIM ACTIVE</span>
              <small>OLED display dimmed · stream continues to OBS</small>
            </motion.div>
          )}
        </AnimatePresence>

        <div className="vf-hud-bot tnum">
          <span>{mode.route}</span>
          <span>
            {mode.codec} · {mode.color}
          </span>
        </div>
      </div>

      <div className="dock-body">
        <div className="telem-row tnum">
          <div className="telem-cell">
            <span>Bitrate</span>
            <strong>{liveBitrate} Mbps</strong>
          </div>
          <div className="telem-cell">
            <span>SRT RTT</span>
            <strong>{mode.rtt} ms</strong>
          </div>
          <div className="telem-cell">
            <span>Packet loss</span>
            <strong>{mode.loss}</strong>
          </div>
          <div className="telem-cell">
            <span>Battery</span>
            <strong>
              {mode.battery}% · {mode.temp}
            </strong>
          </div>
        </div>

        <div className="dock-controls">
          <div className="lens-group" role="group" aria-label="Camera lens">
            {["0.6×", "1×", "3×"].map((l) => (
              <button
                key={l}
                type="button"
                className={`lens-btn${lens === l ? " on" : ""}`}
                onClick={() => setLens(l)}
              >
                {l}
              </button>
            ))}
          </div>

          <div className="zoom-wrap">
            <label htmlFor="zoom-range" className="tnum">
              Zoom {zoom.toFixed(1)}×
            </label>
            <input
              id="zoom-range"
              type="range"
              min="1"
              max="4"
              step="0.1"
              value={zoom}
              onChange={(e) => setZoom(parseFloat(e.target.value))}
              className="zoom-slider"
            />
          </div>

          <div className="dock-toggles">
            <button
              type="button"
              className={`toggle-chip${torch ? " on" : ""}`}
              onClick={() => setTorch((v) => !v)}
              aria-pressed={torch}
            >
              Torch
            </button>
            <button
              type="button"
              className={`toggle-chip${dim ? " on" : ""}`}
              onClick={() => setDim((v) => !v)}
              aria-pressed={dim}
            >
              Dim
            </button>
          </div>
        </div>

        <div className="audio-strip">
          <span>OBS MIXER · PHONE MIC (AAC)</span>
          <div className="vu-meter" aria-hidden="true">
            <div className="vu-fill" />
          </div>
          <span className="tnum">-12 dB</span>
        </div>
      </div>
    </motion.div>
  );
}

/* ───────── Hero ───────── */

function Hero({ detectedPlatform }) {
  const platLabel = platforms[detectedPlatform]?.label || "Windows";
  return (
    <header className="hero">
      <div className="container hero-grid">
        <motion.div
          className="hero-copy"
          initial={{ opacity: 0, y: 18 }}
          animate={{ opacity: 1, y: 0 }}
          transition={{ duration: 0.7, ease }}
        >
          <span className="eyebrow">
            <i className="dot" />
            {releaseVersion} · MIT Open Source · Android → OBS
          </span>

          <h1 className="hero-title">
            Your phone is now a <span className="accent">native OBS camera.</span>
          </h1>

          <p className="hero-lead">
            Multi-cam Android streaming built directly for <strong>OBS Studio</strong> on{" "}
            <strong>Windows and Linux</strong>. Native C++/Qt6 plugin, SRT 1.5.7, Pro Camera2
            controls, and up to <strong>4K30 10-bit HLG HDR over USB</strong>—no virtual webcam,
            no watermarks, no subscriptions.
          </p>

          <div className="hero-cta">
            <a href="#install" className="btn btn-primary">
              Download for {platLabel} ↓
            </a>
            <a href={links.repo} target="_blank" rel="noreferrer" className="btn btn-ghost">
              <GitHubIcon size={15} />
              View on GitHub
            </a>
          </div>

          <div className="hero-meta">
            <span>
              <svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2.2">
                <path d="M20 6 9 17l-5-5" />
              </svg>
              Local LAN &amp; verified USB
            </span>
            <span>
              <svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2.2">
                <path d="M20 6 9 17l-5-5" />
              </svg>
              Zero cloud relays
            </span>
            <span>
              <svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2.2">
                <path d="M20 6 9 17l-5-5" />
              </svg>
              MIT License
            </span>
          </div>
        </motion.div>

        <StudioPreview />
      </div>
    </header>
  );
}

/* ───────── Specs Strip ───────── */

function SpecsStrip() {
  return (
    <section className="specs" aria-label="Key specifications">
      <div className="container specs-grid">
        {specs.map((s, i) => (
          <Reveal key={s.label} delay={i * 0.05}>
            <div className={`spec-card${s.accent ? " accent" : ""}`}>
              <div className="spec-val tnum">
                <strong>{s.value}</strong>
                <small>{s.unit}</small>
              </div>
              <p>{s.label}</p>
            </div>
          </Reveal>
        ))}
      </div>
    </section>
  );
}

/* ───────── Features Bento ───────── */

function Features() {
  return (
    <section className="section" id="features">
      <div className="container">
        <div className="sec-head">
          <span className="eyebrow">
            <i className="dot" />
            Capabilities
          </span>
          <h2 className="sec-title">Built like a broadcast tool, not a webcam hack.</h2>
          <p className="sec-sub">
            Everything you need for multi-camera shoots, manual exposure, HDR capture, screen
            sharing, and on-the-go IRL—engineered natively for OBS Studio.
          </p>
        </div>

        <div className="bento">
          {features.map((f, i) => (
            <Reveal
              key={f.key}
              delay={i * 0.04}
              className={`bento-card${f.span === "wide" ? " wide" : f.span === "full" ? " full" : ""}`}
            >
              <div>
                <div className="bento-top" style={{ marginBottom: 14 }}>
                  <span className="bento-icon">
                    <FeatureIcon kind={f.key} />
                  </span>
                  <span className="bento-tag">{f.tag}</span>
                </div>
                <h3>{f.title}</h3>
                <p style={{ marginTop: 8 }}>{f.body}</p>
              </div>
              <div className="chip-row">
                {f.chips.map((c) => (
                  <span key={c} className="chip">
                    {c}
                  </span>
                ))}
              </div>
            </Reveal>
          ))}
        </div>
      </div>
    </section>
  );
}

/* ───────── Pipeline & Quality Matrix ───────── */

function Pipeline() {
  return (
    <section className="section" id="pipeline">
      <div className="container">
        <div className="sec-head">
          <span className="eyebrow">
            <i className="dot" />
            Architecture
          </span>
          <h2 className="sec-title">From Camera2 straight into OBS.</h2>
          <p className="sec-sub">
            No virtual webcam drivers, no browser wrappers. Hardware-encoded MPEG-TS over SRT 1.5.7
            decoded natively inside OBS Studio.
          </p>
        </div>

        <div className="pipe-grid">
          {pipeline.map((p, i) => (
            <Reveal key={p.key} delay={i * 0.05} className="pipe-card">
              <div className="pipe-head">
                <span className="pipe-num">{p.step}</span>
                <span className="pipe-proto">{p.proto}</span>
              </div>
              <h3>{p.title}</h3>
              <p>{p.body}</p>
            </Reveal>
          ))}
        </div>

        <div className="ports-bar">
          {ports.map((port) => (
            <div key={port.name} className="port-pill">
              <div>
                <strong>{port.name}</strong>
                <small>{port.desc}</small>
              </div>
              <code>{port.value}</code>
            </div>
          ))}
        </div>

        <div className="quality-grid">
          {qualityModes.map((q, idx) => (
            <div key={q.connection} className={`quality-card${idx === 1 ? " hdr-card" : ""}`}>
              <div className="quality-head">
                <h3>{q.connection}</h3>
                <span className="quality-badge">{q.badge}</span>
              </div>
              <div className="mode-pills">
                {q.modes.map((m) => (
                  <span key={m}>{m}</span>
                ))}
              </div>
              <p>{q.note}</p>
            </div>
          ))}
        </div>
      </div>
    </section>
  );
}

/* ───────── Comparison ───────── */

function Compare() {
  return (
    <section className="section" id="compare">
      <div className="container">
        <div className="sec-head">
          <span className="eyebrow">
            <i className="dot" />
            Why OpenStream
          </span>
          <h2 className="sec-title">No 480p caps. No $40/yr subscriptions.</h2>
          <p className="sec-sub">
            Most phone-camera apps lock 1080p, manual exposure, or clean feeds behind paywalls.
            OpenStream ships the full stack under the MIT License.
          </p>
        </div>

        <Reveal className="table-wrap">
          <table className="cmp-table">
            <thead>
              <tr>
                <th>Capability</th>
                <th className="os-col">OpenStream</th>
                <th>DroidCam OBS</th>
                <th>Camo</th>
                <th>Iriun</th>
              </tr>
            </thead>
            <tbody>
              {comparisonRows.map((row) => (
                <tr key={row.feature}>
                  <td>{row.feature}</td>
                  <td className="os-col">{row.openstream}</td>
                  <td>{row.droidcam}</td>
                  <td>{row.camo}</td>
                  <td>{row.iriun}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </Reveal>
      </div>
    </section>
  );
}

/* ───────── Install Hub & Go Live ───────── */

function Install({ tab, setTab }) {
  const [copied, copy] = useCopy();
  const p = platforms[tab] || platforms.windows;

  return (
    <section className="section" id="install">
      <div className="container">
        <div className="sec-head">
          <span className="eyebrow">
            <i className="dot ok" />
            Download &amp; Setup · {releaseVersion}
          </span>
          <h2 className="sec-title">Install in under two minutes.</h2>
          <p className="sec-sub">
            Grab the OBS plugin for Windows or Linux and the signed APK for Android.
          </p>
        </div>

        <div className="install-box">
          <div className="install-top">
            <div className="plat-tabs" role="tablist" aria-label="Target platform">
              {Object.entries(platforms).map(([id, item]) => (
                <button
                  key={id}
                  type="button"
                  role="tab"
                  aria-selected={tab === id}
                  className={`plat-tab${tab === id ? " on" : ""}`}
                  onClick={() => setTab(id)}
                >
                  {tab === id && (
                    <motion.span
                      layoutId="install-plat-bg"
                      className="plat-tab-bg"
                      transition={{ duration: 0.35, ease }}
                    />
                  )}
                  <span>{item.label}</span>
                  <small>{item.side}</small>
                </button>
              ))}
            </div>
            <span className="install-req">{p.need}</span>
          </div>

          <AnimatePresence mode="wait">
            <motion.div
              key={tab}
              className="install-grid"
              initial={{ opacity: 0, y: 12 }}
              animate={{ opacity: 1, y: 0 }}
              exit={{ opacity: 0, y: -8 }}
              transition={{ duration: 0.28, ease }}
            >
              <div className="dl-list">
                {p.files.map((f) => (
                  <a
                    key={f.name}
                    href={f.href}
                    className={`dl-card${f.primary ? " primary" : ""}`}
                    {...(f.external ? { target: "_blank", rel: "noreferrer" } : {})}
                  >
                    <div>
                      <strong>{f.name}</strong>
                      <small>
                        .{f.ext} · {f.desc}
                      </small>
                    </div>
                    <span className="dl-arrow" aria-hidden="true">
                      {f.external ? "↗" : "↓"}
                    </span>
                  </a>
                ))}

                {p.note && <p className="inst-note">{p.note}</p>}

                <a
                  className="inst-all"
                  href={links.release}
                  target="_blank"
                  rel="noreferrer"
                >
                  All release assets &amp; changelog ({releaseVersion}) ↗
                </a>
              </div>

              <ol className="steps-list">
                {p.steps.map((s, i) => (
                  <li key={s.title}>
                    <span className="step-num">0{i + 1}</span>
                    <div>
                      <h4>{s.title}</h4>
                      <p>{s.body}</p>
                      {s.cmds?.map((c) => (
                        <button
                          key={c}
                          type="button"
                          className="cmd-btn"
                          onClick={() => copy(c)}
                        >
                          <code>{c}</code>
                          <span>{copied === c ? "COPIED" : "COPY"}</span>
                        </button>
                      ))}
                    </div>
                  </li>
                ))}
              </ol>
            </motion.div>
          </AnimatePresence>
        </div>

        <div className="golive-grid">
          {golive.map((g) => (
            <div key={g.step} className="move-card">
              <span className="move-step">{g.step}</span>
              <h4>{g.title}</h4>
              <p>{g.body}</p>
            </div>
          ))}
        </div>
      </div>
    </section>
  );
}

/* ───────── FAQ ───────── */

function Faq() {
  const [open, setOpen] = useState(0);
  return (
    <section className="section" id="faq">
      <div className="container">
        <div className="sec-head">
          <span className="eyebrow">
            <i className="dot" />
            FAQ
          </span>
          <h2 className="sec-title">Common questions.</h2>
        </div>

        <div className="faq-list">
          {faq.map((item, i) => (
            <div key={item.q} className={`fq${open === i ? " open" : ""}`}>
              <button
                type="button"
                onClick={() => setOpen(open === i ? -1 : i)}
                aria-expanded={open === i}
              >
                <span>{item.q}</span>
                <span className="fq-icon" aria-hidden="true">
                  +
                </span>
              </button>
              <AnimatePresence initial={false}>
                {open === i && (
                  <motion.div
                    className="fq-body"
                    initial={{ height: 0, opacity: 0 }}
                    animate={{ height: "auto", opacity: 1 }}
                    exit={{ height: 0, opacity: 0 }}
                    transition={{ duration: 0.32, ease }}
                  >
                    <p>{item.a}</p>
                  </motion.div>
                )}
              </AnimatePresence>
            </div>
          ))}
        </div>

        <p className="faq-more">
          Hit a snag or want to request a feature?{" "}
          <a href={links.issues} target="_blank" rel="noreferrer">
            Open an issue on GitHub ↗
          </a>
        </p>
      </div>
    </section>
  );
}

/* ───────── Footer ───────── */

function Footer() {
  return (
    <footer className="footer">
      <div className="container footer-in">
        <div className="footer-cta">
          <div>
            <h3>Ready to replace your webcam?</h3>
            <p>
              Free, open source, local-first Android camera streaming for OBS Studio.
            </p>
          </div>
          <div className="hero-cta" style={{ paddingTop: 0 }}>
            <a href="#install" className="btn btn-primary">
              Get OpenStream {releaseVersion} ↓
            </a>
            <a href={links.repo} target="_blank" rel="noreferrer" className="btn btn-ghost">
              <GitHubIcon size={15} />
              Star on GitHub
            </a>
          </div>
        </div>

        <div className="footer-row">
          <div className="brand" style={{ fontSize: 14 }}>
            <BrandMark />
            <span>
              OpenStream — built by{" "}
              <a
                href={links.author}
                target="_blank"
                rel="noreferrer"
                className="footer-author"
              >
                yashas
              </a>
            </span>
          </div>

          <nav className="footer-nav" aria-label="Footer links">
            <a href={links.repo} target="_blank" rel="noreferrer">
              Source code
            </a>
            <a href={links.license} target="_blank" rel="noreferrer">
              MIT License
            </a>
            <a href={links.release} target="_blank" rel="noreferrer">
              Releases
            </a>
            <a href={links.issues} target="_blank" rel="noreferrer">
              Issues
            </a>
          </nav>
        </div>
      </div>
    </footer>
  );
}

/* ───────── App ───────── */

function App() {
  useSmoothScroll({ duration: 1.05 });
  const [platform, setPlatform] = usePlatform();

  return (
    <div className="page">
      <div className="glass-field" aria-hidden="true">
        <div className="glass-glow" />
        <div className="glass-ribs" />
        <div className="glass-fade" />
      </div>

      <Navbar />

      <main>
        <Hero detectedPlatform={platform} />
        <SpecsStrip />
        <Features />
        <Pipeline />
        <Compare />
        <Install tab={platform} setTab={setPlatform} />
        <Faq />
      </main>

      <Footer />
    </div>
  );
}

createRoot(document.getElementById("root")).render(<App />);
