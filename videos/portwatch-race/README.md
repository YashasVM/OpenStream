# portwatch vi — the race (yash0.in style)

A live PortWatch VI `#race` leaderboard restyled in the **yash0.in** / [`starting-soon`](../starting-soon/index.html) visual language: dark ink background (`#0b0b0c`), animated orange glow behind fluted glass, Geist Pixel display type, Geist Mono metadata/tags, glowing orange milestone progress bars, and a live bottom news ticker.

## Usage

- **Browser:** open `index.html` directly (or serve it locally). It fetches live data from `https://portwatch-vi.xyz/data/tracker.json` every 60 seconds and computes scores using the PortWatch VI scoring model.
- **OBS Browser Source:** point a Browser Source at `index.html` (1920×1080). Add `?stream=1` for a cleaner broadcast layout (hides filter/sort controls) and `?limit=6` to cap the visible entries.

## URL parameters

- `?name=yashas` — top-left brand name
- `?title=the%20race` — hero headline
- `?badge=leaderboard` — badge above headline
- `?filter=all|gta|generic` — initial filter
- `?sort=score|stars|active` — initial sort
- `?stream=1` — compact stream mode
- `?limit=6` — limit number of displayed efforts
