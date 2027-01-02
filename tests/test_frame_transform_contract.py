from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
APP = ROOT / "android/app/src/main/java/dev/openstream/app"


def test_authenticated_frame_commands_and_state_match_obs():
    server = (APP / "control/CameraControlServer.kt").read_text(encoding="utf-8")
    dock = (ROOT / "obs-plugin/src/openstream-dock.cpp").read_text(encoding="utf-8")
    handler = server.split("private fun handleCamera(", 1)[1].split("private fun handleMicOnly", 1)[0]
    assert 'method == "POST" && path == "/camera" -> handleCamera' in server
    for field in ("orientationLock", "mirror"):
        assert handler.index("!isAuthorizedController") < handler.index(f'"{field}" ->')
        assert f'"command", "{field}"' in dock
        assert f'state.value("{field}")' in dock
        assert f'.put("{field}", frame.' in server
    assert 'strictBoolean(json, "mirror")' in handler
    assert "parseOrientationLock(json)" in handler
    assert 'put("cameraControls", cameraControlsJson(camera))' in handler


def test_same_geometry_drives_preview_focus_and_encoded_frames():
    activity = (APP / "MainActivity.kt").read_text(encoding="utf-8")
    camera = (APP / "camera/Camera2Controller.kt").read_text(encoding="utf-8")
    scaler = (APP / "encoder/DynamicScaleSurface.kt").read_text(encoding="utf-8")
    assert "camera.frameTransform = transform" in activity
    assert "corners(transform)" in activity
    assert "frameTransform = { camera.frameTransform }" in activity
    assert "frameTransform.sensorPoint(x, y)" in camera
    assert "transform.sensorPoint(" in scaler
    assert "updateGeometry(frameTransform())" in scaler


def test_texture_resize_and_session_creation_restore_selected_camera_buffer():
    activity = (APP / "MainActivity.kt").read_text(encoding="utf-8")
    controller = (APP / "camera/Camera2Controller.kt").read_text(encoding="utf-8")
    resize = activity.split("override fun onSurfaceTextureSizeChanged", 1)[1].split("override fun", 1)[0]
    assert "restorePreviewBuffer(texture)" in resize
    restore = activity.split("private fun restorePreviewBuffer(", 1)[1].split("private fun", 1)[0]
    assert "val size = previewBufferSize ?: return" in restore
    assert "texture.setDefaultBufferSize(size.width, size.height)" in restore
    assert "preparePreviewBuffer = { previewTexture?.let(::restorePreviewBuffer) }" in activity
    session = controller.split("private fun createSession()", 1)[1].split("private fun", 1)[0]
    restore_at = session.index("if (!exclusiveStreamingOutput) preparePreviewBuffer()")
    assert restore_at < session.index("device.createCaptureSessionByOutputConfigurations(")
    assert restore_at < session.index("device.createCaptureSession(")


def test_screen_capture_gates_both_obs_state_and_camera_commands():
    activity = (APP / "MainActivity.kt").read_text(encoding="utf-8")
    controller = (APP / "camera/Camera2Controller.kt").read_text(encoding="utf-8")
    server = (APP / "control/CameraControlServer.kt").read_text(encoding="utf-8")
    assert "isScreenCaptureActive = { screenCaptureActive }" in activity
    assert "get() = frameTransformsSupported(cameraTransformsAvailable, isScreenCaptureActive())" in controller
    assert 'put("frameTransformSupported", camera.supportsFrameTransform)' in server
    setter = controller.split("fun setFrameSettings(", 1)[1].split("return@synchronized false", 1)[0]
    assert "if (!supportsFrameTransform)" in setter


def test_native_portrait_output_pipeline_and_obs_resize_contract():
    activity = (APP / "MainActivity.kt").read_text(encoding="utf-8")
    policy = (APP / "encoder/PortraitOutputPolicy.kt").read_text(encoding="utf-8")
    encoder = (APP / "encoder/MediaCodecVideoEncoder.kt").read_text(encoding="utf-8")
    camera = (APP / "camera/Camera2Controller.kt").read_text(encoding="utf-8")
    server = (APP / "control/CameraControlServer.kt").read_text(encoding="utf-8")
    abr = (APP / "stream/AdaptiveBitrateController.kt").read_text(encoding="utf-8")
    discovery = (ROOT / "obs-plugin/src/source-discovery.inc").read_text(encoding="utf-8")
    media = (ROOT / "obs-plugin/src/source-media.inc").read_text(encoding="utf-8")
    readme = (ROOT / "README.md").read_text(encoding="utf-8")

    # Android size selection, capability check, live reconfiguration, ROI, and portrait ABR.
    assert "fun resolvePortraitOutput(" in policy
    assert "fun portraitAwareResolutionCandidates(" in policy
    assert "fun supportsSizeAndRate(" in encoder
    assert "resolvePortraitOutput(" in activity
    assert "syncLiveOrientationOutput()" in activity
    assert "portraitAwareResolutionCandidates(" in activity
    assert "HeroRoiMapper.mapToEncodedFrame(" in camera
    assert '.put("nativePortrait", camera.nativePortraitOutput)' in server
    assert '.put("portraitFallbackReason",' in server
    assert "ResolutionTier(1080, 1920," in abr and "ResolutionTier(720, 1280," in abr

    # OBS advertises nativePortrait, validates portrait sessions, and flushes on SPS size change.
    assert r'\"nativePortrait\":true' in discovery
    assert "openstream::is_valid_session_dimensions(" in discovery
    assert "openstream::is_high_mode_session(" in media
    assert "openstream::decoded_dimensions_match_high_mode(" in media
    assert "pkt_scan.dimensions_changed" in media
    assert "avcodec_flush_buffers(video_decoder_ctx)" in media

    # Documentation reflects true portrait output and ISO segment splitting.
    assert "1080×1920" in readme or "1080x1920" in readme
    assert "new file segment" in readme or "new segment" in readme
