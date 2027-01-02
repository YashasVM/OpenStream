from pathlib import Path
import re

SRC = Path("obs-plugin/src")
API = (SRC / "obs-automation.cpp").read_text(encoding="utf8")
DOCK = (SRC / "openstream-dock.cpp").read_text(encoding="utf8")
SCHEMA = (SRC / "automation.hpp").read_text(encoding="utf8")


def test_vendor_shutdown_guards_dispatch_and_drains_before_cleanup():
    callback = API.split("void vendorRequest(", 1)[1].split("\n}", 1)[0]
    assert (callback.index("RequestGuard guard(gate)") < callback.index("if (!guard)")
            < callback.index('obs_data_set_bool(output, "ok", false)')
            < callback.index("return;") < callback.index("static_cast<const Request *>")
            < callback.index("dispatch(") < callback.index("obs_data_release(response)"))
    shutdown = API.split("void openstream_unregister_automation() {", 1)[1]
    assert (shutdown.index("gate.beginShutdown()") < shutdown.index("vendorRequests(false)")
            < shutdown.index("gate.drain()") < shutdown.index("vendor = nullptr")
            < shutdown.index("handler = nullptr") < shutdown.index("obs_hotkey_unregister")
            < shutdown.index("gate.finishShutdown()"))
    teardown = DOCK.split("void openstream_unregister_dock() {", 1)[1]
    assert teardown.index("openstream_unregister_automation()") < teardown.index("g_dock = nullptr")


def test_frontend_bindings_and_dock_actions():
    bindings = dict(re.findall(r'"OpenStream\.(\w+)", "[^"]+", Action::(\w+)', API))
    expected = {"NextLens", "Flip", "ZoomIn", "ZoomOut", "ToggleTorch",
                "ToggleLock", "Identify", "ToggleIso"}
    assert bindings == {action: action for action in expected}
    assert "if (pressed) queueDockAction" in API
    assert "Qt::QueuedConnection" in API
    assert 'config_get_string(profile, "Hotkeys", key.name)' in API
    assert "OBS_FRONTEND_EVENT_PROFILE_CHANGED" in API
    assert "obs_hotkey_load(key.id, bindings)" in API
    assert "obs_hotkey_unregister(key.id)" in API
    action = DOCK.split("void runAction(", 1)[1].split("~OpenStreamDock", 1)[0]
    for call in ("currentSource()", "anySourceIsoRecording()", "startSelectedIsoRecordings(false)",
                 "stopAllIsoRecordings(false)", "openstream_camera_action(source, action)"):
        assert call in action


def test_optional_vendor_registration_and_documented_schema():
    assert "void obs_module_post_load(" in API
    assert '"obs_websocket_api_get_ph"' in API and "if (!handler) return;" in API
    assert '"vendor_request_register"' in API and '"vendor_request_unregister"' in API
    assert '#include <obs-websocket' not in API
    assert 'calldata_set_string(&cd, "name", "openstream")' in API
    assert "obs_get_source_by_uuid" in API and "obs_source_release(source)" in API
    docs = Path("docs/obs-automation.md").read_text(encoding="utf8")
    requests = re.findall(r'\{"(\w+)", Action::\w+\}', SCHEMA)
    assert len(set(requests)) == 21
    for name in requests:
        assert f"`{name}`" in docs
