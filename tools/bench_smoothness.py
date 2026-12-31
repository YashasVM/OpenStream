#!/usr/bin/env python3
"""Measures how smoothly OpenStream plays in OBS when the phone's Wi-Fi is bad.

A stand-in phone sends a clip with a frame counter and beeps through a
repeatable bad link to an isolated OBS, whose recording shows what viewers see.
Needs Linux, OBS, ffmpeg with SRT, and Xvnc or Xvfb. No root.

  tools/bench_smoothness.py --plugin old=a.so --plugin new=b.so --repeat 3

Playback depends on the machine's spare CPU. Compare builds in one command, so
that they take turns, and distrust runs whose other% differs much.
"""

import argparse
import contextlib
import datetime
import fcntl
import heapq
import json
import os
import pathlib
import random
import select
import shutil
import signal
import socket
import statistics
import struct
import subprocess
import sys
import tempfile
import threading
import time

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent.parent / "obs-plugin/tests"))
from phone_stream import Phone, free_udp_port  # noqa: E402

WARM_UP_S = 5  # Not measured.
WIFI = {"jitter_ms": 4, "loss": 0.005}
SCENARIOS = {  # Times count from the first media packet.
    "perfect": {},
    "wifi": WIFI,
    "bursts": {**WIFI, "burst_every": 2},
    "stall": {**WIFI, "stalls": [(10, 1.0), (20, 2.0)]},
    "60in30": {"fps": 60},
    "late-sound": {"sound_late": 0.2},  # A faulty phone, to prove that the test sees it.
}
# Limits for --check. Where main plays 30 fps, the plugin from before #123 and #124 played 20 on "wifi".
SMOOTH = {"fps": (25, 31), "freeze_ms": (0, 700), "delay_ms": (0, 500), "av_ms": (-120, 120), "jumps_per_min": (0, 10)}
CHECKS = {"perfect": SMOOTH, "wifi": SMOOTH, "late-sound": {"av_ms": (120, 300)},
          "stall": {"freeze_ms": (900, 3000), "delay_ms": (0, 500), "delay_growth_ms": (-200, 200), "av_ms": (-120, 120)}}
COLUMNS = {"fps": "fps", "repeated": "repeat", "missing": "missing", "freeze_ms": "freeze", "delay_ms": "delay",
           "delay_growth_ms": "growth", "av_ms": "a-v", "silence_ms": "silent", "jumps_per_min": "jumps/min",
           "cpu_pct": "cpu%", "other_cpu_pct": "other%"}
LEGEND = """Times in ms. repeat, missing: frames in the recording. freeze: longest time on one picture. delay: phone to recording.
growth: last 5 s against first 5 s. a-v: + means late sound. jumps: "Media timestamp discontinuity" in the OBS log."""

# The clip. The counter is drawn on a small grid and scaled up; it counts 60ths of a second at any frame rate.
GRID_W, GRID_H = 240, 135
BEEP_S, PITCHES = 0.6, 16


def counter_frame(tick):
    frame = bytearray([128]) * (GRID_W * GRID_H)
    for top, value in (10, 0xAAA), (34, tick), (58, tick ^ 0xFFF):
        for bit in range(12):
            cell = bytes([240 if value >> (11 - bit) & 1 else 16]) * 14
            for y in range(top, top + 14):
                at = y * GRID_W + 12 + bit * 18
                frame[at:at + 14] = cell
    return bytes(frame)


def read_counter(frame):
    """The counter in a picture, or None if the picture is not intact."""
    check, tick, inverse = (sum((frame[y * GRID_W + 19 + bit * 18] >= 128) << (11 - bit) for bit in range(12)) for y in (17, 41, 65))
    return tick if check == 0xAAA and inverse == tick ^ 0xFFF else None


def make_clip(folder, seconds, fps):
    clip = pathlib.Path(folder, f"{fps}fps-{seconds}s.ts")
    if not clip.exists():
        clip.parent.mkdir(parents=True, exist_ok=True)
        # A keyframe every 0.5 s stands in for the app's quick answer to a keyframe request. Noise uses up the bitrate.
        sound = f"0.05*sin(400*PI*t)+0.5*lt(mod(t,{BEEP_S}),0.06)*sin(2*PI*t*(800+150*mod(floor(t/{BEEP_S}),{PITCHES})))"
        subprocess.run(
            ["ffmpeg", "-y", "-v", "error", "-f", "rawvideo", "-pix_fmt", "gray", "-s", f"{GRID_W}x{GRID_H}", "-r", str(fps), "-i", "-",
             "-f", "lavfi", "-i", f"aevalsrc='{sound}':s=48000", "-t", str(seconds),
             "-vf", "scale=1920:1080:flags=neighbor,format=yuv420p,noise=c0s=14:c0f=t",
             "-c:v", "libx264", "-preset", "ultrafast", "-tune", "zerolatency", "-g", str(fps // 2), "-b:v", "8M", "-maxrate", "8M",
             "-bufsize", "2M", "-c:a", "aac", "-b:a", "128k", "-f", "mpegts", f"{clip}.part"],
            input=b"".join(counter_frame(n * 60 // fps) for n in range(seconds * fps)), check=True)
        os.replace(f"{clip}.part", clip)
    return clip


class Link:
    """A UDP relay to the phone whose faults depend only on the seed, the packet and the time since the first one.

    burst_every: mean seconds between bad spells of 30-120 ms. stalls: (start, length) with nothing delivered.
    """

    def __init__(self, target_port, seed=1, jitter_ms=0, loss=0, burst_every=0, stalls=()):
        self.target, self.seed, self.loss, self.stalls = ("127.0.0.1", target_port), seed, loss, stalls
        rng = random.Random(seed)
        # Extra delay per 10 ms: mostly small, sometimes a spike while the air is busy.
        self.jitter = [rng.expovariate(1000 / jitter_ms) + (rng.random() < 0.01) * rng.uniform(0.01, 0.03)
                       for _ in range(12000)] if jitter_ms else [0]
        starts = [n * burst_every + rng.uniform(0, burst_every) for n in range(60)] if burst_every else []
        self.bursts = [(start, start + rng.uniform(0.03, 0.12)) for start in starts]
        self.start = self.first_number = self.obs = None
        self.sent = self.lost = self.late_s = 0
        self.seen, self.last = {}, {}
        self.running = True
        self.sockets = [socket.socket(socket.AF_INET, socket.SOCK_DGRAM) for _ in range(2)]
        for sock in self.sockets:
            sock.bind(("127.0.0.1", 0))
        self.port = self.sockets[0].getsockname()[1]

    def deliver_at(self, packet, from_phone, now):
        """When the packet arrives, or None if it is lost. Order is kept, as on real Wi-Fi."""
        media = from_phone and not packet[0] & 0x80
        number = struct.unpack(">I", packet[:4])[0] if media else -1
        if self.start is None:
            if not media:
                return now  # Still connecting.
            self.start, self.first_number = now, number
        at = now - self.start
        # A media packet is known by its place in the stream, whenever it is sent.
        key = (from_phone, number - self.first_number & 0x7FFFFFFF if media else None)
        self.seen[key] = self.seen.get(key, 0) + 1
        rate = 0.6 if any(start <= at < end for start, end in self.bursts) else self.loss
        self.sent += from_phone
        if any(start <= at < start + length for start, length in self.stalls) or \
                random.Random(repr((self.seed, key, self.seen[key]))).random() < rate:
            self.lost += from_phone
            return None
        self.last[from_phone] = max(self.last.get(from_phone, 0), now + 0.002 + self.jitter[int(at * 100) % len(self.jitter)])
        return self.last[from_phone]

    def run(self):
        waiting, order = [], 0
        outside, inside = self.sockets
        while self.running:
            timeout = min(0.2, max(0, waiting[0][0] - time.monotonic())) if waiting else 0.2
            for sock in select.select(self.sockets, [], [], timeout)[0]:
                with contextlib.suppress(OSError):  # The phone is not listening yet.
                    packet, address = sock.recvfrom(2048)
                    if sock is outside:
                        self.obs = address
                    due = self.deliver_at(packet, sock is inside, time.monotonic())
                    if due is not None:
                        order += 1
                        heapq.heappush(waiting, (due, order, sock is inside, packet))
            while waiting and waiting[0][0] <= time.monotonic():
                due, _, from_phone, packet = heapq.heappop(waiting)
                self.late_s = max(self.late_s, time.monotonic() - due)
                if from_phone:
                    outside.sendto(packet, self.obs)
                else:
                    inside.sendto(packet, self.target)


class HdPhone(Phone):
    def handle(self, path, body):
        reply = super().handle(path, body)
        if path == "/reserve":
            reply["session"].update(width=1920, height=1080)
        return reply


# From the recording to figures. Recording time 0 is [offset] seconds into the clip.

def analyze_video(counters, offset, start, end, fps=30):
    repeated = missing = run = longest = 0
    delays, last = [], None
    for n, tick in enumerate(counters):
        elapsed = offset + n / fps
        if not start <= elapsed < end:
            continue
        steps = 1 if last is None else 0 if tick is None else (tick - last) * fps / 60
        if tick is None or steps < 0.1:
            repeated, run = repeated + 1, run + 1
        else:
            delays.append((elapsed, (elapsed - tick / 60) * 1000))
            missing, run, last = missing + max(0, int(steps + 0.49) - 1), 1, tick
        longest = max(longest, run)
    if not delays:
        raise RuntimeError("the recording never shows the phone's picture")
    first, final = ([d for t, d in delays if low <= t < high] for low, high in ((start, start + 5), (end - 5, end)))
    return {"fps": len(delays) / (end - start), "repeated": repeated, "missing": missing, "freeze_ms": longest * 1000 / fps,
            "delay_ms": statistics.median(d for _, d in delays),
            "delay_growth_ms": statistics.median(final) - statistics.median(first) if first and final else None}, delays


def analyze_audio(samples, offset, start, end, delays, rate=8000):
    """Silence, and how much later the beeps are than their pictures."""
    step = rate // 200  # 5 ms
    first = max(0, int((start - offset) * rate))
    loud = [max(map(abs, samples[i:i + step])) for i in range(first, min(int((end - offset) * rate), len(samples)) - step, step)]
    offsets = []
    for n in range(4, len(loud) - 12):
        # A whole beep that starts out of the steady tone.
        if 400 < min(loud[n - 4:n]) and max(loud[n - 4:n]) < 6000 < min(loud[n:n + 9]):
            at = first + n * step
            tone = samples[at + 2 * step:at + 10 * step]
            crossings = [i + a / (a - b) for i, (a, b) in enumerate(zip(tone, tone[1:])) if a < 0 <= b]
            pitch = ((len(crossings) - 1) * rate / (crossings[-1] - crossings[0]) - 800) / 150
            if abs(pitch - round(pitch)) > 0.17 or not 0 <= round(pitch) < PITCHES:
                continue
            heard = offset + next(i for i in range(at - step, at + step) if abs(samples[i]) > 4000) / rate
            cycle = PITCHES * BEEP_S
            late = (heard + 0.05 - round(pitch) * BEEP_S) % cycle - 0.05
            near = [delay for t, delay in delays if abs(t - heard) < 0.3]
            if near:
                offsets.append(late * 1000 - statistics.median(near))
    return {"silence_ms": sum(level < 400 for level in loud) * 5, "av_ms": statistics.median(offsets) if offsets else None}


def analyze(recording, offset, end):
    decode = ["ffmpeg", "-v", "error", "-i", recording]
    size = GRID_W * GRID_H
    with subprocess.Popen([*decode, "-an", "-fps_mode", "passthrough", "-vf", f"scale={GRID_W}:{GRID_H}:flags=area,format=gray",
                           "-f", "rawvideo", "-"], stdout=subprocess.PIPE) as video:
        frames = iter(lambda: video.stdout.read(size), b"")
        figures, delays = analyze_video((read_counter(f) for f in frames if len(f) == size), offset, WARM_UP_S, end)
    sound = subprocess.run([*decode, "-vn", "-af", "aresample=async=1:first_pts=0", "-ac", "1", "-ar", "8000", "-f", "s16le", "-"],
                           stdout=subprocess.PIPE, check=True).stdout
    return {**figures, **analyze_audio(memoryview(sound).cast("h"), offset, WARM_UP_S, end, delays)}


# The isolated OBS.

def isolate():
    """Moves this process to its own network, so that a running OBS cannot meet the stand-in phone."""
    if os.environ.get("SMOOTHNESS_ISOLATED"):
        with socket.socket() as control:  # Same as: ip link set lo up
            fcntl.ioctl(control, 0x8914, struct.pack("16sH14x", b"lo", 1))
    elif subprocess.run(["unshare", "-rn", "true"], stderr=subprocess.DEVNULL).returncode == 0:
        os.environ["SMOOTHNESS_ISOLATED"] = "1"
        os.execvp("unshare", ["unshare", "-rn", sys.executable, *sys.argv])
    elif any(name.read_text().strip() == "obs" for name in pathlib.Path("/proc").glob("[0-9]*/comm")):
        sys.exit("OBS is already running and this system cannot isolate the test from it.")


def write_config(home, plugin, width):
    config = home / "obs-studio"
    profile, scenes, binary = config / "basic/profiles/test", config / "basic/scenes", config / "plugins/openstream-obs/bin/64bit"
    for folder in (profile, scenes, binary):
        folder.mkdir(parents=True)
    shutil.copy(plugin, binary / "openstream-obs.so")
    for name in ("global.ini", "user.ini"):
        (config / name).write_text("[General]\nFirstRun=true\nEnableAutoUpdates=false\nConfirmOnExit=false\n")
    # The recording is small, so that encoding it hardly costs CPU. OBS still renders the full canvas.
    (profile / "basic.ini").write_text(
        f"[General]\nName=test\n[Video]\nBaseCX={width}\nBaseCY={width * 9 // 16}\nOutputCX=480\nOutputCY=270\nFPSCommon=30\n"
        "[Output]\nMode=Advanced\nFilenameFormatting=recording\n"
        f"[AdvOut]\nRecType=Standard\nRecFilePath={home}\nRecFormat2=mkv\nRecEncoder=obs_x264\nRecTracks=1\n")
    (profile / "recordEncoder.json").write_text('{"rate_control": "CRF", "crf": 18, "preset": "ultrafast"}')
    item = {"name": "Phone", "id": 1, "visible": True, "bounds_type": 2, "bounds": {"x": float(width), "y": width * 9 / 16}}
    (scenes / "test.json").write_text(json.dumps({"name": "test", "current_scene": "Scene", "current_program_scene": "Scene", "sources": [
        {"id": "shin_phone_source", "name": "Phone", "mixers": 255, "settings": {"enabled": True, "selected_phone_id": "synthetic-phone"}},
        {"id": "scene", "name": "Scene", "settings": {"id_counter": 1, "items": [item]}}]}))


@contextlib.contextmanager
def display(home):
    """A private X server; Xvnc renders on the GPU where there is one."""
    read, write = os.pipe()
    if shutil.which("Xvnc") and os.access("/dev/dri/renderD128", os.R_OK | os.W_OK):
        command = ["Xvnc", "-SecurityTypes", "None", "-rfbport", "-1", "-rfbunixpath", home / "vnc", "-rendernode", "/dev/dri/renderD128"]
    else:
        command = ["Xvfb", "-screen", "0", "1280x720x24"]
    server = subprocess.Popen([*command, "-displayfd", str(write)], pass_fds=[write], stderr=subprocess.DEVNULL)
    os.close(write)
    try:
        yield ":" + os.fdopen(read).readline().strip()
    finally:
        server.terminate()
        server.wait()


def cpu_seconds(pid):
    """CPU time used by OBS, and by everything else on the machine."""
    fields = pathlib.Path(f"/proc/{pid}/stat").read_text().rsplit(")", 1)[1].split()
    obs = int(fields[11]) + int(fields[12])
    total = [int(field) for field in pathlib.Path("/proc/stat").read_text().split("\n", 1)[0].split()[1:9]]
    return [ticks / os.sysconf("SC_CLK_TCK") for ticks in (obs, sum(total) - total[3] - total[4] - obs)]


def log_time(line, near):
    """The time.time() of an OBS log line, which only has the time of day."""
    clock = datetime.datetime.strptime(line.split(": ", 1)[0], "%H:%M:%S.%f").time()
    at = datetime.datetime.combine(datetime.datetime.fromtimestamp(near), clock).timestamp()
    return at + 86400 * round((near - at) / 86400)


def run(args, plugin, scenario, label):
    """Plays one scenario in a fresh OBS and returns its figures."""
    faults = dict(SCENARIOS[scenario])
    end = WARM_UP_S + args.seconds
    clip = make_clip(args.media, end + 3, faults.pop("fps", 30))
    sound_late = faults.pop("sound_late", 0)
    phone = HdPhone()
    port = free_udp_port()
    link = Link(port, args.seed, **faults)
    phone.media_port = link.port
    obs = None
    with tempfile.TemporaryDirectory(prefix="openstream-smoothness-") as folder:
        home = pathlib.Path(folder)
        write_config(home, plugin, args.canvas)
        try:
            threading.Thread(target=link.run, daemon=True).start()
            # Live like the app: every sound frame at once, and nothing early. A burst of 0 would mean ffmpeg's default of 0.5 s.
            live = ["-re", "-readrate_initial_burst", "0.001"]
            phone.sender = subprocess.Popen(
                ["ffmpeg", "-v", "fatal", *live, "-i", clip, *live, "-itsoffset", str(sound_late), "-i", clip, "-map", "0:v", "-map", "1:a",
                 "-c", "copy", "-f", "mpegts", "-pes_payload_size", "0", "-flush_packets", "1", f"srt://127.0.0.1:{port}?mode=listener&latency=80000"], stdin=subprocess.DEVNULL)
            with display(home) as screen, open(home / "obs.out", "w") as output:
                environment = {**os.environ, "DISPLAY": screen, "QT_QPA_PLATFORM": "xcb", "HOME": folder, "XDG_CONFIG_HOME": folder,
                               "XDG_RUNTIME_DIR": folder}
                obs = subprocess.Popen([args.obs, "--multi", "--disable-updater", "--profile", "test", "--collection", "test",
                                        "--startrecording"], env=environment, stdout=output, stderr=output)
                deadline = time.monotonic() + 60
                while link.start is None:
                    if obs.poll() is not None or time.monotonic() > deadline:
                        raise RuntimeError("OBS did not connect to the phone:\n" + (home / "obs.out").read_text()[-3000:])
                    time.sleep(0.05)
                started = time.time() - (time.monotonic() - link.start)
                time.sleep(max(0, started + WARM_UP_S - time.time()))
                before = cpu_seconds(obs.pid)
                time.sleep(max(0, started + end - time.time()))
                cpu, other = (100 * (b - a) / args.seconds for a, b in zip(before, cpu_seconds(obs.pid)))
                time.sleep(1)
                obs.send_signal(signal.SIGTERM)
                with contextlib.suppress(subprocess.TimeoutExpired):
                    obs.wait(10)
        finally:
            if obs and obs.poll() is None:
                obs.kill()
            link.running = False
            phone.close()
        log = next((home / "obs-studio/logs").glob("*.txt")).read_text(errors="replace").splitlines()
        if args.keep:
            os.makedirs(args.keep, exist_ok=True)
            shutil.copy(home / "recording.mkv", pathlib.Path(args.keep, label + ".mkv"))
            pathlib.Path(args.keep, label + ".log").write_text("\n".join(log))
        offset = next(log_time(line, started) for line in log if "==== Recording Start" in line) - started
        figures = analyze(home / "recording.mkv", offset, end)
    jumps = sum(WARM_UP_S <= log_time(line, started) - started < end for line in log if "Media timestamp discontinuity" in line)
    return {**figures, "jumps_per_min": jumps * 60 / args.seconds, "cpu_pct": cpu, "other_cpu_pct": other,
            "link_packets": link.sent, "link_lost": link.lost, "link_late_ms": link.late_s * 1000}


def print_table(results):
    """[results] is {scenario: {build: [figures of each run]}}. Shows medians, and the range of repeated runs."""
    rows = [["scenario", "build", *COLUMNS.values()]]
    for scenario, builds in results.items():
        for build, runs in builds.items():
            columns = [sorted(r[key] for r in runs if r[key] is not None) for key in COLUMNS]
            rows.append([scenario, build, *(f"{statistics.median(c):.0f}" if c else "-" for c in columns)])
            if len(runs) > 1:
                rows.append(["", f" {len(runs)} runs", *(f"{c[0]:.0f}..{c[-1]:.0f}" if c else "-" for c in columns)])
    widths = [max(map(len, column)) for column in zip(*rows)]
    for row in rows:
        print("  ".join(cell.ljust(w) if n < 2 else cell.rjust(w) for n, (cell, w) in enumerate(zip(row, widths))))
    print(LEGEND)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--plugin", action="append", required=True, metavar="NAME=FILE", help="plugin build; repeat to compare")
    parser.add_argument("--scenario", action="append", choices=SCENARIOS, help="default: all")
    parser.add_argument("--seconds", type=int, default=30, help="measured time per run")
    parser.add_argument("--repeat", type=int, default=1, help="runs per scenario and build")
    parser.add_argument("--seed", type=int, default=1, help="chooses the link's faults")
    parser.add_argument("--obs", default="obs", help="OBS program")
    parser.add_argument("--canvas", type=int, default=1920, help="OBS canvas width; 480 helps machines without a GPU")
    parser.add_argument("--media", default=os.path.expanduser("~/.cache/openstream-smoothness"), help="folder for the clips")
    parser.add_argument("--lock", default=os.devnull, help="file to lock during each run, on a shared machine")
    parser.add_argument("--keep", help="folder for recordings and OBS logs")
    parser.add_argument("--json", type=pathlib.Path, help="write the figures of every run to this file")
    parser.add_argument("--check", action="store_true", help="fail if a figure is far from normal")
    args = parser.parse_args()
    isolate()
    results, failures = {}, []
    for scenario in args.scenario or SCENARIOS:
        results[scenario] = {}
        for n in range(args.repeat):  # Builds take turns, so that a busy spell hits both.
            for build, plugin in (p.split("=", 1) for p in args.plugin):
                with open(args.lock, "w") as lock:
                    fcntl.flock(lock, fcntl.LOCK_EX)
                    figures = run(args, plugin, scenario, f"{scenario}-{build}-{n + 1}")
                results[scenario].setdefault(build, []).append(figures)
                failures += [f"{scenario} ({build}): {key} is {figures[key]}, expected {low} to {high}"
                             for key, (low, high) in CHECKS.get(scenario, {}).items()
                             if figures[key] is None or not low <= figures[key] <= high]
    print_table(results)
    if args.json:
        args.json.write_text(json.dumps(results, indent=2) + "\n")
    print(*failures, sep="\n")
    return bool(args.check and failures)


if __name__ == "__main__":
    sys.exit(main())
