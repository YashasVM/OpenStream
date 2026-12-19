import { spawn, spawnSync } from 'node:child_process';
import { randomBytes } from 'node:crypto';
import { existsSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { homedir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import QRCode from 'qrcode';

const RELAY_DIR = fileURLToPath(new URL('.', import.meta.url));
const OBS_WORK_DIR = 'C:\\Users\\ADMIN\\code\\OBS';
const OBS_BIN_DIR = 'C:\\Program Files\\obs-studio\\bin\\64bit';
const OBS_EXE = join(OBS_BIN_DIR, 'obs64.exe');
const KEY_DIR = join(homedir(), '.openstream-irl-beta');
const KEY_FILE = join(KEY_DIR, 'access-key.txt');
const PUBLIC_ORIGIN = (process.env.PUBLIC_RELAY_ORIGIN || 'https://irl.yash0.in').replace(/\/$/, '');
const CF_ACCOUNT_ID = process.env.CLOUDFLARE_ACCOUNT_ID || 'bb13c5aed893f0140aacff72cab0747b';

mkdirSync(KEY_DIR, { recursive: true });
if (!existsSync(KEY_FILE)) {
  writeFileSync(KEY_FILE, randomBytes(16).toString('hex'), 'utf8');
}
const accessKey = readFileSync(KEY_FILE, 'utf8').trim();

const children = [];
let shuttingDown = false;

function killTree(pid) {
  if (!pid) return;
  try {
    spawnSync('taskkill', ['/PID', String(pid), '/T', '/F'], { stdio: 'ignore', windowsHide: true });
  } catch {}
}

function shutdownAll(reason) {
  if (shuttingDown) return;
  shuttingDown = true;
  console.log(`\nShutting down (${reason}) — closing OBS, scenes server, PC relay, and Cloudflare Tunnel...`);
  for (const child of children.reverse()) {
    killTree(child.pid);
  }
  process.exit(0);
}

process.on('SIGINT', () => shutdownAll('Ctrl+C'));
process.on('SIGTERM', () => shutdownAll('SIGTERM'));
process.on('SIGHUP', () => shutdownAll('Terminal closed'));

async function waitForHealth(url, checkFn, timeoutMs = 8000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    try {
      const res = await fetch(url, { signal: AbortSignal.timeout(1000) });
      if (res.ok && checkFn(await res.json())) return true;
    } catch {}
    await new Promise(r => setTimeout(r, 250));
  }
  return false;
}

// 1. Start OpenStream IRL PC Relay (8790) — kill any stale listener first if unhealthy.
if (!(await waitForHealth('http://127.0.0.1:8790/api/health', d => d.app === 'openstream-irl-relay', 800))) {
  console.log('Starting OpenStream IRL PC Relay (127.0.0.1:8790)...');
  const relay = spawn(process.execPath, ['self-hosted/server.mjs'], {
    cwd: RELAY_DIR,
    stdio: 'ignore',
    windowsHide: true,
    env: {
      ...process.env,
      HOST: '127.0.0.1',
      PORT: '8790',
      CREATE_SESSION_TOKEN_FILE: KEY_FILE,
      PUBLIC_RELAY_ORIGIN: PUBLIC_ORIGIN,
    },
  });
  children.push(relay);
  const relayUp = await waitForHealth('http://127.0.0.1:8790/api/health', d => d.app === 'openstream-irl-relay', 8000);
  if (!relayUp) {
    console.error('ERROR: PC Relay failed to start on port 8790. Check if another process is holding port 8790.');
    shutdownAll('relay failed');
  }
}

// 2. Start OBS Scenes Server (127.0.0.1:8799) if not already running (for Be Right Back, etc.).
if (existsSync(join(OBS_WORK_DIR, 'serve.mjs'))) {
  let scenesUp = false;
  try {
    const res = await fetch('http://127.0.0.1:8799/be-right-back/', { signal: AbortSignal.timeout(600) });
    scenesUp = res.ok;
  } catch {}
  if (!scenesUp) {
    console.log('Starting OBS Scenes Server (127.0.0.1:8799)...');
    const scenesServer = spawn(process.execPath, ['serve.mjs'], {
      cwd: OBS_WORK_DIR,
      stdio: 'ignore',
      windowsHide: true,
    });
    children.push(scenesServer);
  }
}

// 3. Start Cloudflare Tunnel (openstream-irl-beta -> https://irl.yash0.in).
console.log('Starting Cloudflare Tunnel (https://irl.yash0.in/)...');
const tunnel = spawn('cmd.exe', ['/c', 'cf', 'tunnels', 'run', 'openstream-irl-beta'], {
  cwd: RELAY_DIR,
  stdio: 'ignore',
  windowsHide: true,
  env: { ...process.env, CLOUDFLARE_ACCOUNT_ID: CF_ACCOUNT_ID },
});
children.push(tunnel);

// 4. Reuse existing personal pairing link (or create one if none exists) & print crisp QR code.
try {
  let shortCode = null;
  try {
    const stRes = await fetch('http://127.0.0.1:8790/api/dock/state', { signal: AbortSignal.timeout(2000) });
    if (stRes.ok) {
      const st = await stRes.json();
      if (st.shortCode) shortCode = st.shortCode;
    }
  } catch {}
  if (!shortCode) {
    const res = await fetch('http://127.0.0.1:8790/api/sessions', {
      method: 'POST',
      headers: { Authorization: `Bearer ${accessKey}` },
      signal: AbortSignal.timeout(4000),
    });
    if (!res.ok) throw new Error(`HTTP ${res.status}`);
    shortCode = (await res.json()).shortCode;
  }
  const phoneUrl = `${PUBLIC_ORIGIN}/p/${shortCode}`;
  const obsUrl = 'http://127.0.0.1:8790/obs/latest?delay=45';
  const remoteUrl = `${PUBLIC_ORIGIN}/remote`;
  const qr = await QRCode.toString(phoneUrl, { type: 'terminal', small: true });

  console.log('');
  console.log('==================================================');
  console.log('  OpenStream IRL - Scan QR in OpenStream Beta');
  console.log('==================================================');
  console.log(qr);
  console.log(`  Phone URL:  ${phoneUrl}`);
  console.log(`  OBS URL:    ${obsUrl}`);
  console.log(`  OBS Remote: ${remoteUrl}  (code: ${process.env.OBS_REMOTE_CODE || 'yvm'})`);
  console.log('==================================================');
  console.log('  Close OBS or press Ctrl+C here to stop everything.');
  console.log('');
} catch (err) {
  console.error('Could not create IRL pairing link:', err.message);
}

// Ensure IRL profile uses ffmpeg_aac (libfdk_aac is not bundled on Windows OBS).
try {
  const iniPath = join(process.env.APPDATA || '', 'obs-studio', 'basic', 'profiles', 'yashas_IRL_1440p30', 'basic.ini');
  if (existsSync(iniPath)) {
    const raw = readFileSync(iniPath, 'utf8');
    if (raw.includes('libfdk_aac')) {
      writeFileSync(iniPath, raw.replaceAll('libfdk_aac', 'ffmpeg_aac'), 'utf8');
    }
  }
} catch {}

// Ensure OBS WebSocket server is enabled so the phone OBS Remote can switch scenes & sources.
try {
  const wsCfgPath = join(process.env.APPDATA || '', 'obs-studio', 'plugin_config', 'obs-websocket', 'config.json');
  if (existsSync(wsCfgPath)) {
    const wsCfg = JSON.parse(readFileSync(wsCfgPath, 'utf8'));
    if (!wsCfg.server_enabled) {
      wsCfg.server_enabled = true;
      writeFileSync(wsCfgPath, JSON.stringify(wsCfg, null, 2), 'utf8');
    }
  }
} catch {}

// 4. Launch OBS Studio with the dedicated IRL 1440p30 profile & clean IRL-only scene collection.
const obsArgs = [
  '--disable-shutdown-check',
  '--profile', 'yashas IRL 1440p30',
  '--collection', 'yashas IRL',
  '--scene', 'IRL Camera',
  '--use-fake-ui-for-media-stream',
  '--autoplay-policy=no-user-gesture-required',
];
if (process.argv.includes('--startrecording')) {
  obsArgs.push('--startrecording');
}
console.log('Launching OBS Studio (yashas IRL 1440p30 / yashas IRL)...');
const obs = spawn(OBS_EXE, obsArgs, { cwd: OBS_BIN_DIR, stdio: 'ignore' });
children.push(obs);
obs.on('exit', () => shutdownAll('OBS closed'));
