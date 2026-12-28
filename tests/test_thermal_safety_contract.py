from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
APP = ROOT / "android/app/src/main/java/dev/openstream/app"
OBS = ROOT / "obs-plugin/src"


def test_safety_fields_protected_and_shared_with_obs():
    server = (APP / "control/CameraControlServer.kt").read_text(encoding="utf8")
    route = server.split('path == "/status" ->', 1)[1].split('method == "POST"', 1)[0]
    assert "if (isAuthorizedController(controllerAddress)) 200 to handleStatus()" in route
    assert "401 to unauthorizedControlResponse()" in route
    parser = (OBS / "control-json.hpp").read_text(encoding="utf8")
    for field in ("thermalTier", "batteryTemperatureC", "batteryPercent", "charging",
                  "autoDimmed", "bitrateCapBps", "capRejected", "safetyEnabled", "safetyWarning"):
        assert f'.put("{field}",' in server
        assert f'"{field}"' in parser
    assert '.put("thermalStatus",' in server
    assert '.put("thermalHeadroom",' in server


def test_automation_defaults_on_and_clamps_encoder_restarts():
    main = (APP / "MainActivity.kt").read_text(encoding="utf8")
    settings = (APP / "SettingsActivity.kt").read_text(encoding="utf8")
    encoder = (APP / "encoder/MediaCodecVideoEncoder.kt").read_text(encoding="utf8")
    assert "getBoolean(SettingsActivity.KEY_SAFETY, true)" in main
    assert "getBoolean(KEY_SAFETY, true)" in settings
    assert "putBoolean(KEY_SAFETY, safetySwitch.isChecked)" in settings
    assert "safetyRate.request(bitsPerSecond, ::applyRate)" in encoder
    assert "startWithDimensions(newWidth, newHeight, activeBitrate," in encoder
    assert "startWithDimensions(width, height, activeBitrate," in encoder
