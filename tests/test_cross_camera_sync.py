"""Cross-camera integration contracts. Timing behavior runs in test_contracts.cpp."""
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / "obs-plugin" / "src"
SOURCE = (SRC / "openstream-source.cpp").read_text(encoding="utf-8")
DOCK = (SRC / "openstream-dock.cpp").read_text(encoding="utf-8")


def test_ingress_timing_and_iso_precede_shared_decode_queue():
    decoder = SOURCE.split("uint64_t decode_packets(", 1)[1].split("void openstream_worker", 1)[0]
    enqueue = decoder.index("pending.push_back")
    for marker in ("iso_recorder.push_packet(packet.get(), true)",
                   "iso_recorder.push_packet(packet.get(), false)",
                   "parse_openstream_capture_sei", "camera_sync.update"):
        assert decoder.index(marker) < enqueue
    assert enqueue < decoder.index("avcodec_send_packet(video_decoder_ctx")
    assert enqueue < decoder.index("avcodec_send_packet(audio_decoder_ctx")
    assert "camera_sync.remove(source)" in decoder
    assert "pending_bytes >=" in decoder and "pending.size() >=" in decoder


def test_both_streams_share_mapping_before_delay():
    assert "presentation(frame.get(), video_stream" in SOURCE
    assert "presentation(audio_frame.get(), audio_stream" in SOURCE
    assert "media_clock.map(*pts, arrival_ns" in SOURCE
    assert "media_clock.reanchor(*pts, arrival_ns" in SOURCE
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
