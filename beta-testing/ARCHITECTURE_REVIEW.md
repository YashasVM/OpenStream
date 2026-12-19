# OpenStream Beta Testing — Home PC IRL Relay Architecture Review

This folder (`beta-testing/`) is a standalone sandbox for consolidating:
- **`standalone-studio/`** — Standalone Android IRL app (no OBS required)
- **`mobile-relay/`** — Wi-Fi + mobile data disk-backed segment uploader (`DiskQueue` + `RelayUploader`)
- **`pc-relay/`** — Self-hosted Home PC relay + OBS receiver

The main OpenStream Wi-Fi-to-OBS app (`android/app/` and `obs-plugin/`) is untouched.

---

## Ranked Architecture Comparison (Reviewed with Sol / `gpt-6.2-sol`)

| Rank | Architecture | What works in real life | What breaks in real life | Latency before YouTube | Effort |
|---|---|---|---|---|---|
| **1** | **Option 1 · Disk-backed HTTPS → Home PC (50 Mbps) → OBS/FFmpeg → YouTube** | Full-quality footage survives 15–30s dead zones when queued segments upload before the PC buffer runs dry. PC keeps YouTube RTMP 100% alive even through total phone blackouts. | Repeated dead zones or sustained phone uplink below the capture bitrate empty the PC buffer (then viewers see a BRB slate). | **20–60s** by design (start at **45s** for 15–30s dead zones). | **Medium** (reuse `DiskQueue` + `RelayUploader` + `pc-relay`; add deterministic playout + BRB). |
| **2** | **Option 3 · Two carriers bonded via SRTLA → Home PC → YouTube** | Best option for interactive low-latency IRL when 2 carriers have complementary coverage. | Both carriers can still die in the same tunnel/elevator. Two SIMs in one phone do not automatically give two simultaneous active uplinks (requires cellular + separate hotspot / custom `Network` binding). | **A few seconds**. | **High** (multi-route Android socket binding + SRTLA scheduler + receiver). |
| **3** | **Option 2 · Single-link SRT → Home PC/OBS with auto-BRB** | Handles packet loss and brief stalls inside SRT's 2–10s latency window. | A 15–30s blackout exceeds SRT's window; missing footage isn't recovered without sender-side disk storage. | **2–5s** (+ any PC delay). | **Low–medium** (`standalone-studio` already has SRT). |
| **4** | **Option 4 · Direct-to-YouTube with phone cache** | Simplest on consistently strong routes; hides short dips without dropping bitrate. | On a total 0 Mbps phone blackout, YouTube stops receiving bytes immediately and viewers hit a spinner once YouTube's player buffer empties. | **10s** phone cache + YouTube latency. | **Done** (already in `standalone-studio`). |

---

## Brutally Honest Critique of Specific Ideas

1. **45–60s Home PC playout buffer:**
   - **Works** if your phone's recovered upload speed is higher than your capture bitrate.
   - Example math: at **8 Mbps** capture and a **30s blackout** (45s PC reserve leaves 15s margin), if recovered 5G sustains **12 Mbps**, you have +4 Mbps surplus → it takes ~**60 seconds** of continuous 12 Mbps to refill the reserve while filming continues. At ≤ 8 Mbps, it never refills.
   - Tradeoff: viewers are ~60s behind live, so real-time chat reactions feel delayed.

2. **Dropping/removing pixelated segments or adding a "small jitter effect":**
   - **Don't drop arbitrary segments or add synthetic jitter.** Cutting segments mid-sentence wrecks audio/story continuity, and jitter makes the stream feel broken.
   - **Instead:** Capture at a fixed crisp quality (or conservative ABR floor) into the phone's `DiskQueue`, play at strict **1.00×** on the PC, and if a segment misses its playout deadline, hold briefly then switch cleanly to a **BRB / blurred-last-frame slate with clean audio** (keeping YouTube RTMP uninterrupted). Resume on a decodable keyframe with aligned audio.

3. **HEVC (Phone → PC) + PC Hardware Encode (NVENC/QuickSync) → YouTube:**
   - **Worthwhile phase 2.** Start field-testing with **H.264 1080p30 @ ~8 Mbps** (existing pipeline), then A/B test hardware HEVC on the phone for motion detail and thermals.

4. **Home PC Reachability (Indian carriers / Home ISP CGNAT):**
   - Test reachability early! Home ISPs often sit behind CGNAT.
   - **Start with Tailscale** and verify whether the phone↔PC path is **Direct** vs **DERP relay** (DERP can throttle the recovery goodput needed to refill the buffer).
   - If Tailscale falls back to DERP and is too slow, use a nearby cheap VPS with an outbound **WireGuard** tunnel from the Home PC. (Avoid Cloudflare Tunnel for video streaming due to plan restrictions and no raw UDP.)

---

## Recommended Next Build Steps (Inside `beta-testing/`)

1. **Unify `mobile-relay` (`DiskQueue` + `RelayUploader`) into `standalone-studio`** as a "Home PC Relay" target alongside direct RTMP/SRT:
   - 2-second keyframe-aligned `.ts` / fMP4 segments written to `DiskQueue`.
   - Prompt stall recovery on cellular network handoffs (cancel wedged HTTP socket immediately on network switch).
   - Start with serial HTTPS uploads; add bounded parallel upload + out-of-order server acks only if field testing shows serial upload leaves recovery bandwidth unused.
2. **Upgrade `pc-relay/` into a deadline-driven 45s playout buffer for OBS / FFmpeg**:
   - Raise receiver delay cap from 20s → configurable **10–60s** (default 45s).
   - Maintain one continuous OBS/FFmpeg RTMPS output to YouTube that seamlessly switches between the contiguous camera buffer and a clean BRB slate when the buffer runs dry, resuming on the next decodable IDR with monotonic timestamps.
3. **Field acceptance test**:
   - Run repeated **15–30s blackouts** plus one **>45s blackout** while roaming.
   - Verify: **0 YouTube disconnects**, crisp 1080p quality throughout, clean audio transitions, and smooth BRB ↔ live recovery.
