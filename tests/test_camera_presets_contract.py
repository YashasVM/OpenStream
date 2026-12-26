"""Contract between Android status, the OBS dock, and its serial control worker."""
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / "obs-plugin/src"
DOCK = (SRC / "openstream-dock.cpp").read_text(encoding="utf-8")
SOURCE = (SRC / "openstream-source.cpp").read_text(encoding="utf-8")
PRESETS = (SRC / "camera-presets.hpp").read_text(encoding="utf-8")
SERVER = (ROOT / "android/app/src/main/java/dev/openstream/app/control/CameraControlServer.kt").read_text(encoding="utf-8")


def test_preset_fields_and_storage():
    snapshot = PRESETS.split("inline QJsonObject snapshot", 1)[1].split("inline bool valid", 1)[0]
    for field in ("currentLens", "zoom", "exposureCompensation", "exposureStep",
                  "exposureTimeNs", "sensitivityIso", "whiteBalanceMode", "awbLocked",
                  "aeLocked", "focusLocked", "focusDiopters"):
        assert f'"{field}"' in snapshot
        assert f'.put("{field}"' in SERVER
    assert 'obs_module_config_path("camera-presets.json")' in DOCK
    assert "library_.load(" in DOCK and "next.serialize()" in DOCK
    assert "QSaveFile" in DOCK and "file.commit()" in DOCK


def test_match_targets_and_ranges():
    batch = DOCK.split("void captureSettings(", 1)[1].split("Section *buildPresets", 1)[0]
    assert "obs_source_get_uuid(target)) == uuid" in batch
    assert "!status.receiving || status.manual" in batch
    assert "Scope::Match" in batch
    assert "ctx->camera_controls->post" in SOURCE
    assert 'current.value("cameraControls").toObject(), scope' in SOURCE
    match = PRESETS.split("inline QList<QJsonObject> commands", 1)[1].split("Scope::Match", 1)[0]
    for field in ("isoMin", "isoMax", "exposureTimeMinNs", "exposureTimeMaxNs",
                  "exposureMin", "exposureMax", "whiteBalanceModes", "awbLock", "aeLock"):
        assert f'"{field}"' in match
    assert "manualFocus" not in match and "focusLock" not in match
    assert match.count("std::clamp") >= 3


def test_scene_recall_targets_bound_camera():
    assert "OBS_FRONTEND_EVENT_SCENE_CHANGED" in DOCK
    assert "next.scenes[scene][displayed_source_uuid_]" in DOCK
    recall = DOCK.split("void recallScene()", 1)[1].split("void persist(", 1)[0]
    assert "library_.scenes.value(scene)" in recall
    assert "obs_get_source_by_uuid" in recall and "obs_source_release" in recall
    assert "currentSource()" not in recall and "Scope::Full" in recall
