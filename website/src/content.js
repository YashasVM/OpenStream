export const releaseVersion = "v1.7.0";

const repo = "https://github.com/YashasVM/OpenStream";
const assets = `${repo}/releases/download/${releaseVersion}`;

export const links = {
  apk: `${assets}/openstream-android.apk`,
  apkSha: `${assets}/openstream-android.apk.sha256`,
  installer: `${assets}/openstream-obs-plugin-installer-windows-x64.exe`,
  zip: `${assets}/openstream-obs-windows-x64.zip`,
  linux: `${assets}/openstream-obs-linux-x86_64.tar.gz`,
  linuxSha: `${assets}/openstream-obs-linux-x86_64.tar.gz.sha256`,
  linuxFfmpeg8: `${assets}/openstream-obs-linux-x86_64-ffmpeg8.tar.gz`,
  linuxFfmpeg8Sha: `${assets}/openstream-obs-linux-x86_64-ffmpeg8.tar.gz.sha256`,
  license: `${repo}/blob/main/LICENSE`,
  release: `${repo}/releases/tag/${releaseVersion}`,
  repo,
  issues: `${repo}/issues`,
  author: "https://yash0.in",
};

export const ticker = [
  "USB 4K30",
  "10-bit HLG HDR",
  "1080p60 over Wi-Fi",
  "Multi-cam",
  "Native Qt6 dock",
  "SRT 1.5.7",
  "Live ABR + Scaling",
  "Zero-tear OBS decode",
  "1-click Mic Sync",
  "Mic-Only background mode",
  "Background streaming",
  "Tally lights",
  "Hotspot ready",
  "Camera2 Pro controls",
  "Screen share",
  "IRL Live",
  "Windows + Linux",
  "MIT licensed",
];

export const specs = [
  { value: "4K30", label: "SDR & 10-bit HLG HDR over USB", accent: true },
  { value: "1080p60", label: "Over local Wi-Fi or USB" },
  { value: "Win + Linux", label: "Native OBS plugin & Qt6 dock" },
  { value: "MIT", label: "Free, open source, local only" },
];

export const cameras = [
  { id: "a", name: "Cam A", device: "Galaxy S24 Ultra", transport: "USB" },
  { id: "b", name: "Cam B", device: "Pixel 8", transport: "Wi-Fi" },
  { id: "c", name: "Screen", device: "Pixel 8 · display", transport: "Auto" },
];

export const features = [
  {
    key: "multicam",
    tag: "OBS plugin · Qt6 dock",
    title: "Multi-cam inside OBS",
    body: "Add an OpenStream Camera source for each Android phone. The All cameras tab shows every phone's connection, bitrate, loss, battery, and temperature, with Connect all and one shared Wi-Fi limit.",
    span: "wide",
  },
  {
    key: "hdr",
    tag: "USB · HEVC Main10",
    title: "4K30 and 10-bit HLG HDR",
    body: "Camera2 HLG10 encodes in hardware HEVC Main10 and outputs I010/P010 with BT.2020 metadata in OBS. 8-bit fallback is blocked when HDR is selected.",
    span: "wide",
  },
  {
    key: "pro",
    tag: "Camera2 · HTTP :9101",
    title: "Manual camera controls",
    body: "Switch lenses, zoom smoothly, toggle torch, and set ISO, shutter speed, EV, focus, white balance, and AE/AWB/AF locks from OBS or tap-to-focus on Android.",
  },
  {
    key: "abr",
    tag: "SRT 1.5.7 · MPEG-TS",
    title: "Live adaptive bitrate",
    body: "ABR lowers bitrate under Wi-Fi congestion and recovers without restarting the encoder. Reconnects re-anchor the OBS media clock to avoid frozen frames.",
  },
  {
    key: "audio",
    tag: "OBS audio mixer",
    title: "Separate phone mic track",
    body: "Hardware AAC audio from each phone lands on its own OBS Audio Mixer channel, separate from desktop audio.",
  },
  {
    key: "smooth",
    tag: "New in 1.7 · Linux",
    title: "Smooth on small PCs",
    body: "OBS draws the decoder's picture without copying it, and each frame is ready before it is due. Good Wi-Fi stays smooth on a two-core computer, about a third of a second behind live.",
  },
  {
    key: "iso",
    tag: "New in 1.7 · Recording",
    title: "Record every camera",
    body: "Save each phone to its own file with sound while OBS records the program. Export an FCPXML timeline with your scene changes as markers.",
  },
  {
    key: "background",
    tag: "New in 1.7 · Android",
    title: "Lock the phone, stay live",
    body: "The camera keeps streaming while the app is hidden or the phone is locked. Tally lights show program and preview, and End stream really disconnects.",
  },
  {
    key: "screen",
    tag: "MediaProjection · Screen Dim",
    title: "Screen share & Screen Dim",
    body: "Share your Android screen after approving the system prompt, with mic or muted. Screen Dim cuts display power and heat during long sessions.",
    span: "wide",
  },
  {
    key: "irl",
    tag: "Standalone · beta",
    title: "Direct IRL streaming",
    body: "Stream straight from Android to Twitch, YouTube, Kick, Facebook, or a custom RTMP/RTMPS/SRT server with locked-screen capture, ABR, and network handover.",
    span: "wide",
  },
];

export const transports = {
  auto: {
    label: "Auto",
    title: "Prefers USB, falls back to Wi-Fi.",
    body: "Auto picks USB tethering when a verified cable connection is active and uses LAN Wi-Fi otherwise. 4K and HDR stay gated to verified USB.",
    modes: ["720p30", "1080p30", "1080p60", "4K30 on USB"],
    stats: [
      ["Route", "USB then Wi-Fi"],
      ["Selection", "Per source in dock"],
      ["4K / HDR", "USB only"],
    ],
  },
  usb: {
    label: "USB",
    title: "Wired tethering for 4K and HDR.",
    body: "Enable Android USB tethering and OpenStream pins SRT UDP sockets to that interface via IP_UNICAST_IF so traffic stays off Wi-Fi. If the cable disconnects, high mode stops cleanly.",
    modes: ["1080p60", "4K30 SDR", "1080p30 HLG10", "4K30 HLG10"],
    stats: [
      ["Typical RTT", "~2 ms"],
      ["Route check", "Continuous"],
      ["Color", "Up to 10-bit BT.2020"],
    ],
  },
  wifi: {
    label: "Wi-Fi",
    title: "Local network streaming.",
    body: "Use the same Wi-Fi network, or a hotspot from the phone, the computer, or another phone. No internet needed. OpenStream finds your phone and streams straight to OBS. Use 5 GHz or Wi-Fi 6 for 1080p60.",
    modes: ["480p24 HEVC", "720p30 HEVC", "1080p30", "1080p60", "Mic Only"],
    stats: [
      ["Discovery", "UDP :51615"],
      ["SRT buffer", "120 ms default"],
      ["ABR", "Bitrate + FPS + Res"],
    ],
  },
};

export const pipeline = [
  { step: "01", title: "Capture", proto: "Camera2 · MediaProjection", body: "Captures from any lens Android exposes, up to 10-bit HLG on Android 13+, or a consented screen share." },
  { step: "02", title: "Encode", proto: "MediaCodec · H.264 / HEVC · AAC", body: "Hardware video encoding and AAC mic audio muxed into MPEG-TS with live bitrate adaptation." },
  { step: "03", title: "Transport", proto: "SRT 1.5.7 · LAN or pinned USB", body: "Local SRT stream with RTT, packet loss, and retransmit telemetry." },
  { step: "04", title: "Decode", proto: "Native plugin · FFmpeg · Qt6", body: "Decoded inside OBS on Windows or Linux with 10-bit HDR intact and controls in the dock." },
];

export const ports = [
  { name: "Media", value: "SRT :9100" },
  { name: "Control", value: "HTTP :9101" },
  { name: "Discovery", value: "UDP :51615" },
];

export const competitors = ["OpenStream", "DroidCam", "Camo", "Iriun", "NDI HX", "scrcpy", "VDO.Ninja"];
export const comparison = [
  ["License & price", ["yes", "MIT · Free"], ["part", "480p / Pro"], ["part", "~$40/yr"], ["part", "Watermark"], ["part", "~$20"], ["yes", "Apache 2.0"], ["yes", "Free OSS"]],
  ["OBS integration", ["yes", "Native + dock"], ["yes", "Native + dock"], ["no", "Virtual cam"], ["no", "Virtual cam"], ["part", "Extra plugin"], ["no", "Window/V4L2"], ["no", "Browser src"]],
  ["Multi-cam", ["yes", "Native sources"], ["yes", "Native sources"], ["part", "Pro tier"], ["part", "Limited"], ["yes", "Native NDI"], ["part", "Manual CLI"], ["yes", "Rooms"]],
  ["1080p60 & 4K", ["yes", "Free (4K USB)"], ["no", "Paid Pro"], ["part", "Paid Pro"], ["yes", "Free"], ["no", "Paid"], ["yes", "Free"], ["yes", "Free"]],
  ["10-bit HLG HDR", ["yes", "USB Main10"], ["no", "SDR"], ["no", "SDR"], ["no", "SDR"], ["no", "SDR"], ["no", "SDR"], ["no", "SDR"]],
  ["Manual Camera2", ["yes", "ISO, shutter, WB"], ["part", "Paid Pro"], ["part", "Paid Pro"], ["part", "Paid Pro"], ["part", "Basic"], ["no", "None"], ["part", "Limited"]],
  ["Transport & ABR", ["yes", "SRT 1.5 + ABR"], ["no", "Proprietary"], ["part", "USB / Wi-Fi"], ["no", "Proprietary"], ["part", "NDI HX"], ["no", "Raw ADB"], ["yes", "WebRTC"]],
  ["Phone mic track", ["yes", "Own OBS track"], ["yes", "Own track"], ["part", "Virtual audio"], ["part", "Virtual audio"], ["yes", "Own track"], ["part", "Desktop mix"], ["part", "Browser mix"]],
  ["Screen dim & share", ["yes", "Both built in"], ["part", "Dim only"], ["part", "Limited"], ["part", "Dim only"], ["no", "No"], ["yes", "Both built in"], ["part", "Share only"]],
  ["Direct IRL live", ["yes", "RTMP/SRT beta"], ["no", "No"], ["no", "No"], ["no", "No"], ["no", "No"], ["no", "No"], ["no", "No"]],
];

export const disadvantages = [
  {
    title: "No iOS or macOS support",
    body: "OpenStream only runs on Android 10+ phones and Windows x64 or Linux x86_64 OBS hosts. If you shoot on an iPhone or Mac, pick Camo, DroidCam, or VDO.Ninja.",
    note: "I don't own an iOS device or Mac to test on. If you do, feel free to fork OpenStream and build it yourself or open a PR.",
  },
  {
    title: "OBS only, not a system webcam",
    body: "There is no standalone virtual webcam driver. To use your phone in Zoom, Discord, or Google Meet, run OBS Studio and turn on OBS Virtual Camera.",
    note: "Building and signing OS virtual webcam drivers is a whole different rabbit hole. OBS Virtual Camera already handles calls fine.",
  },
  {
    title: "4K and HDR are strictly wired",
    body: "4K30 and 10-bit HLG10 require verified USB tethering (plus Android 13+ and hardware HEVC Main10 for HDR). Phone preview pauses to keep thermals steady.",
    note: "High-bitrate 4K Main10 falls apart on busy Wi-Fi. Locking it to verified USB keeps it reliable instead of shipping a stuttery wireless mode.",
  },
  {
    title: "Sideloaded APK & manual updates",
    body: "Not listed on the Play Store, F-Droid, or Linux distro repos yet. Grab APKs and plugin updates from GitHub Releases and verify them with SHA-256. The app and dock can check for updates once a day.",
    note: "Play Store fees and review hoops slow everything down. Play Store, F-Droid, and Linux packages are planned once things settle.",
  },
  {
    title: "Weak Wi-Fi still shows",
    body: "When the signal drops, the picture freezes for a moment and the sound cuts out. Stay close to a 5 GHz router, or use a USB cable.",
    note: "After a dropout the picture catches up to live instead of falling behind. The phone also lowers its bitrate, but it can't bring back a lost signal.",
  },
  {
    title: "No SRT passphrase encryption yet",
    body: "Phone to OBS stays on your local network or USB cable, but the stream is not encrypted, and neither are custom IRL SRT pushes. Anyone on the same network can open it, so use one you trust.",
    note: "AES passphrase support is already in progress. USB is the private option until then.",
  },
];

export const platforms = {
  windows: {
    label: "Windows",
    need: "Windows x64 · OBS Studio",
    files: [
      { name: "OBS plugin installer", desc: "Detects your OBS install", ext: "exe", href: links.installer, primary: true },
      { name: "Manual ZIP", desc: "Portable or custom OBS paths", ext: "zip", href: links.zip },
    ],
    steps: [
      { title: "Close OBS", body: "Quit OBS Studio before installing or updating." },
      { title: "Run the installer", body: "Approve admin elevation to install the plugin and Qt6 dock." },
      { title: "Add a source", body: "Reopen OBS, add OpenStream Camera, and open Docks → OpenStream Camera Control." },
    ],
    note: "Using the ZIP? Extract it and run install-openstream-plugin.bat as administrator.",
  },
  linux: {
    label: "Linux",
    need: "Linux x86_64 · Native OBS Studio",
    files: [
      { name: "Ubuntu 24.04 plugin tarball", desc: "FFmpeg 6 · libavformat 60", ext: "tar.gz", href: links.linux, primary: true },
      { name: "Ubuntu 24.04 SHA-256 checksum", desc: "Verify package integrity", ext: "sha256", href: links.linuxSha },
      { name: "Ubuntu 26.04 plugin tarball", desc: "FFmpeg 8 · libavformat 62", ext: "tar.gz", href: links.linuxFfmpeg8 },
      { name: "Ubuntu 26.04 SHA-256 checksum", desc: "Verify package integrity", ext: "sha256", href: links.linuxFfmpeg8Sha },
    ],
    steps: [
      { title: "Extract the tarball", body: "Close OBS, extract the archive, and open a terminal in that folder." },
      { title: "Install for your user", body: "Run the bundled script.", cmd: "bash install-openstream-plugin-linux.sh" },
      { title: "Reopen OBS", body: "Add OpenStream Camera and open Docks → OpenStream Camera Control." },
    ],
    note: "Building from source? Clone the repo and run ./build_plugin_linux.sh --install-user.",
  },
  android: {
    label: "Android",
    need: "Android 10+ · Android 13+ for HLG HDR",
    files: [
      { name: "Signed Android APK", desc: "16 KB aligned release build", ext: "apk", href: links.apk, primary: true },
      { name: "SHA-256 checksum", desc: "Verify APK integrity", ext: "sha256", href: links.apkSha },
    ],
    steps: [
      { title: "Download the APK", body: "Open os.yash0.in on your phone or copy the APK over USB." },
      { title: "Allow installation", body: "Permit installing unknown apps from your browser or file manager." },
      { title: "Grant permissions", body: "Allow camera access, plus microphone if you want phone audio in OBS." },
    ],
  },
};

export const golive = [
  { title: "Install both sides", body: "Quit OBS, run the Windows installer or Linux script, then install the signed APK on Android." },
  { title: "Link phone and PC", body: "Join the same 5 GHz Wi-Fi network or hotspot, or plug in a USB data cable with USB tethering enabled." },
  { title: "Add the OBS source", body: "Add one OpenStream Camera source per phone and open Docks → OpenStream Camera Control." },
  { title: "Connect and shoot", body: "Pick Auto, USB, or Wi-Fi in the dock, click Connect, and adjust lens, zoom, or Pro controls." },
];

export const roadmap = [
  { status: "building", title: "SRT encryption", body: "End-to-end AES passphrase support across OBS, Android, and IRL SRT." },
  { status: "building", title: "Several wired phones", body: "Keep multiple USB-tethered phones on separate routes at the same time." },
  { status: "planned", title: "Long-session testing", body: "Heat, battery, and stability checks for 4K and HDR over USB on more phones." },
  { status: "planned", title: "Distro & store packages", body: "Prebuilt .deb, .rpm, and Flatpak packages, plus Play Store and F-Droid releases." },
];

export const faq = [
  {
    q: "Why are 4K or 10-bit HLG HDR unavailable?",
    a: "4K30 and HLG10 require verified USB tethering and the current OBS plugin. HLG10 also needs Android 13+, 10-bit Camera2 support, a hardware HEVC Main10 encoder, and an HDR-configured OBS project. The phone preview pauses in these modes to keep thermals and pacing stable.",
  },
  {
    q: "My phone isn't showing up in OBS.",
    a: "Check that both devices are on the same LAN or linked with a USB data cable and USB tethering enabled. Guest Wi-Fi, client isolation, and VPNs can block UDP multicast discovery on port 51615. Make sure the dock transport matches your connection. If they still don't find each other, type the computer's IPv4 address under Settings → Computer address in the app.",
  },
  {
    q: "How do I share my Android screen?",
    a: "Connect with an SDR profile, switch the source to Screen in the app, and accept Android's MediaProjection prompt. You can stream muted or include your microphone (Android app playback audio is not captured). For per-app capture, see the scrcpy helper in the repo.",
  },
  {
    q: "Video stutters over Wi-Fi.",
    a: "Keep ABR turned on, try a lower bitrate profile, switch to 5 GHz or Wi-Fi 6, or connect over USB tethering for stable bandwidth and low RTT.",
  },
  {
    q: "Can I lock my phone while streaming?",
    a: "Yes. The camera keeps streaming with the app hidden or the phone locked, and a notification has a Stop button. You can turn this off in Settings. Android can still end the stream if it closes the app to free memory.",
  },
  {
    q: "How do I update from an older version?",
    a: "Update both sides together. Install the new APK over the old one, close OBS, then run the new plugin installer. If you aligned an external microphone with Auto-sync, run it again.",
  },
  {
    q: "Can I stream without a PC?",
    a: "Phone to OBS stays strictly local with no cloud relay. For direct streaming, use IRL Live (beta) to send RTMP, RTMPS, or custom SRT from Android, or run the self-hosted OpenStream-IRL Tailscale HLS relay.",
  },
  {
    q: "Is there an iOS or macOS version?",
    a: "Not right now. OpenStream currently supports Android 10+ on the phone and Windows x64 or Linux x86_64 for OBS Studio.",
  },
  {
    q: "What does OpenStream cost?",
    a: "Nothing. It is free and open source under the MIT License with no watermarks, resolution limits, or accounts.",
  },
];
