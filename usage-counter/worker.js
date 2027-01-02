// Counts OpenStream users without knowing who they are. The apps remember on
// the device when they were last counted, and say only which totals go up.
const SYSTEMS = { obs: ['windows', 'linux'], android: ['android'] };
const PERIODS = ['day', 'week', 'month', 'ever'];
const DAY_MS = 86_400_000;

const iso = date => date.toISOString().slice(0, 10);

export function starts(now) {
  const day = iso(now);
  const week = iso(new Date(now.getTime() - ((now.getUTCDay() + 6) % 7) * DAY_MS));
  return { day, week, month: day.slice(0, 8) + '01', ever: day };
}

// Anything unexpected is refused, so an app can never send more than this.
export function parse(text) {
  let body;
  try { body = JSON.parse(text); } catch { return null; }
  if (!body || typeof body !== 'object') return null;
  const { app, version, os, first } = body;
  if (Object.keys(body).sort().join() !== 'app,first,os,version') return null;
  if (!Object.hasOwn(SYSTEMS, app) || !SYSTEMS[app].includes(os)) return null;
  if (typeof version !== 'string' || !/^\d{1,2}\.\d{1,2}\.\d{1,2}$/.test(version)) return null;
  if (!Array.isArray(first) || !first.includes('day') || new Set(first).size !== first.length ||
      !first.every(period => PERIODS.includes(period))) return null;
  return { app, version, os, first };
}

async function count(request, env) {
  // Browsers always send Origin here; the apps never do.
  if (request.headers.has('Origin')) return new Response(null, { status: 403 });
  // The address is only the key of a one-minute spam limit. It is not stored.
  const { success } = await env.LIMIT.limit({ key: request.headers.get('CF-Connecting-IP') ?? '' });
  if (!success) return new Response(null, { status: 429 });
  const length = Number(request.headers.get('Content-Length'));
  if (!(length > 0 && length <= 200)) return new Response(null, { status: 400 });
  const ping = parse(await request.text());
  if (!ping) return new Response(null, { status: 400 });
  const start = starts(new Date());
  const add = env.DB.prepare(`INSERT INTO counts VALUES (?, ?, ?, ?, ?, 1)
    ON CONFLICT (period, start, app, version, os) DO UPDATE SET n = n + 1`);
  await env.DB.batch(ping.first.map(period => add.bind(period, start[period], ping.app, ping.version, ping.os)));
  return new Response(null, { status: 204 });
}

export async function totals(db, now) {
  const start = starts(now);
  const before = Object.fromEntries(['day', 'week', 'month'].map(period =>
    [period, starts(new Date(Date.parse(start[period]) - DAY_MS))[period]]));
  const since = iso(new Date(now.getTime() - 29 * DAY_MS));
  const [periods, ever, days, versions] = await db.batch([
    db.prepare(`SELECT period, start, app, SUM(n) AS n FROM counts
      WHERE (period = 'day' AND start >= ?) OR (period = 'week' AND start >= ?) OR (period = 'month' AND start >= ?)
      GROUP BY period, start, app`).bind(before.day, before.week, before.month),
    db.prepare("SELECT app, SUM(n) AS n FROM counts WHERE period = 'ever' GROUP BY app"),
    db.prepare("SELECT start, app, SUM(n) AS n FROM counts WHERE period = 'day' AND start >= ? GROUP BY start, app").bind(since),
    db.prepare("SELECT app, version, os, n FROM counts WHERE period = 'month' AND start = ? ORDER BY n DESC LIMIT 20").bind(start.month),
  ]);
  const of = (app, period, from) =>
    periods.results.find(row => row.app === app && row.period === period && row.start === from)?.n ?? 0;
  const forApp = app => ({
    day: [of(app, 'day', start.day), of(app, 'day', before.day)],
    week: [of(app, 'week', start.week), of(app, 'week', before.week)],
    month: [of(app, 'month', start.month), of(app, 'month', before.month)],
    ever: ever.results.find(row => row.app === app)?.n ?? 0,
    days: Array.from({ length: 30 }, (_, i) => {
      const date = iso(new Date(Date.parse(since) + i * DAY_MS));
      return { date, n: days.results.find(row => row.app === app && row.start === date)?.n ?? 0 };
    }),
  });
  return { obs: forApp('obs'), android: forApp('android'), versions: versions.results };
}

// Every value below is a number or passed parse(), so none of it needs escaping.
const MARK = '<path fill-rule="evenodd" d="M0 80a80 80 0 1 0 160 0a80 80 0 1 0 -160 0ZM48 80a32 32 0 1 0 64 0a32 32 0 1 0 -64 0ZM125.455 0.013A80 80 0 0 1 125.455 159.987A92 92 0 0 0 125.455 0.013ZM172.79 2.003A80 80 0 0 1 172.79 157.997A92 92 0 0 0 172.79 2.003Z"/>';
const NAMES = { windows: 'Windows', linux: 'Linux' };
const number = n => n.toLocaleString('en-US');
const date = text => new Date(text).toLocaleDateString('en-US', { month: 'short', day: 'numeric', timeZone: 'UTC' });

function panel(name, { day, week, ever, days }) {
  const top = Math.max(...days.map(one => one.n));
  const bars = days.map(one =>
    `<li><i style="height:${top ? (one.n / top) * 100 : 0}%"></i><span><b>${number(one.n)}</b> ${date(one.date)}</span></li>`).join('');
  const stat = (label, now, note) => `<div><dt>${label}</dt><dd>${number(now)}</dd><dd class="note">${note}</dd></div>`;
  return `<section class="panel"><h2>${name}</h2>
<dl>${stat('Today', day[0], `${number(day[1])} yesterday`)}${stat('This week', week[0], `${number(week[1])} last week`)}${stat('All time', ever, 'since counting began')}</dl>
<div class="chart"><p>People per day<em>${top ? `Busiest day: ${number(top)}` : 'No streams counted yet'}</em></p>
<ol aria-hidden="true"${top ? '' : ' class="none"'}>${bars}</ol><p class="axis"><span>${date(days[0].date)}</span><span>Today</span></p></div>
<details><summary>Daily numbers</summary><table><tr><th>Day (UTC)</th><th>People</th></tr>${days.toReversed().map(one =>
    `<tr><td>${date(one.date)}</td><td>${number(one.n)}</td></tr>`).join('')}</table></details></section>`;
}

export function page({ obs, android, versions }) {
  const most = Math.max(1, ...versions.map(row => row.n));
  const hero = (name, [now, last]) =>
    `<div><strong>${number(now)}</strong><span>${name}<br>${number(last)} last month</span></div>`;
  return `<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>OpenStream user count</title><meta name="description" content="How many people use OpenStream, and exactly what is counted.">
<meta name="theme-color" content="#ef5a00"><link rel="icon" href="https://os.yash0.in/favicon.svg"><style>
@font-face{font-family:"Instrument Sans";src:url("https://os.yash0.in/fonts/instrument-sans.woff2") format("woff2");font-weight:400 700;font-display:swap}
:root{color-scheme:dark;--ink:#0b0b0c;--bone:#f2f1ec;--soft:#b3aea6;--line:#f2f1ec1f;--orange:#ef5a00}
*{box-sizing:border-box;margin:0}
body{background:var(--ink);color:var(--bone);font:400 16px/1.55 "Instrument Sans",system-ui,sans-serif;-webkit-font-smoothing:antialiased}
.wrap{max-width:1080px;margin:auto;padding-inline:clamp(20px,4vw,40px)}
a{color:inherit;text-underline-offset:3px}:focus-visible{outline:2px solid currentColor;outline-offset:4px;border-radius:6px}
h1,h2,h3,strong,dd{letter-spacing:-.03em}h2,h3{font-weight:600}

header{position:relative;overflow:hidden;background:var(--orange);color:var(--ink);padding-block:24px 44px}
header>svg{position:absolute;top:60px;right:-56px;height:clamp(150px,23vw,272px);fill:var(--ink)}
header .wrap{position:relative}
.brand{display:inline-flex;align-items:center;gap:9px;font-weight:600;font-size:19px;letter-spacing:-.03em;text-decoration:none}.brand svg{height:22px}
h1{max-width:11ch;margin-top:clamp(56px,10vw,104px);font-size:clamp(40px,7vw,80px);font-weight:600;line-height:1.02;letter-spacing:-.04em}
.now{display:flex;flex-wrap:wrap;gap:24px clamp(40px,8vw,96px);margin-top:36px;padding-top:28px;border-top:1px solid #0b0b0c59}
.now div{display:flex;align-items:flex-end;gap:14px}.now strong{font-size:clamp(56px,9vw,96px);font-weight:600;line-height:.8}.now span{line-height:1.3;font-weight:500}
.now p{flex-basis:100%;font-weight:500}

.panels{display:grid;grid-template-columns:repeat(auto-fit,minmax(min(100%,340px),1fr));gap:16px;margin-block:40px 20px}
.panel{min-width:0;padding:24px;background:#121213;border:1px solid var(--line);border-radius:18px}
.panel h2{font-size:20px}
dl{display:grid;grid-template-columns:repeat(3,1fr);gap:12px;margin-top:22px}dt,.note,.chart p,summary,small{color:var(--soft);font-size:13.5px;line-height:1.35;letter-spacing:0}
dd:not(.note){font-size:34px;font-weight:600;line-height:1.25}
.chart{margin-top:30px}.chart p{display:flex;justify-content:space-between;gap:12px}.chart em{font-style:normal}
ol{display:flex;height:120px;margin-block:12px 8px;padding:0;list-style:none;border-bottom:1px solid #f2f1ec40}
ol.none{height:24px}
li{position:relative;flex:1;display:flex;align-items:flex-end;padding-inline:1px}
li i{width:100%;background:var(--orange);border-radius:4px 4px 0 0}li:hover i{background:#ff8a3d}
li span{display:none;position:absolute;z-index:1;bottom:calc(100% + 6px);left:50%;transform:translateX(-50%);padding:5px 9px;border-radius:8px;background:var(--bone);color:var(--ink);font-size:13px;white-space:nowrap}
li:hover span{display:block}li:nth-child(-n+4) span{left:0;transform:none}li:nth-last-child(-n+4) span{left:auto;right:0;transform:none}
details{margin-top:16px}summary{width:max-content;cursor:pointer}summary:hover{color:var(--bone)}
table{width:100%;margin-top:10px;border-collapse:collapse;font-size:14px;font-variant-numeric:tabular-nums}th{font-weight:500;text-align:left;color:var(--soft)}th,td{padding:6px 0;border-bottom:1px solid var(--line)}th+th,td+td{text-align:right}
small{display:block}

.versions{margin-top:56px}.versions h2,.sent h2{font-size:clamp(26px,3.6vw,38px);line-height:1.1}
.versions div{display:grid;grid-template-columns:minmax(0,220px) 1fr 5ch;align-items:center;gap:16px;padding-block:10px;border-bottom:1px solid var(--line)}
.versions h2+div{margin-top:16px}.versions i{height:8px;min-width:3px;background:var(--orange);border-radius:0 4px 4px 0}.versions b{text-align:right;font-weight:600;font-variant-numeric:tabular-nums}

.sent{display:grid;grid-template-columns:repeat(auto-fit,minmax(min(100%,340px),1fr));gap:32px clamp(32px,6vw,80px);margin-top:88px}
.sent>div>p{margin-top:14px;color:var(--soft);max-width:46ch}
pre{align-self:center;min-width:0;overflow-x:auto;padding:24px;border-radius:18px;background:var(--bone);color:var(--ink);font:500 clamp(13px,1.6vw,15px)/1.9 ui-monospace,SFMono-Regular,Menlo,Consolas,monospace}
.facts{display:grid;grid-template-columns:repeat(auto-fit,minmax(min(100%,260px),1fr));gap:32px 40px;margin-top:56px;padding-top:36px;border-top:1px solid var(--line)}
.facts h3{font-size:18px}.facts p{margin-top:8px;color:var(--soft)}
footer{display:flex;flex-wrap:wrap;gap:12px 28px;margin-top:64px;padding-block:28px 48px;border-top:1px solid var(--line);font-weight:500}
@media(max-width:720px){header>svg{top:auto;bottom:40px;right:-48px;height:124px}}
@media(max-width:480px){.panel{padding:20px}dd:not(.note){font-size:28px}.versions div{grid-template-columns:1fr 5ch;gap:6px 12px}.versions i{grid-row:2;grid-column:1/-1}}
</style></head><body>
<header><svg viewBox="0 0 235 160" aria-hidden="true">${MARK}</svg><div class="wrap">
<a class="brand" href="https://os.yash0.in/"><svg viewBox="0 0 235 160" aria-hidden="true">${MARK}</svg>OpenStream</a>
<h1>How many people use this?</h1>
<div class="now"><p>This month</p>${hero('in OBS', obs.month)}${hero('on Android', android.month)}</div>
</div></header>
<main class="wrap">
<div class="panels">${panel('OBS plugin', obs)}${panel('Android app', android)}</div>
<small>Only people who chose to be counted. Someone who uses a phone with OBS can appear once in each.</small>
${versions.length ? `<section class="versions"><h2>Versions this month</h2>${versions.map(row =>
    `<div><span>${row.app === 'obs' ? `OBS on ${NAMES[row.os]}` : 'Android'} ${row.version}</span><i style="width:${(row.n / most) * 100}%"></i><b>${number(row.n)}</b></div>`).join('')}</section>` : ''}
<section class="sent"><div><h2>This is the whole message.</h2>
<p>If you say yes, OpenStream sends this on days you stream. It means “add 1 to today and to this week”.</p>
<p>Your own device remembers when it was last counted, so there is no ID. These totals are all that is kept, and you see the same ones I do.</p></div>
<pre>{
  "app": "obs",
  "version": "1.7.0",
  "os": "windows",
  "first": ["day", "week"]
}</pre></section>
<div class="facts">
<div><h3>Never sent</h3><p>Your video, sound, name, device model, camera names, network details or stream keys.</p></div>
<div><h3>Your IP address</h3><p>Every internet request carries one. Cloudflare hosts this counter and sees it to deliver the message. The counter uses it for about a minute to block spam. It does not save it, and request logs are off.</p></div>
<div><h3>Changing your mind</h3><p>Counting is off until you say yes. Switch it on or off in the app’s Settings, or at the bottom of the OpenStream dock in OBS. Past totals can’t be undone, because nothing says which 1 was yours.</p></div>
</div>
<footer><a href="https://os.yash0.in/">Get OpenStream</a><a href="https://github.com/YashasVM/OpenStream/tree/main/usage-counter">Read the counter’s code</a></footer>
</main></body></html>`;
}

export default {
  async fetch(request, env) {
    const { pathname } = new URL(request.url);
    if (pathname === '/v1/count' && request.method === 'POST') return count(request, env);
    if (pathname !== '/' || !['GET', 'HEAD'].includes(request.method)) return new Response('Not found', { status: 404 });
    return new Response(page(await totals(env.DB, new Date())), {
      headers: {
        'Content-Type': 'text/html; charset=utf-8',
        'Cache-Control': 'public, max-age=300',
        'Content-Security-Policy': "default-src 'none'; style-src 'unsafe-inline'; font-src https://os.yash0.in; img-src https://os.yash0.in; base-uri 'none'; frame-ancestors 'none'; form-action 'none'",
        'Referrer-Policy': 'no-referrer',
        'X-Content-Type-Options': 'nosniff',
      },
    });
  },
};
