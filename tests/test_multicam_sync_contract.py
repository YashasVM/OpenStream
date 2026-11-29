"""Contract checks for Feature 2: Cross-Camera Sync Alignment."""

from pathlib import Path
import unittest


ROOT = Path(__file__).resolve().parents[1]
MEDIA_CLOCK = (ROOT / "obs-plugin/src/media-clock.hpp").read_text(encoding="utf-8")
SOURCE = (ROOT / "obs-plugin/src/openstream-source.cpp").read_text(encoding="utf-8")
CONTROL_API = (ROOT / "obs-plugin/src/openstream-control-api.hpp").read_text(encoding="utf-8")
DOCK = (ROOT / "obs-plugin/src/openstream-dock.cpp").read_text(encoding="utf-8")
ANDROID_SERVER = (
    ROOT / "android/app/src/main/java/dev/openstream/app/control/CameraControlServer.kt"
).read_text(encoding="utf-8")
ANDROID_MAIN = (
    ROOT / "android/app/src/main/java/dev/openstream/app/MainActivity.kt"
).read_text(encoding="utf-8")


class MultiCamSyncContractTests(unittest.TestCase):
    def test_media_clock_and_coordinator_contracts(self) -> None:
        for symbol in (
            "class MediaClock",
            "set_target_sync_offset_ns",
            "current_sync_offset_ns",
            "slew_sync_offset",
            "class MultiCamSyncCoordinator",
            "kMaxAutoAlignCeilingMs",
            "update_source",
            "mark_source_inactive",
            "unregister_source",
            "snapshot_for",
        ):
            self.assertIn(symbol, MEDIA_CLOCK)

    def test_obs_source_wires_media_clock_and_sync_coordinator(self) -> None:
        for symbol in (
            "MultiCamSyncCoordinator::shared()",
            "media_clock.set_target_sync_offset_ns",
            "media_clock.map(",
            "media_clock.reanchor(",
            "mark_source_inactive",
            "unregister_source",
            '"syncTelemetry"',
            '"sync_auto_align"',
            '"sync_manual_offset_ms"',
            "openstream_camera_sync_state",
            "openstream_set_multicam_auto_align",
            "openstream_set_camera_sync_manual_offset",
        ):
            self.assertIn(symbol, SOURCE)

        for symbol in (
            "struct OpenStreamSyncState",
            "openstream_camera_sync_state",
            "openstream_set_multicam_auto_align",
            "openstream_get_multicam_auto_align",
            "openstream_set_camera_sync_manual_offset",
        ):
            self.assertIn(symbol, CONTROL_API)

    def test_obs_dock_exposes_multicam_sync_controls_and_readouts(self) -> None:
        for symbol in (
            '"Multi-Cam Sync"',
            '"openstreamAutoAlignSync"',
            '"openstreamSyncManualOffset"',
            '"openstreamSyncLatency"',
            '"openstreamSyncOffset"',
            "openstream_camera_sync_state",
            "openstream_set_multicam_auto_align",
            "openstream_set_camera_sync_manual_offset",
        ):
            self.assertIn(symbol, DOCK)

    def test_android_control_status_reports_sync_telemetry(self) -> None:
        self.assertIn("syncTelemetryProvider", ANDROID_SERVER)
        self.assertIn('"syncTelemetry"', ANDROID_SERVER)
        self.assertIn("buildSyncTelemetryJson", ANDROID_SERVER)
        self.assertIn("syncTelemetryProvider =", ANDROID_MAIN)
        self.assertIn("latestSrtTelemetry", ANDROID_MAIN)


if __name__ == "__main__":
    unittest.main()
