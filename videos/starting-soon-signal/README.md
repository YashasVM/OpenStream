# starting soon — signal check (broadcast/CRT loop)

A 30 s, 1920×1080, 60 fps "starting soon" loop in a broadcast test-card style: SMPTE color bars, a slowly rotating reticle, an oscilloscope audio preview with a VU ladder, scanlines, film grain and a ticker.

Every animation repeats a whole number of times in 30 s, so the last frame flows straight into the first.

## Use it in OBS

**Option A — video (lightest on CPU)**
1. `npm install && npm run render` → `renders/starting-soon-signal-1080p60.mp4`
2. OBS → Sources → **Media Source** → pick the MP4 → tick **Loop**.

**Option B — live browser source (easy to edit)**
OBS → Sources → **Browser** → *Local file* → `index.html`, width 1920, height 1080.

## Customise

- Edit the `CONFIG` block near the top of the `<script>` in `index.html`. It holds the brand, status, the two headline lines, the "typing" lines and the ticker.
- **Countdown:** set `countdownMinutes` in CONFIG, or pass `?countdown=10` (minutes) in a browser source to show a big `T–MM:SS` timer that hits zero and flips the status to "going live". (In rendered video the countdown runs on scene time, so it only makes sense as a browser source.)
- URL overrides work in both modes, so the same file can be a BRB or ending screen:
  - Browser source: `index.html?line1=be right&line2=back&badge=on a break&status=afk`
  - Render: `node render.mjs --query "line1=be right&line2=back" --out renders/brb.mp4`

## Render options

```
node render.mjs --fps 30 --workers 6 --crf 16 --out renders/starting-soon-signal-1080p30.mp4
node render.mjs --stills 0,7,15,22    # PNG previews
```

The script needs Chromium (`/usr/bin/chromium`, or set `CHROME=/path/to/chrome`) and `ffmpeg` on PATH.

Fonts are Geist / Geist Mono / Geist Pixel (same set as `../starting-soon`).
