"""Cross-camera integration contracts. Timing behavior runs in test_contracts.cpp."""
from pathlib import Path

from _helpers import obs_source

ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / "obs-plugin" / "src"
SOURCE = obs_source()
DOCK = (SRC / "openstream-dock.cpp").read_text(encoding="utf-8")


def test_ingress_timing_and_iso_precede_shared_decode_queue():
    decoder = SOURCE.split("uint64_t decode_packets(", 1)[1].split("void openstream_worker", 1)[0]
    enqueue = decoder.index("pending.push(")
    for marker in ("iso_recorder.push_packet(packet.get(), true)",
                   "iso_recorder.push_packet(packet.get(), false)",
                   "parse_openstream_capture_sei", "camera_sync.update"):
        assert decoder.index(marker) < enqueue
    assert enqueue < decoder.index("avcodec_send_packet(video_decoder_ctx")
    assert enqueue < decoder.index("avcodec_send_packet(audio_decoder_ctx")
    assert "camera_sync.remove(source)" in decoder
    queue = (SRC / "playback-queue.hpp").read_text(encoding="utf-8")
    assert "bytes_ < 32 * 1024 * 1024" in queue and "items_.size() < 256" in queue


def test_ingress_can_block_while_decoder_drains_until_eof():
    ingress, playback = SOURCE.split("std::thread ingress(", 1)[1].split("pending.close();", 1)
    assert "av_read_frame(" in ingress and "pending.push(" in ingress
    assert playback.index("pending.take(") < playback.index("drain_video();") < playback.index("ingress.join()")


def test_both_streams_share_mapping_before_delay():
    assert "presentation(frame.get(), video_time_base" in SOURCE
    assert "presentation(audio_frame.get(), audio_time_base" in SOURCE
    assert "media_clock.map(*pts, arrival_ns" in SOURCE
    assert "if (!mapped) return std::nullopt;" in SOURCE
    assert SOURCE.count("if (!timestamp) {") >= 2
    assert "MediaClock::present(*mapped, delay_ns)" in SOURCE


def test_dock_persists_independent_settings_and_reports_delay():
    for key in ("auto_sync", "manual_sync_ms"):
        assert SOURCE.count(f'"{key}"') >= 3
    for marker in ("Auto Sync", "Manual Offset (ms)", "Sync delay", "sync.latency_ms",
                   "openstream_set_camera_alignment", "QSignalBlocker block_manual"):
        assert marker in DOCK


def test_clock_response_supplies_optional_transport_fallback():
    phone = (ROOT / "android/app/src/main/java/dev/openstream/app/control/CameraControlServer.kt").read_text(
        encoding="utf-8")
    for key in ("srtRttMs", "srtSendBufferMs"):
        assert f'.put("{key}"' in phone
        assert f'control_json_value(response, "{key}")' in SOURCE
    assert "measured ? measured_ms : estimate" in SOURCE
    assert "buffer_ms = effective_latency_ms" in SOURCE
