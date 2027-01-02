# Screen Share & Internal App Audio

OpenStream can share your Android screen directly to an OBS Studio source over the same SRT connection used for camera streaming.

## Single-App and Full-Screen Sharing

- **Android 14+ (API 34+):** OpenStream requests screen consent with `MediaProjectionConfig.createConfigForUserChoice()`, so Android's system dialog lets you choose **a single app** or **the entire screen**.
- **Android 10–13 (API 29–33):** Android's standard full-screen consent prompt is used unchanged.
- **Dynamic resize and rotation:** When a shared app changes size, aspect ratio, or orientation, OpenStream handles `onCapturedContentResize` by resizing the existing `VirtualDisplay` (never creating a second one) and fitting the content inside the fixed encoded video resolution with black letterbox/pillarbox bars and no stretching.
- **Backgrounded app visibility:** When a single shared app moves out of view, `onCapturedContentVisibilityChanged(false)` blanks the outgoing video to black and updates the status and notification until the app returns.
- **Consent tokens are single-use:** Consent is never stored. Stopping the share or revoking consent in Android immediately releases the `VirtualDisplay`, GL surface, audio recorders, and `MediaProjection`.

## Internal App Audio & Mixing (Android 10+)

Before Android's consent prompt opens, OpenStream lets you choose the audio mode for the screen share:

- **Microphone** — Captures your selected microphone only. (Default when microphone is enabled and unmuted.)
- **App audio** — Captures internal playback audio from other apps via Android's `AudioPlaybackCapture` API.
- **Mic + App audio** — Mixes microphone and internal app audio onto a single `CLOCK_BOOTTIME` clock using saturating 16-bit PCM addition and matching sample rate/channel count, without blocking when either input is silent.
- **Muted** — Sends silence only; neither microphone nor app audio is captured or sent.

You can switch between all four choices while live from the **Sound** sheet (**Input**) or toggle **Mute** without stopping video. Camera mode and Mic-Only mode are unaffected.

## Privacy & Android Limitations

- **App audio is opt-in:** New screen shares default to Microphone (or Muted if microphone is disabled/muted) so internal app audio is off until you explicitly choose it.
- **Clear live indicators:** Both the in-app status line and the persistent foreground notification show what is currently being captured (and whether a shared app is hidden/paused).
- **Apps can block audio capture:** Android's `AudioPlaybackCapture` only captures `USAGE_MEDIA`, `USAGE_GAME`, and `USAGE_UNKNOWN` streams from apps that allow capture. Many apps (DRM video players, banking apps, voice/call apps, or apps that set `ALLOW_CAPTURE_BY_NONE`) opt out and will be silent.
- **Missing permission or refused capture:** `AudioPlaybackCapture` requires the `RECORD_AUDIO` permission and the active `MediaProjection`. If permission is denied or Android refuses playback capture, OpenStream continues sharing video and displays a clear notice.
