"""Exercise FFmpeg's probe behaviour on a non-seekable Android-style feed."""
import shutil
import subprocess

import pytest

from _helpers import read_text
from tools.benchmark_stream_start import first_frame


def test_obs_keeps_initial_keyframe():
    source = read_text("obs-plugin/src/openstream-source.cpp")
    assert '"nobuffer"' not in source
    assert 'std::to_string(phone->latency_ms * 1000)' in source
    assert 'std::to_string(ctx->latency_ms * 1000)' in source
    assert 'av_dict_set(&options, "analyzeduration", "250000", 0)' in source
    assert 'av_dict_set(&options, "probesize", "262144", 0)' in source


def test_non_seekable_probe_decodes_first_gop():
    ffmpeg = shutil.which("ffmpeg")
    if not ffmpeg or "libx264" not in subprocess.check_output(
        [ffmpeg, "-hide_banner", "-encoders"], text=True
    ):
        pytest.skip("FFmpeg with libx264 is required")
    pts, _ = first_frame(ffmpeg, discard_probe=False, paced=False)
    assert pts < 1 / 30
