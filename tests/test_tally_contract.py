from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
ANDROID = ROOT / "android/app/src/main"
APP = ANDROID / "java/dev/openstream/app"
OBS = ROOT / "obs-plugin/src"


def test_tally_frontend_and_control_contract():
    dock = (OBS / "openstream-dock.cpp").read_text(encoding="utf-8")
    source = (OBS / "openstream-source.cpp").read_text(encoding="utf-8")
    server = (APP / "control/CameraControlServer.kt").read_text(encoding="utf-8")
    for event in ("SCENE_CHANGED", "PREVIEW_SCENE_CHANGED", "STUDIO_MODE_ENABLED", "STUDIO_MODE_DISABLED"):
        assert f"OBS_FRONTEND_EVENT_{event}" in dock
    assert "obs_frontend_preview_program_mode_active()" in dock
    assert "obs_source_enum_active_tree" in dock
    assert 'send_control_command(host, port, "/tally", body)' in source
    assert "tally_body(state, phone.reservation_token)" in source
    release = source.split("void queue_release_phone(")[-1]
    assert release.index("tally_body(Tally::Off") < release.index('"/release"')
    assert 'method == "POST" && path == "/tally" -> handleTally' in server
    assert '"/tally"' in server.split('method == "POST" && path == "/tally"')[0]


def test_tally_above_dim_overlay_and_enabled_by_default():
    layout = (ANDROID / "res/layout/activity_main.xml").read_text(encoding="utf-8")
    activity = (APP / "MainActivity.kt").read_text(encoding="utf-8")
    settings = (APP / "SettingsActivity.kt").read_text(encoding="utf-8")
    assert layout.index("@+id/screenOffOverlay") < layout.index("@+id/tallyBorder")
    assert "tallyBorder.alpha = if (displayOff)" in activity
    assert "getBoolean(SettingsActivity.KEY_TALLY, true)" in activity
    assert "getBoolean(KEY_TALLY, true)" in settings
    assert "putBoolean(KEY_TALLY, tallySwitch.isChecked)" in settings
