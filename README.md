<div align="center">

<img src="brand/social/readme-header.svg" alt="OpenStream. Android cameras, live in OBS Studio." width="100%">

# OpenStream

Multi-cam Android streaming for OBS Studio on Windows and Linux.
Native OBS plugin, Qt6 control dock, SRT 1.5.7, and up to 4K30 camera streaming over USB tethering only. MIT licensed.

[![Website](https://img.shields.io/badge/Website-os.yash0.in-EF5A00)](https://os.yash0.in)
[![License: MIT](https://img.shields.io/badge/License-MIT-0B0B0C.svg)](#license)
[![Android 10+](https://img.shields.io/badge/Android-10%2B-3DDC84?logo=android&logoColor=white)](#requirements)
[![OBS: Windows & Linux](https://img.shields.io/badge/OBS-Windows%20%26%20Linux-302E31?logo=obsstudio&logoColor=white)](#building-from-source)
[![SRT 1.5.7](https://img.shields.io/badge/Transport-SRT%201.5.7-444444)](#architecture)
[![Latest Release](https://img.shields.io/github/v/release/YashasVM/OpenStream?label=Release)](https://github.com/YashasVM/OpenStream/releases/latest)

[os.yash0.in](https://os.yash0.in) · [Downloads](https://github.com/YashasVM/OpenStream/releases/latest) · [Comparison](#comparison) · [Quick Start](#quick-start) · [Features & Roadmap](#features--roadmap) · [Building](#building-from-source)

</div>

---

## What OpenStream Is

Most Android phone-camera tools cap free users at 480p, charge $40/year for manual exposure, or pipe video through a virtual webcam driver. OpenStream is an open-source multi-cam stack built directly for **OBS Studio** on **Windows** and **Linux**:

- **No virtual webcam middleman.** Android encodes hardware H.264/HEVC + AAC into MPEG-TS over SRT 1.5.7, and the native OBS plugin decodes it directly with FFmpeg.
- **Multi-cam first.** Add multiple OpenStream sources in OBS, bind discovered phones, and control lenses, zoom, torch, ISO, shutter, focus, and white balance from a native Qt6 dock.
- **Local only.** Runs over your LAN, a hotspot, or verified USB tethering. No accounts, no cloud relays, no watermarks.

---

## Comparison

| Capability | **OpenStream** | DroidCam OBS | Reincubate Camo | Iriun Webcam | NDI HX Camera | scrcpy (Camera) | VDO.Ninja |
| :--- | :---: | :---: | :---: | :---: | :---: | :---: | :---: |
| **License & Pricing** | ✅ **MIT (Free)** | ❌ 480p / Paid Pro | ❌ ~$40/yr Pro | ❌ Paid Pro | ❌ ~$20 | ✅ Apache 2.0 | ✅ Free OSS |
| **OBS Integration** | ✅ **Native plugin + dock** | ✅ Native plugin + dock | ❌ Virtual webcam | ❌ Virtual webcam | ⚠️ Extra plugin | ❌ Window / V4L2 | ❌ Browser source |
| **Multi-Cam Assignment** | ✅ **Native multi-source** | ✅ Native multi-source | ⚠️ Pro tier | ⚠️ Limited | ✅ Native NDI | ⚠️ Manual CLI | ✅ Rooms |
| **1080p60 & 4K Support** | ✅ **Free / 4K over USB only** | ❌ Paid Pro | ⚠️ Paid Pro | ✅ Free | ❌ Paid | ✅ Free | ✅ Free |
| **10-Bit HLG10 HDR → OBS** | ✅ **USB Main10 (`I010`/`P010`)** | ❌ SDR only | ❌ SDR only | ❌ SDR only | ❌ SDR only | ❌ SDR only | ❌ SDR only |
| **Manual Camera2 Controls** | ✅ **ISO, Shutter, EV, WB, Focus** | ⚠️ Paid Pro | ✅ Paid Pro | ⚠️ Paid Pro | ⚠️ Basic | ❌ None | ⚠️ Limited |
| **Transport & Bitrate** | ✅ **SRT 1.5.7 + Live ABR** | ❌ Proprietary | ⚠️ USB / Wi-Fi | ❌ Proprietary | ⚠️ NDI HX | ❌ Raw ADB | ✅ WebRTC |
| **USB Route Enforcement** | ✅ **Verified + `IP_UNICAST_IF`** | ✅ USB | ✅ USB | ✅ USB | ❌ LAN only | ✅ ADB USB | ❌ Web only |
| **OBS Audio Integration** | ✅ **Dedicated AAC channel** | ✅ Dedicated channel | ⚠️ Virtual audio | ⚠️ Virtual audio | ✅ Dedicated channel | ⚠️ Desktop audio | ⚠️ Browser audio |
| **Screen Dim Mode** | ✅ **Built-in** | ✅ Built-in | ⚠️ Limited | ✅ Built-in | ❌ No | ✅ Screen off | ❌ No |
| **Consented Screen Share** | ✅ **Built-in (MediaProjection)** | ❌ No | ❌ No | ❌ No | ❌ No | ✅ Built-in | ✅ Built-in |
| **Direct IRL Streaming** | ✅ **Built-in (RTMP/S, SRT)** | ❌ No | ❌ No | ❌ No | ❌ No | ❌ No | ❌ No |

---

## Architecture

```text
+-------------------------------+      SRT 1.5.7 (MPEG-TS)       +-------------------------------+
|   Android Phone (10+)         | ---- H.264 / HEVC Main10 ----> |   OBS Studio (Win / Linux)    |
|                               |          + AAC Audio           |                               |
|  - Camera2 / MediaProjection  |                                |  - Native FFmpeg Decode       |
|  - Hardware MediaCodec        | <-- Authenticated HTTP API --> |  - I010/P010 HDR & SDR Output |
|  - Pro Controls & ABR         |    (Lens, Zoom, ISO, WB, EV)   |  - Native Qt6 Control Dock    |
|  - USB IP_UNICAST_IF / Wi-Fi  | <---- LAN UDP Discovery -----> |  - Dedicated OBS Audio Mixer  |
+-------------------------------+                                +-------------------------------+
```

---

## Quick Start

### Requirements
- **Phone:** Android 10+ with Camera2 and hardware MediaCodec (Android 13 / API 33+, 10-bit Camera2, and hardware HEVC Main10 for HLG10 HDR)
- **Host:** Windows x64 or Linux with OBS Studio
- **Network:** Same LAN (5 GHz / Wi-Fi 6 recommended), a [phone or computer hotspot](docs/hotspot.md), or USB tethering

See the [tested devices](docs/devices.md) for phones checked on real hardware.

### 1. Install
- **Windows & Android:** Download the v1.7.0 signed APK and Windows OBS installer from [GitHub Releases](https://github.com/YashasVM/OpenStream/releases/tag/v1.7.0).
- **Linux:** Download `openstream-obs-linux-x86_64.tar.gz` for Ubuntu 24.04 or `openstream-obs-linux-x86_64-ffmpeg8.tar.gz` for Ubuntu 26.04 from the same page. Extract the archive you downloaded, then install it for your user:
  ```bash
  # Ubuntu 24.04
  tar -xzf openstream-obs-linux-x86_64.tar.gz
  # Ubuntu 26.04
  tar -xzf openstream-obs-linux-x86_64-ffmpeg8.tar.gz
  ./openstream-obs-linux-x86_64/install-openstream-plugin-linux.sh
  ```
  Each package is built against the FFmpeg ABI shipped by its Ubuntu version. If OBS does not load it on your system, [build it yourself](#building-from-source).

### 2. Connect
1. Open **OpenStream** on each Android phone and grant camera access. Grant microphone access if you want audio.
2. In **OBS Studio**, add an **OpenStream Camera** source per phone and open **Docks → OpenStream Camera Control**.
3. Click **Connect** beside your phone. Lens, zoom, and torch controls appear once video is live. Exposure and other advanced camera controls are under **Pro controls**.

For remote framing, read `cameraControls.frameTransformSupported`, `orientationLock` and `mirror` from `GET /status`. The authorized controller can send `{"command":"orientationLock","orientationLock":"90"}` or `{"command":"mirror","mirror":true}` to `POST /camera`. Angles are strings (`"auto"`, `"0"`, `"90"`, `"180"`, `"270"`). Each command preserves the other setting. Reset restores Auto with mirror off.

For a wired connection, use a USB data cable, turn on **USB tethering** in Android Settings, and select **USB** under **Connect over** in the dock. **Auto** uses USB when available and can fall back to Wi-Fi.

### 3. Export an ISO timeline (optional)

In the dock’s **Recording** tab, select cameras and leave **Export FCPXML timeline** checked. When the last ISO recorder stops, the dock shows the path to a Final Cut Pro XML 1.10 file alongside the recordings. Each camera has its own lane. Markers name the OBS program scene and list its visible OpenStream cameras in the marker notes.

Offsets use the arrival of each segment’s first keyframe at OBS. Different network delays can still affect sync. Changing orientation lock between landscape and portrait (or any other mid-stream resolution change) while an ISO recording is active finalizes the current segment cleanly and starts a new segment file at the new dimensions so the recording is never corrupted. Keep the original media available when importing. Choose MP4 if your editor cannot read MKV. Editors that require legacy Final Cut Pro XML may need a converter.

---

## Features & Roadmap

### Shipped

**OBS Plugin & Multi-Cam**
- [x] Native C++/Qt6 OBS source plugin and Control Dock for Windows x64 and Linux
- [x] Cross-camera sync for USB and Wi-Fi phones. In the Control Dock, **Auto Sync** delays each faster camera and its AAC audio to match the slowest active feed. The source list shows latency (`~` for estimates) plus applied delay. **Manual Offset (ms)** trims that camera's delay. Negative values reduce an existing delay. Total added delay stays between 0 and 500 ms and changes gradually. ISO recordings keep their original timing.
- [x] LAN UDP multicast discovery (`239.255.43.99`) with manual receive fallback
- [x] Multi-source phone assignment, source renaming, and connect/disconnect reservation release
- [x] Continuous live zoom slider in OBS without queued stale commands
- [x] Remote lens switching (ultrawide, wide, telephoto, front), torch toggle, and phone identify
- [x] Live battery temperature and connection status in the OBS dock
- [x] **All cameras** tab: state, connection, bitrate, round trip, loss, battery, and temperature for every phone, with Connect all and Disconnect all
- [x] Shared Wi-Fi limit split between wireless phones. USB phones are exempt
- [x] Update notice in the dock and the app. It asks GitHub once a day, sends nothing about you or your devices, and can be turned off
- [x] Native FFmpeg decode directly in OBS (no virtual webcam)
- [x] Live OBS timestamp re-anchoring (`MediaClock::reanchor`) to avoid stale-frame freezes after reconnects

**Android App & Camera2 Pro Controls**
- [x] Manual EV compensation, ISO, shutter speed, and focus distance
- [x] AE, AWB, and AF locks, white balance presets, and one-tap reset
- [x] Preview tap-to-focus with orientation, mirror, and crop coordinate mapping
- [x] **Orientation and mirror** in phone and OBS Pro controls. Auto follows the phone. Lock at 0°, 90°, 180° or 270° clockwise from the sensor, then optionally mirror horizontally. Locking to 90° or 270° encodes and delivers true portrait frames (for example 1080×1920 with no black side bars) when the phone's hardware encoder supports the swapped size, frame rate and bitrate, and falls back to letterboxed landscape output with a notice if not. Auto, 0° and 180° keep landscape output. Changing between landscape and portrait while live recreates the encoder in place with new SPS/PPS/VPS and an IDR while keeping audio running and timestamps monotonic; ABR resolution scaling preserves the portrait aspect. HLG10 and direct encoder fallback disable these controls.
- [x] Synced capability and state reporting between the phone UI and the authenticated OBS HTTP control API
- [x] Keeps streaming to OBS while the app is hidden or the phone is locked, with a Stop button in the notification
- [x] Tally lights on the phone for program and preview
- [x] Screen dim mode to cut battery drain and heat on long shoots
- [x] Dedicated AAC audio stream arriving in its own OBS Audio Mixer channel
- [x] 16 KB ELF / ZIP page-aligned builds across all four ABIs (`arm64-v8a`, `armeabi-v7a`, `x86`, `x86_64`)

**Transport, ABR & Reconnects**
- [x] Native SRT 1.5.7 carrying hardware `MediaCodec` H.264/HEVC + AAC in MPEG-TS
- [x] Cumulative SRT RTT, packet loss, retransmit, and send-buffer telemetry with transport generation checks
- [x] Live adaptive bitrate (ABR) that backs off under congestion and recovers without recreating the encoder surface or breaking timestamps
- [x] ABR opt-out setting and live bitrate/RTT/queue readout on Android
- [x] Bounded queues and reservation-aware fast reconnect across short Wi-Fi drops

**USB 4K SDR & 10-Bit HLG10 HDR**
4K30 camera streaming requires USB tethering, a compatible phone, and the updated OpenStream OBS plugin. Verified 3840×2160 SDR and 10-bit HLG reception in OBS over USB on a Galaxy S24 Ultra.
- [x] 4K30 SDR, 1080p30 HLG10 HDR, and 4K30 HLG10 HDR profiles with per-device capability checks
- [x] Versioned `receiverCapabilities` handshake between OBS and Android before starting high modes
- [x] Verified USB tethering checks (Android USB transport, sysfs ancestry, active RNDIS/NCM tether evidence)
- [x] Interface-pinned SRT UDP sockets via `IP_UNICAST_IF` (`srt_bind_acquire`) so USB high modes never silently fall back to Wi-Fi
- [x] Continuous route checks that tear down high mode if the USB route drops
- [x] Direct Camera2 HLG10 → hardware HEVC Main10 → MPEG-TS (`0x24` + VPS/SPS/PPS) → OBS `I010`/`P010` with BT.2020/HLG metadata and strict 8-bit downgrade rejection

**Screen Share & IRL**
- [x] In-app Android screen share via `MediaProjection` with explicit consent, foreground service, and revocation teardown
- [x] Standalone `scrcpy` screen-share launcher (`screen-share/`) with per-app virtual display mode
- [x] Built-in IRL Live (Beta) for direct RTMP(S)/SRT streaming to Twitch, YouTube, Kick, Facebook, or custom servers with locked-screen capture, ABR, auto-reconnect, and network handover *(single-destination H.264; unencrypted custom SRT; no OAuth, chat, or SRTLA)*
- [x] Companion self-hosted [OpenStream-IRL](openstream-irl/README.md) Android + Tailscale HLS relay with on-device MPEG-TS buffering for OBS Browser Source

**Build & Tests**
- [x] Windows (`build_plugin.bat`) and Linux (`build_plugin_linux.sh`) build, test, and install scripts
- [x] Automated test suite: OBS CTest, Android JVM unit tests, and 120+ Python native/pipeline contract tests

### In Progress
- [ ] **Batch controls:** White balance and exposure matching across all cameras at once
- [ ] **SRT encryption & multi-USB hardening:** End-to-end AES passphrase support (`SRTO_PASSPHRASE`) across OBS, Android, and IRL SRT, plus multi-USB tethering isolation

### Planned
- [ ] **Physical hardware validation:** Long-session thermal, battery, and sensor verification for multi-USB 4K SDR and 10-bit HLG10 HDR
- [ ] **Linux & Android packaging:** `.deb` and `.rpm` packages plus Flathub, F-Droid, and Play Store listings. Draft Flathub and F-Droid files are in [`packaging/`](packaging/README.md)

---

## Building from Source

### OBS Plugin (Linux)
Dependencies: `cmake`, `g++`, `pkg-config`, `libobs-dev`, `libavformat-dev`, `libavcodec-dev`, `libavutil-dev`, `libswscale-dev`, `qt6-base-dev`.

```bash
./build_plugin_linux.sh                # Configure, build, and run CTest
./build_plugin_linux.sh --install-user # Install to ~/.config/obs-studio/plugins
```

### OBS Plugin (Windows)
```bat
build_plugin.bat
```

### Android App
Requires Android SDK and NDK (configured in `android/`):

```bash
cd android
./gradlew assembleDebug
# Output: android/app/build/outputs/apk/debug/
```

### Tests
```bash
# Repository & native contract tests
python -m pytest -q

# Android JVM unit tests
cd android && ./gradlew testDebugUnitTest

# OBS plugin CTest
ctest --test-dir obs-plugin/build --output-on-failure
```

---

## Repository Layout

```text
OpenStream/
├── android/          # Android sender (Camera2, MediaCodec, SRT 1.5.7 JNI, Pro UI, IRL)
├── obs-plugin/       # Native C++/Qt6 OBS plugin & Control Dock (Windows/Linux)
├── openstream-irl/   # Self-hosted Tailscale HLS relay & companion IRL app
├── screen-share/     # Standalone scrcpy screen-share helper
├── website/          # Landing page (os.yash0.in)
├── packaging/        # Draft Flathub and F-Droid files
├── docs/             # Architecture & release status notes
├── tests/            # Python contract & native pipeline tests
└── tools/            # Build, verification, and alignment scripts
```

---

## Contributing

1. Fork the repo and create a branch (`git checkout -b feat/your-feature`).
2. Run the relevant OBS, Android, and Python tests.
3. Open a pull request describing what changed and what OS/hardware you tested on.

## License

[MIT License](LICENSE).
