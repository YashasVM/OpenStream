# Tested devices

Only results from real hardware are listed here. A phone that is missing has not been tested. It may still work.

| Phone | Mode | Connection | Result |
| --- | --- | --- | --- |
| Galaxy S24 Ultra | 4K30 SDR | USB | Received in OBS at 3840×2160 |
| Galaxy S24 Ultra | 4K30 HLG10 HDR | USB | Received in OBS as 10-bit HLG |

The app needs Android 10 or newer. 4K and HDR also need USB tethering and a phone whose camera and hardware encoder support the mode. HDR needs Android 13 or newer. Unsupported modes are greyed out in **Settings**, with the reason.

Native portrait output (when orientation is locked to 90° or 270°) checks hardware encoder `VideoCapabilities` for the swapped dimensions, frame rate, and bitrate. If a phone's encoder rejects portrait 4K or 60 fps, OpenStream falls back to letterboxed landscape output with a notice rather than failing to start. True portrait output has not yet been verified on physical hardware in the table above.

## Add a phone

Open a pull request or an [issue](https://github.com/YashasVM/OpenStream/issues) with:

- the phone model, Android version and app version
- the mode and the connection: Wi-Fi, hotspot or USB
- the OBS version and operating system
- how long you streamed, and anything that went wrong
