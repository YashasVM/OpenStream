import { useEffect, useState } from "react";
import Lenis from "lenis";

export const reducedMotion = () =>
  typeof window !== "undefined" && window.matchMedia("(prefers-reduced-motion: reduce)").matches;

const easeOutQuart = (t) => 1 - Math.pow(1 - t, 4);
const easeInOutQuart = (t) => (t < 0.5 ? 8 * t * t * t * t : 1 - Math.pow(-2 * t + 2, 4) / 2);

/** Inertial scrolling + buttery distance-scaled in-page #anchor jumps. */
export function useSmoothScroll() {
  useEffect(() => {
    if (reducedMotion()) return;
    const lenis = new Lenis({
      duration: 1.15,
      easing: easeOutQuart,
      smoothWheel: true,
      wheelMultiplier: 0.95,
    });
    let raf = requestAnimationFrame(function loop(t) {
      lenis.raf(t);
      raf = requestAnimationFrame(loop);
    });
    const onClick = (e) => {
      const a = e.target.closest('a[href^="#"]');
      if (!a) return;
      const id = a.getAttribute("href");
      const target = id === "#top" ? 0 : document.querySelector(id);
      if (target === null) return;
      e.preventDefault();
      const targetY = typeof target === "number" ? 0 : target.getBoundingClientRect().top + window.scrollY - 76;
      const dist = Math.abs(targetY - window.scrollY);
      const duration = Math.min(1.65, Math.max(0.95, dist / 2400));
      lenis.scrollTo(target, {
        offset: -76,
        duration,
        easing: easeInOutQuart,
        onComplete: () => {
          if (id === "#download") {
            const hub = document.querySelector(".dl-hub");
            if (hub) {
              hub.classList.remove("dl-arrived");
              void hub.offsetWidth;
              hub.classList.add("dl-arrived");
            }
          }
        },
      });
      history.replaceState(null, "", id);
    };
    document.addEventListener("click", onClick);
    return () => {
      cancelAnimationFrame(raf);
      document.removeEventListener("click", onClick);
      lenis.destroy();
    };
  }, []);
}

/** Adds .in to every [data-reveal] element as it enters the viewport. */
export function useReveal() {
  useEffect(() => {
    const els = document.querySelectorAll("[data-reveal]");
    if (reducedMotion() || !("IntersectionObserver" in window)) {
      els.forEach((el) => el.classList.add("in"));
      return;
    }
    const io = new IntersectionObserver(
      (entries) => {
        for (const e of entries) {
          if (e.isIntersecting) {
            e.target.classList.add("in");
            io.unobserve(e.target);
          }
        }
      },
      { rootMargin: "0px 0px -2% 0px", threshold: 0.01 }
    );
    els.forEach((el) => io.observe(el));
    return () => io.disconnect();
  }, []);
}

/** Which section id is currently under the nav. */
export function useActiveSection(ids) {
  const [active, setActive] = useState(null);
  useEffect(() => {
    const io = new IntersectionObserver(
      (entries) => {
        for (const e of entries) if (e.isIntersecting) setActive(e.target.id);
      },
      { rootMargin: "-45% 0px -50% 0px" }
    );
    ids.forEach((id) => {
      const el = document.getElementById(id);
      if (el) io.observe(el);
    });
    return () => io.disconnect();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);
  return active;
}

export function useScrolled(px = 12) {
  const [scrolled, setScrolled] = useState(false);
  useEffect(() => {
    const on = () => setScrolled(window.scrollY > px);
    on();
    window.addEventListener("scroll", on, { passive: true });
    return () => window.removeEventListener("scroll", on);
  }, [px]);
  return scrolled;
}

export function usePlatform() {
  const [platform, setPlatform] = useState("windows");
  useEffect(() => {
    const ua = navigator.userAgent || "";
    if (/android/i.test(ua)) setPlatform("android");
    else if (/linux/i.test(ua) && !/cros/i.test(ua)) setPlatform("linux");
  }, []);
  return [platform, setPlatform];
}

export function useCopy() {
  const [copied, setCopied] = useState(null);
  const copy = async (text) => {
    try {
      await navigator.clipboard.writeText(text);
      setCopied(text);
      setTimeout(() => setCopied((c) => (c === text ? null : c)), 1600);
    } catch {
      /* clipboard blocked; text stays selectable */
    }
  };
  return [copied, copy];
}

function playShutterClick() {
  try {
    const AudioCtx = window.AudioContext || window.webkitAudioContext;
    if (!AudioCtx) return;
    const ctx = new AudioCtx();
    const now = ctx.currentTime;
    const len = Math.floor(ctx.sampleRate * 0.045);
    const buf = ctx.createBuffer(1, len, ctx.sampleRate);
    const data = buf.getChannelData(0);
    for (let i = 0; i < len; i++) {
      const env = Math.exp(-i / (ctx.sampleRate * 0.008));
      data[i] = (Math.random() * 2 - 1) * env;
    }
    const src = ctx.createBufferSource();
    src.buffer = buf;
    const hp = ctx.createBiquadFilter();
    hp.type = "bandpass";
    hp.frequency.setValueAtTime(2400, now);
    hp.Q.setValueAtTime(1.2, now);
    const gain = ctx.createGain();
    gain.gain.setValueAtTime(0.18, now);
    gain.gain.exponentialRampToValueAtTime(0.001, now + 0.045);
    src.connect(hp).connect(gain).connect(ctx.destination);
    src.start(now);
    setTimeout(() => ctx.close().catch(() => {}), 200);
  } catch {
    /* audio blocked or unsupported */
  }
}

/** Pull down past the top edge (wheel or touch) to reveal a random HQ iOS emoji. */
export function usePullEmoji(count) {
  const [state, setState] = useState({ pull: 0, popped: false, idx: 0 });

  useEffect(() => {
    let pull = 0;
    let releaseTimer = 0;
    let popResetTimer = 0;
    let touchStartY = null;
    let triggered = false;
    let currentIdx = Math.floor(Math.random() * count);
    const maxPull = 114;
    const threshold = 70;

    const pickNext = () => {
      if (count <= 1) return 0;
      let next = Math.floor(Math.random() * (count - 1));
      if (next >= currentIdx) next += 1;
      currentIdx = next;
      return next;
    };

    const syncPull = (val, active) => {
      pull = Math.max(0, Math.min(maxPull, val));
      document.body.classList.toggle("pulling", Boolean(active) && pull > 0);
      document.documentElement.style.setProperty("--pull", `${pull.toFixed(1)}px`);

      if (pull >= threshold && !triggered) {
        triggered = true;
        playShutterClick();
        const next = pickNext();
        clearTimeout(popResetTimer);
        setState({ pull, popped: true, idx: next });
        popResetTimer = setTimeout(() => {
          setState((s) => ({ ...s, popped: false }));
        }, 620);
      } else {
        setState((s) => ({ ...s, pull, idx: currentIdx }));
      }
    };

    const release = () => {
      clearTimeout(releaseTimer);
      document.body.classList.remove("pulling");
      triggered = false;
      syncPull(0, false);
    };

    const onWheel = (e) => {
      if (window.scrollY <= 1 && e.deltaY < 0) {
        const next = pull + -e.deltaY * 0.34 * (1 - pull / (maxPull * 1.35));
        syncPull(next, true);
        clearTimeout(releaseTimer);
        releaseTimer = setTimeout(release, 380);
      } else if (pull > 0 && e.deltaY > 0) {
        release();
      }
    };

    const onTouchStart = (e) => {
      if (window.scrollY <= 1 && e.touches.length === 1) touchStartY = e.touches[0].clientY;
      else touchStartY = null;
    };

    const onTouchMove = (e) => {
      if (touchStartY == null || window.scrollY > 1) return;
      const dy = e.touches[0].clientY - touchStartY;
      if (dy > 0) {
        syncPull(Math.min(maxPull, dy * 0.48), true);
      } else if (pull > 0) {
        release();
      }
    };

    const onTouchEnd = () => {
      touchStartY = null;
      if (pull > 0) release();
    };

    window.addEventListener("wheel", onWheel, { passive: true });
    window.addEventListener("touchstart", onTouchStart, { passive: true });
    window.addEventListener("touchmove", onTouchMove, { passive: true });
    window.addEventListener("touchend", onTouchEnd, { passive: true });
    window.addEventListener("touchcancel", onTouchEnd, { passive: true });

    return () => {
      clearTimeout(releaseTimer);
      clearTimeout(popResetTimer);
      document.body.classList.remove("pulling");
      document.documentElement.style.removeProperty("--pull");
      window.removeEventListener("wheel", onWheel);
      window.removeEventListener("touchstart", onTouchStart);
      window.removeEventListener("touchmove", onTouchMove);
      window.removeEventListener("touchend", onTouchEnd);
      window.removeEventListener("touchcancel", onTouchEnd);
    };
  }, [count]);

  return state;
}
