"""Exercise FFmpeg's probe behaviour on a non-seekable Android-style feed."""
import shutil
import subprocess

import pytest

from _helpers import read_text
from tools.benchmark_stream_start import first_frame
from tools.srt_timeout_probe import ReceiverProgress


def test_obs_keeps_initial_keyframe():
    source = read_text("obs-plugin/src/openstream-source.cpp")
    assert '"nobuffer"' not in source


def test_non_seekable_probe_decodes_first_gop():
    ffmpeg = shutil.which("ffmpeg")
    if not ffmpeg or "libx264" not in subprocess.check_output(
        [ffmpeg, "-hide_banner", "-encoders"], text=True
    ):
        pytest.skip("FFmpeg with libx264 is required")
    pts, _ = first_frame(ffmpeg, discard_probe=False, paced=False)
    assert pts < 1 / 30


def test_outage_probe_only_counts_matching_pictures_in_order():
    progress = ReceiverProgress({"initial": 1, "clean": 4})
    progress.update_from_line("0, 0, 0, 1, 86400, initial")
    progress.update_from_line("0, 1, 1, 1, 86400, damaged")
    assert progress.frame() == 1
    progress.update_from_line("0, 3, 3, 1, 86400, clean")
    progress.update_from_line("0, 0, 0, 1, 86400, initial")
    assert progress.frame() == 4
