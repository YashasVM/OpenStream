"""Streams from a stand-in phone into the real OBS source, start to finish.

The phone announces itself, accepts the reservation, sends H.264 and AAC over
SRT with ffmpeg, drops off the network once, comes back, ends the stream itself,
connects again, and is released. Then a phone that picks its source ends the
stream without OBS hearing it, and connects again.
Usage: phone_stream.py <openstream-phone-stream-host>. Exits 77 to skip.
"""

import hashlib
import json
import shutil
import socket
import subprocess
import sys
import threading
import time
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

SKIP = 77
DISCOVERY_PORT = 51615


def free_udp_port():
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as probe:
        probe.bind(("127.0.0.1", 0))
        return probe.getsockname()[1]


class Phone:
    def __init__(self):
        self.media_port = free_udp_port()
        self.calls = []
        self.limit_kbps = 0
        self.owner = ""
        self.token = ""
        self.wanted = ""  # The source picked on the phone.
        self.port_id = str(uuid.uuid4())
        self.started = time.monotonic()
        self.sender = None
        self.running = True
        self.open = True
        self.radio = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        phone = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def reply(self, body, code=200):
                data = json.dumps(body).encode()
                self.send_response(code)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

            def do_GET(self):
                self.reply(phone.status())

            def do_POST(self):
                body = json.loads(self.rfile.read(int(self.headers["Content-Length"])) or b"{}")
                phone.calls.append((self.path, body))
                if not phone.open:
                    return self.reply({"ok": False, "error": "disconnected"}, 403)
                self.reply(phone.handle(self.path, body))

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        threading.Thread(target=self.announce, daemon=True).start()

    def status(self):
        elapsed_ms = int((time.monotonic() - self.started) * 1000)
        return {
            "bitrateLimitKbps": self.limit_kbps,
            # A steady 8 Mbps.
            "link": {"session": 1, "atMs": elapsed_ms, "bytes": elapsed_ms * 1000,
                     "packets": elapsed_ms, "lost": 0, "rttMs": 4.5},
        }

    def handle(self, path, body):
        if path == "/reserve":
            self.owner = body["sourceInstanceId"]
            self.token = body["reservationToken"]
            return {"ok": True, "reservedBy": self.owner, "session": {
                "codec": "video/avc", "width": 640, "height": 360, "fps": 30, "dynamicRange": "sdr"}}
        if path == "/bitrate-limit":
            self.limit_kbps = body["limitKbps"]
        if path == "/release":
            self.owner = ""
        if path == "/mic-only":
            return {"ok": True, "micOnly": body["enabled"]}
        return {"ok": True}

    def say(self, message):
        beacon = {"type": "dev.shin.phone", "version": 1, "instanceId": "synthetic-phone", **message}
        self.radio.sendto(b"SHIN_PHONE/1 " + json.dumps(beacon).encode(), ("127.0.0.1", DISCOVERY_PORT))

    def beacon(self):
        return {"name": "Synthetic phone", "listenerPort": self.media_port, "portId": self.port_id,
                "controlPort": self.server.server_port, "latencyMs": 80,
                "busy": bool(self.owner), "reservedBy": self.owner or self.wanted}

    def announce(self):
        while self.running:
            if self.open:
                self.say(self.beacon())
            time.sleep(0.3)

    def say_goodbye(self, token):
        proof = hashlib.sha256(f"{token}|goodbye|{self.port_id}".encode()).hexdigest()
        self.say({"closed": True, "portId": self.port_id, "proof": proof})

    def start_camera(self):
        command = ["ffmpeg", "-hide_banner", "-loglevel", "error", "-re",
                   "-f", "lavfi", "-i", "testsrc2=size=640x360:rate=30",
                   "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000",
                   "-c:v", "libx264", "-preset", "ultrafast", "-tune", "zerolatency", "-g", "15", "-pix_fmt", "yuv420p",
                   # The app sends each AAC frame in its own packet. FFmpeg would collect about 15,
                   # and the source drops sound that arrives that late.
                   "-c:a", "aac", "-ac", "1", "-pes_payload_size", "1", "-f", "mpegts"]
        for attempt in range(5):
            self.media_port = free_udp_port()
            sender = subprocess.Popen(
                [*command, f"srt://127.0.0.1:{self.media_port}?mode=listener&latency=80000"],
                stdin=subprocess.DEVNULL)
            # A port can be claimed after free_udp_port() closes its probe socket.
            # Retry only if FFmpeg exits during listener startup; a live process is
            # the long-running stream and the phone can announce this port safely.
            deadline = time.monotonic() + 1.0
            while sender.poll() is None and time.monotonic() < deadline:
                time.sleep(0.02)
            if sender.poll() is None:
                self.sender = sender
                return
            sender.wait()
        raise RuntimeError("FFmpeg could not open an SRT listener after 5 port attempts")

    def stop_camera(self):
        if self.sender:
            self.sender.kill()
            self.sender.wait()

    def end_stream(self, heard=True):
        """What End stream does in the app: say goodbye and stop answering."""
        late = self.beacon()
        self.open = False
        self.owner = self.wanted = ""
        if heard:
            # The app closes the connection. A kill would look like lost Wi-Fi.
            self.sender.terminate()
            self.sender.wait()
            self.say_goodbye(self.token)
        else:
            self.stop_camera()
        return late

    def connect(self, source=""):
        self.start_camera()
        self.port_id = str(uuid.uuid4())
        self.wanted = source
        self.open = True

    def close(self):
        self.running = False
        self.stop_camera()
        self.server.shutdown()

    def count(self, path):
        return sum(1 for called, _ in self.calls if called == path)


class Host:
    """The OBS side. [seen] is the newest report."""

    def __init__(self, *command):
        self.seen = {}
        self.process = subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True)
        threading.Thread(target=self.read, daemon=True).start()

    def read(self):
        for line in self.process.stdout:
            if line.startswith("{"):
                self.seen = json.loads(line)

    def wait(self, what, condition, seconds=15):
        deadline = time.monotonic() + seconds
        while time.monotonic() < deadline:
            assert self.process.poll() is None, f"the source crashed before {what}"
            if self.seen and condition(self.seen):
                return dict(self.seen)
            time.sleep(0.05)
        raise AssertionError(f"timed out waiting for {what}: {self.seen}")

    def close(self):
        if self.process.poll() is None:
            self.process.kill()
            self.process.wait()


def main():
    if not shutil.which("ffmpeg"):
        print("ffmpeg is not installed")
        return SKIP
    protocols = subprocess.run(["ffmpeg", "-hide_banner", "-protocols"], capture_output=True, text=True).stdout
    if "srt" not in protocols.split():
        print("this ffmpeg has no SRT")
        return SKIP

    stream_drop_end_and_connect(sys.argv[1])
    miss_the_goodbye(sys.argv[1])
    return 0


def miss_the_goodbye(program):
    phone = Phone()
    host = Host(program, "auto")
    try:
        source = host.wait("the source", lambda s: s["source"])["source"]
        phone.start_camera()
        time.sleep(1)
        assert not phone.count("/reserve"), "a source took a phone that did not pick it"
        phone.wanted = source
        host.wait("video", lambda s: s["video"] >= 45 and s["held"])

        phone.end_stream(heard=False)
        lost = host.wait("the drop to be noticed", lambda s: not s["connected"])
        assert lost["held"], "a short drop gave the source up"
        gone = host.wait("the source to be free again", lambda s: not s["held"], seconds=12)
        assert gone["status"] == "Phone disconnected", gone
        phone.connect(source)
        host.wait("video after Connect", lambda s: s["video"] >= gone["video"] + 45 and s["held"])
        print("missed the goodbye and connected again", host.seen)
    finally:
        phone.close()
        host.close()


def stream_drop_end_and_connect(program):
    phone = Phone()
    phone.start_camera()
    host = Host(program)
    try:
        live = host.wait("video and audio", lambda s: s["video"] >= 45 and s["audio"] >= 48000)
        assert live["width"] == 640, live
        host.wait("link figures", lambda s: 7.5 < s["mbps"] < 8.5 and s["rtt"] == 4.5)
        host.wait("the shared bitrate limit", lambda s: phone.limit_kbps == 6000)
        token = next(body["reservationToken"] for path, body in phone.calls if path == "/reserve")

        phone.stop_camera()
        lost = host.wait("the drop to be noticed", lambda s: not s["connected"])
        assert phone.count("/release") == 0, "a short drop gave the phone up"
        phone.start_camera()
        host.wait("video after the drop", lambda s: s["video"] >= lost["video"] + 45)
        # A limit the phone already holds is not sent again.
        assert phone.count("/bitrate-limit") == 1, phone.calls

        # Somebody else on the network says goodbye.
        before = dict(host.seen)
        phone.say_goodbye("not the token")
        host.wait("video after a false goodbye", lambda s: s["video"] >= before["video"] + 30)
        phone.stop_camera()
        host.wait("the second drop to be noticed", lambda s: not s["connected"])
        time.sleep(0.5)
        assert host.seen["held"] and not host.seen["cleared"], f"a false goodbye ended the stream: {host.seen}"
        phone.start_camera()
        host.wait("video after the second drop", lambda s: s["connected"] and s["video"] >= before["video"] + 75)

        # Not even a real one counts while video still arrives.
        before = dict(host.seen)
        phone.say_goodbye(phone.token)
        going = host.wait("video after an early goodbye", lambda s: s["video"] >= before["video"] + 30)
        assert going["connected"] and going["held"], going

        late = phone.end_stream()
        host.wait("OBS to let go", lambda s: s["status"] == "Phone disconnected" and s["cleared"] and not s["held"],
                  seconds=3)
        asked = len(phone.calls)
        # Sent before the goodbye, but it arrives after it.
        for _ in range(8):
            phone.say(late)
            time.sleep(0.5)
        assert len(phone.calls) == asked, f"OBS kept asking: {phone.calls[asked:]}"
        ended = host.wait("OBS to stay disconnected", lambda s: not s["connected"])
        phone.connect()
        host.wait("video after Connect", lambda s: s["video"] >= ended["video"] + 45)
        token = [body["reservationToken"] for path, body in phone.calls if path == "/reserve"][-1]

        host.process.stdin.close()
        assert host.process.wait(timeout=10) == 0
        releases = [body for path, body in phone.calls if path == "/release"]
        assert releases and releases[-1]["reservationToken"] == token, phone.calls[-3:]
        print("streamed, recovered and released", live, host.seen)
    finally:
        phone.close()
        host.close()


if __name__ == "__main__":
    sys.exit(main())
