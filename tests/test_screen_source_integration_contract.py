"""Screen source lifecycle guards; device consent still requires an instrumentation run."""
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SOURCE = (ROOT / 'android/app/src/main/java/dev/openstream/app/MainActivity.kt').read_text(encoding='utf-8')
DIALOGS = (ROOT / 'android/app/src/main/java/dev/openstream/app/screen/ScreenShareDialogs.kt').read_text(encoding='utf-8')
AUDIO_MODE = (ROOT / 'android/app/src/main/java/dev/openstream/app/audio/ScreenAudioMode.kt').read_text(encoding='utf-8')


def body(name, next_name):
    return SOURCE.split(name, 1)[1].split(next_name, 1)[0]


def test_background_capture_preserves_pipeline_and_surface_destruction_does_not_disconnect():
    stopped = body('override fun onStop()', 'override fun onDestroy()')
    assert stopped.index('if (obsPort.isOpen && (screenCaptureActive || screenConsentPending))') < stopped.index('camera.stop()')
    destroyed = body('override fun onSurfaceTextureDestroyed', 'setupButtons()')
    assert destroyed.index('if (!screenCaptureActive && !screenConsentPending && !micOnlyMode && !hiddenLive) {') < destroyed.index('camera.stop()')


def test_projection_releases_before_codec_and_cannot_reconnect_into_hidden_camera():
    teardown = body('private fun stopActiveEncoding', 'private fun selectForSource')
    assert teardown.index('stopScreenCapture()') < teardown.index('encoder.stop()')
    projection = body('private fun stopScreenCapture()', 'private fun updateAdaptiveBitrate()')
    assert 'val nextMicMuted = screenShareSession.postShareMicMuted()' in projection
    assert projection.index('micMuted = nextMicMuted') < projection.index('screenCapture.stop()')
    assert projection.index('audioEncoder.muted = nextMicMuted') < projection.index('screenCapture.stop()')
    assert 'screenShareSession.reset()' in projection
    assert 'phoneServerRunning = false' in projection
    assert 'listenerGeneration += 1' in projection
    assert 'camera.start' not in projection


def test_consent_is_explicit_and_app_audio_disclosure_is_visible():
    assert 'startActivityForResult(screenCapture.consentIntent(), 402)' in SOURCE
    assert 'ScreenShareDialogs.showStartDialog(' in SOURCE
    assert 'ScreenAudioPolicy.APPS_CAN_BLOCK_NOTE' in DIALOGS
    assert 'some apps block capture' in AUDIO_MODE
    assert 'App audio stays off unless you choose it' in DIALOGS
    assert 'requestCode == 402' in SOURCE
    assert 'resultCode == RESULT_OK && data != null && activeTargetName != null' in SOURCE


def test_screen_capture_recreates_encoder_surface_with_repeat_keepalive():
    consent = body('if (requestCode == 402)', 'override fun onNewIntent(')
    assert consent.index('camera.stop()') < consent.index('encoder.stop()')
    assert consent.index('audioEncoder.stop()') < consent.index('screenCapture.start(')
    assert consent.index('encoder.stop()') < consent.index('encoder.start(repeatPreviousFrameAfterUs = SCREEN_FRAME_REPEAT_US)')
    assert consent.index('encoder.inputSurface()') < consent.index('screenCapture.start(')
    assert 'onProjectionReady =' in consent
    assert 'onSignalAudioStop =' in consent
    assert 'onFinishAudioStop =' in consent
    assert 'onContentVisibilityChanged =' in consent
    encoder_src = (ROOT / 'android/app/src/main/java/dev/openstream/app/encoder/MediaCodecVideoEncoder.kt').read_text(encoding='utf-8')
    assert 'MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER' in encoder_src
