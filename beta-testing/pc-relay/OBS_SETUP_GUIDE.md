# OpenStream Beta — Home PC Relay + OBS 1440p Setup Guide (Cloudflare Tunnel)

## 1. Start the Relay + Cloudflare Tunnel on Your Laptop
1. Double-click [`start-pc-relay.bat`](start-pc-relay.bat).
   - Starts the local relay on `127.0.0.1:8790` and connects your personal Cloudflare Tunnel (`openstream-irl-beta`) to **`https://irl-beta.yash0.in/`**.
   - Your personal access key is stored locally at `%USERPROFILE%\.openstream-irl-beta\access-key.txt` (never committed to git).
2. Open **`https://irl-beta.yash0.in/`** in your laptop browser.
3. Paste your personal access key from `%USERPROFILE%\.openstream-irl-beta\access-key.txt` and click **Create connection**.
4. Keep the **PC Playout Buffer** slider at **45 seconds** (recommended for 15–30s dead zones).

## 2. Pair the Android Beta App
1. Install the **OpenStream Beta** APK on your phone.
2. Open **Stream Settings** → Platform: **Home PC Relay**.
3. Paste the **Private camera pairing link** (`openstreamirl://pair?relay=https%3A%2F%2Firl-beta.yash0.in&session=...&token=...`) into the Server/Pairing field (or open it directly on your phone to auto-pair).
4. Choose **1080p30** (automatically uses **8 Mbps VBR** + `DiskQueue` 2s segments).
5. Tap **Go Live**.

## 3. Configure OBS for Maximum YouTube Quality
1. Add a **Browser Source** in OBS:
   - **URL:** Paste the **Private OBS receiver URL** (`https://irl-beta.yash0.in/watch.html#...` — or replace the host with `http://127.0.0.1:8790/watch.html#...` so OBS reads directly over localhost without looping out to Cloudflare!).
   - **Width:** `1920`, **Height:** `1080`
   - Check **Control audio via OBS**.
2. Go to **Settings → Video**:
   - **Base (Canvas) Resolution:** `1920x1080`
   - **Output (Scaled) Resolution:** `2560x1440`
   - **Downscale Filter:** `Lanczos`
   - **Common FPS Values:** `30`
3. Go to **Settings → Output (Streaming)** (using YouTube RTMPS):
   - **Best (if GPU supports HEVC):** Video Encoder = Hardware **HEVC (NVENC / QSV / AMF)**, Rate Control = **CBR**, Bitrate = **15000 Kbps**, Keyframe Interval = **2 s**.
   - **Fallback (H.264):** Video Encoder = Hardware **H.264**, Rate Control = **CBR**, Bitrate = **21000 Kbps**, Keyframe Interval = **2 s**.
   - **Audio:** 48 kHz Stereo, **128 kbps** AAC.
4. On YouTube Studio, set stream latency to **Normal latency**.
