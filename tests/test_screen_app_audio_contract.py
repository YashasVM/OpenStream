"""Contracts for single-app screen share and Android 10+ AudioPlaybackCapture mixing."""
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
ANDROID_JAVA = ROOT / "android/app/src/main/java/dev/openstream/app"


def read(rel: str) -> str:
    return (ROOT / rel).read_text(encoding="utf-8")


def test_playback_capture_uses_allowed_usages_and_non_blocking_reads():
    src = read("android/app/src/main/java/dev/openstream/app/audio/AppPlaybackAudioCapture.kt")
    assert "AudioPlaybackCaptureConfiguration.Builder(mediaProjection)" in src
    assert "AudioAttributes.USAGE_MEDIA" in src
    assert "AudioAttributes.USAGE_GAME" in src
    assert "AudioAttributes.USAGE_UNKNOWN" in src
    assert "setAudioPlaybackCaptureConfig(captureConfig)" in src
    assert "AudioRecord.READ_NON_BLOCKING" in src
    assert "AudioPcmMixer.convertChannelsPcm16(" in src
    assert "recorder?.release()" in src


def test_screen_audio_pipeline_uses_single_clock_saturating_mixer_and_live_mode_switching():
    pipeline = read("android/app/src/main/java/dev/openstream/app/audio/ScreenAudioPipeline.kt")
    mixer = read("android/app/src/main/java/dev/openstream/app/audio/AudioPcmMixer.kt")

    assert "AudioTimestampTracker(sampleRate)" in pipeline
    assert "SingleClockPacer(sampleRate, AAC_LC_FRAME_SAMPLES)" in pipeline
    assert "AudioPcmMixer.mixPcm16Saturating(" in pipeline
    assert "drainNonBlocking(" in pipeline
    assert "fun setMode(nextMode: ScreenAudioMode)" in pipeline
    assert "appCapture?.clearBuffer()" in pipeline
    assert "stopActiveInputsLocked()" in pipeline

    # Saturating clamp to signed 16-bit range and silence on mute.
    assert "Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()" in mixer
    assert "if (muted)" in mixer
    assert "output.fill(0, 0, safeOut)" in mixer


def test_screen_audio_policy_defaults_app_audio_off_and_handles_denial_and_mute():
    mode_src = read("android/app/src/main/java/dev/openstream/app/audio/ScreenAudioMode.kt")
    session_src = read("android/app/src/main/java/dev/openstream/app/screen/ScreenShareSession.kt")
    main_src = read("android/app/src/main/java/dev/openstream/app/MainActivity.kt")

    for variant in ("MICROPHONE(", "APP_AUDIO(", "BOTH(", "MUTED("):
        assert variant in mode_src
    assert "defaultModeForNewShare(" in mode_src
    assert "NOTICE_PERMISSION_DENIED" in mode_src
    assert "NOTICE_APP_AUDIO_FALLBACK_MIC" in mode_src
    assert "NOTICE_APP_AUDIO_UNAVAILABLE" in mode_src

    assert "fun setModeLive(nextMode: ScreenAudioMode)" in session_src
    assert "fun setMuted(muteOn: Boolean)" in session_src
    assert "fun releaseAudio()" in session_src
    assert "if (screenCaptureActive) chooseScreenAudio() else chooseMicrophone()" in main_src
    assert "screenShareSession.setMuted(on)" in main_src


def test_screen_share_gl_bridge_handles_resize_and_background_blanking():
    surface = read("android/app/src/main/java/dev/openstream/app/screen/ScreenCaptureSurface.kt")
    geom = read("android/app/src/main/java/dev/openstream/app/screen/ScreenCaptureGeometry.kt")

    assert "setDefaultBufferSize(fit.virtualWidth, fit.virtualHeight)" in surface
    assert "fun resizeInput(fit: ScreenCaptureFit)" in surface
    assert "fun setContentVisible(visible: Boolean)" in surface
    assert "drawBlackFrameOnGlThread()" in surface
    assert "drawLatchedFrameOnGlThread()" in surface
    assert "ScreenFrameVisibilityState" in surface
    assert "ScreenRenderAction.REDRAW_LATCHED" in surface
    assert "fun beginRelease()" in surface
    assert "fun awaitRelease(remainingMs: Long)" in surface
    assert "EGLExt.eglPresentationTimeANDROID(" in surface
    assert "SystemClock.elapsedRealtimeNanos()" in surface
    assert "GLES20.glViewport(fit.viewportX, fit.viewportY, fit.viewportWidth, fit.viewportHeight)" in surface
    assert "fun fit(" in geom
    assert "class ScreenFrameVisibilityState" in geom


def test_camera_and_mic_only_audio_encoder_remains_isolated():
    # Camera audio and Mic-Only mode continue using MediaCodecAudioEncoder untouched.
    audio_encoder = read("android/app/src/main/java/dev/openstream/app/encoder/MediaCodecAudioEncoder.kt")
    assert "AudioPlaybackCapture" not in audio_encoder
    assert "MediaProjection" not in audio_encoder


def test_readme_and_screen_share_docs_document_single_app_and_audio_blocking():
    readme = read("README.md")
    doc = read("docs/screen-share.md")

    assert "docs/screen-share.md" in readme
    assert "single-app" in readme.lower()
    assert "app audio" in readme.lower()

    assert "Android 14" in doc
    assert "AudioPlaybackCapture" in doc
    assert "block" in doc.lower()
    assert "Microphone" in doc
    assert "App audio" in doc
    assert "Muted" in doc
