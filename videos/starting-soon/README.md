# starting soon — looping stream scene

A 96 s, 1920×1080, 60 fps "starting soon" loop. The look comes from yash0.in: dark ink background, an orange glow behind fluted glass, Geist Pixel type, mono labels, a commit graph and a ticker.

Every animation repeats a whole number of times in 96 s, so the last frame flows straight into the first.

## Use it in OBS

**Option A — video (lightest on CPU)**
1. `npm install && npm run render` → `renders/starting-soon-1080p60.mp4`
2. OBS → Sources → **Media Source** → pick the MP4 → tick **Loop**.

**Option B — live browser source (easy to edit)**
Run `python3 videos/starting-soon/serve.py` from the repository root, then add an OBS **Browser** source with URL `http://127.0.0.1:8765/`, width 1920, height 1080. Keep the server running. The scene displays media playing in Zen; it hides the track when paused. The local file and rendered video do not show live track information.

The live page embeds YouTube chat for the video ID in `CONFIG.youtubeVideoId`. Change that ID for a new stream. Chat is not included in rendered video.

## Customise

- Edit the `CONFIG` block near the top of the `<script>` in `index.html`. It holds the name, status, title, the "right now I'm…" lines, socials (`x`, `github`, `instagram`, `youtube`, `twitch`, `web`) and the ticker.
- URL overrides work in both modes, so the same file can be a BRB or ending screen:
  - Browser source: `index.html?title=be right back&badge=on a break&status=back soon`
  - Render: `node render.mjs --query "title=be right back&badge=on a break" --out renders/brb.mp4`

## Render options

```
node render.mjs --fps 30 --workers 6 --crf 16 --out renders/starting-soon-1080p30.mp4
node render.mjs --stills 0,6,12        # PNG previews
```

The script needs Chromium (`/usr/bin/chromium`, or set `CHROME=/path/to/chrome`) and `ffmpeg` on PATH.
