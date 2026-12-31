"""bench_smoothness.py without OBS: the link is repeatable and the figures catch known faults."""

import math
import pathlib
import struct
import sys

import pytest

if sys.platform != "linux":
    pytest.skip("the smoothness benchmark runs on Linux", allow_module_level=True)

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1] / "tools"))
from bench_smoothness import Link, analyze_audio, analyze_video, counter_frame, read_counter  # noqa: E402


def video(shown_tick):
    """Figures of a 30 s recording that shows shown_tick(n) in frame n."""
    return analyze_video([shown_tick(n) for n in range(900)], 0, 1, 29)


def test_video_faults_are_measured():
    assert read_counter(counter_frame(1234)) == 1234
    clean, _ = video(lambda n: 2 * n - 12)
    assert (round(clean["fps"]), clean["repeated"], clean["missing"], round(clean["delay_ms"])) == (30, 0, 0, 200)
    frozen, _ = video(lambda n: 2 * (300 if 300 <= n < 315 else n))
    assert (round(frozen["freeze_ms"]), frozen["repeated"], frozen["missing"]) == (500, 14, 14)
    assert video(lambda n: 2 * n * 0.99)[0]["delay_growth_ms"] == pytest.approx(230, abs=15)


@pytest.mark.parametrize("late", [0, 0.12, -0.08])
def test_sound_offset_and_silence_are_measured(late):
    def sample(at):
        t = at - 0.2 - late
        beep = 0.5 * math.sin(2 * math.pi * t * (800 + 150 * (t // 0.6 % 16))) if t % 0.6 < 0.06 else 0
        return 0 if 8 <= at < 8.1 else int(32000 * (beep + 0.05 * math.sin(400 * math.pi * t)))
    sound = analyze_audio([sample(i / 8000) for i in range(160000)], 0, 1, 19, video(lambda n: 2 * n - 12)[1])
    assert sound["av_ms"] == pytest.approx(late * 1000, abs=6)
    assert sound["silence_ms"] == pytest.approx(100, abs=10)


def test_link_loses_the_same_packets_every_time():
    def lost(seed, spacing, first_number):
        link = Link(9, seed, loss=0.02, stalls=[(2, 0.5)])
        packets = (struct.pack(">I", first_number + n) for n in range(4000))
        return {n for n, packet in enumerate(packets) if link.deliver_at(packet, True, 100 + n * spacing) is None}
    once = lost(1, 0.001, 50)
    assert set(range(2000, 2499)) <= once and 540 < len(once) < 620
    assert len(once ^ lost(1, 0.001001, 7000)) < 10  # Another start number and other timing.
    assert once != lost(2, 0.001, 50)
