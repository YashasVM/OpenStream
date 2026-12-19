# OpenStream Studio audio and chat

Run `./gradlew :lib:testDebugUnitTest :lib:assembleDebug` from this directory with JDK 17 and Android SDK 35. On Windows PowerShell use `./gradlew.bat`.

## Studio integration

Add the library directory to the Studio Gradle settings and use an implementation project dependency. The host build provides the Android library and Kotlin Android plugins and resolves OkHttp from Maven Central.

```kotlin
// openstream-studio/settings.gradle.kts
include(":audio-chat")
project(":audio-chat").projectDir = file("audio-chat/lib")

// Studio app build.gradle.kts
dependencies { implementation(project(":audio-chat")) }
```

- Request the runtime microphone permission before starting `StudioAudioEncoder`. Share its processor with `AudioMixerPanelView`. The encoder uses a monotonic clock and a PCM frame counter for AAC timestamps through mute. The format callback supplies AAC codec configuration. Consume or copy access units before the callback returns. Close the encoder when capture ends.
- Create a `ChatBurnInRenderer` and give it to `StudioLiveChat`, then supply that controller to `ChatSetupPanelView`. The host may observe connection status through the controller constructor. Marshal status to the UI thread if needed. The YouTube key is session-only. For OAuth, pass a bearer token to the controller directly.
- On the GL thread, read `renderer.snapshot()` once per frame. When the version changes, upload its immutable bitmap using `GLUtils.texImage2D` or `texSubImage2D` for an unchanged texture size. Draw the texture as a source in the outgoing composition, using premultiplied-alpha blending (`GL_ONE`, `GL_ONE_MINUS_SRC_ALPHA`). A null bitmap hides the source. Reset the cached version after GL context recreation so the current overlay gets uploaded again.
- Close the chat controller before the renderer. The default style redraws on visible feed or style changes. Setting `fadeAfterMillis` enables timed updates only while messages are fading.

`AudioRecord.setPreferredDevice` requests a route. The Android audio stack determines the effective route, including USB and Bluetooth device support.

