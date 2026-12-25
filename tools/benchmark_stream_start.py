"""Compare the first decoded frame on a live, non-seekable MPEG-TS input."""
import argparse
import re
import shutil
import subprocess
import time


def first_frame(ffmpeg, discard_probe, paced):
    # Match the phone's 30 fps, two-second GOP and AAC, with no B-frame delay.
    source = [ffmpeg, "-loglevel", "error"]
    if paced:
        source += ["-re", "-readrate_initial_burst", "0.001"]
    source += [
        "-f", "lavfi", "-i", "testsrc2=size=640x360:rate=30",
        "-f", "lavfi", "-i", "sine=sample_rate=48000", "-t", "3",
        "-c:v", "libx264", "-preset", "ultrafast", "-tune", "zerolatency",
        "-g", "60", "-c:a", "aac", "-muxdelay", "0", "-f", "mpegts", "pipe:1",
    ]
    receiver = [ffmpeg, "-hide_banner", "-copyts"]
    if discard_probe:
        receiver += ["-fflags", "nobuffer"]
    receiver += [
        "-flags", "low_delay", "-probesize", "65536", "-analyzeduration", "250000",
        "-fpsprobesize", "0", "-max_delay", "0", "-flush_packets", "1",
        "-f", "mpegts", "-i", "pipe:0", "-vf", "showinfo", "-frames:v", "1",
        "-an", "-f", "null", "-",
    ]
    start = time.perf_counter()
    with subprocess.Popen(source, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL) as sender:
        try:
            result = subprocess.run(receiver, stdin=sender.stdout, capture_output=True,
                                    text=True, timeout=12, check=True)
            elapsed = time.perf_counter() - start
        finally:
            sender.stdout.close()
            sender.kill()
    match = re.search(r"n:\s*0\s+pts:\s*\d+\s+pts_time:([\d.]+)", result.stderr)
    if not match:
        raise RuntimeError(result.stderr)
    return float(match[1]), elapsed


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--ffmpeg", default=shutil.which("ffmpeg") or "ffmpeg")
    parser.add_argument("--paced", action="store_true", help="Send at camera speed")
    args = parser.parse_args()
    for discard in (True, False):
        pts, elapsed = first_frame(args.ffmpeg, discard, args.paced)
        print(f"{'discard' if discard else 'retain'} probe: first PTS {pts:.3f}s, process time {elapsed:.3f}s")
