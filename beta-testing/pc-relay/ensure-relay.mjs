import { spawn } from 'node:child_process';
import { randomBytes } from 'node:crypto';
import { existsSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { homedir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import QRCode from 'qrcode';

const RELAY_DIR = fileURLToPath(new URL('.', import.meta.url));
const KEY_DIR = join(homedir(), '.openstream-irl-beta');
const KEY_FILE = join(KEY_DIR, 'access-key.txt');
const PUBLIC_ORIGIN = (process.env.PUBLIC_RELAY_ORIGIN || 'https://irl.yash0.in').replace(/\/$/, '');
const CF_ACCOUNT_ID = process.env.CLOUDFLARE_ACCOUNT_ID || 'bb13c5aed893f0140aacff72cab0747b';

mkdirSync(KEY_DIR, { recursive: true });
if (!existsSync(KEY_FILE)) {
  writeFileSync(KEY_FILE, randomBytes(16).toString('hex'), 'utf8');
}
const accessKey = readFileSync(KEY_FILE, 'utf8').trim();

async function isHealthy() {
  try {
    const res = await fetch('http://127.0.0.1:8790/api/health', { signal: AbortSignal.timeout(1000) });
    if (!res.ok) return false;
    const data = await res.json();
    return data.app === 'openstream-irl-relay';
  } catch {
    return false;
  }
}

if (!(await isHealthy())) {
  console.log('Starting OpenStream IRL PC Relay + Cloudflare Tunnel...');
  const relayProc = spawn(process.execPath, ['self-hosted/server.mjs'], {
    cwd: RELAY_DIR,
    detached: true,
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
  relayProc.unref();

  const cfProc = spawn('cmd.exe', ['/c', 'cf', 'tunnels', 'run', 'openstream-irl-beta'], {
    cwd: RELAY_DIR,
    detached: true,
    stdio: 'ignore',
    windowsHide: true,
    env: { ...process.env, CLOUDFLARE_ACCOUNT_ID: CF_ACCOUNT_ID },
  });
  cfProc.unref();

  for (let i = 0; i < 25; i++) {
    await new Promise(r => setTimeout(r, 200));
    if (await isHealthy()) break;
  }
}

if (!(await isHealthy())) {
  console.error('WARNING: OpenStream IRL PC Relay did not start on port 8790.');
  process.exit(0);
}

try {
  const res = await fetch('http://127.0.0.1:8790/api/sessions', {
    method: 'POST',
    headers: { Authorization: `Bearer ${accessKey}` },
    signal: AbortSignal.timeout(3000),
  });
  if (!res.ok) throw new Error(`HTTP ${res.status}`);
  const { shortCode } = await res.json();
  const phoneUrl = `${PUBLIC_ORIGIN}/p/${shortCode}`;
  const obsUrl = 'http://127.0.0.1:8790/obs/latest?delay=45';
  const qr = await QRCode.toString(phoneUrl, { type: 'terminal', small: true });

  console.log('');
  console.log('==================================================');
  console.log('  OpenStream IRL · Scan QR with Phone Camera');
  console.log('==================================================');
  console.log(qr);
  console.log(`  Phone URL: ${phoneUrl}`);
  console.log(`  OBS URL:   ${obsUrl}`);
  console.log('==================================================');
  console.log('');
} catch (err) {
  console.error('Could not create IRL pairing link:', err.message);
}
