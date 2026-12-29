"""End-to-end contracts for Audio-Only (Mic Only) MPEG-TS muxing, OBS decode, and Android FGS lifecycle."""
import json
import shutil
import subprocess

import pytest

from _helpers import block_after, obs_source, read_text as read


def test_mpegts_muxer_emits_audio_only_pmt_with_audio_pcr() -> None:
    native = read("android/app/src/main/cpp/openstream_srt.cpp")
    pmt = block_after(native, "void writePmt(std::vector<uint8_t> &output)")
    audio_mux = block_after(native, "muxAudioAccessUnit(")

    assert "const uint16_t sectionLength = audioOnly_ ? 18 : 23;" in pmt
    assert "const uint16_t pcrPid = audioOnly_ ? kAudioPid : kVideoPid;" in pmt
    assert "if (!audioOnly_)" in pmt
    assert "audioOnly_ ? std::optional<uint64_t>(pts) : std::nullopt" in audio_mux
    assert "Java_dev_openstream_app_stream_SrtNativeBridge_nativeSetAudioOnly" in native


def test_obs_receiver_supports_audio_only_and_syncs_both_profile_states() -> None:
    source = obs_source()
    assert "apply_mic_only_profile(" in source
    assert "if (!apply_mic_only_profile(" in source
    assert "previous_audio_only" in source
    assert "const bool has_video = video_stream_index >= 0 && video_decoder_ctx != nullptr;" in source
    assert "const bool has_audio = audio_stream_index >= 0 && audio_decoder_ctx != nullptr;" in source
    assert "if (!has_video && !has_audio)" in source
    assert 'set_slot_status(ctx, "Live (Audio Only)")' in source
    assert "ctx->clear_video();" in source
    clear = source.split("void clear_video()", 1)[1].split("}", 1)[0]
    assert "video_pacer.clear();" in clear
    assert "obs_source_output_video(source, nullptr);" in clear
    assert "requiresForeground" in source
    assert "renegotiate_requested" in source


def test_android_mic_only_never_starts_fgs_from_on_stop_and_requires_applied_ack() -> None:
    main = read("android/app/src/main/java/dev/openstream/app/MainActivity.kt")
    service = read("android/app/src/main/java/dev/openstream/app/audio/MicOnlyService.kt")
    control = read("android/app/src/main/java/dev/openstream/app/control/CameraControlServer.kt")

    on_stop = main[main.index("override fun onStop()") : main.index("override fun onDestroy()")]
    assert "startForegroundService" not in on_stop
    assert "startAndConfirm" not in on_stop
    assert "MicOnlyService.updateNotification(" in on_stop

    assert "ForegroundServiceStartNotAllowedException" in service
    assert "RetainedSession" in service
    assert "startAndConfirm(" in service
    assert "updateNotification(" in service
    assert "MicOnlyPrecheck(readyToPromote = true)" in main
    assert "OpenStreamMicOnlyPromote" in main
    assert "OpenStreamActivityDestroy" in main

    camera = read("android/app/src/main/java/dev/openstream/app/camera/Camera2Controller.kt")
    assert "failedCameraIds.add(failedCameraId)" in camera
    assert "activeRequestTemplate" in camera

    assert '"/mic-only"' in control
    assert '"applied"' in control
    assert '"requiresForeground"' in control
    assert "val statusCode = if (result.applied) 200 else 409" in control


def test_audio_only_mpegts_muxer_produces_valid_audio_only_stream(tmp_path) -> None:
    for tool in ("ffmpeg", "ffprobe", "g++"):
        if not shutil.which(tool):
            pytest.skip(f"requires {tool}")

    adts_path = tmp_path / "tone.aac"
    subprocess.run(
        [
            "ffmpeg", "-v", "error", "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=0.35",
            "-ac", "1", "-c:a", "aac", "-b:a", "128k", "-f", "adts", str(adts_path),
        ],
        check=True,
        timeout=30,
    )
    media = read("android/app/src/main/cpp/openstream_srt.cpp")
    media = media[media.index("enum class VideoCodec") : media.index("struct SrtUrl")]
    cpp = tmp_path / "audio_only_mux.cpp"
    cpp.write_text(
        r"""
#include <algorithm>
#include <array>
#include <cassert>
#include <cstdint>
#include <fstream>
#include <iterator>
#include <map>
#include <optional>
#include <string>
#include <utility>
#include <vector>
constexpr int kAudioSampleRate = 48000;
constexpr int kAudioChannelCount = 1;
"""
        + media
        + r"""
int main(int argc, char **argv) {
  std::ifstream input(argv[1], std::ios::binary);
  std::vector<uint8_t> bytes((std::istreambuf_iterator<char>(input)), {});
  std::ofstream output(argv[2], std::ios::binary);
  MpegTsMuxer mux(VideoCodec::Avc, true);
  size_t offset = 0;
  int64_t frameIndex = 0;
  std::vector<uint8_t> asc{0x11, 0x88};  // AAC-LC 48kHz mono
  while (offset + 7 <= bytes.size()) {
    assert(bytes[offset] == 0xff && (bytes[offset + 1] & 0xf0) == 0xf0);
    const size_t frameLen =
        ((static_cast<size_t>(bytes[offset + 3] & 0x03)) << 11) |
        (static_cast<size_t>(bytes[offset + 4]) << 3) |
        ((static_cast<size_t>(bytes[offset + 5]) >> 5) & 0x07);
    assert(frameLen >= 7 && offset + frameLen <= bytes.size());
    std::vector<uint8_t> frame(bytes.begin() + offset, bytes.begin() + offset + frameLen);
    auto ts = mux.muxAudioAccessUnit(frame, asc, frameIndex * 21333);
    assert(ts.size() % 188 == 0);
    output.write(reinterpret_cast<char *>(ts.data()), ts.size());
    offset += frameLen;
    ++frameIndex;
  }
  assert(frameIndex >= 10);
  return 0;
}
""",
        encoding="utf-8",
    )
    exe = tmp_path / "audio_only_mux"
    ts_path = tmp_path / "audio_only.ts"
    subprocess.run(["g++", "-std=c++20", "-O2", str(cpp), "-o", str(exe)], check=True)
    subprocess.run([str(exe), str(adts_path), str(ts_path)], check=True)

    probe = json.loads(
        subprocess.check_output(
            ["ffprobe", "-v", "error", "-show_streams", "-show_programs", "-of", "json", str(ts_path)]
        )
    )
    streams = probe["streams"]
    assert len(streams) == 1
    assert streams[0]["codec_type"] == "audio"
    assert streams[0]["codec_name"] == "aac"
    assert int(streams[0]["sample_rate"]) == 48000
    assert int(streams[0]["channels"]) == 1
    assert probe["programs"][0]["pcr_pid"] == 0x102
