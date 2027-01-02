"""Platform wiring checks; physical projection consent/revocation needs device testing."""
from pathlib import Path
import unittest
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
ANDROID = ROOT / "android/app/src/main"
NS = "{http://schemas.android.com/apk/res/android}"


class ScreenCaptureContract(unittest.TestCase):
    def test_projection_foreground_service_is_private_and_declared(self):
        manifest = ET.parse(ANDROID / "AndroidManifest.xml").getroot()
        permissions = {node.get(NS + "name") for node in manifest.findall("uses-permission")}
        self.assertIn("android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION", permissions)
        self.assertIn("android.permission.FOREGROUND_SERVICE_MICROPHONE", permissions)
        service = next(node for node in manifest.findall("application/service")
                       if node.get(NS + "name") == ".screen.ScreenCaptureService")
        self.assertEqual(service.get(NS + "exported"), "false")
        self.assertEqual(set(service.get(NS + "foregroundServiceType").split("|")),
                         {"mediaProjection", "microphone"})

    def test_callback_registered_before_single_virtual_display_and_released(self):
        service = (ANDROID / "java/dev/openstream/app/screen/ScreenCaptureService.kt").read_text(encoding="utf-8")
        self.assertLess(service.index("capture.registerCallback"), service.index("capture.createVirtualDisplay"))
        self.assertEqual(service.count("createVirtualDisplay("), 1)
        self.assertIn("display?.release()", service)
        self.assertIn("capture?.stop()", service)
        self.assertIn("return START_NOT_STICKY", service)
        self.assertIn("override fun onStop()", service)
        self.assertIn("checkNotNull(capture.createVirtualDisplay(", service)
        self.assertIn("catch (error: SecurityException)", service)
        self.assertIn("startForeground(101, notification, baseType)", service)

    def test_api34_single_app_config_and_callbacks_are_sdk_gated_and_resize_reuses_display(self):
        sdk = (ANDROID / "java/dev/openstream/app/screen/ScreenCaptureSdk.kt").read_text(encoding="utf-8")
        service = (ANDROID / "java/dev/openstream/app/screen/ScreenCaptureService.kt").read_text(encoding="utf-8")

        self.assertIn("Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE", sdk)
        self.assertIn("MediaProjectionConfig.createConfigForUserChoice()", sdk)
        self.assertIn("manager.createScreenCaptureIntent()", sdk)
        self.assertNotIn("createProjectionCallback", sdk)

        self.assertIn("Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE", service)
        self.assertIn("override fun onCapturedContentResize(", service)
        self.assertIn("override fun onCapturedContentVisibilityChanged(", service)
        self.assertNotIn("override fun onStop() = onStop()", service)
        self.assertIn("activeDisplay.resize(", service)
        self.assertEqual(service.count("createVirtualDisplay("), 1)
        self.assertIn("captureSurface?.resizeInput(fit)", service)
        self.assertIn("captureSurface?.setContentVisible(isVisible)", service)

    def test_teardown_signals_all_workers_first_and_releases_before_projection_stop(self):
        service = (ANDROID / "java/dev/openstream/app/screen/ScreenCaptureService.kt").read_text(encoding="utf-8")
        finish = service[service.index("private fun finishCapture") : service.index("override fun onDestroy")]
        self.assertLess(finish.index("display?.release()"), finish.index("surface?.beginRelease()"))
        self.assertLess(finish.index("surface?.beginRelease()"), finish.index("signalAudioHook?.invoke()"))
        self.assertLess(finish.index("signalAudioHook?.invoke()"), finish.index("surface?.awaitRelease(remainingMs)"))
        self.assertLess(finish.index("surface?.awaitRelease(remainingMs)"), finish.index("finishAudioHook?.invoke(remainingMs)"))
        self.assertLess(finish.index("finishAudioHook?.invoke(remainingMs)"), finish.index("capture?.stop()"))


if __name__ == "__main__":
    unittest.main()
