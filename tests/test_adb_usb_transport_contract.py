"""Contract tests for optional wired USB (ADB) transport across OBS and Android."""

from pathlib import Path
import unittest

from _helpers import obs_source


ROOT = Path(__file__).resolve().parents[1]


def read(rel: str) -> str:
    return (ROOT / rel).read_text(encoding="utf-8")


class AdbUsbTransportContractTests(unittest.TestCase):
    def test_wire_protocol_parity_and_bounds(self) -> None:
        obs_framing = read("obs-plugin/src/adb-framing.hpp")
        android_native = read("android/app/src/main/cpp/openstream_srt.cpp")
        android_kt = read("android/app/src/main/java/dev/openstream/app/stream/AdbTcpProtocol.kt")

        for text in (obs_framing, android_native, android_kt):
            self.assertIn("OSADB1", text)
            self.assertIn("188", text)

        self.assertIn("kMaxFrameBytes = 4 * 1024 * 1024", obs_framing)
        self.assertIn("MAX_FRAME_BYTES = 4 * 1024 * 1024", android_kt)
        self.assertIn("kMinTokenBytes = 32", obs_framing)
        self.assertIn("kMaxTokenBytes = 256", obs_framing)

    def test_loopback_only_bind_and_auth_enforcement(self) -> None:
        android_native = read("android/app/src/main/cpp/openstream_srt.cpp")
        obs_transport = read("obs-plugin/src/adb-transport.cpp")
        control_server = read(
            "android/app/src/main/java/dev/openstream/app/control/CameraControlServer.kt"
        )

        # Android ADB TCP media listener must bind strictly to 127.0.0.1 and verify auth.
        self.assertIn('inet_pton(AF_INET, "127.0.0.1", &bindAddr.sin_addr)', android_native)
        self.assertIn("verifyAdbHandshake", android_native)
        self.assertIn("INADDR_LOOPBACK", android_native)

        # OBS ADB media client connects strictly to 127.0.0.1 with TCP_NODELAY.
        self.assertIn('inet_pton(AF_INET, "127.0.0.1", &addr.sin_addr)', obs_transport)
        self.assertIn("TCP_NODELAY", obs_transport)

        # Control server enforces X-OpenStream-Token on loopback requests.
        self.assertIn("X-OpenStream-Token", control_server)
        self.assertIn("isLoopbackAddress", control_server)

    def test_adb_subprocess_safety_and_forward_cleanup(self) -> None:
        obs_transport = read("obs-plugin/src/adb-transport.cpp")
        source = obs_source()

        # Direct exec with handle/FD isolation, no console window on Windows, and no shell invocation.
        self.assertIn("CREATE_NO_WINDOW", obs_transport)
        self.assertIn("CreateProcessW", obs_transport)
        self.assertIn("PROC_THREAD_ATTRIBUTE_HANDLE_LIST", obs_transport)
        self.assertIn("PeekNamedPipe", obs_transport)
        self.assertIn("pipe2(", obs_transport)
        self.assertIn("SYS_close_range", obs_transport)
        self.assertIn("::execv(", obs_transport)
        self.assertIn("is_valid_adb_executable_path", obs_transport)
        self.assertIn("reconcile_with_forward_list", obs_transport)
        for forbidden in ("cmd.exe", "/bin/sh", "std::system(", "popen(", "kill-server", "--remove-all"):
            self.assertNotIn(forbidden, obs_transport)

        # adb_path must NEVER be read from scene/source settings.
        self.assertNotIn('obs_data_get_string(settings, "adb_path")', source)

        # Removes only owned forwards via --remove tcp:<port>.
        self.assertIn('"--remove"', obs_transport)

    def test_opt_in_default_and_strict_wireless_rejection(self) -> None:
        source = obs_source()
        obs_transport = read("obs-plugin/src/adb-transport.cpp")
        adb_route = read("android/app/src/main/java/dev/openstream/app/network/UsbAdbRoute.kt")

        # Default transport stays Auto; USB (ADB) is opt-in.
        self.assertIn('obs_data_set_default_string(settings, "connection_transport", kTransportAuto)', source)
        self.assertIn('kTransportUsbAdb = "usb_adb"', source)

        # Wireless ADB (ip:port, mDNS _adb-tls-connect._tcp) strictly rejected on OBS.
        self.assertIn("_adb-tls-connect._tcp", obs_transport)
        self.assertIn("is_wireless_adb_serial", obs_transport)

        # Android route gate requires physical USB + configured + adb gadget function + loopback.
        self.assertIn("android.hardware.usb.action.USB_STATE", adb_route)
        self.assertIn("usbConnected", adb_route)
        self.assertIn("usbConfigured", adb_route)
        self.assertIn("usbAdbFunction", adb_route)
        self.assertIn("Settings.Global.ADB_ENABLED", adb_route)

    def test_docs_and_readme_document_usb_adb(self) -> None:
        doc = read("docs/usb-adb.md")
        readme = read("README.md")
        self.assertIn("USB debugging", doc)
        self.assertIn("Allow USB debugging", doc)
        self.assertIn("docs/usb-adb.md", readme)


if __name__ == "__main__":
    unittest.main()
