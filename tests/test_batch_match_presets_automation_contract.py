"""Contract tests for batch WB & exposure matching, scene presets, and extended obs-websocket."""
from pathlib import Path
import re

ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / "obs-plugin/src"
OVERVIEW = (SRC / "camera-overview.cpp").read_text(encoding="utf-8")
DOCK = (SRC / "openstream-dock.cpp").read_text(encoding="utf-8")
MATCH = (SRC / "camera-match.hpp").read_text(encoding="utf-8")
PRESETS = (SRC / "camera-presets.hpp").read_text(encoding="utf-8")
SCENE_PRESETS = (SRC / "scene-presets.hpp").read_text(encoding="utf-8")
SCHEMA = (SRC / "automation.hpp").read_text(encoding="utf-8")
API = (SRC / "obs-automation.cpp").read_text(encoding="utf-8")
DOCS = (ROOT / "docs/obs-automation.md").read_text(encoding="utf-8")
README = (ROOT / "README.md").read_text(encoding="utf-8")


def test_overview_reuses_dock_match_path_and_explains_limits():
    assert '"Match WB & Exposure"' in OVERVIEW
    assert "openstreamMatchReference" in OVERVIEW
    assert "openstreamMatchIdentify" in OVERVIEW
    assert "openstreamMatchAll" in OVERVIEW
    assert "openstreamMatchSummary" in OVERVIEW
    assert '"/identify"' in OVERVIEW
    # Overview delegates through the dock's shared captureSettings match handler rather than duplicating matching.
    assert "overview_->setMatchHandler([this](const QString &uuid) { captureSettings({}, true, uuid); });" in DOCK
    assert "openstream_apply_preset" not in OVERVIEW
    assert "openstream_capture_preset" not in OVERVIEW
    assert "does not calibrate colour" in MATCH
    assert "kNoColorCalibrationNotice" in OVERVIEW
    assert "kNoColorCalibrationNotice" in DOCK
    assert "does not calibrate colour" in DOCS.lower() or "does not calibrate color" in DOCS.lower()


def test_matching_respects_fps_clamping_skips_and_auto_reference():
    assert "max_exposure_time_for_fps" in PRESETS
    assert "nearest_white_balance_mode" in PRESETS
    assert "CameraOutcome::Skipped" in PRESETS
    assert "CameraOutcome::Clamped" in PRESETS
    assert "reference_mode_summary" in MATCH
    assert "format_batch_summary" in MATCH
    assert "openstream_apply_preset_detailed" in DOCK


def test_scene_preset_recall_handles_offline_renames_deletes_and_manual_edits():
    assert "OBS_FRONTEND_EVENT_SCENE_LIST_CHANGED" in DOCK
    assert "OBS_FRONTEND_EVENT_SCENE_COLLECTION_CHANGING" in DOCK
    assert "OBS_FRONTEND_EVENT_SCENE_COLLECTION_CLEANUP" in DOCK
    assert "OBS_FRONTEND_EVENT_SCENE_COLLECTION_CHANGED" in DOCK
    assert "suspend_reconcile()" in DOCK
    assert "resume_reconcile()" in DOCK
    assert "begin_exit()" in DOCK
    assert "reconcileScenes()" in DOCK
    assert "flushPendingSceneRecalls()" in DOCK
    assert "consume_pending_online" in DOCK
    assert "record_manual_change" in DOCK
    assert "record_manual_change" in API
    assert "sceneUuids" in PRESETS
    assert "reconcile_scenes" in SCENE_PRESETS
    assert "deleted_scenes_cache_" in SCENE_PRESETS
    assert "same_collection" in SCENE_PRESETS
    assert "valid_scene_name" in SCHEMA
    assert 'args.value("scene").toString().trimmed()' not in DOCK
    assert 'args.value("scene").toString().trimmed()' not in API


def test_extended_vendor_requests_validation_threading_and_privacy():
    expected_new = {
        "ListPresets", "ApplyPreset", "SavePreset", "DeletePreset",
        "LinkScenePreset", "UnlinkScenePreset", "MatchCameras",
        "SetExposure", "SetWhiteBalance", "SetOrientation",
        "ConnectCamera", "DisconnectCamera",
    }
    registered = set(re.findall(r'\{"(\w+)", Action::\w+\}', SCHEMA))
    assert expected_new.issubset(registered)
    for name in expected_new:
        assert f"`{name}`" in DOCS

    # Strict validation: unknown keys, finite numbers, exact types.
    assert "has_only_keys" in SCHEMA
    assert "std::isfinite" in SCHEMA
    assert "strict_int64" in SCHEMA

    # Connect/Disconnect reuses the same dock/source path on the UI thread (non-blocking).
    conn_helper = API.split("bool queueConnectionChange(", 1)[1].split("\n}", 1)[0]
    assert "Qt::QueuedConnection" in conn_helper
    assert "openstream_start_camera_source" in conn_helper
    assert "openstream_stop_camera_source" in conn_helper
    assert "gate.isOpen()" in conn_helper

    # No blocking queued connections or secret/pairing data exposed by obs-automation.cpp.
    assert "BlockingQueuedConnection" not in API
    for secret_key in ("reservationToken", "reservation_token", "pairingUrl", "pairing_hint", "srt_url"):
        assert secret_key not in API

    # Read access exposes exposure, white balance, and orientation in GetStatus, with object arrays for obs_data.
    for field in ("exposureCompensation", "exposureTimeMinNs", "exposureTimeMaxNs",
                  "isoMin", "isoMax", "manualExposure", "whiteBalanceMode",
                  "whiteBalanceModes", "awbLock", "awbLocked",
                  "frameTransformSupported", "orientationLock", "mirror"):
        assert f'"{field}"' in API

    # README reflects shipped batch matching and obs-websocket control.
    assert "Match WB & Exposure" in README
    assert "obs-websocket" in README
