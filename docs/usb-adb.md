# Stream over USB without tethering (ADB)

If your phone cannot enable **USB tethering** (for example, carrier-locked phones) or Windows RNDIS routing fails, you can stream over a USB data cable using **ADB** instead. This is opt-in; Wi-Fi, hotspot, and USB tethering remain the default.

1080p60, 4K30 SDR, and 10-bit HLG10 HDR all work over USB (ADB) when the phone is physically attached by USB. **Wireless ADB is rejected** so high modes never silently run over Wi-Fi.

## Setup

### 1. Install `adb` on the computer
OpenStream does not bundle `adb`. Install **Android SDK Platform-Tools** from [developer.android.com/tools/releases/platform-tools](https://developer.android.com/tools/releases/platform-tools) (or your Linux package manager, e.g. `sudo apt install adb`).

OpenStream searches for `adb` in this order:
1. **ADB executable path** in the OpenStream source **Properties** (optional)
2. Your system `PATH`
3. Standard Android SDK locations (`ANDROID_SDK_ROOT`, `ANDROID_HOME`, `%LOCALAPPDATA%\Android\Sdk\platform-tools` on Windows, `~/Android/Sdk/platform-tools` and `/usr/bin/adb` on Linux)

### 2. Enable USB debugging on the phone
1. Open **Settings → About phone** and tap **Build number** 7 times to enable **Developer options**.
2. Open **Settings → System → Developer options** (or **Settings → Developer options**) and turn on **USB debugging**.
3. Plug the phone into the computer with a USB data cable.
4. Unlock the phone and tap **Allow** on the **Allow USB debugging?** prompt to trust this computer.

### 3. Select USB (ADB) in OBS
1. Open **OpenStream** on the phone.
2. In OBS Studio, open **Docks → OpenStream Camera Control** and choose **USB (ADB)** under **Connect over**.
3. Click **Connect** beside your phone.

## Multiple USB phones

When several phones are plugged in over USB, each phone appears in the dock with its serial number. Click **Connect** beside the phone you want, or set **USB ADB device serial** in the source **Properties** (matching `adb devices`).

## Security & how it works

- `adb forward` carries TCP only, so OpenStream sends framed MPEG-TS over a loopback-only (`127.0.0.1`) TCP socket (`OSADB1`) and forwards the HTTP control channel (`127.0.0.1:9101`) separately.
- Because other apps on the phone can reach `127.0.0.1`, both the media socket handshake and all loopback control requests authenticate with the active session's `reservationToken`.
- OpenStream removes only the port forwards it created and never runs `adb kill-server`.

## Troubleshooting

| Message | What to do |
| --- | --- |
| `adb not found` | Install Android Platform-Tools, add it to `PATH`, or set **ADB executable path** in source **Properties**. |
| `USB device <serial> is unauthorized` | Unlock the phone and tap **Allow** on the **Allow USB debugging?** dialog. If no prompt appears, revoke USB debugging authorizations in Developer options and replug the cable. |
| `USB device <serial> is offline` | Unplug and replug the USB data cable, or try another USB port/cable. |
| `No USB permission` (Linux) | Add your user to `plugdev` and install `android-sdk-platform-tools-common` (udev rules). |
| `Wireless ADB devices are ignored` | Connect a physical USB data cable. Wireless ADB (`ip:port` or mDNS) is blocked by design. |
| `Multiple USB phones attached` | Pick the phone in the dock, or enter its serial in **USB ADB device serial** in source **Properties**. |
