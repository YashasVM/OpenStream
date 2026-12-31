"""Screen source lifecycle guards; device consent still requires an instrumentation run."""
from pathlib import Path

SOURCE = (Path(__file__).resolve().parents[1] / 'android/app/src/main/java/dev/openstream/app/MainActivity.kt').read_text()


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
    assert 'phoneServerRunning = false' in projection
    assert 'listenerGeneration += 1' in projection
    assert 'camera.start' not in projection


def test_consent_is_explicit_and_audio_limit_is_visible():
    assert 'startActivityForResult(screenCapture.consentIntent(), 402)' in SOURCE
    assert "playback audio is not captured" in SOURCE
    assert 'requestCode == 402' in SOURCE
    assert 'resultCode == RESULT_OK && data != null && activeTargetName != null' in SOURCE


def test_screen_capture_recreates_encoder_surface_with_repeat_keepalive():
    consent = body('if (requestCode == 402)', 'if (requestCode == SETTINGS_REQUEST_CODE')
    assert consent.index('camera.stop()') < consent.index('encoder.stop()')
    assert consent.index('encoder.stop()') < consent.index('encoder.start(repeatPreviousFrameAfterUs = SCREEN_FRAME_REPEAT_US)')
    assert consent.index('encoder.inputSurface()') < consent.index('screenCapture.start(')
    encoder_src = (Path(__file__).resolve().parents[1] /
                   'android/app/src/main/java/dev/openstream/app/encoder/MediaCodecVideoEncoder.kt').read_text()
    assert 'MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER' in encoder_src
