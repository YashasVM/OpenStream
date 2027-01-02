#include "../src/deferred-audio.hpp"
#include "../src/iso-recorder.hpp"
#include "contract_helpers.hpp"

#include <arpa/inet.h>
#include <netinet/in.h>
#include <sys/socket.h>
#include <unistd.h>

#include <atomic>
#include <chrono>
#include <cstring>
#include <filesystem>
#include <iostream>
#include <string>
#include <thread>
#include <vector>

extern "C" {
#include <libavcodec/avcodec.h>
#include <libavformat/avformat.h>
#include <libavutil/avutil.h>
#include <libavutil/channel_layout.h>
#include <libavutil/dict.h>
#include <libavutil/imgutils.h>
#include <libavutil/opt.h>
}

namespace {

namespace fs = std::filesystem;
using namespace openstream::iso;

struct TempDir {
  fs::path path;
  explicit TempDir(const std::string &tag) {
    const auto stamp = std::chrono::steady_clock::now().time_since_epoch().count();
    path = fs::temp_directory_path() / ("openstream_iso_test_" + tag + "_" + std::to_string(stamp));
    fs::create_directories(path);
  }
  ~TempDir() {
    std::error_code ec;
    fs::remove_all(path, ec);
  }
};

std::vector<fs::path> list_files(const fs::path &dir) {
  std::vector<fs::path> files;
  std::error_code ec;
  for (const auto &entry : fs::directory_iterator(dir, ec)) {
    if (entry.is_regular_file(ec)) {
      files.push_back(entry.path());
    }
  }
  std::sort(files.begin(), files.end());
  return files;
}

int pick_free_udp_port() {
  int fd = ::socket(AF_INET, SOCK_DGRAM, 0);
  check(fd >= 0);
  sockaddr_in addr{};
  addr.sin_family = AF_INET;
  addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
  addr.sin_port = 0;
  check(::bind(fd, reinterpret_cast<sockaddr *>(&addr), sizeof(addr)) == 0);
  socklen_t len = sizeof(addr);
  check(::getsockname(fd, reinterpret_cast<sockaddr *>(&addr), &len) == 0);
  const int port = ntohs(addr.sin_port);
  ::close(fd);
  return port;
}

struct EncodedSegment {
  AVCodecID video_codec = AV_CODEC_ID_NONE;
  std::vector<AVPacket *> video_packets;
  std::vector<AVPacket *> audio_packets;

  ~EncodedSegment() {
    for (AVPacket *p : video_packets) av_packet_free(&p);
    for (AVPacket *p : audio_packets) av_packet_free(&p);
  }
};

// Encodes synthetic Annex-B H.264 or HEVC video + ADTS AAC audio (exact format
// emitted by MPEG-TS demuxer on SRT streams) without global headers so SPS/PPS
// (and VPS for HEVC) are strictly in-band on keyframes.
bool encode_annexb_av(AVCodecID video_codec_id, int width, int height,
                      int num_video_frames, int gop_size, int64_t pts_offset_90k,
                      EncodedSegment *out) {
  out->video_codec = video_codec_id;
  const AVCodec *vcodec = avcodec_find_encoder(video_codec_id);
  if (!vcodec) return false;

  AVCodecContext *vctx = avcodec_alloc_context3(vcodec);
  check(vctx != nullptr);
  vctx->width = width;
  vctx->height = height;
  vctx->pix_fmt = AV_PIX_FMT_YUV420P;
  vctx->time_base = AVRational{1, 30};
  vctx->framerate = AVRational{30, 1};
  vctx->gop_size = gop_size;
  vctx->max_b_frames = 0;
  vctx->bit_rate = 400000;
  // Do NOT set AV_CODEC_FLAG_GLOBAL_HEADER: keep SPS/PPS/VPS strictly in-band.
  if (video_codec_id == AV_CODEC_ID_H264) {
    av_opt_set(vctx->priv_data, "preset", "ultrafast", 0);
    av_opt_set(vctx->priv_data, "tune", "zerolatency", 0);
    av_opt_set(vctx->priv_data, "repeat-headers", "1", 0);
  } else if (video_codec_id == AV_CODEC_ID_HEVC) {
    av_opt_set(vctx->priv_data, "preset", "ultrafast", 0);
    av_opt_set(vctx->priv_data, "x265-params", "log-level=error:repeat-headers=1:bframes=0", 0);
  }
  if (avcodec_open2(vctx, vcodec, nullptr) < 0) {
    avcodec_free_context(&vctx);
    return false;
  }

  AVFrame *vframe = av_frame_alloc();
  vframe->format = vctx->pix_fmt;
  vframe->width = width;
  vframe->height = height;
  check(av_frame_get_buffer(vframe, 32) == 0);

  AVPacket *pkt = av_packet_alloc();
  auto drain_video = [&]() {
    while (avcodec_receive_packet(vctx, pkt) == 0) {
      AVPacket *copy = av_packet_alloc();
      check(av_packet_ref(copy, pkt) == 0);
      copy->pts = pts_offset_90k + av_rescale_q(pkt->pts, vctx->time_base, AVRational{1, 90000});
      copy->dts = pts_offset_90k + av_rescale_q(pkt->dts, vctx->time_base, AVRational{1, 90000});
      copy->duration = 3000;
      out->video_packets.push_back(copy);
      av_packet_unref(pkt);
    }
  };

  for (int i = 0; i < num_video_frames; ++i) {
    check(av_frame_make_writable(vframe) == 0);
    for (int y = 0; y < height; ++y) {
      std::memset(vframe->data[0] + y * vframe->linesize[0],
                  static_cast<uint8_t>((i * 7 + y) & 0xFF),
                  static_cast<size_t>(width));
    }
    for (int y = 0; y < height / 2; ++y) {
      std::memset(vframe->data[1] + y * vframe->linesize[1], 128, static_cast<size_t>(width / 2));
      std::memset(vframe->data[2] + y * vframe->linesize[2], 128, static_cast<size_t>(width / 2));
    }
    vframe->pts = i;
    vframe->pict_type = (i % gop_size == 0) ? AV_PICTURE_TYPE_I : AV_PICTURE_TYPE_NONE;
    check(avcodec_send_frame(vctx, vframe) == 0);
    drain_video();
  }
  check(avcodec_send_frame(vctx, nullptr) == 0);
  drain_video();

  av_frame_free(&vframe);
  avcodec_free_context(&vctx);

  // Encode AAC and wrap each frame in a 7-byte ADTS header (just like MPEG-TS).
  const AVCodec *acodec = avcodec_find_encoder(AV_CODEC_ID_AAC);
  if (acodec) {
    AVCodecContext *actx = avcodec_alloc_context3(acodec);
    check(actx != nullptr);
    actx->sample_rate = 48000;
    av_channel_layout_default(&actx->ch_layout, 1);
    actx->sample_fmt = AV_SAMPLE_FMT_FLTP;
    actx->bit_rate = 64000;
    actx->time_base = AVRational{1, 48000};
    if (avcodec_open2(actx, acodec, nullptr) == 0) {
      const int total_audio_frames = std::max(4, (num_video_frames * 48000) / (30 * actx->frame_size));
      AVFrame *aframe = av_frame_alloc();
      aframe->format = actx->sample_fmt;
      av_channel_layout_copy(&aframe->ch_layout, &actx->ch_layout);
      aframe->sample_rate = actx->sample_rate;
      aframe->nb_samples = actx->frame_size;
      check(av_frame_get_buffer(aframe, 0) == 0);

      auto drain_audio = [&]() {
        while (avcodec_receive_packet(actx, pkt) == 0) {
          const int adts_len = 7 + pkt->size;
          AVPacket *adts = av_packet_alloc();
          check(av_new_packet(adts, adts_len) == 0);
          uint8_t *h = adts->data;
          // ADTS header: MPEG-4, AAC-LC (profile=1), 48 kHz (freq_idx=3), 1 ch.
          h[0] = 0xFF;
          h[1] = 0xF1;
          h[2] = static_cast<uint8_t>((1u << 6u) | (3u << 2u) | (1u >> 2u));
          h[3] = static_cast<uint8_t>(((1u & 3u) << 6u) | ((adts_len >> 11) & 3));
          h[4] = static_cast<uint8_t>((adts_len >> 3) & 0xFF);
          h[5] = static_cast<uint8_t>(((adts_len & 7) << 5) | 0x1F);
          h[6] = 0xFC;
          std::memcpy(adts->data + 7, pkt->data, static_cast<size_t>(pkt->size));
          adts->pts = pts_offset_90k + av_rescale_q(pkt->pts, actx->time_base, AVRational{1, 90000});
          adts->dts = adts->pts;
          adts->duration = av_rescale_q(actx->frame_size, actx->time_base, AVRational{1, 90000});
          out->audio_packets.push_back(adts);
          av_packet_unref(pkt);
        }
      };

      for (int i = 0; i < total_audio_frames; ++i) {
        check(av_frame_make_writable(aframe) == 0);
        auto *samples = reinterpret_cast<float *>(aframe->data[0]);
        for (int s = 0; s < aframe->nb_samples; ++s) {
          samples[s] = 0.05f * static_cast<float>((s % 32) - 16) / 16.0f;
        }
        aframe->pts = static_cast<int64_t>(i) * actx->frame_size;
        check(avcodec_send_frame(actx, aframe) == 0);
        drain_audio();
      }
      check(avcodec_send_frame(actx, nullptr) == 0);
      drain_audio();
      av_frame_free(&aframe);
    }
    avcodec_free_context(&actx);
  }
  av_packet_free(&pkt);
  return !out->video_packets.empty();
}

struct ProbedFile {
  int width = 0;
  int height = 0;
  int decoded_video_frames = 0;
  int decoded_audio_frames = 0;
  AVCodecID video_codec = AV_CODEC_ID_NONE;
  uint64_t file_size = 0;
};

// Opens a recorded file with FFmpeg and actually decodes video & audio frames
// to verify the container header, extradata, dimensions, and playability.
ProbedFile verify_playable_file(const fs::path &file_path) {
  ProbedFile out;
  out.file_size = fs::file_size(file_path);
  check(out.file_size > 0);

  AVFormatContext *fmt = nullptr;
  check(avformat_open_input(&fmt, file_path.c_str(), nullptr, nullptr) == 0);
  check(avformat_find_stream_info(fmt, nullptr) >= 0);
  check(fmt->nb_streams >= 1 && fmt->nb_streams <= 2);

  const int vidx = av_find_best_stream(fmt, AVMEDIA_TYPE_VIDEO, -1, -1, nullptr, 0);
  check(vidx >= 0);
  AVStream *vstream = fmt->streams[vidx];
  out.width = vstream->codecpar->width;
  out.height = vstream->codecpar->height;
  out.video_codec = vstream->codecpar->codec_id;
  check(out.width > 0 && out.height > 0);

  const AVCodec *vdec = avcodec_find_decoder(vstream->codecpar->codec_id);
  check(vdec != nullptr);
  AVCodecContext *vctx = avcodec_alloc_context3(vdec);
  check(avcodec_parameters_to_context(vctx, vstream->codecpar) == 0);
  check(avcodec_open2(vctx, vdec, nullptr) == 0);

  const int aidx = av_find_best_stream(fmt, AVMEDIA_TYPE_AUDIO, -1, -1, nullptr, 0);
  AVCodecContext *actx = nullptr;
  if (aidx >= 0) {
    AVStream *astream = fmt->streams[aidx];
    const AVCodec *adec = avcodec_find_decoder(astream->codecpar->codec_id);
    check(adec != nullptr);
    actx = avcodec_alloc_context3(adec);
    check(avcodec_parameters_to_context(actx, astream->codecpar) == 0);
    check(avcodec_open2(actx, adec, nullptr) == 0);
  }

  AVPacket *pkt = av_packet_alloc();
  AVFrame *frame = av_frame_alloc();
  while (av_read_frame(fmt, pkt) >= 0) {
    if (pkt->stream_index == vidx) {
      if (avcodec_send_packet(vctx, pkt) == 0) {
        while (avcodec_receive_frame(vctx, frame) == 0) {
          check(frame->width == out.width && frame->height == out.height);
          ++out.decoded_video_frames;
          av_frame_unref(frame);
        }
      }
    } else if (actx && pkt->stream_index == aidx) {
      if (avcodec_send_packet(actx, pkt) == 0) {
        while (avcodec_receive_frame(actx, frame) == 0) {
          ++out.decoded_audio_frames;
          av_frame_unref(frame);
        }
      }
    }
    av_packet_unref(pkt);
  }
  avcodec_send_packet(vctx, nullptr);
  while (avcodec_receive_frame(vctx, frame) == 0) {
    ++out.decoded_video_frames;
    av_frame_unref(frame);
  }
  if (actx) {
    avcodec_send_packet(actx, nullptr);
    while (avcodec_receive_frame(actx, frame) == 0) {
      ++out.decoded_audio_frames;
      av_frame_unref(frame);
    }
    avcodec_free_context(&actx);
  }
  av_frame_free(&frame);
  av_packet_free(&pkt);
  avcodec_free_context(&vctx);
  avformat_close_input(&fmt);

  check(out.decoded_video_frames > 0);
  return out;
}

// Helper to create a dummy AVFormatContext with 0x0 video_par (and unprobed
// 0-sample-rate audio_par) simulating an MPEG-TS stream that opened fast.
AVFormatContext *make_unprobed_template(AVCodecID video_codec_id, bool with_audio,
                                        AVStream **vstream_out, AVStream **astream_out) {
  AVFormatContext *ctx = avformat_alloc_context();
  check(ctx != nullptr);
  AVStream *vs = avformat_new_stream(ctx, nullptr);
  check(vs != nullptr);
  vs->codecpar->codec_type = AVMEDIA_TYPE_VIDEO;
  vs->codecpar->codec_id = video_codec_id;
  vs->codecpar->width = 0;
  vs->codecpar->height = 0;
  vs->time_base = AVRational{1, 90000};
  vs->avg_frame_rate = AVRational{30, 1};
  *vstream_out = vs;

  *astream_out = nullptr;
  if (with_audio) {
    AVStream *as = avformat_new_stream(ctx, nullptr);
    check(as != nullptr);
    as->codecpar->codec_type = AVMEDIA_TYPE_AUDIO;
    as->codecpar->codec_id = AV_CODEC_ID_AAC;
    as->codecpar->sample_rate = 0;
    as->time_base = AVRational{1, 90000};
    *astream_out = as;
  }
  return ctx;
}

void push_interleaved(IsoRecorder &rec, const EncodedSegment &seg, size_t start_video_idx = 0) {
  size_t vi = start_video_idx;
  size_t ai = 0;
  while (vi < seg.video_packets.size() || ai < seg.audio_packets.size()) {
    const int64_t vpts = vi < seg.video_packets.size() ? seg.video_packets[vi]->pts : INT64_MAX;
    const int64_t apts = ai < seg.audio_packets.size() ? seg.audio_packets[ai]->pts : INT64_MAX;
    if (apts < vpts) {
      rec.push_packet(seg.audio_packets[ai++], false);
    } else {
      rec.push_packet(seg.video_packets[vi++], true);
    }
  }
}

void wait_for_writer_drain(const IsoRecorder &rec, uint64_t min_bytes = 1) {
  uint64_t prev = 0;
  int stable_ticks = 0;
  for (int i = 0; i < 200; ++i) {
    const auto st = rec.status();
    if (st.bytes_written >= min_bytes && st.bytes_written == prev) {
      if (++stable_ticks >= 5) return;
    } else {
      prev = st.bytes_written;
      stable_ticks = 0;
    }
    std::this_thread::sleep_for(std::chrono::milliseconds(10));
  }
}

void test_codec_and_container(AVCodecID codec_id, const std::string &container,
                              const char *label) {
  EncodedSegment seg1;
  if (!encode_annexb_av(codec_id, 640, 360, 20, 10, 90000, &seg1)) {
    std::cout << "Skipping " << label << " (encoder unavailable)\n";
    return;
  }
  EncodedSegment seg2;
  check(encode_annexb_av(codec_id, 320, 240, 20, 10, 90000 + 20 * 3000, &seg2));

  TempDir dir(std::string(label) + "_" + container);
  AVStream *vs = nullptr;
  AVStream *as = nullptr;
  AVFormatContext *tmpl_ctx = make_unprobed_template(codec_id, true, &vs, &as);

  IsoRecorder recorder;
  OpenStreamIsoRecordConfig cfg;
  cfg.output_dir = dir.path.string();
  cfg.container = container;
  cfg.include_audio = true;
  cfg.timeline = std::make_shared<IsoTimeline>();

  recorder.on_stream_opened(vs, as);
  check(recorder.start(cfg, label));

  // Push a few non-keyframes first (frames 1..3), then full seg1 starting at keyframe 0,
  // then mid-recording resolution change to 320x240 (seg2).
  for (size_t i = 1; i < 4 && i < seg1.video_packets.size(); ++i) {
    recorder.push_packet(seg1.video_packets[i], true);
  }
  push_interleaved(recorder, seg1, 0);
  wait_for_writer_drain(recorder);
  const uint64_t after_seg1 = recorder.status().bytes_written;
  push_interleaved(recorder, seg2, 0);
  wait_for_writer_drain(recorder, after_seg1 + 1);

  recorder.stop();
  recorder.shutdown();
  avformat_free_context(tmpl_ctx);

  const auto st = recorder.status();
  check(st.last_error.empty());
  check(st.bytes_written > 0);

  const auto files = list_files(dir.path);
  check(files.size() == 2);
  const auto p1 = verify_playable_file(files[0]);
  const auto p2 = verify_playable_file(files[1]);
  check(p1.width == 640 && p1.height == 360 && p1.video_codec == codec_id);
  check(p2.width == 320 && p2.height == 240 && p2.video_codec == codec_id);
  check(p1.decoded_video_frames >= 10 && p2.decoded_video_frames >= 10);
  check(p1.decoded_audio_frames > 0 && p2.decoded_audio_frames > 0);
  check(cfg.timeline->clips.size() == 2);
  check(cfg.timeline->clips[0].width == 640 && cfg.timeline->clips[0].height == 360);
  check(cfg.timeline->clips[1].width == 320 && cfg.timeline->clips[1].height == 240);
  std::cout << "PASS " << label << " " << container << ": 640x360 (" << p1.decoded_video_frames
            << "v/" << p1.decoded_audio_frames << "a) -> 320x240 (" << p2.decoded_video_frames
            << "v/" << p2.decoded_audio_frames << "a)\n";
}

void test_reconnects_and_stop_before_keyframe() {
  EncodedSegment seg;
  check(encode_annexb_av(AV_CODEC_ID_H264, 640, 360, 20, 10, 90000, &seg));

  // 1. Stop before first keyframe: must leave 0 files and no error.
  {
    TempDir dir("stop_before_kf");
    AVStream *vs = nullptr;
    AVStream *as = nullptr;
    AVFormatContext *tmpl_ctx = make_unprobed_template(AV_CODEC_ID_H264, true, &vs, &as);
    IsoRecorder recorder;
    OpenStreamIsoRecordConfig cfg;
    cfg.output_dir = dir.path.string();
    cfg.container = "mkv";
    recorder.on_stream_opened(vs, as);
    check(recorder.start(cfg, "CamA"));
    for (size_t i = 1; i < 6 && i < seg.video_packets.size(); ++i) {
      recorder.push_packet(seg.video_packets[i], true);
    }
    recorder.stop();
    recorder.shutdown();
    avformat_free_context(tmpl_ctx);
    const auto st = recorder.status();
    check(!st.recording && !st.waiting_for_keyframe);
    check(st.last_error.empty() && st.current_file.empty());
    check(list_files(dir.path).empty());
    std::cout << "PASS stop_before_keyframe: 0 files, no error\n";
  }

  // 2. Reconnect mid-recording: creates 2 playable segments, preserves duration.
  {
    TempDir dir("reconnect");
    AVStream *vs = nullptr;
    AVStream *as = nullptr;
    AVFormatContext *tmpl_ctx = make_unprobed_template(AV_CODEC_ID_H264, true, &vs, &as);
    IsoRecorder recorder;
    OpenStreamIsoRecordConfig cfg;
    cfg.output_dir = dir.path.string();
    cfg.container = "mkv";
    recorder.on_stream_opened(vs, as);
    check(recorder.start(cfg, "CamReconn"));
    push_interleaved(recorder, seg, 0);
    wait_for_writer_drain(recorder);
    const uint64_t after_first = recorder.status().bytes_written;
    recorder.on_stream_closed();
    std::this_thread::sleep_for(std::chrono::milliseconds(50));
    recorder.on_stream_opened(vs, as);
    push_interleaved(recorder, seg, 0);
    wait_for_writer_drain(recorder, after_first + 1);
    recorder.stop();
    recorder.shutdown();
    avformat_free_context(tmpl_ctx);

    const auto st = recorder.status();
    check(st.last_error.empty());
    const auto files = list_files(dir.path);
    check(files.size() == 2);
    check(files[1].filename().string().find("_part02.mkv") != std::string::npos);
    const auto p1 = verify_playable_file(files[0]);
    const auto p2 = verify_playable_file(files[1]);
    check(p1.width == 640 && p1.height == 360 && p2.width == 640 && p2.height == 360);
    check(st.duration_ms >= 1000);
    std::cout << "PASS reconnect: 2 playable segments, total duration=" << st.duration_ms << "ms\n";
  }
}

void test_header_failure_deletes_file_and_backs_off() {
  TempDir dir("header_fail");
  AVFormatContext *tmpl_ctx = avformat_alloc_context();
  AVStream *vs = avformat_new_stream(tmpl_ctx, nullptr);
  // Raw video with unspecified pix_fmt passes dimension check (640x360) for
  // VideoCodecKind::Other, opens the output file via avio_open, and fails in
  // mp4's avformat_write_header().
  vs->codecpar->codec_type = AVMEDIA_TYPE_VIDEO;
  vs->codecpar->codec_id = AV_CODEC_ID_RAWVIDEO;
  vs->codecpar->format = AV_PIX_FMT_NONE;
  vs->codecpar->width = 640;
  vs->codecpar->height = 360;
  vs->time_base = AVRational{1, 90000};

  IsoRecorder recorder;
  OpenStreamIsoRecordConfig cfg;
  cfg.output_dir = dir.path.string();
  cfg.container = "mp4";
  cfg.include_audio = false;
  recorder.on_stream_opened(vs, nullptr);
  check(recorder.start(cfg, "BadCodec"));

  AVPacket *pkt = av_packet_alloc();
  check(av_new_packet(pkt, 128) == 0);
  std::memset(pkt->data, 0x55, 128);
  pkt->flags = AV_PKT_FLAG_KEY;
  for (int i = 0; i < 40; ++i) {
    pkt->pts = 90000 + i * 3000;
    pkt->dts = pkt->pts;
    recorder.push_packet(pkt, true);
  }
  av_packet_free(&pkt);

  // Give the writer thread time to process the queued packets.
  for (int i = 0; i < 50 && recorder.status().last_error.empty(); ++i) {
    std::this_thread::sleep_for(std::chrono::milliseconds(10));
  }
  const auto mid_status = recorder.status();
  check(!mid_status.last_error.empty());
  check(mid_status.bytes_written == 0);
  check(list_files(dir.path).empty());

  recorder.stop();
  recorder.shutdown();
  avformat_free_context(tmpl_ctx);
  check(list_files(dir.path).empty());
  std::cout << "PASS header_failure: 0 empty files left, error=\"" << mid_status.last_error << "\"\n";
}

// End-to-end test over a real localhost SRT MPEG-TS stream whose receiver
// opens BEFORE the first IDR so codecpar->width == 0 && codecpar->height == 0.
void test_real_mpegts_over_srt_zero_dimensions() {
  avformat_network_init();
  const int port = pick_free_udp_port();
  const std::string listen_url =
      "srt://127.0.0.1:" + std::to_string(port) + "?mode=listener&latency=80000";
  const std::string call_url =
      "srt://127.0.0.1:" + std::to_string(port) + "?mode=caller&latency=80000";

  EncodedSegment seg;
  check(encode_annexb_av(AV_CODEC_ID_H264, 640, 360, 50, 25, 90000, &seg));
  check(seg.video_packets.size() >= 45);

  std::atomic<bool> sender_ready{false};
  std::atomic<bool> sender_ok{false};
  std::atomic<bool> stop_sender{false};

  std::thread sender([&]() {
    AVFormatContext *out = nullptr;
    if (avformat_alloc_output_context2(&out, nullptr, "mpegts", listen_url.c_str()) < 0 || !out) {
      sender_ready = true;
      return;
    }
    AVStream *vs = avformat_new_stream(out, nullptr);
    vs->codecpar->codec_type = AVMEDIA_TYPE_VIDEO;
    vs->codecpar->codec_id = AV_CODEC_ID_H264;
    vs->codecpar->width = 640;
    vs->codecpar->height = 360;
    vs->time_base = AVRational{1, 90000};

    AVStream *as = avformat_new_stream(out, nullptr);
    as->codecpar->codec_type = AVMEDIA_TYPE_AUDIO;
    as->codecpar->codec_id = AV_CODEC_ID_AAC;
    as->codecpar->sample_rate = 48000;
    av_channel_layout_default(&as->codecpar->ch_layout, 1);
    as->time_base = AVRational{1, 90000};

    AVDictionary *opts = nullptr;
    av_dict_set(&opts, "connect_timeout", "5000", 0);
    av_dict_set(&opts, "timeout", "5000000", 0);
    sender_ready = true;
    if (avio_open2(&out->pb, listen_url.c_str(), AVIO_FLAG_WRITE, nullptr, &opts) < 0) {
      av_dict_free(&opts);
      avformat_free_context(out);
      return;
    }
    av_dict_free(&opts);
    if (avformat_write_header(out, nullptr) < 0) {
      avio_closep(&out->pb);
      avformat_free_context(out);
      return;
    }

    // Start at frame 1 (non-keyframe, no SPS/PPS) for the first 24 frames so
    // the receiver's fast probesize/analyzeduration probe finishes with 0x0
    // video dimensions, then frame 25 delivers the first real SPS+PPS+IDR!
    size_t ai = 0;
    for (size_t vi = 1; vi < seg.video_packets.size() && !stop_sender.load(); ++vi) {
      const int64_t vpts = seg.video_packets[vi]->pts;
      while (ai < seg.audio_packets.size() && seg.audio_packets[ai]->pts <= vpts) {
        AVPacket *ap = av_packet_clone(seg.audio_packets[ai++]);
        ap->stream_index = as->index;
        av_interleaved_write_frame(out, ap);
        av_packet_free(&ap);
      }
      AVPacket *vp = av_packet_clone(seg.video_packets[vi]);
      vp->stream_index = vs->index;
      av_interleaved_write_frame(out, vp);
      av_packet_free(&vp);
      std::this_thread::sleep_for(std::chrono::milliseconds(25));
    }
    av_write_trailer(out);
    avio_closep(&out->pb);
    avformat_free_context(out);
    sender_ok = true;
  });

  while (!sender_ready.load()) {
    std::this_thread::sleep_for(std::chrono::milliseconds(5));
  }
  std::this_thread::sleep_for(std::chrono::milliseconds(50));

  AVFormatContext *in = nullptr;
  AVDictionary *in_opts = nullptr;
  av_dict_set(&in_opts, "flags", "low_delay", 0);
  av_dict_set(&in_opts, "probesize", "65536", 0);
  av_dict_set(&in_opts, "analyzeduration", "250000", 0);
  av_dict_set(&in_opts, "fpsprobesize", "0", 0);
  av_dict_set(&in_opts, "timeout", "5000000", 0);
  av_dict_set(&in_opts, "connect_timeout", "5000", 0);
  const AVInputFormat *mpegts_in = av_find_input_format("mpegts");
  int open_ret = avformat_open_input(&in, call_url.c_str(), mpegts_in, &in_opts);
  av_dict_free(&in_opts);
  check(open_ret == 0);
  check(avformat_find_stream_info(in, nullptr) >= 0);

  const int vidx = av_find_best_stream(in, AVMEDIA_TYPE_VIDEO, -1, -1, nullptr, 0);
  const int aidx = av_find_best_stream(in, AVMEDIA_TYPE_AUDIO, -1, -1, nullptr, 0);
  check(vidx >= 0);
  AVStream *vstream = in->streams[vidx];
  AVStream *astream = aidx >= 0 ? in->streams[aidx] : nullptr;

  // Confirm the exact bug condition: stream opened as 0x0 before first IDR.
  check(vstream->codecpar->width == 0 && vstream->codecpar->height == 0);

  TempDir dir("srt_0x0");
  IsoRecorder recorder_mkv;
  IsoRecorder recorder_mp4;
  OpenStreamIsoRecordConfig cfg_mkv;
  cfg_mkv.output_dir = dir.path.string();
  cfg_mkv.container = "mkv";
  cfg_mkv.include_audio = true;
  OpenStreamIsoRecordConfig cfg_mp4 = cfg_mkv;
  cfg_mp4.container = "mp4";

  recorder_mkv.on_stream_opened(vstream, astream);
  recorder_mp4.on_stream_opened(vstream, astream);
  check(recorder_mkv.start(cfg_mkv, "SRT_MKV"));
  check(recorder_mp4.start(cfg_mp4, "SRT_MP4"));

  AVPacket *pkt = av_packet_alloc();
  while (av_read_frame(in, pkt) >= 0) {
    if (pkt->stream_index == vidx) {
      recorder_mkv.push_packet(pkt, true);
      recorder_mp4.push_packet(pkt, true);
    } else if (pkt->stream_index == aidx) {
      recorder_mkv.push_packet(pkt, false);
      recorder_mp4.push_packet(pkt, false);
    }
    av_packet_unref(pkt);
  }
  av_packet_free(&pkt);

  wait_for_writer_drain(recorder_mkv);
  wait_for_writer_drain(recorder_mp4);
  recorder_mkv.stop();
  recorder_mp4.stop();
  recorder_mkv.shutdown();
  recorder_mp4.shutdown();
  avformat_close_input(&in);
  stop_sender = true;
  sender.join();
  check(sender_ok.load());

  check(recorder_mkv.status().last_error.empty());
  check(recorder_mp4.status().last_error.empty());
  const auto files = list_files(dir.path);
  check(files.size() == 2);
  for (const auto &f : files) {
    const auto p = verify_playable_file(f);
    check(p.width == 640 && p.height == 360);
    check(p.decoded_video_frames >= 20);
    check(p.decoded_audio_frames > 0);
    std::cout << "PASS real SRT 0x0 -> " << f.filename().string() << ": "
              << p.width << "x" << p.height << ", " << p.decoded_video_frames
              << "v/" << p.decoded_audio_frames << "a, " << p.file_size << " bytes\n";
  }
}

// Finding #1: When the first video keyframe arrives before audio format is
// known, wait up to 2 s of media for audio params; if audio arrives later
// after a video-only segment opened, roll over to a new segment with sound
// at the next clean keyframe.
void test_deferred_audio_wait_and_late_audio_segment_split() {
  EncodedSegment seg;
  // 90 frames at 30 fps = 3.0 s, keyframe every 15 frames (0.5 s).
  check(encode_annexb_av(AV_CODEC_ID_H264, 640, 360, 90, 15, 90000, &seg));
  check(seg.video_packets.size() >= 85 && seg.audio_packets.size() >= 60);

  // Case 1A: Audio arrives 0.4 s after the first video keyframe (< 2 s wait):
  // recorder waits and opens a single file containing BOTH video and audio.
  {
    TempDir dir("audio_wait_short");
    AVStream *vs = nullptr;
    AVStream *as = nullptr;
    AVFormatContext *tmpl_ctx = make_unprobed_template(AV_CODEC_ID_H264, true, &vs, &as);
    IsoRecorder recorder;
    OpenStreamIsoRecordConfig cfg;
    cfg.output_dir = dir.path.string();
    cfg.container = "mkv";
    cfg.include_audio = true;
    recorder.on_stream_opened(vs, as);
    check(recorder.start(cfg, "WaitAudio"));

    // Push first 12 video frames (0.4 s, starting with keyframe 0) without audio.
    for (size_t i = 0; i < 12; ++i) {
      recorder.push_packet(seg.video_packets[i], true);
    }
    std::this_thread::sleep_for(std::chrono::milliseconds(50));
    check(list_files(dir.path).empty());

    // Now audio arrives alongside frames 12..45 (keyframe at 15 opens with audio).
    size_t ai = 0;
    for (size_t vi = 12; vi < 45; ++vi) {
      const int64_t vpts = seg.video_packets[vi]->pts;
      while (ai < seg.audio_packets.size() && seg.audio_packets[ai]->pts <= vpts) {
        recorder.push_packet(seg.audio_packets[ai++], false);
      }
      recorder.push_packet(seg.video_packets[vi], true);
    }
    wait_for_writer_drain(recorder);
    recorder.stop();
    recorder.shutdown();
    avformat_free_context(tmpl_ctx);

    const auto files = list_files(dir.path);
    check(files.size() == 1);
    const auto p = verify_playable_file(files[0]);
    check(p.width == 640 && p.height == 360);
    check(p.decoded_video_frames >= 25);
    check(p.decoded_audio_frames > 0);
    std::cout << "PASS audio_wait_short: 1 file with " << p.decoded_video_frames
              << "v/" << p.decoded_audio_frames << "a\n";
  }

  // Case 1B: Audio arrives AFTER >2.2 s of video: segment 1 opens video-only
  // after the 2 s bound, then when audio arrives later, segment 2 (_part02)
  // starts at the next keyframe WITH sound.
  {
    TempDir dir("audio_late_split");
    AVStream *vs = nullptr;
    AVStream *as = nullptr;
    AVFormatContext *tmpl_ctx = make_unprobed_template(AV_CODEC_ID_H264, true, &vs, &as);
    IsoRecorder recorder;
    OpenStreamIsoRecordConfig cfg;
    cfg.output_dir = dir.path.string();
    cfg.container = "mkv";
    cfg.include_audio = true;
    recorder.on_stream_opened(vs, as);
    check(recorder.start(cfg, "LateAudio"));

    // Push 72 video-only frames (2.4 s -> keyframe at frame 60 is >= 2.0 s,
    // so segment 1 opens video-only at frame 60).
    for (size_t i = 0; i < 72; ++i) {
      recorder.push_packet(seg.video_packets[i], true);
    }
    wait_for_writer_drain(recorder);
    const uint64_t after_seg1 = recorder.status().bytes_written;
    check(after_seg1 > 0);

    // Now audio packets arrive at frame 72+, and frame 75 is the next keyframe
    // which must roll over to _part02 with audio!
    size_t ai = 0;
    while (ai < seg.audio_packets.size() &&
           seg.audio_packets[ai]->pts < seg.video_packets[72]->pts) {
      ++ai;
    }
    for (size_t vi = 72; vi < seg.video_packets.size(); ++vi) {
      const int64_t vpts = seg.video_packets[vi]->pts;
      while (ai < seg.audio_packets.size() && seg.audio_packets[ai]->pts <= vpts) {
        recorder.push_packet(seg.audio_packets[ai++], false);
      }
      recorder.push_packet(seg.video_packets[vi], true);
    }
    wait_for_writer_drain(recorder, after_seg1 + 1);
    recorder.stop();
    recorder.shutdown();
    avformat_free_context(tmpl_ctx);

    const auto files = list_files(dir.path);
    check(files.size() == 2);
    check(files[1].filename().string().find("_part02.mkv") != std::string::npos);
    const auto p1 = verify_playable_file(files[0]);
    const auto p2 = verify_playable_file(files[1]);
    check(p1.decoded_video_frames >= 10 && p1.decoded_audio_frames == 0);
    check(p2.decoded_video_frames >= 10 && p2.decoded_audio_frames > 0);
    std::cout << "PASS audio_late_split: seg1 (" << p1.decoded_video_frames << "v/0a) -> seg2 ("
              << p2.decoded_video_frames << "v/" << p2.decoded_audio_frames << "a)\n";
  }
}

// Finding #4: A quick stop() followed immediately by start() must not carry
// over the old segment_index (_part02) or prior_segments_duration_ms_.
void test_quick_stop_and_start_resets_session_state() {
  EncodedSegment seg1;
  EncodedSegment seg2;
  check(encode_annexb_av(AV_CODEC_ID_H264, 640, 360, 45, 15, 90000, &seg1));
  check(encode_annexb_av(AV_CODEC_ID_H264, 640, 360, 15, 15, 90000, &seg2));

  TempDir dir1("quick_restart_1");
  TempDir dir2("quick_restart_2");
  AVStream *vs = nullptr;
  AVStream *as = nullptr;
  AVFormatContext *tmpl_ctx = make_unprobed_template(AV_CODEC_ID_H264, true, &vs, &as);
  IsoRecorder recorder;
  recorder.on_stream_opened(vs, as);

  OpenStreamIsoRecordConfig cfg1;
  cfg1.output_dir = dir1.path.string();
  cfg1.container = "mkv";
  check(recorder.start(cfg1, "QuickCam"));
  push_interleaved(recorder, seg1, 0);
  wait_for_writer_drain(recorder);
  const uint64_t dur1 = recorder.status().duration_ms;
  check(dur1 >= 1000);

  // Immediately stop and start a new recording with ZERO sleep so the writer
  // thread sees armed_==true while closing session 1's out_ctx_.
  OpenStreamIsoRecordConfig cfg2;
  cfg2.output_dir = dir2.path.string();
  cfg2.container = "mkv";
  recorder.stop();
  check(recorder.start(cfg2, "QuickCam"));
  push_interleaved(recorder, seg2, 0);
  wait_for_writer_drain(recorder);
  const auto st2 = recorder.status();
  recorder.stop();
  recorder.shutdown();
  avformat_free_context(tmpl_ctx);

  const auto files1 = list_files(dir1.path);
  const auto files2 = list_files(dir2.path);
  check(files1.size() == 1 && files2.size() == 1);
  check(files2[0].filename().string().find("_part02") == std::string::npos);
  // Session 2 is ~0.5 s (15 frames at 30 fps); must NOT include session 1's >=1 s!
  check(st2.duration_ms > 0 && st2.duration_ms < dur1);
  verify_playable_file(files1[0]);
  verify_playable_file(files2[0]);
  std::cout << "PASS quick_stop_start: dur1=" << dur1 << "ms, dur2=" << st2.duration_ms
            << "ms, file2=" << files2[0].filename().string() << "\n";
}

// Finding #5: When a 12 Mbps MPEG-TS stream starts with a 300 KB keyframe so
// probesize=65536 ends before any AAC packet, find_audio_stream_index() still
// finds the programme's audio stream, opens the live audio decoder from the
// first ADTS packet, and feeds IsoRecorder. Also verifies audio-first streams
// (video opens as 0x0) and true video-only streams.
void test_mpegts_large_keyframe_and_audio_first_probing() {
  EncodedSegment seg;
  check(encode_annexb_av(AV_CODEC_ID_H264, 640, 360, 45, 15, 90000, &seg));
  check(seg.video_packets.size() >= 40 && seg.audio_packets.size() >= 40);

  auto write_ts_file = [&](const fs::path &ts_path, bool include_audio,
                           bool pad_first_keyframe_300kb, bool start_with_audio) {
    AVFormatContext *out = nullptr;
    check(avformat_alloc_output_context2(&out, nullptr, "mpegts", ts_path.c_str()) == 0);
    AVStream *vs = avformat_new_stream(out, nullptr);
    vs->codecpar->codec_type = AVMEDIA_TYPE_VIDEO;
    vs->codecpar->codec_id = AV_CODEC_ID_H264;
    vs->codecpar->width = 640;
    vs->codecpar->height = 360;
    vs->time_base = AVRational{1, 90000};
    AVStream *as = nullptr;
    if (include_audio) {
      as = avformat_new_stream(out, nullptr);
      as->codecpar->codec_type = AVMEDIA_TYPE_AUDIO;
      as->codecpar->codec_id = AV_CODEC_ID_AAC;
      as->codecpar->sample_rate = 48000;
      av_channel_layout_default(&as->codecpar->ch_layout, 1);
      as->time_base = AVRational{1, 90000};
    }
    check(avio_open(&out->pb, ts_path.c_str(), AVIO_FLAG_WRITE) == 0);
    check(avformat_write_header(out, nullptr) == 0);

    if (start_with_audio && as) {
      // Send initial audio + non-keyframe video (frames 1..14) before first IDR
      // at frame 15 so audio probes immediately while video opens as 0x0.
      size_t ai = 0;
      for (size_t vi = 1; vi < seg.video_packets.size(); ++vi) {
        const int64_t vpts = seg.video_packets[vi]->pts;
        while (ai < seg.audio_packets.size() && seg.audio_packets[ai]->pts <= vpts) {
          AVPacket *ap = av_packet_clone(seg.audio_packets[ai++]);
          ap->stream_index = as->index;
          av_interleaved_write_frame(out, ap);
          av_packet_free(&ap);
        }
        AVPacket *vp = av_packet_clone(seg.video_packets[vi]);
        vp->stream_index = vs->index;
        av_interleaved_write_frame(out, vp);
        av_packet_free(&vp);
      }
    } else {
      // Start with frame 0 (keyframe), optionally padded to >=300 KB with a
      // valid H.264 filler_data NAL (type 12) so 64 KB probe sees zero audio!
      size_t ai = 0;
      for (size_t vi = 0; vi < seg.video_packets.size(); ++vi) {
        AVPacket *vp = av_packet_alloc();
        if (vi == 0 && pad_first_keyframe_300kb) {
          constexpr int kPadBytes = 300 * 1024;
          const AVPacket *src = seg.video_packets[vi];
          check(av_new_packet(vp, src->size + 6 + kPadBytes) == 0);
          std::memcpy(vp->data, src->data, static_cast<size_t>(src->size));
          uint8_t *filler = vp->data + src->size;
          filler[0] = 0x00;
          filler[1] = 0x00;
          filler[2] = 0x00;
          filler[3] = 0x01;
          filler[4] = 0x0C;  // H.264 filler_data NAL
          std::memset(filler + 5, 0xFF, kPadBytes);
          filler[5 + kPadBytes] = 0x80;  // RBSP stop bit
          vp->pts = src->pts;
          vp->dts = src->dts;
          vp->duration = src->duration;
          vp->flags = src->flags;
        } else {
          check(av_packet_ref(vp, seg.video_packets[vi]) == 0);
        }
        vp->stream_index = vs->index;
        av_write_frame(out, vp);
        av_packet_free(&vp);

        if (as && vi >= 2) {
          const int64_t vpts = seg.video_packets[vi]->pts;
          while (ai < seg.audio_packets.size() && seg.audio_packets[ai]->pts <= vpts) {
            AVPacket *ap = av_packet_clone(seg.audio_packets[ai++]);
            ap->stream_index = as->index;
            av_write_frame(out, ap);
            av_packet_free(&ap);
          }
        }
      }
    }
    av_write_trailer(out);
    avio_closep(&out->pb);
    avformat_free_context(out);
  };

  struct NonSeekableTs {
    std::vector<uint8_t> bytes;
    size_t pos = 0;
    AVIOContext *avio = nullptr;
    AVFormatContext *fmt = nullptr;

    static int read_packet(void *opaque, uint8_t *buf, int buf_size) {
      auto *self = static_cast<NonSeekableTs *>(opaque);
      if (self->pos >= self->bytes.size()) return AVERROR_EOF;
      const size_t n = std::min<size_t>(static_cast<size_t>(buf_size),
                                        self->bytes.size() - self->pos);
      std::memcpy(buf, self->bytes.data() + self->pos, n);
      self->pos += n;
      return static_cast<int>(n);
    }

    explicit NonSeekableTs(const fs::path &ts_path) {
      const size_t sz = static_cast<size_t>(fs::file_size(ts_path));
      bytes.resize(sz);
      FILE *fp = std::fopen(ts_path.c_str(), "rb");
      check(fp != nullptr);
      check(std::fread(bytes.data(), 1, sz, fp) == sz);
      std::fclose(fp);

      constexpr int kIoBuf = 4096;
      auto *io_buf = static_cast<uint8_t *>(av_malloc(kIoBuf));
      check(io_buf != nullptr);
      avio = avio_alloc_context(io_buf, kIoBuf, 0, this, &read_packet, nullptr, nullptr);
      check(avio != nullptr);
      avio->seekable = 0;

      fmt = avformat_alloc_context();
      check(fmt != nullptr);
      fmt->pb = avio;
      fmt->flags |= AVFMT_FLAG_CUSTOM_IO;
      AVDictionary *opts = nullptr;
      av_dict_set(&opts, "flags", "low_delay", 0);
      av_dict_set(&opts, "probesize", "65536", 0);
      av_dict_set(&opts, "analyzeduration", "250000", 0);
      av_dict_set(&opts, "fpsprobesize", "0", 0);
      const AVInputFormat *mpegts_in = av_find_input_format("mpegts");
      check(avformat_open_input(&fmt, nullptr, mpegts_in, &opts) == 0);
      av_dict_free(&opts);
      check(avformat_find_stream_info(fmt, nullptr) >= 0);
    }

    ~NonSeekableTs() {
      avformat_close_input(&fmt);
      if (avio) {
        av_freep(&avio->buffer);
        avio_context_free(&avio);
      }
    }
  };

  // Case 5A: 300 KB keyframe followed by AAC -> audio stream unprobed at open,
  // deferred audio decoder opens from first ADTS packet, live audio decodes,
  // and IsoRecorder records playable file WITH audio!
  {
    TempDir dir("big_kf_audio");
    const fs::path ts_path = dir.path / "big_kf.ts";
    write_ts_file(ts_path, true, true, false);
    NonSeekableTs stream(ts_path);
    AVFormatContext *in = stream.fmt;
    const int vidx = av_find_best_stream(in, AVMEDIA_TYPE_VIDEO, -1, -1, nullptr, 0);
    check(vidx >= 0);
    // Reproduce the exact bug: av_find_best_stream skips the unprobed audio
    // stream (or leaves sample_rate == 0), while find_audio_stream_index finds it.
    bool needs_deferred = false;
    const int aidx = openstream::find_audio_stream_index(in, vidx, &needs_deferred);
    check(aidx >= 0 && needs_deferred);
    check(in->streams[aidx]->codecpar->sample_rate == 0);

    AVCodecParameters *audio_params = avcodec_parameters_alloc();
    check(avcodec_parameters_copy(audio_params, in->streams[aidx]->codecpar) == 0);
    AVCodecContext *adec = nullptr;

    TempDir rec_dir("big_kf_iso");
    IsoRecorder recorder;
    OpenStreamIsoRecordConfig cfg;
    cfg.output_dir = rec_dir.path.string();
    cfg.container = "mkv";
    cfg.include_audio = true;
    recorder.on_stream_opened(in->streams[vidx], in->streams[aidx]);
    check(recorder.start(cfg, "BigKf"));

    int live_audio_decoded = 0;
    AVPacket *pkt = av_packet_alloc();
    AVFrame *aframe = av_frame_alloc();
    while (av_read_frame(in, pkt) >= 0) {
      if (pkt->stream_index == vidx) {
        recorder.push_packet(pkt, true);
      } else if (pkt->stream_index == aidx) {
        recorder.push_packet(pkt, false);
        if (!adec) {
          adec = openstream::open_audio_decoder_from_params(audio_params, pkt);
        }
        if (adec && avcodec_send_packet(adec, pkt) == 0) {
          while (avcodec_receive_frame(adec, aframe) == 0) {
            ++live_audio_decoded;
            av_frame_unref(aframe);
          }
        }
      }
      av_packet_unref(pkt);
    }
    av_frame_free(&aframe);
    av_packet_free(&pkt);
    check(adec != nullptr && adec->sample_rate == 48000 && live_audio_decoded > 10);
    avcodec_free_context(&adec);
    avcodec_parameters_free(&audio_params);

    wait_for_writer_drain(recorder);
    recorder.stop();
    recorder.shutdown();

    const auto files = list_files(rec_dir.path);
    check(files.size() == 1);
    const auto p = verify_playable_file(files[0]);
    check(p.width == 640 && p.height == 360);
    check(p.decoded_video_frames >= 15 && p.decoded_audio_frames > 0);
    std::cout << "PASS 300KB_kf_deferred_audio: live=" << live_audio_decoded
              << "a, iso=" << p.decoded_video_frames << "v/" << p.decoded_audio_frames << "a\n";
  }

  // Case 5B: Audio-first stream (audio probed immediately, video opens as 0x0).
  {
    TempDir dir("audio_first");
    const fs::path ts_path = dir.path / "audio_first.ts";
    write_ts_file(ts_path, true, false, true);
    NonSeekableTs stream(ts_path);
    AVFormatContext *in = stream.fmt;
    const int vidx = av_find_best_stream(in, AVMEDIA_TYPE_VIDEO, -1, -1, nullptr, 0);
    check(vidx >= 0);
    check(in->streams[vidx]->codecpar->width == 0 &&
          in->streams[vidx]->codecpar->height == 0);
    bool needs_deferred = false;
    const int aidx = openstream::find_audio_stream_index(in, vidx, &needs_deferred);
    check(aidx >= 0 && !needs_deferred);
    AVCodecContext *adec =
        openstream::open_audio_decoder_from_params(in->streams[aidx]->codecpar);
    check(adec != nullptr && adec->sample_rate == 48000);

    TempDir rec_dir("audio_first_iso");
    IsoRecorder recorder;
    OpenStreamIsoRecordConfig cfg;
    cfg.output_dir = rec_dir.path.string();
    cfg.container = "mp4";
    cfg.include_audio = true;
    recorder.on_stream_opened(in->streams[vidx], in->streams[aidx]);
    check(recorder.start(cfg, "AudioFirst"));

    int live_audio_decoded = 0;
    AVPacket *pkt = av_packet_alloc();
    AVFrame *aframe = av_frame_alloc();
    while (av_read_frame(in, pkt) >= 0) {
      if (pkt->stream_index == vidx) {
        recorder.push_packet(pkt, true);
      } else if (pkt->stream_index == aidx) {
        recorder.push_packet(pkt, false);
        if (avcodec_send_packet(adec, pkt) == 0) {
          while (avcodec_receive_frame(adec, aframe) == 0) {
            ++live_audio_decoded;
            av_frame_unref(aframe);
          }
        }
      }
      av_packet_unref(pkt);
    }
    av_frame_free(&aframe);
    av_packet_free(&pkt);
    avcodec_free_context(&adec);
    check(live_audio_decoded > 10);

    wait_for_writer_drain(recorder);
    recorder.stop();
    recorder.shutdown();

    const auto files = list_files(rec_dir.path);
    check(files.size() == 1);
    const auto p = verify_playable_file(files[0]);
    check(p.width == 640 && p.height == 360);
    check(p.decoded_video_frames >= 15 && p.decoded_audio_frames > 0);
    std::cout << "PASS audio_first_stream: live=" << live_audio_decoded
              << "a, iso=" << p.decoded_video_frames << "v/" << p.decoded_audio_frames << "a\n";
  }

  // Case 5C: True video-only stream returns -1 (no audio stream).
  {
    TempDir dir("true_video_only");
    const fs::path ts_path = dir.path / "video_only.ts";
    write_ts_file(ts_path, false, false, false);
    NonSeekableTs stream(ts_path);
    AVFormatContext *in = stream.fmt;
    const int vidx = av_find_best_stream(in, AVMEDIA_TYPE_VIDEO, -1, -1, nullptr, 0);
    check(vidx >= 0);
    bool needs_deferred = true;
    check(openstream::find_audio_stream_index(in, vidx, &needs_deferred) == -1);
    check(!needs_deferred);
    std::cout << "PASS true_video_only: find_audio_stream_index == -1\n";
  }
}

void test_backward_jump_audio_only_and_late_old_audio() {
  EncodedSegment seg1, seg_fwd, seg_bwd;
  check(encode_annexb_av(AV_CODEC_ID_H264, 640, 360, 30, 15, 90000, &seg1));
  // +4 s forward gap stays in seg1; -5 s backward reset splits to seg2.
  check(encode_annexb_av(AV_CODEC_ID_H264, 640, 360, 30, 15, 90000 + 5 * 90000, &seg_fwd));
  check(encode_annexb_av(AV_CODEC_ID_H264, 640, 360, 30, 15, 90000, &seg_bwd));

  // 1. Forward gap stays in seg1; video backward jump splits to seg2; late old
  // audio arriving right after seg2's opening keyframe is ignored.
  {
    TempDir dir("bwd_jump_late_audio");
    AVStream *vs = nullptr, *as = nullptr;
    AVFormatContext *tmpl_ctx = make_unprobed_template(AV_CODEC_ID_H264, true, &vs, &as);
    IsoRecorder rec;
    OpenStreamIsoRecordConfig cfg;
    cfg.output_dir = dir.path.string();
    cfg.timeline = std::make_shared<IsoTimeline>();
    rec.on_stream_opened(vs, as);
    check(rec.start(cfg, "JumpCam"));
    push_interleaved(rec, seg1, 0);
    push_interleaved(rec, seg_fwd, 0);
    wait_for_writer_drain(rec);
    const uint64_t after_seg1 = rec.status().bytes_written;

    // Push seg_bwd's opening IDR BEFORE a late old audio packet from seg_fwd,
    // then the rest of seg_bwd.
    rec.push_packet(seg_bwd.video_packets[0], true);
    rec.push_packet(seg_fwd.audio_packets.back(), false);
    push_interleaved(rec, seg_bwd, 1);
    wait_for_writer_drain(rec, after_seg1 + 1);
    rec.stop();
    rec.shutdown();
    avformat_free_context(tmpl_ctx);

    const auto files = list_files(dir.path);
    check(files.size() == 2 && cfg.timeline->clips.size() == 2);
    check(verify_playable_file(files[0]).decoded_video_frames == 60);
    const auto p2 = verify_playable_file(files[1]);
    check(p2.decoded_video_frames == 30 && p2.decoded_audio_frames > 0);

    AVFormatContext *fmt = nullptr;
    check(avformat_open_input(&fmt, files[1].c_str(), nullptr, nullptr) == 0);
    check(avformat_find_stream_info(fmt, nullptr) >= 0);
    const int vidx = av_find_best_stream(fmt, AVMEDIA_TYPE_VIDEO, -1, -1, nullptr, 0);
    const int aidx = av_find_best_stream(fmt, AVMEDIA_TYPE_AUDIO, -1, -1, nullptr, 0);
    AVPacket *pkt = av_packet_alloc();
    int64_t prev_v_ms = INT64_MIN, max_a_ms = 0;
    while (av_read_frame(fmt, pkt) >= 0) {
      if (pkt->stream_index == vidx && pkt->pts != AV_NOPTS_VALUE) {
        const int64_t ms = av_rescale_q(pkt->pts, fmt->streams[vidx]->time_base, AVRational{1, 1000});
        if (prev_v_ms != INT64_MIN) check(ms - prev_v_ms > 5);
        prev_v_ms = ms;
      } else if (pkt->stream_index == aidx && pkt->pts != AV_NOPTS_VALUE) {
        const int64_t ms = av_rescale_q(pkt->pts, fmt->streams[aidx]->time_base, AVRational{1, 1000});
        max_a_ms = std::max(max_a_ms, ms);
      }
      av_packet_unref(pkt);
    }
    av_packet_free(&pkt);
    avformat_close_input(&fmt);
    check(max_a_ms < 2000);  // Late old +5 s audio must not enter seg2.
  }

  // 2. Audio-only backward jump must NOT close the file or drop video.
  {
    EncodedSegment cont_v;
    check(encode_annexb_av(AV_CODEC_ID_H264, 640, 360, 30, 15, 90000 + 30 * 3000, &cont_v));
    TempDir dir("audio_only_bwd");
    AVStream *vs = nullptr, *as = nullptr;
    AVFormatContext *tmpl_ctx = make_unprobed_template(AV_CODEC_ID_H264, true, &vs, &as);
    IsoRecorder rec;
    OpenStreamIsoRecordConfig cfg;
    cfg.output_dir = dir.path.string();
    rec.on_stream_opened(vs, as);
    check(rec.start(cfg, "AudJump"));
    push_interleaved(rec, seg1, 0);
    // Rewind audio by -3 s while video continues monotonically.
    for (size_t i = 0; i < cont_v.video_packets.size(); ++i) {
      rec.push_packet(cont_v.video_packets[i], true);
      if (i < cont_v.audio_packets.size()) {
        AVPacket *ap = av_packet_clone(cont_v.audio_packets[i]);
        ap->pts -= 3 * 90000;
        ap->dts -= 3 * 90000;
        rec.push_packet(ap, false);
        av_packet_free(&ap);
      }
    }
    wait_for_writer_drain(rec);
    rec.stop();
    rec.shutdown();
    avformat_free_context(tmpl_ctx);

    const auto files = list_files(dir.path);
    check(files.size() == 1);
    check(verify_playable_file(files[0]).decoded_video_frames == 60);
  }
  std::cout << "PASS backward_jump_audio_only_and_late_old_audio\n";
}

void test_corrupt_and_overflow_wait_for_keyframe() {
  EncodedSegment seg;
  check(encode_annexb_av(AV_CODEC_ID_H264, 640, 360, 30, 15, 90000, &seg));
  check(seg.video_packets.size() >= 30);

  // 1. Corrupt video packet mid-GOP drops orphaned P-frames until next IDR.
  {
    TempDir dir("corrupt_kf");
    AVStream *vs = nullptr, *as = nullptr;
    AVFormatContext *tmpl_ctx = make_unprobed_template(AV_CODEC_ID_H264, false, &vs, &as);
    IsoRecorder rec;
    OpenStreamIsoRecordConfig cfg;
    cfg.output_dir = dir.path.string();
    cfg.include_audio = false;
    rec.on_stream_opened(vs, as);
    check(rec.start(cfg, "Corrupt"));
    for (size_t i = 0; i < 5; ++i) rec.push_packet(seg.video_packets[i], true);
    AVPacket *bad = av_packet_clone(seg.video_packets[5]);
    bad->flags |= AV_PKT_FLAG_CORRUPT;
    rec.push_packet(bad, true);
    av_packet_free(&bad);
    for (size_t i = 6; i < seg.video_packets.size(); ++i) rec.push_packet(seg.video_packets[i], true);
    wait_for_writer_drain(rec);
    rec.stop();
    rec.shutdown();
    avformat_free_context(tmpl_ctx);
    check(rec.status().dropped_packets == 9);
    const auto files = list_files(dir.path);
    check(files.size() == 1 && verify_playable_file(files[0]).decoded_video_frames == 20);
  }

  // 2. Queue-byte overflow drops subsequent P-frames until next keyframe.
  {
    TempDir dir("overflow_kf");
    AVStream *vs = nullptr, *as = nullptr;
    AVFormatContext *tmpl_ctx = make_unprobed_template(AV_CODEC_ID_H264, false, &vs, &as);
    IsoRecorder rec;
    OpenStreamIsoRecordConfig cfg;
    cfg.output_dir = dir.path.string();
    cfg.include_audio = false;
    rec.on_stream_opened(vs, as);
    check(rec.start(cfg, "Overflow"));
    for (size_t i = 0; i < 5; ++i) rec.push_packet(seg.video_packets[i], true);
    AVPacket *huge = av_packet_alloc();
    check(av_new_packet(huge, 33 * 1024 * 1024) == 0);
    huge->pts = seg.video_packets[5]->pts;
    huge->dts = seg.video_packets[5]->dts;
    rec.push_packet(huge, true);
    av_packet_free(&huge);
    for (size_t i = 6; i < seg.video_packets.size(); ++i) rec.push_packet(seg.video_packets[i], true);
    wait_for_writer_drain(rec);
    rec.stop();
    rec.shutdown();
    avformat_free_context(tmpl_ctx);
    check(rec.status().dropped_packets == 10);
    const auto files = list_files(dir.path);
    check(files.size() == 1 && verify_playable_file(files[0]).decoded_video_frames == 20);
  }
  std::cout << "PASS corrupt_and_overflow_wait_for_keyframe\n";
}

void test_same_label_untimed_kf_and_failed_first_write() {
  EncodedSegment seg;
  check(encode_annexb_av(AV_CODEC_ID_H264, 640, 360, 20, 10, 90000, &seg));

  // 1. Two concurrent cameras with the same label never overwrite each other.
  {
    TempDir dir("same_label");
    AVStream *vs = nullptr, *as = nullptr;
    AVFormatContext *tmpl_ctx = make_unprobed_template(AV_CODEC_ID_H264, true, &vs, &as);
    IsoRecorder r1, r2;
    OpenStreamIsoRecordConfig cfg;
    cfg.output_dir = dir.path.string();
    r1.on_stream_opened(vs, as);
    r2.on_stream_opened(vs, as);
    check(r1.start(cfg, "SameCam") && r2.start(cfg, "SameCam"));
    push_interleaved(r1, seg, 0);
    push_interleaved(r2, seg, 0);
    wait_for_writer_drain(r1);
    wait_for_writer_drain(r2);
    r1.stop(); r2.stop();
    r1.shutdown(); r2.shutdown();
    avformat_free_context(tmpl_ctx);
    const auto files = list_files(dir.path);
    check(files.size() == 2);
    check(verify_playable_file(files[0]).decoded_video_frames == 20);
    check(verify_playable_file(files[1]).decoded_video_frames == 20);
  }

  // 2. Untimed opening keyframe (AV_NOPTS_VALUE) must not open an empty file.
  {
    TempDir dir("untimed_kf");
    AVStream *vs = nullptr, *as = nullptr;
    AVFormatContext *tmpl_ctx = make_unprobed_template(AV_CODEC_ID_H264, false, &vs, &as);
    IsoRecorder rec;
    OpenStreamIsoRecordConfig cfg;
    cfg.output_dir = dir.path.string();
    cfg.include_audio = false;
    rec.on_stream_opened(vs, as);
    check(rec.start(cfg, "Untimed"));
    AVPacket *nopts = av_packet_clone(seg.video_packets[0]);
    nopts->pts = AV_NOPTS_VALUE;
    nopts->dts = AV_NOPTS_VALUE;
    rec.push_packet(nopts, true);
    av_packet_free(&nopts);
    std::this_thread::sleep_for(std::chrono::milliseconds(50));
    check(rec.status().current_file.empty() && list_files(dir.path).empty());
    rec.stop();
    rec.shutdown();
    avformat_free_context(tmpl_ctx);
  }

  // 3. Failed first write (both video-only and with audio enabled, where
  // av_interleaved_write_frame holds packet #1) leaves no empty file behind.
  for (bool with_audio : {false, true}) {
    TempDir dir(with_audio ? "failed_first_av" : "failed_first_v");
    AVFormatContext *tmpl_ctx = avformat_alloc_context();
    AVStream *vs = avformat_new_stream(tmpl_ctx, nullptr);
    vs->codecpar->codec_type = AVMEDIA_TYPE_VIDEO;
    vs->codecpar->codec_id = AV_CODEC_ID_AV1;
    vs->codecpar->width = 640;
    vs->codecpar->height = 360;
    vs->time_base = AVRational{1, 90000};
    AVStream *as = nullptr;
    if (with_audio) {
      as = avformat_new_stream(tmpl_ctx, nullptr);
      as->codecpar->codec_type = AVMEDIA_TYPE_AUDIO;
      as->codecpar->codec_id = AV_CODEC_ID_AAC;
      as->codecpar->sample_rate = 48000;
      av_channel_layout_default(&as->codecpar->ch_layout, 1);
      as->time_base = AVRational{1, 90000};
    }

    IsoRecorder rec;
    OpenStreamIsoRecordConfig cfg;
    cfg.output_dir = dir.path.string();
    cfg.include_audio = with_audio;
    rec.on_stream_opened(vs, as);
    check(rec.start(cfg, "FailWrite"));
    AVPacket *bad = av_packet_alloc();
    check(av_new_packet(bad, 4) == 0);
    std::memset(bad->data, 0xFF, 4);
    bad->pts = 90000;
    bad->dts = 90000;
    bad->flags = AV_PKT_FLAG_KEY;
    rec.push_packet(bad, true);
    av_packet_free(&bad);
    if (with_audio && !seg.audio_packets.empty()) {
      rec.push_packet(seg.audio_packets[0], false);
    }
    for (int i = 0; i < 50 && rec.status().last_error.empty(); ++i) {
      std::this_thread::sleep_for(std::chrono::milliseconds(10));
    }
    rec.stop();
    rec.shutdown();
    avformat_free_context(tmpl_ctx);
    check(!rec.status().last_error.empty() && list_files(dir.path).empty());
  }
  std::cout << "PASS same_label_untimed_kf_and_failed_first_write\n";
}

void test_annexb_memchr_scanner_edge_cases() {
  const uint8_t stream[] = {
      0x00, 0x00, 0x00, 0x00, 0x01, 0x67, 0x01, 0xAA,
      0x00, 0x00, 0x01, 0x68, 0x00, 0x01, 0xBB,
      0x00, 0x00, 0x00, 0x01, 0x65, 0x11, 0x00, 0x00};
  std::vector<std::vector<uint8_t>> nals;
  check(for_each_annexb_nalu(stream, sizeof(stream), [&](const uint8_t *nal, size_t len) {
    nals.emplace_back(nal, nal + len);
  }));
  check(nals.size() == 3);
  check(nals[0] == (std::vector<uint8_t>{0x67, 0x01, 0xAA}));
  check(nals[1] == (std::vector<uint8_t>{0x68, 0x00, 0x01, 0xBB}));
  check(nals[2] == (std::vector<uint8_t>{0x65, 0x11, 0x00, 0x00}));
  std::cout << "PASS annexb_memchr_scanner_edge_cases\n";
}

void test_mid_stream_portrait_orientation_segment_split() {
  for (const std::string container : {"mkv", "mp4"}) {
    TempDir dir("iso_portrait_split_" + container);
    EncodedSegment seg_land;
    EncodedSegment seg_port;
    EncodedSegment seg_land2;
    check(encode_annexb_av(AV_CODEC_ID_H264, 640, 360, 20, 10, 90000, &seg_land));
    check(encode_annexb_av(AV_CODEC_ID_H264, 360, 640, 20, 10, 90000 + 20 * 3000, &seg_port));
    check(encode_annexb_av(AV_CODEC_ID_H264, 640, 360, 20, 10, 90000 + 40 * 3000, &seg_land2));

    AVFormatContext *tmpl_ctx = avformat_alloc_context();
    AVStream *vs = avformat_new_stream(tmpl_ctx, nullptr);
    vs->codecpar->codec_type = AVMEDIA_TYPE_VIDEO;
    vs->codecpar->codec_id = AV_CODEC_ID_H264;
    vs->codecpar->width = 640;
    vs->codecpar->height = 360;
    vs->time_base = AVRational{1, 90000};
    AVStream *as = avformat_new_stream(tmpl_ctx, nullptr);
    as->codecpar->codec_type = AVMEDIA_TYPE_AUDIO;
    as->codecpar->codec_id = AV_CODEC_ID_AAC;
    as->codecpar->sample_rate = 48000;
    av_channel_layout_default(&as->codecpar->ch_layout, 1);
    as->time_base = AVRational{1, 90000};

    IsoRecorder rec;
    OpenStreamIsoRecordConfig cfg;
    cfg.output_dir = dir.path.string();
    cfg.container = container;
    cfg.include_audio = true;
    rec.on_stream_opened(vs, as);
    check(rec.start(cfg, "PortraitCam"));

    auto push_all = [&](const EncodedSegment &seg) {
      size_t ai = 0;
      for (size_t vi = 0; vi < seg.video_packets.size(); ++vi) {
        rec.push_packet(seg.video_packets[vi], true);
        if (ai < seg.audio_packets.size()) {
          rec.push_packet(seg.audio_packets[ai++], false);
        }
      }
      while (ai < seg.audio_packets.size()) {
        rec.push_packet(seg.audio_packets[ai++], false);
      }
    };
    push_all(seg_land);
    push_all(seg_port);
    push_all(seg_land2);

    std::this_thread::sleep_for(std::chrono::milliseconds(150));
    rec.stop();
    rec.shutdown();
    avformat_free_context(tmpl_ctx);

    const auto files = list_files(dir.path);
    check(files.size() == 3);
    const ProbedFile p0 = verify_playable_file(files[0]);
    const ProbedFile p1 = verify_playable_file(files[1]);
    const ProbedFile p2 = verify_playable_file(files[2]);
    check(p0.width == 640 && p0.height == 360 && p0.decoded_video_frames > 0);
    check(p1.width == 360 && p1.height == 640 && p1.decoded_video_frames > 0);
    check(p2.width == 640 && p2.height == 360 && p2.decoded_video_frames > 0);
  }
  std::cout << "PASS mid_stream_portrait_orientation_segment_split\n";
}

}  // namespace

int main() {
  test_codec_and_container(AV_CODEC_ID_H264, "mkv", "H264");
  test_codec_and_container(AV_CODEC_ID_H264, "mp4", "H264");
  test_codec_and_container(AV_CODEC_ID_HEVC, "mkv", "HEVC");
  test_codec_and_container(AV_CODEC_ID_HEVC, "mp4", "HEVC");
  test_reconnects_and_stop_before_keyframe();
  test_header_failure_deletes_file_and_backs_off();
  test_real_mpegts_over_srt_zero_dimensions();
  test_deferred_audio_wait_and_late_audio_segment_split();
  test_quick_stop_and_start_resets_session_state();
  test_mpegts_large_keyframe_and_audio_first_probing();
  test_backward_jump_audio_only_and_late_old_audio();
  test_corrupt_and_overflow_wait_for_keyframe();
  test_same_label_untimed_kf_and_failed_first_write();
  test_annexb_memchr_scanner_edge_cases();
  test_mid_stream_portrait_orientation_segment_split();
  return 0;
}
