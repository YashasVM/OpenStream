"""Contract tests for Multi-Cam Wi-Fi Bandwidth Budget across OBS and Android."""

from pathlib import Path
import unittest


ROOT = Path(__file__).resolve().parents[1]
BUDGET_HPP = (ROOT / "obs-plugin/src/wifi-bandwidth-budget.hpp").read_text(encoding="utf-8")
CONTROL_API = (ROOT / "obs-plugin/src/openstream-control-api.hpp").read_text(encoding="utf-8")
SOURCE = (ROOT / "obs-plugin/src/openstream-source.cpp").read_text(encoding="utf-8")
DOCK = (ROOT / "obs-plugin/src/openstream-dock.cpp").read_text(encoding="utf-8")
ANDROID_CONTROL = (
    ROOT / "android/app/src/main/java/dev/openstream/app/control/CameraControlServer.kt"
).read_text(encoding="utf-8")
ANDROID_ABR = (
    ROOT / "android/app/src/main/java/dev/openstream/app/stream/AdaptiveBitrateController.kt"
).read_text(encoding="utf-8")
ANDROID_MAIN = (
    ROOT / "android/app/src/main/java/dev/openstream/app/MainActivity.kt"
).read_text(encoding="utf-8")


class WifiBandwidthBudgetContractTests(unittest.TestCase):
    def test_obs_coordinator_and_bridge_wire_usb_exemption_and_dock_controls(self) -> None:
        for symbol in (
            "openstream_wifi_budget_enabled",
            "openstream_set_wifi_budget_enabled",
            "openstream_wifi_budget_total_mbps",
            "openstream_set_wifi_budget_total_mbps",
            "openstream_wifi_budget_summary_json",
        ):
            self.assertIn(symbol, CONTROL_API)
            self.assertIn(symbol, SOURCE)
            self.assertIn(symbol, DOCK)

        # USB-verified exemption and 2/3/4+ defaults live in the coordinator.
        self.assertIn("kDefaultTwoCamTotalMbps = 24", BUDGET_HPP)
        self.assertIn("kDefaultThreeCamTotalMbps = 30", BUDGET_HPP)
        self.assertIn("kDefaultFourPlusCamTotalMbps = 32", BUDGET_HPP)
        self.assertIn('alloc.exempt_reason = "USB"', BUDGET_HPP)
        self.assertIn('alloc.exempt_reason = "Fixed bitrate"', BUDGET_HPP)

        # OBS posts live bitrate cap updates asynchronously via /bitrate and reads streamHealth.
        self.assertIn('queue_control_command(found->second.get(), "/bitrate", body)', SOURCE)
        self.assertIn('control_json_value(response, "streamHealth")', SOURCE)
        self.assertIn("reconcile_wifi_bandwidth_budget()", SOURCE)

        # Dock exposes toggle, total Mbps cap, and live per-camera allocation without UI networking.
        for widget_id in (
            '"openstreamWifiBudgetGroup"',
            '"openstreamWifiBudgetEnabled"',
            '"openstreamWifiBudgetTotalMbps"',
            '"openstreamWifiBudgetSummary"',
        ):
            self.assertIn(widget_id, DOCK)

    def test_android_bitrate_endpoint_and_abr_avoid_encoder_surface_restart(self) -> None:
        self.assertIn('method == "POST" && path == "/bitrate"', ANDROID_CONTROL)
        self.assertIn('"/bitrate"', ANDROID_CONTROL)
        self.assertIn('json.put("streamHealth", it)', ANDROID_CONTROL)
        self.assertIn("fun setExternalCap(", ANDROID_ABR)
        self.assertIn("val effectiveMaxBitrate: Int", ANDROID_ABR)

        # Live cap application in MainActivity uses encoder.setBitrate() and never recreates encoder.
        start = ANDROID_MAIN.index("private fun applyLiveBitrateCap(")
        end = ANDROID_MAIN.index("private fun updateAdaptiveBitrate(", start)
        body = ANDROID_MAIN[start:end]
        self.assertIn("encoder.setBitrate(", body)
        self.assertNotIn("createVideoEncoder(", body)
        self.assertNotIn("encoder.stop()", body)


if __name__ == "__main__":
    unittest.main()
