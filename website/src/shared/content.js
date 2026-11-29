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
  { value: 4, unit: "K", label: "30 fps over USB" },
  { value: 1080, unit: "p", label: "up to 60 fps in SDR" },
  { value: 10, unit: "-bit", label: "HLG HDR over USB" },
  { value: 120, unit: "ms", label: "default SRT latency buffer" },
];

export const pipeline = [
  { key: "capture", title: "Camera2", body: "Capture from the lenses your phone exposes or share your Android screen after approving the system prompt." },
  { key: "encode", title: "Hardware encode", body: "The phone encodes H.264 or HEVC video and AAC microphone audio. HDR uses hardware HEVC Main10." },
  { key: "transmit", title: "SRT over Wi-Fi or USB", body: "MPEG-TS carries video and audio over SRT 1.5.7. The phone verifies the USB route before starting a 4K or HDR stream." },
  { key: "receive", title: "Native OBS source", body: "The plugin decodes the feed directly into OBS and preserves ten-bit HLG for compatible HDR projects." },
];

export const ports = [
  { name: "Media", value: "SRT :9100" },
  { name: "Discovery", value: "UDP :51615" },
  { name: "Camera control", value: "HTTP :9101" },
];

export const features = [
  { key: "discover", title: "Multiple phone cameras", body: "Add one OpenStream source per phone. Connect to a discovered phone in the dock and choose Auto, USB, or Wi-Fi for each source. Auto prefers USB and can fall back to Wi-Fi." },
  { key: "dock", title: "Pro camera controls", body: "Switch lenses, zoom, and toggle the torch from OBS. Adjust ISO, shutter, focus, exposure compensation, and white balance where your phone supports them. Tap the Android preview to focus." },
  { key: "usb", title: "4K and HDR over USB", body: "Stream 4K30 SDR or ten-bit HLG at 1080p30 or 4K30 with a compatible Android phone and the current OBS plugin." },
  { key: "reconnect", title: "Adaptive bitrate", body: "Video bitrate adjusts during congestion. The phone shows live bitrate and connection stats, and the OBS source can reconnect after a brief network drop." },
  { key: "screen", title: "Share your Android screen", body: "Connect to OBS on a standard SDR profile, then choose Screen as the source and approve Android’s capture prompt. Use the microphone or share muted." },
  { key: "audio", title: "Separate microphone audio", body: "AAC audio from the phone microphone appears on its own channel in the OBS mixer." },
  { key: "irl", title: "IRL Live (Beta)", body: "Stream directly from the Android app to an RTMP, RTMPS, or custom SRT destination. This mode works without an OBS computer." },
];

export const presets = [
  { name: "Data saver", res: "720p", fps: 30, rate: "8 Mbps", note: "For crowded Wi-Fi" },
  { name: "Balanced", res: "1080p", fps: 30, rate: "12 Mbps", note: "Standard camera and screen sharing profile", isDefault: true },
  { name: "High", res: "1080p", fps: 60, rate: "25 Mbps", note: "For smooth motion on a compatible phone" },
  { name: "USB 4K SDR", res: "4K", fps: 30, rate: "35 Mbps", note: "Verified USB tethering" },
  { name: "USB HLG10 HDR", res: "1080p", fps: 30, rate: "20 Mbps", note: "Verified USB tethering and compatible HDR hardware" },
  { name: "USB 4K HLG10 HDR", res: "4K", fps: 30, rate: "40 Mbps", note: "Verified USB tethering and compatible HDR hardware" },
];

export const platforms = {
  android: {
    label: "Android",
    side: "Phone",
    need: "Android 10 or newer",
    files: [
      { name: "OpenStream for Android", desc: "Signed APK", ext: "apk", href: links.apk, primary: true },
      { name: "SHA-256 checksum", desc: "Verify your download", ext: "sha256", href: links.apkSha },
    ],
    steps: [
      { title: "Download the APK", body: "Open this page on your phone and tap download, or copy the file across." },
      { title: "Allow the install", body: "Android may ask you to allow installs from your browser or file manager." },
      { title: "Grant camera access", body: "Open OpenStream and grant camera access. Allow microphone access if you want audio." },
    ],
  },
  windows: {
    label: "Windows",
    side: "OBS",
    need: "Windows x64 · OBS Studio 32.2.1 build baseline",
    files: [
      { name: "OBS plugin installer", desc: "Finds your OBS installation", ext: "exe", href: links.installer, primary: true },
      { name: "Manual ZIP", desc: "For custom OBS install paths", ext: "zip", href: links.zip },
    ],
    steps: [
      { title: "Close OBS", body: "Close OBS before replacing the plugin." },
      { title: "Run the installer", body: "The installer asks for administrator rights and installs into your OBS folder." },
      { title: "Reopen OBS", body: "Add an OpenStream Camera source and open the OpenStream Camera Control dock." },
    ],
    note: "For the ZIP, extract the archive and run install-openstream-plugin.bat as administrator.",
  },
  linux: {
    label: "Linux",
    side: "OBS",
    need: "Linux x86_64 · native OBS Studio",
    files: [
      { name: "OBS plugin package", desc: "Native Linux tarball", ext: "tar.gz", href: links.linux, primary: true },
      { name: "SHA-256 checksum", desc: "Verify your download", ext: "sha256", href: links.linuxSha },
      { name: "Build from source", desc: "For a different OBS or FFmpeg ABI", ext: "git", href: `${repo}#obs-plugin-linux`, external: true },
    ],
    steps: [
      { title: "Close OBS and extract the tarball", body: "Open a terminal in the extracted directory." },
      { title: "Install for your user", body: "Run the bundled installer from that directory.", cmds: ["bash install-openstream-plugin-linux.sh"] },
      { title: "Reopen OBS", body: "Add an OpenStream Camera source and open the OpenStream Camera Control dock." },
    ],
  },
};

export const golive = [
  { title: "Choose Wi-Fi or USB", body: "Join the same LAN, or connect a USB data cable and enable USB tethering in Android Settings." },
  { title: "Add the source", body: "Add an OpenStream Camera source in OBS for each phone." },
  { title: "Connect in the dock", body: "Open Docks → OpenStream Camera Control. Set Connect over to Auto, USB, or Wi-Fi, then click Connect beside the phone." },
  { title: "Select your quality", body: "Choose a profile in Android Settings. For 4K or HDR, use a compatible phone with USB tethering and select USB in OBS." },
  { title: "Frame and check audio", body: "Adjust the lens, zoom, or Pro controls and verify the phone microphone in the OBS mixer before going live." },
];

export const faq = [
  { q: "Why are 4K or HDR unavailable?", a: "Use verified USB tethering and the current OBS plugin. The phone must support the selected size and frame rate. HLG10 also requires Android 13 or newer, Camera2 ten-bit support, a hardware HEVC Main10 encoder, and an HDR-configured OBS project. The phone preview pauses in USB 4K and HDR modes." },
  { q: "My phone or OBS source doesn’t show up.", a: "Put both devices on the same LAN or enable USB tethering with a data cable. Guest networks, client isolation, and VPN routing can prevent discovery. Check UDP 51615 and make sure the dock’s transport choice matches your connection." },
  { q: "How do I share my screen?", a: "Connect to OBS using a standard SDR profile. In OpenStream, choose Screen as the source and approve Android’s prompt. Capture supports microphone audio or mute. Android app playback audio is unavailable in this mode." },
  { q: "The picture stutters or freezes.", a: "Try Balanced or Data saver, enable adaptive bitrate, or switch to a stronger Wi-Fi connection or USB tethering." },
  { q: "Can I stream over the internet?", a: "Phone-to-OBS runs over your local network or USB tethering. For direct internet streaming, use IRL Live (Beta) and configure your streaming destination in the Android app." },
  { q: "Is there an iPhone app or a macOS plugin?", a: "The phone app is for Android. The OBS plugin is available for Windows and Linux." },
  { q: "What does it cost?", a: "OpenStream is free and open source under the MIT License." },
];
