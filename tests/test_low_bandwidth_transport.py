"""Verify low-bandwidth, weak-signal, and low-latency transport optimizations."""
import shutil
import subprocess

import pytest

from _helpers import read_text


def test_native_sender_low_bandwidth_shedding_coalescing_and_rich_telemetry(tmp_path):
    compiler = shutil.which("g++") or shutil.which("clang++")
    pkg_config = shutil.which("pkg-config")
    if not compiler or not pkg_config:
        pytest.skip("native transport check requires a compiler and pkg-config")
    flags = subprocess.run([pkg_config, "--cflags", "--libs", "srt"], capture_output=True, text=True)
    if flags.returncode:
        pytest.skip("native transport check requires host libsrt development files")

    production = read_text("android/app/src/main/cpp/openstream_srt.cpp")
    sender = production[production.index("struct SrtUrl") : production.index("struct StreamState")]
    harness = r'''
#include <srt/srt.h>
#include <arpa/inet.h>
#include <netdb.h>
#include <net/if.h>
#include <unistd.h>
#include <algorithm>
#include <array>
#include <atomic>
#include <cassert>
#include <charconv>
#include <chrono>
#include <condition_variable>
#include <cstdint>
#include <cstring>
#include <deque>
#include <iostream>
#include <map>
#include <mutex>
#include <optional>
#include <string>
#include <thread>
#include <vector>
#define OPENSTREAM_HAVE_LIBSRT 1
using jlong = int64_t;
#define ANDROID_LOG_INFO 1
#define ANDROID_LOG_WARN 2
#define ANDROID_LOG_ERROR 3
int __android_log_print(int, const char*, const char*, ...) { return 0; }
void logInfo(const char*) {}
void logError(const char*) {}
constexpr const char* kTag = "test";
constexpr int kMinSrtLatencyMs = 40, kMaxSrtLatencyMs = 1000, kListenerAcceptPollMs = 100;
''' + sender + r'''
int main() {
  // 1. Latency clamp allows ultra-low LAN (40 ms) and poor-signal Wi-Fi (1000 ms).
  assert(parseSrtUrl("srt://127.0.0.1:9100?latency=40")->latencyMs == 40);
  assert(parseSrtUrl("srt://127.0.0.1:9100?latency=20")->latencyMs == 40);
  assert(parseSrtUrl("srt://127.0.0.1:9100?latency=600")->latencyMs == 600);
  assert(parseSrtUrl("srt://127.0.0.1:9100?latency=2000")->latencyMs == 1000);

  // 2. Real loopback SRT session: verify 11-element rich telemetry and wireless tuning.
  NativeSender sender;
  sender.initializeRuntime();
  const auto listener = srt_create_socket();
  assert(listener != SRT_INVALID_SOCK);
  int latency = 80;
  srt_setsockopt(listener, 0, SRTO_LATENCY, &latency, sizeof(latency));
  sockaddr_in address{};
  address.sin_family = AF_INET;
  assert(inet_pton(AF_INET, "127.0.0.1", &address.sin_addr) == 1);
  assert(srt_bind(listener, reinterpret_cast<sockaddr*>(&address), sizeof(address)) == 0);
  int length = sizeof(address);
  assert(srt_getsockname(listener, reinterpret_cast<sockaddr*>(&address), &length) == 0);
  assert(srt_listen(listener, 1) == 0);

  sender.advanceLifecycleGeneration(1);
  const auto url = "srt://127.0.0.1:" + std::to_string(ntohs(address.sin_port)) + "?latency=80";
  assert(sender.connect(url, 1));

  sockaddr_storage peer{};
  int peerLength = sizeof(peer);
  const auto receiver = srt_accept(listener, reinterpret_cast<sockaddr*>(&peer), &peerLength);
  assert(receiver != SRT_INVALID_SOCK);
  int rcvTimeout = 2000;
  assert(srt_setsockopt(receiver, 0, SRTO_RCVTIMEO, &rcvTimeout, sizeof(rcvTimeout)) == 0);

  // 3. Push burst of small 188-byte TS chunks and verify all bytes arrive cleanly
  // with strictly continuous wire continuity counters per PID.
  const int smallPackets = 14;  // 14 * 188 = 2632 bytes = 2 full 1316-byte SRT datagrams
  for (int i = 0; i < smallPackets; ++i) {
    std::vector<uint8_t> pkt(188, static_cast<uint8_t>(0x47));
    pkt[1] = 0x01;
    pkt[2] = (i % 2 == 1) ? 0x02 : 0x01; // video PID 0x101, audio PID 0x102
    pkt[3] = static_cast<uint8_t>(0x10 | ((i * 5) & 0x0f)); // scrambled input CC
    assert(sender.sendMedia(std::move(pkt), i == 0, i % 2 == 1, i * 33333));
  }
  std::vector<uint8_t> receivedBytes;
  receivedBytes.reserve(static_cast<size_t>(smallPackets * 188));
  int datagrams = 0;
  std::array<char, 1500> buf{};
  while (receivedBytes.size() < static_cast<size_t>(smallPackets * 188)) {
    const int n = srt_recvmsg(receiver, buf.data(), buf.size());
    assert(n > 0);
    receivedBytes.insert(receivedBytes.end(), buf.begin(), buf.begin() + n);
    ++datagrams;
  }
  assert(receivedBytes.size() == static_cast<size_t>(smallPackets * 188));
  assert(datagrams <= smallPackets);
  // Verify wire continuity counters are strictly monotonic mod 16 per PID!
  std::map<uint16_t, uint8_t> expectedCc;
  for (size_t pos = 0; pos + 188 <= receivedBytes.size(); pos += 188) {
    assert(receivedBytes[pos] == 0x47);
    const uint16_t pid = static_cast<uint16_t>(((receivedBytes[pos + 1] & 0x1fu) << 8u) | receivedBytes[pos + 2]);
    const uint8_t cc = receivedBytes[pos + 3] & 0x0fu;
    assert(cc == (expectedCc[pid] & 0x0fu));
    expectedCc[pid] = static_cast<uint8_t>((expectedCc[pid] + 1u) & 0x0fu);
  }

  // 4. Verify 12-element rich telemetry is populated (including waitingForKeyframe flag).
  const auto stats = sender.telemetry();
  assert(stats.has_value());
  assert(stats->size() == 12);
  assert((*stats)[0] >= 1);    // pktSentTotal
  assert((*stats)[7] >= 0);    // mbpsBandwidth
  assert((*stats)[8] >= 0);    // mbpsSendRate
  assert((*stats)[9] >= 0);    // pktSndDropTotal
  assert((*stats)[10] == 0);   // droppedFrames_ (no congestion yet)
  assert((*stats)[11] == 0.0); // waitingForKeyframe_ == false

  // 5. Verify GOP-clean P-frame shedding keeps the session ALIVE under burst overload,
  // sets waitingForKeyframe_ == true (stats[11] == 1.0) so no zombie P-frames are sent,
  // and clears waitingForKeyframe_ once a recovery keyframe arrives.
  for (int i = 0; i < 12; ++i) {
    std::vector<uint8_t> pframe(100 * 1024, 0x47);
    assert(sender.sendMedia(std::move(pframe), /*keyFrame=*/false, /*isAudio=*/false, (i + 1) * 33333));
  }
  const auto duringCongestion = sender.telemetry();
  assert(duringCongestion.has_value());
  assert((*duringCongestion)[10] > 0);
  assert((*duringCongestion)[11] == 1.0); // waitingForKeyframe_ armed!
  assert(sender.isWaitingForKeyframe());

  // Audio and a fresh keyframe must still succeed without tearing down the session.
  std::vector<uint8_t> audio(376, 0x47);
  assert(sender.sendMedia(std::move(audio), false, true, 400000));
  std::vector<uint8_t> keyframe(64 * 1024, 0x47);
  assert(sender.sendMedia(std::move(keyframe), true, false, 433333));

  const auto afterBurst = sender.telemetry();
  assert(afterBurst.has_value());
  assert((*afterBurst)[11] == 0.0); // cleared cleanly by recovery keyframe!
  assert(!sender.isWaitingForKeyframe());
  std::cout << "OK datagrams=" << datagrams
            << " shedFrames=" << (*afterBurst)[10]
            << " estBwMbps=" << (*afterBurst)[7] << "\n";

  sender.disconnect();
  srt_close(receiver);
  srt_close(listener);
  return 0;
}
'''
    source = tmp_path / "low_bw_test.cpp"
    binary = tmp_path / "low_bw_test"
    source.write_text(harness)
    subprocess.run(
        [compiler, "-std=c++20", "-O2", "-pthread", str(source), "-o", str(binary), *flags.stdout.split()],
        check=True,
        capture_output=True,
    )
    proc = subprocess.run([str(binary)], check=True, capture_output=True, text=True, timeout=15)
    assert "OK " in proc.stdout


def test_obs_low_bandwidth_decoder_and_srt_options():
    source = read_text("obs-plugin/src/openstream-source.cpp")
    assert 'av_dict_set(&options, "probesize", "65536", 0);' in source
    assert 'av_dict_set(&options, "analyzeduration", "250000", 0);' in source
    assert 'av_dict_set(&options, "fpsprobesize", "0", 0);' in source
    assert 'av_dict_set(&options, "max_delay", "0", 0);' in source
    assert 'av_dict_set(&options, "tlpktdrop", "1", 0);' in source
    assert 'av_dict_set(&options, "nakreport", "1", 0);' in source
    assert 'av_dict_set_int(&options, "oheadbw", 30, 0);' in source
    assert 'av_dict_set_int(&options, "lossmaxttl", 10, 0);' in source
    assert 'av_dict_set_int(&options, "iptos", 0x88, 0);' in source
    assert "static_cast<int64_t>(effective_latency_ms) * 1000LL" in source
    assert "codec_ctx->thread_type = FF_THREAD_SLICE;" in source
    assert "codec_ctx->flags2 |= AV_CODEC_FLAG2_FAST;" in source
    assert "FF_EC_GUESS_MVS | FF_EC_DEBLOCK" in source
    assert "av_hwframe_transfer_data(" in source
    assert "av_frame_copy_props(" in source
    assert 'queue_control_command(ctx, "/keyframe", "{}")' in source
    assert "AV_FRAME_FLAG_CORRUPT" in source
    assert "AV_PKT_FLAG_CORRUPT" in source
    assert "quarantine_next_video_packet" in source
    assert "avcodec_flush_buffers(" in source
    assert "AV_EF_CAREFUL | AV_EF_BITSTREAM | AV_EF_BUFFER" in source
    assert "obs_source_set_async_unbuffered(ctx->source, true)" in source
    assert "awaiting_clean_keyframe" in source
    assert "TCP_NODELAY" in source


def test_android_low_bandwidth_stack_contracts():
    abr = read_text("android/app/src/main/java/dev/openstream/app/stream/AdaptiveBitrateController.kt")
    srt = read_text("android/app/src/main/cpp/openstream_srt.cpp")
    main = read_text("android/app/src/main/java/dev/openstream/app/MainActivity.kt")
    encoder = read_text("android/app/src/main/java/dev/openstream/app/encoder/MediaCodecVideoEncoder.kt")
    audio = read_text("android/app/src/main/java/dev/openstream/app/encoder/MediaCodecAudioEncoder.kt")
    camera = read_text("android/app/src/main/java/dev/openstream/app/camera/Camera2Controller.kt")
    control = read_text("android/app/src/main/java/dev/openstream/app/control/CameraControlServer.kt")
    config = read_text("android/app/src/main/java/dev/openstream/app/stream/StreamConfig.kt")

    assert "minOf(250_000, maxBitrate)" in abr
    assert "MIN_SAMPLE_INTERVAL_MS = 250L" in abr
    assert "MIN_LOSS_WINDOW_PACKETS = 20L" in abr
    assert "LOW_FPS_SUSTAINED_SAMPLES = 3" in abr
    assert "flushCoalesceTailIfIdle(" in srt
    assert "excessBufferMs" in abr
    assert "requestKeyframe" in abr
    assert "needsKeyframe" in abr
    assert "targetFps" in abr
    assert "WIFI_MODE_FULL_LOW_LATENCY" in main
    assert "ABR_POLL_MS = 250L" in main
    assert "camera.setDynamicFps" in main
    assert "onRequestKeyframe" in main
    assert "minOf(streamConfig.bitrate, requestedBps ?: streamConfig.bitrate)" in main
    assert "encoder.resolvedCodecMime()" in main
    assert "CodecPreference.HevcSdr" in encoder
    assert "AVCProfileHigh" in encoder
    assert "KEY_LEVEL" in encoder
    assert "COLOR_STANDARD_BT709" in encoder
    assert "FEATURE_QpBounds" in encoder
    assert "KEY_VIDEO_QP_I_MIN" in encoder
    assert "AAC_LC_FRAME_SAMPLES = 1024" in audio
    assert "LENS_OPTICAL_STABILIZATION_MODE_ON" in camera
    assert "NOISE_REDUCTION_MODE_FAST" in camera
    assert "EDGE_MODE_FAST" in camera
    assert 'path == "/keyframe"' in control
    assert "client.tcpNoDelay = true" in control
    assert "VideoQuality.LowBandwidth" in config
    assert "VideoQuality.UltraLow" in config
    assert "width = 848" in config
    assert "audioBitrate = 56_000" in config


def test_capture_timestamp_sei_roundtrip_h264_and_hevc(tmp_path):
    """Feature #5: Verify production MpegTsMuxer SEI embeds exact timestamps and OBS parser recovers them."""
    compiler = shutil.which("g++") or shutil.which("clang++")
    if not compiler:
        pytest.skip("SEI round-trip test requires a C++ compiler")

    android_src = read_text("android/app/src/main/cpp/openstream_srt.cpp")
    obs_src = read_text("obs-plugin/src/openstream-source.cpp")

    mux_slice = android_src[android_src.index("enum class VideoCodec") : android_src.index("struct SrtUrl")]
    sei_start = obs_src.index("struct OpenStreamCaptureSei")
    sei_end = obs_src.index("// Runs a 5-sample NTP-style", sei_start)
    obs_sei_slice = obs_src[sei_start:sei_end]

    harness = r'''
#include <algorithm>
#include <array>
#include <cassert>
#include <cstdint>
#include <cstring>
#include <iostream>
#include <map>
#include <optional>
#include <string>
#include <utility>
#include <vector>
constexpr int kAudioSampleRate = 48000;
constexpr int kAudioChannelCount = 1;
''' + mux_slice + "\n" + obs_sei_slice + r'''
// Reassemble video PID 0x101 PES elementary stream payload from TS packets.
static std::vector<uint8_t> extractEsFromTs(const std::vector<uint8_t>& ts) {
  std::vector<uint8_t> pes;
  for (size_t pos = 0; pos + 188 <= ts.size(); pos += 188) {
    assert(ts[pos] == 0x47);
    const uint16_t pid = static_cast<uint16_t>(((ts[pos + 1] & 0x1fu) << 8u) | ts[pos + 2]);
    if (pid != 0x101) continue;
    const uint8_t afc = (ts[pos + 3] >> 4u) & 0x03u;
    size_t off = 4;
    if (afc == 3) off += 1 + ts[pos + 4];
    if (off < 188) pes.insert(pes.end(), ts.begin() + pos + off, ts.begin() + pos + 188);
  }
  assert(pes.size() > 14 && pes[0] == 0x00 && pes[1] == 0x00 && pes[2] == 0x01 && pes[3] == 0xe0);
  const size_t headerLen = 9 + pes[8];
  return std::vector<uint8_t>(pes.begin() + headerLen, pes.end());
}

int main() {
  // Include timestamps containing 0x00 0x00 0x01 and 0x00 0x00 0x03 to stress emulation prevention!
  const uint64_t timestamps[] = {
      1234567890123ULL,
      0x0000000100000003ULL,
      0x0000010000020000ULL,
  };
  for (VideoCodec codec : {VideoCodec::Avc, VideoCodec::Hevc}) {
    MpegTsMuxer mux(codec);
    std::vector<uint8_t> cfg = {0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1e};
    std::vector<uint8_t> slice = {0, 0, 0, 1, 0x65, 0x88, 0x84, 0x21, 0xff};
    for (uint32_t i = 0; i < 3; ++i) {
      auto ts = mux.muxAccessUnit(slice, static_cast<int64_t>(timestamps[i]), i == 0, i == 0 ? &cfg : nullptr);
      auto es = extractEsFromTs(ts);
      auto sei = parse_openstream_capture_sei(es.data(), es.size());
      assert(sei.has_value());
      assert(sei->capture_time_us == timestamps[i]);
      assert(sei->sequence == i);
      assert(sei->flags == (i == 0 ? 1u : 0u));
    }
  }
  std::cout << "SEI_OK\n";
  return 0;
}
'''
    src = tmp_path / "sei_test.cpp"
    exe = tmp_path / "sei_test"
    src.write_text(harness)
    subprocess.run([compiler, "-std=c++20", "-O2", str(src), "-o", str(exe)], check=True, capture_output=True)
    proc = subprocess.run([str(exe)], check=True, capture_output=True, text=True, timeout=10)
    assert "SEI_OK" in proc.stdout


def test_native_srt_multipath_backup_bonding_and_fallback(tmp_path):
    """Feature #4: Verify libsrt 1.5.7 SRT_GTYPE_BACKUP group connect + graceful fallback."""
    compiler = shutil.which("g++") or shutil.which("clang++")
    pkg_config = shutil.which("pkg-config")
    if not compiler or not pkg_config:
        pytest.skip("SRT bonding check requires compiler and pkg-config")
    flags = subprocess.run([pkg_config, "--cflags", "--libs", "srt"], capture_output=True, text=True)
    if flags.returncode:
        pytest.skip("SRT bonding check requires host libsrt development files")

    production = read_text("android/app/src/main/cpp/openstream_srt.cpp")
    sender = production[production.index("struct SrtUrl") : production.index("struct StreamState")]
    harness = r'''
#include <srt/srt.h>
#include <arpa/inet.h>
#include <netdb.h>
#include <net/if.h>
#include <unistd.h>
#include <algorithm>
#include <array>
#include <atomic>
#include <cassert>
#include <charconv>
#include <chrono>
#include <condition_variable>
#include <cstdint>
#include <cstring>
#include <deque>
#include <iostream>
#include <map>
#include <mutex>
#include <optional>
#include <string>
#include <thread>
#include <vector>
#define OPENSTREAM_HAVE_LIBSRT 1
using jlong = int64_t;
#define ANDROID_LOG_INFO 1
#define ANDROID_LOG_WARN 2
#define ANDROID_LOG_ERROR 3
int __android_log_print(int, const char*, const char*, ...) { return 0; }
void logInfo(const char*) {}
void logError(const char*) {}
constexpr const char* kTag = "test";
constexpr int kMinSrtLatencyMs = 40, kMaxSrtLatencyMs = 1000, kListenerAcceptPollMs = 100;
''' + sender + r'''
int main() {
  // 1. Verify URL parser extracts bonding params cleanly.
  auto parsed = parseSrtUrl("srt://127.0.0.1:9100?latency=80&bonding=backup&backupaddr=127.0.0.1&backupport=9102");
  assert(parsed.has_value());
  assert(parsed->bondingMode == "backup");
  assert(parsed->backupAddress == "127.0.0.1");
  assert(parsed->backupPort == "9102");

  NativeSender sender;
  sender.initializeRuntime();
  sender.setBondingApi(NativeSender::BondingApi{
      &srt_create_group, &srt_connect_group, &srt_prepare_endpoint});

  // 2. Test live multi-path hot failover: connect primary -> kill primary link ->
  //    verify NativeSender seamlessly fails over to backup listener & delivers packets!
  auto makeListener = [](uint16_t &outPort, bool tryGroup) -> SRTSOCKET {
    SRTSOCKET l = srt_create_socket();
    assert(l != SRT_INVALID_SOCK);
    if (tryGroup) {
      int yes = 1;
      srt_setsockopt(l, 0, SRTO_GROUPCONNECT, &yes, sizeof yes);
    }
    int lat = 80;
    srt_setsockopt(l, 0, SRTO_LATENCY, &lat, sizeof lat);
    sockaddr_in addr{};
    addr.sin_family = AF_INET;
    inet_pton(AF_INET, "127.0.0.1", &addr.sin_addr);
    assert(srt_bind(l, reinterpret_cast<sockaddr*>(&addr), sizeof addr) == 0);
    int addrLen = sizeof addr;
    assert(srt_getsockname(l, reinterpret_cast<sockaddr*>(&addr), &addrLen) == 0);
    assert(srt_listen(l, 4) == 0);
    outPort = ntohs(addr.sin_port);
    return l;
  };

  uint16_t primaryPort = 0, backupPort = 0;
  SRTSOCKET primaryListener = makeListener(primaryPort, false);
  SRTSOCKET backupListener = makeListener(backupPort, false);

  SRTSOCKET primaryRx = SRT_INVALID_SOCK;
  SRTSOCKET backupRx = SRT_INVALID_SOCK;
  std::thread acceptPrimary([&]() {
    sockaddr_storage peer{}; int len = sizeof peer;
    primaryRx = srt_accept(primaryListener, reinterpret_cast<sockaddr*>(&peer), &len);
  });
  std::thread acceptBackup([&]() {
    sockaddr_storage peer{}; int len = sizeof peer;
    backupRx = srt_accept(backupListener, reinterpret_cast<sockaddr*>(&peer), &len);
  });

  sender.advanceLifecycleGeneration(1);
  const std::string bondUrl = "srt://127.0.0.1:" + std::to_string(primaryPort) +
      "?latency=80&bonding=backup&backupaddr=127.0.0.1&backupport=" + std::to_string(backupPort);
  assert(sender.connect(bondUrl, 1));
  acceptPrimary.join();
  assert(primaryRx != SRT_INVALID_SOCK);

  int rcvTimeout = 2000;
  srt_setsockopt(primaryRx, 0, SRTO_RCVTIMEO, &rcvTimeout, sizeof rcvTimeout);
  std::vector<uint8_t> pkt1(1316, 0x47);
  pkt1[1] = 0x01; pkt1[2] = 0x01; pkt1[3] = 0x10;
  assert(sender.sendMedia(std::move(pkt1), true, false, 100000));
  std::array<char, 1500> rx{};
  assert(srt_recvmsg(primaryRx, rx.data(), rx.size()) == 1316);

  // Kill primary link mid-stream to simulate walking out of Wi-Fi range!
  srt_close(primaryRx);
  srt_close(primaryListener);
  std::this_thread::sleep_for(std::chrono::milliseconds(100));

  // Subsequent multi-chunk 3,948-byte (3 * 1316 B) access unit must fail over
  // automatically onto the backup route and deliver ALL 3,948 bytes cleanly!
  std::vector<uint8_t> bigAu(3 * 1316, 0x47);
  for (size_t pos = 0; pos < bigAu.size(); pos += 188) {
    bigAu[pos] = 0x47;
    bigAu[pos + 1] = 0x01;
    bigAu[pos + 2] = 0x01;
    bigAu[pos + 3] = static_cast<uint8_t>(0x10 | ((pos / 188) & 0x0f));
  }
  assert(sender.sendMedia(std::move(bigAu), true, false, 133333));
  acceptBackup.join();
  assert(backupRx != SRT_INVALID_SOCK);
  srt_setsockopt(backupRx, 0, SRTO_RCVTIMEO, &rcvTimeout, sizeof rcvTimeout);
  std::vector<uint8_t> backupReceived;
  backupReceived.reserve(3 * 1316);
  while (backupReceived.size() < 3 * 1316) {
    const int n = srt_recvmsg(backupRx, rx.data(), rx.size());
    assert(n > 0);
    backupReceived.insert(backupReceived.end(), rx.begin(), rx.begin() + n);
  }
  assert(backupReceived.size() == 3 * 1316);
  // Verify strictly monotonic per-PID MPEG-TS continuity counters (0,1,2... mod 16)
  // across ALL 21 TS packets on the backup link so FFmpeg sees 0 continuity errors!
  std::map<uint16_t, uint8_t> expectedCc;
  for (size_t pos = 0; pos + 188 <= backupReceived.size(); pos += 188) {
    assert(backupReceived[pos] == 0x47);
    const uint16_t pid = static_cast<uint16_t>(
        ((backupReceived[pos + 1] & 0x1fu) << 8u) | backupReceived[pos + 2]);
    const uint8_t cc = backupReceived[pos + 3] & 0x0fu;
    assert(cc == (expectedCc[pid] & 0x0fu));
    expectedCc[pid] = static_cast<uint8_t>((expectedCc[pid] + 1u) & 0x0fu);
  }
  // Sender must remain healthy after multi-chunk failover!
  assert(sender.telemetry().has_value());

  sender.disconnect();
  srt_close(backupRx);
  srt_close(backupListener);

  std::cout << "BONDING_OK\n";
  return 0;
}
'''
    src = tmp_path / "bond_test.cpp"
    exe = tmp_path / "bond_test"
    src.write_text(harness)
    subprocess.run([compiler, "-std=c++20", "-O2", "-pthread", str(src), "-o", str(exe), *flags.stdout.split()], check=True, capture_output=True)
    proc = subprocess.run([str(exe)], check=True, capture_output=True, text=True, timeout=15)
    assert "BONDING_OK" in proc.stdout


def test_advanced_features_1_3_4_5_7_contracts():
    obs = read_text("obs-plugin/src/openstream-source.cpp")
    dock = read_text("obs-plugin/src/openstream-dock.cpp")
    control = read_text("android/app/src/main/java/dev/openstream/app/control/CameraControlServer.kt")
    main = read_text("android/app/src/main/java/dev/openstream/app/MainActivity.kt")
    camera = read_text("android/app/src/main/java/dev/openstream/app/camera/Camera2Controller.kt")
    encoder = read_text("android/app/src/main/java/dev/openstream/app/encoder/MediaCodecVideoEncoder.kt")
    scaler = read_text("android/app/src/main/java/dev/openstream/app/encoder/DynamicScaleSurface.kt")
    roi = read_text("android/app/src/main/java/dev/openstream/app/encoder/HeroRoiMapper.kt")
    multipath = read_text("android/app/src/main/java/dev/openstream/app/network/MultiPathNetworkMonitor.kt")
    manifest = read_text("android/app/src/main/AndroidManifest.xml")

    # Feature #1: 1-Click Optical-Acoustic External Mic Auto-Sync
    assert "openstream_calibrate_external_mic_sync" in obs
    assert "obs_source_add_audio_capture_callback" in obs
    assert "obs_source_set_sync_offset" in obs
    assert "openstreamSyncMic" in dock
    assert 'path == "/sync-pulse"' in control
    assert "triggerSyncPulse(" in main

    # Feature #3: Seamless Mid-Stream Dynamic Resolution Scaling
    assert "DynamicScaleSurface" in main
    assert "reconfigureResolution(" in encoder
    assert "swapOutputSurface(" in scaler
    assert "eglPresentationTimeANDROID" in scaler

    # Feature #4: Native libsrt 1.5.7 Multi-Path Bonding
    assert "TRANSPORT_CELLULAR" in multipath
    assert "CHANGE_NETWORK_STATE" in manifest
    assert "MultiPathNetworkMonitor" in main

    # Feature #5: Per-Frame Capture-Timestamp SEI + NTP Control Clock Sync
    assert 'path == "/clock-sync"' in control
    assert "parse_openstream_capture_sei" in obs
    assert "queue_clock_sync" in obs

    # Feature #7: Encoder ROI Face / Hero Subject Priority
    assert "STATISTICS_FACE_DETECT_MODE" in camera
    assert "onHeroFaceDetected" in camera
    assert "FEATURE_Roi" in encoder
    assert "PARAMETER_KEY_QP_OFFSET_RECTS" in encoder
    assert "buildRoiQpOffsetString" in roi
