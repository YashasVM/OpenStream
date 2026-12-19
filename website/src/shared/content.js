export const releaseVersion = "v1.4.0";

const repo = "https://github.com/YashasVM/OpenStream";
const release = `${repo}/releases/tag/${releaseVersion}`;
const assets = `${repo}/releases/download/${releaseVersion}`;

export const links = {
  apk: `${assets}/openstream-android.apk`,
  apkSha: `${assets}/openstream-android.apk.sha256`,
  installer: `${assets}/openstream-obs-plugin-installer-windows-x64.exe`,
  zip: `${assets}/openstream-obs-windows-x64.zip`,
  linux: `${assets}/openstream-obs-linux-x86_64.tar.gz`,
  linuxSha: `${assets}/openstream-obs-linux-x86_64.tar.gz.sha256`,
  license: `${repo}/blob/main/LICENSE`,
  release,
  repo,
  issues: `${repo}/issues`,
  author: "https://yash0.in",
};

export const specs = [
  { value: "4K", unit: "30 fps", label: "USB SDR & 10-bit HLG HDR", accent: true },
  { value: "1080p", unit: "60 fps", label: "Wi-Fi or USB SDR streaming" },
  { value: "120", unit: "ms", label: "Default SRT 1.5.7 buffer" },
  { value: "MIT", unit: "Free", label: "No cloud, no watermark, no paywall" },
];

export const dockModes = [
  {
    id: "usb-hdr",
    label: "USB 4K HLG10",
    transport: "USB",
    resolution: "3840×2160",
    fps: "30 fps",
    codec: "HEVC Main10",
    color: "BT.2020 · HLG10",
    bitrate: 24.6,
    rtt: 3.4,
    loss: "0.0%",
    temp: "36.2°C",
    battery: 88,
    badge: "10-BIT HDR",
    route: "IP_UNICAST_IF · RNDIS",
  },
  {
    id: "wifi-60",
    label: "Wi-Fi 1080p60",
    transport: "Wi-Fi",
    resolution: "1920×1080",
    fps: "60 fps",
    codec: "H.264 HW",
    color: "Rec.709 · 8-bit",
    bitrate: 11.8,
    rtt: 11.2,
    loss: "0.0%",
    temp: "34.8°C",
    battery: 91,
    badge: "LOW LATENCY",
    route: "LAN 5 GHz · ABR ON",
  },
  {
    id: "screen",
    label: "Screen Share",
    transport: "Auto (USB)",
    resolution: "1920×1080",
    fps: "30 fps",
    codec: "H.264 HW",
    color: "Rec.709 · SDR",
    bitrate: 8.4,
    rtt: 4.1,
    loss: "0.0%",
    temp: "33.5°C",
    battery: 94,
    badge: "MEDIAPROJECTION",
    route: "Consented Capture · Mic",
  },
];

export const features = [
  {
    key: "multicam",
    tag: "OBS Plugin · Qt6 Dock",
    title: "Native multi-cam in OBS",
    body: "Add one OpenStream Camera source per phone on Windows or Linux. Auto-discover devices over LAN UDP, choose Auto, USB, or Wi-Fi per source, rename cameras, and monitor live battery temperature right in the Qt6 dock.",
    span: "wide",
    chips: ["Native FFmpeg decode", "No virtual webcam", "Auto / USB / Wi-Fi"],
  },
  {
    key: "hdr",
    tag: "USB Tethering · Main10",
    title: "4K30 & 10-bit HLG10 HDR",
    body: "Direct Camera2 HLG10 → hardware HEVC Main10 → OBS I010/P010 with BT.2020 metadata. USB sockets are interface-pinned via IP_UNICAST_IF so high modes never silently fall back to Wi-Fi.",
    span: "wide",
    chips: ["3840×2160 @ 30", "10-bit I010 / P010", "Verified USB route"],
  },
  {
    key: "pro",
    tag: "Camera2 · HTTP :9101",
    title: "Pro camera controls",
    body: "Switch lenses (ultrawide, wide, telephoto, front), glide the live zoom slider, toggle the torch, and dial in ISO, shutter speed, focus distance, EV, white balance, and AE/AWB/AF locks from OBS or tap-to-focus on Android.",
    span: "normal",
    chips: ["ISO & Shutter", "Live zoom", "AE / AWB / AF lock"],
  },
  {
    key: "abr",
    tag: "SRT 1.5.7 · MPEG-TS",
    title: "Adaptive bitrate & fast reconnect",
    body: "Live ABR backs off smoothly during congestion and recovers without recreating the encoder surface. Bounded queues and OBS MediaClock re-anchoring prevent stale-frame freezes after brief drops.",
    span: "normal",
    chips: ["Live RTT / Loss", "MediaClock re-anchor", "ABR opt-out"],
  },
  {
    key: "screen",
    tag: "Capture · Efficiency",
    title: "Screen share & Screen Dim",
    body: "Share your Android display via consented MediaProjection (with mic or muted) or use the standalone scrcpy per-app virtual display launcher. Built-in Screen Dim cuts heat and battery drain on long shoots.",
    span: "normal",
    chips: ["MediaProjection", "Screen Dim mode", "scrcpy helper"],
  },
  {
    key: "audio",
    tag: "OBS Audio Mixer",
    title: "Dedicated AAC microphone",
    body: "Hardware-encoded AAC audio from each phone microphone lands on its own dedicated channel in the OBS Audio Mixer—no virtual audio cables or desktop audio routing hacks.",
    span: "normal",
    chips: ["Dedicated track", "Hardware AAC", "Per-phone gain"],
  },
  {
    key: "irl",
    tag: "Standalone · Beta",
    title: "IRL Live & Tailscale relay",
    body: "Stream straight from Android to RTMP, RTMPS, or custom SRT destinations (Twitch, YouTube, Kick) with locked-screen capture and network handover—or pair with the self-hosted OpenStream-IRL Tailscale HLS relay.",
    span: "full",
    chips: ["RTMP / RTMPS / SRT", "No PC required", "Tailscale HLS relay"],
  },
];

export const pipeline = [
  {
    step: "01",
    key: "capture",
    title: "Camera2 / Screen",
    proto: "Android 10+",
    body: "Captures from any exposed Camera2 lens (up to 10-bit HLG10 on Android 13+) or consented MediaProjection screen capture.",
  },
  {
    step: "02",
    key: "encode",
    title: "Hardware MediaCodec",
    proto: "H.264 · HEVC Main10 · AAC",
    body: "Zero-copy hardware video encoding with live ABR bitrate adjustment and dedicated AAC microphone audio muxed into MPEG-TS.",
  },
  {
    step: "03",
    key: "transmit",
    title: "SRT 1.5.7 Transport",
    proto: "Wi-Fi LAN · Pinned USB",
    body: "Low-latency SRT with RTT/loss telemetry. Verified USB tethering pins sockets with IP_UNICAST_IF for rock-solid 4K and HDR.",
  },
  {
    step: "04",
    key: "receive",
    title: "Native OBS Plugin",
    proto: "FFmpeg · Qt6 Dock",
    body: "Decodes straight into OBS Studio on Windows and Linux, preserving 10-bit I010/P010 HDR and exposing full Pro controls.",
  },
];

export const ports = [
  { name: "Media", value: "SRT :9100", desc: "MPEG-TS video + AAC audio" },
  { name: "Discovery", value: "UDP :51615", desc: "LAN multicast 239.255.43.99" },
  { name: "Control", value: "HTTP :9101", desc: "Authenticated Camera2 API" },
];

export const qualityModes = [
  {
    connection: "Wi-Fi or USB",
    badge: "SDR · 8-bit Rec.709",
    modes: ["720p30", "1080p30 (default)", "1080p60"],
    note: "Recommended on 5 GHz / Wi-Fi 6 or USB tethering. Supports live ABR and Screen Share.",
  },
  {
    connection: "Verified USB tethering",
    badge: "4K & 10-bit HLG10 HDR",
    modes: ["4K30 SDR", "1080p30 HLG10 HDR", "4K30 HLG10 HDR"],
    note: "Requires verified USB tethering, compatible Android hardware (Android 13+ & HEVC Main10 for HDR), and current OBS plugin.",
  },
];

export const comparisonRows = [
  {
    feature: "License & price",
    openstream: "MIT (100% Free)",
    droidcam: "480p free / Paid Pro",
    camo: "~$40/yr Pro",
    iriun: "Watermark / Paid",
  },
  {
    feature: "OBS integration",
    openstream: "Native C++ plugin + Qt6 dock",
    droidcam: "Native plugin + dock",
    camo: "Virtual webcam",
    iriun: "Virtual webcam",
  },
  {
    feature: "1080p60 & 4K",
    openstream: "Free (4K over USB)",
    droidcam: "Paid Pro",
    camo: "Paid Pro",
    iriun: "Free (watermarked)",
  },
  {
    feature: "10-bit HLG10 HDR",
    openstream: "USB Main10 (I010/P010)",
    droidcam: "SDR only",
    camo: "SDR only",
    iriun: "SDR only",
  },
  {
    feature: "Manual Camera2 Pro",
    openstream: "ISO, Shutter, EV, WB, Focus",
    droidcam: "Paid Pro",
    camo: "Paid Pro",
    iriun: "Limited",
  },
  {
    feature: "Transport & ABR",
    openstream: "SRT 1.5.7 + Live ABR",
    droidcam: "Proprietary",
    camo: "USB / Wi-Fi",
    iriun: "Proprietary",
  },
  {
    feature: "Screen share & IRL",
    openstream: "Built-in + Direct RTMP/SRT",
    droidcam: "No",
    camo: "No",
    iriun: "No",
  },
];

export const platforms = {
  windows: {
    label: "Windows",
    side: "OBS Plugin",
    need: "Windows x64 · OBS Studio 32.2.1 baseline",
    files: [
      { name: "OBS plugin installer", desc: "Auto-detects your OBS installation", ext: "exe", href: links.installer, primary: true },
      { name: "Manual ZIP archive", desc: "For portable or custom OBS paths", ext: "zip", href: links.zip },
    ],
    steps: [
      { title: "Close OBS Studio", body: "Exit OBS completely before installing or updating the plugin." },
      { title: "Run the installer", body: "Approve administrator elevation so the plugin and Qt6 dock install into your OBS folder." },
      { title: "Add source & open dock", body: "Reopen OBS, add an OpenStream Camera source, and open Docks → OpenStream Camera Control." },
    ],
    note: "Using the ZIP? Extract it and run install-openstream-plugin.bat as administrator.",
  },
  linux: {
    label: "Linux",
    side: "OBS Plugin",
    need: "Linux x86_64 · Native OBS Studio",
    files: [
      { name: "OBS plugin tarball", desc: "Prebuilt Linux x86_64 package", ext: "tar.gz", href: links.linux, primary: true },
      { name: "SHA-256 checksum", desc: "Verify package integrity", ext: "sha256", href: links.linuxSha },
      { name: "Build from source", desc: "For custom OBS or FFmpeg ABIs", ext: "git", href: `${repo}#obs-plugin-linux`, external: true },
    ],
    steps: [
      { title: "Close OBS & extract", body: "Extract the tarball and open a terminal inside the extracted directory." },
      { title: "Install for your user", body: "Run the bundled user installer script.", cmds: ["bash install-openstream-plugin-linux.sh"] },
      { title: "Reopen OBS Studio", body: "Add an OpenStream Camera source and open Docks → OpenStream Camera Control." },
    ],
    note: "Prefer compiling locally? Clone the repo and run ./build_plugin_linux.sh --install-user.",
  },
  android: {
    label: "Android",
    side: "Phone App",
    need: "Android 10+ (Android 13+ for HLG10 HDR)",
    files: [
      { name: "OpenStream for Android", desc: "Signed release APK (16 KB aligned)", ext: "apk", href: links.apk, primary: true },
      { name: "SHA-256 checksum", desc: "Verify APK integrity", ext: "sha256", href: links.apkSha },
    ],
    steps: [
      { title: "Download the APK", body: "Open os.yash0.in on your phone and tap Download, or transfer the APK over USB." },
      { title: "Allow unknown apps", body: "Grant install permission for your browser or file manager when prompted." },
      { title: "Grant camera & mic", body: "Launch OpenStream and allow Camera access (plus Microphone if you want the dedicated OBS audio track)." },
    ],
  },
};

export const golive = [
  { step: "01", title: "Pick Wi-Fi or USB", body: "Join the same 5 GHz LAN, or plug in a USB data cable and turn on USB tethering in Android Settings." },
  { step: "02", title: "Add the OBS source", body: "Add one OpenStream Camera source in OBS for each Android phone you want to bring in." },
  { step: "03", title: "Connect in the dock", body: "Open Docks → OpenStream Camera Control, pick Auto, USB, or Wi-Fi, and click Connect beside your phone." },
  { step: "04", title: "Dial in quality", body: "Choose your profile in Android Settings. For 4K30 or 10-bit HLG HDR, use verified USB tethering." },
  { step: "05", title: "Frame & check audio", body: "Switch lenses, zoom, tune Pro exposure, and confirm the dedicated phone mic meter in OBS." },
];

export const faq = [
  {
    q: "Why are 4K or 10-bit HLG HDR unavailable?",
    a: "4K30 and HLG10 HDR require verified USB tethering and the current OpenStream OBS plugin. HLG10 also requires Android 13+, Camera2 10-bit support, a hardware HEVC Main10 encoder, and an HDR-configured OBS project. To keep thermals and frame pacing stable, the phone preview pauses in USB 4K and HDR modes.",
  },
  {
    q: "My phone or OBS source isn't showing up.",
    a: "Make sure both devices are on the same LAN or connected with a USB data cable with USB tethering enabled. Guest Wi-Fi, client isolation, and VPNs can block UDP multicast discovery on port 51615. Also check that the dock's transport selector (Auto / USB / Wi-Fi) matches your setup.",
  },
  {
    q: "How do I share my Android screen to OBS?",
    a: "Connect to OBS using a standard SDR profile, switch the source to Screen inside OpenStream, and approve Android's MediaProjection prompt. You can include your microphone or stream muted (Android app playback audio isn't captured in this mode). For per-app virtual display capture, check out the bundled scrcpy helper in the repo.",
  },
  {
    q: "The video stutters or drops frames over Wi-Fi.",
    a: "Keep Adaptive Bitrate (ABR) enabled, switch to Balanced or Data saver, move to 5 GHz / Wi-Fi 6, or plug in via USB tethering for guaranteed bandwidth and single-digit millisecond RTT.",
  },
  {
    q: "Can I stream over the internet without a PC?",
    a: "Phone-to-OBS runs strictly locally over LAN or USB with zero cloud relays. For direct internet streaming, use built-in IRL Live (Beta) to push RTMP, RTMPS, or custom SRT directly from Android, or deploy the self-hosted OpenStream-IRL Tailscale HLS relay.",
  },
  {
    q: "Is there an iOS app or macOS OBS plugin?",
    a: "Right now OpenStream targets Android 10+ for the phone sender and Windows x64 + Linux x86_64 for native OBS Studio.",
  },
  {
    q: "What does OpenStream cost?",
    a: "Nothing. OpenStream is 100% free and open source under the MIT License—no watermarks, no resolution paywalls, and no accounts.",
  },
];
