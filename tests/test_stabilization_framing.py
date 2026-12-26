from pathlib import Path
from xml.etree import ElementTree

ROOT = Path(__file__).resolve().parents[1]
MAIN = ROOT / "android/app/src/main"
APP = MAIN / "java/dev/openstream/app"
ID = "{http://schemas.android.com/apk/res/android}id"


def test_authenticated_stabilization_round_trip():
    server = (APP / "control/CameraControlServer.kt").read_text(encoding="utf8")
    handle = server.split("private fun handleCamera(")[1].split("private fun ")[0]
    assert handle.index("isAuthorizedController") < handle.index('"stabilization" -> camera.setStabilization')
    dock = (ROOT / "obs-plugin/src/openstream-dock.cpp").read_text(encoding="utf8")
    codec = (ROOT / "obs-plugin/src/control-json.hpp").read_text(encoding="utf8")
    for key in ('"stabilizationModes"', '"stabilizationMode"'):
        assert key in server and key in dock + codec
    assert 'sendPro({{"command", "stabilization"}, {"mode",' in dock
    assert "&QComboBox::activated" in dock
    controller = (APP / "camera/Camera2Controller.kt").read_text(encoding="utf8")
    assert "mode !in proCapabilities.stabilizationModes" in controller
    assert controller.count("applyQualityControls(this)") >= 2


def test_guides_are_preview_siblings_with_independent_preferences():
    layout = ElementTree.parse(MAIN / "res/layout/activity_main.xml")
    preview = next(v for v in layout.iter() if v.get(ID) == "@+id/previewContainer")
    children = [v.get(ID) for v in preview]
    assert children.index("@+id/cameraPreview") < children.index("@+id/framingGrid")
    activity = (APP / "MainActivity.kt").read_text(encoding="utf8")
    settings = (APP / "SettingsActivity.kt").read_text(encoding="utf8")
    for key in ("KEY_FRAMING_GRID", "KEY_SAFE_ZONE", "KEY_CROSSHAIR"):
        assert key in activity
        setter = "putString" if key == "KEY_SAFE_ZONE" else "putBoolean"
        assert f"{setter}({key}," in settings
    assert "!displayOff && !screenCaptureActive" in activity
    assert "updateFramingVisibility()" in activity.split("private fun toggleDisplayOff()")[1]
    assert "framingGrid" not in (APP / "camera/Camera2Controller.kt").read_text(encoding="utf8")
