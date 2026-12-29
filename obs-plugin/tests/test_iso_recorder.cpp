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

}  // namespace

int main() {
  test_codec_and_container(AV_CODEC_ID_H264, "mkv", "H264");
  test_codec_and_container(AV_CODEC_ID_H264, "mp4", "H264");
  test_codec_and_container(AV_CODEC_ID_HEVC, "mkv", "HEVC");
  test_codec_and_container(AV_CODEC_ID_HEVC, "mp4", "HEVC");
  test_reconnects_and_stop_before_keyframe();
  test_header_failure_deletes_file_and_backs_off();
  test_real_mpegts_over_srt_zero_dimensions();
  return 0;
}
