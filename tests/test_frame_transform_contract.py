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
