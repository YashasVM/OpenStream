// Renders index.html frame-by-frame into a seamless looping MP4.
//   node render.mjs [--fps 60] [--workers 4] [--crf 16] [--out renders/x.mp4] [--stills 0,6,12]
//   Extra URL params:  node render.mjs --query "line1=be right&line2=back&badge=on a break"
import { chromium } from 'playwright-core';
import { spawn } from 'node:child_process';
import { existsSync, mkdirSync, writeFileSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';

const here = dirname(fileURLToPath(import.meta.url));
const arg = (k, d) => { const i = process.argv.indexOf(`--${k}`); return i > -1 ? process.argv[i + 1] : d; };
const fps = Number(arg('fps', 60));
const workers = Number(arg('workers', 4));
const crf = arg('crf', '16');
const query = arg('query', '');
const stills = arg('stills', '');
const out = resolve(here, arg('out', `renders/starting-soon-signal-1080p${fps}.mp4`));
const exe = process.env.CHROME || ['/usr/bin/chromium', '/usr/bin/google-chrome', '/usr/bin/chromium-browser'].find(existsSync);

const url = pathToFileURL(resolve(here, 'index.html')).href + '?render=1' + (query ? '&' + new URLSearchParams(query) : '');
mkdirSync(dirname(out), { recursive: true });

const browser = await chromium.launch({ executablePath: exe, args: ['--force-color-profile=srgb', '--font-render-hinting=none', '--hide-scrollbars'] });
const newPage = async () => {
  const page = await browser.newPage({ viewport: { width: 1920, height: 1080 }, deviceScaleFactor: 1 });
  await page.goto(url);
  await page.waitForFunction('window.__ready === true');
  return page;
};
const shot = async (page, t) => {
  await page.evaluate((t) => new Promise((r) => { window.renderAt(t); requestAnimationFrame(() => requestAnimationFrame(r)); }), t);
  return page.screenshot({ type: 'png' });
};

if (stills) {
  const page = await newPage();
  for (const t of stills.split(',').map(Number)) {
    const f = resolve(here, `renders/still-${t}.png`);
    writeFileSync(f, await shot(page, t));
    console.log(f);
  }
  await browser.close();
  process.exit(0);
}

const pages = await Promise.all(Array.from({ length: workers }, newPage));
const loop = await pages[0].evaluate('window.__loop');
const total = Math.round(loop * fps);
console.log(`rendering ${total} frames (${loop}s @ ${fps}fps) with ${workers} workers → ${out}`);

const ff = spawn('ffmpeg', ['-y', '-loglevel', 'error', '-f', 'image2pipe', '-framerate', String(fps), '-c:v', 'png', '-i', '-',
  '-c:v', 'libx264', '-preset', 'slow', '-crf', crf, '-tune', 'film', '-pix_fmt', 'yuv420p', '-g', String(fps * 2),
  '-color_primaries', 'bt709', '-color_trc', 'bt709', '-colorspace', 'bt709', '-movflags', '+faststart', out], { stdio: ['pipe', 'inherit', 'inherit'] });
const ffDone = new Promise((res, rej) => ff.on('close', (c) => (c === 0 ? res() : rej(new Error('ffmpeg exited ' + c)))));

const done = new Map();
let next = 0, written = 0;
const started = Date.now();
const flush = async () => {
  while (done.has(written)) {
    const buf = done.get(written); done.delete(written); written++;
    if (!ff.stdin.write(buf)) await new Promise((r) => ff.stdin.once('drain', r));
    if (written % fps === 0 || written === total) {
      const el = (Date.now() - started) / 1000;
      process.stdout.write(`\r${written}/${total} frames · ${el.toFixed(0)}s elapsed · eta ${((el / written) * (total - written)).toFixed(0)}s   `);
    }
  }
};
let flushing = Promise.resolve();
await Promise.all(pages.map(async (page) => {
  while (next < total) {
    const i = next++;
    done.set(i, await shot(page, i / fps));
    // keep memory bounded when a worker races ahead
    while (i - written > workers * 8) await new Promise((r) => setTimeout(r, 5));
    flushing = flushing.then(flush);
  }
}));
await flushing;
ff.stdin.end();
await ffDone;
await browser.close();
console.log(`\ndone → ${out}`);
