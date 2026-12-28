#include "iso-recorder.hpp"

#include <chrono>
#include <ctime>
#include <filesystem>
#include <iomanip>
#include <set>
#include <sstream>

extern "C" {
#include <libavcodec/avcodec.h>
#include <libavcodec/bsf.h>
#include <libavformat/avformat.h>
#include <libavutil/avutil.h>
#include <libavutil/dict.h>
#include <libavutil/error.h>
#include <libavutil/mathematics.h>
}

namespace openstream::iso {
namespace {

std::mutex g_active_paths_mutex;
std::set<std::string> g_active_iso_paths;

void register_active_path(const std::string &path) {
  if (path.empty()) return;
  std::lock_guard<std::mutex> lock(g_active_paths_mutex);
  g_active_iso_paths.insert(path);
}

void unregister_active_path(const std::string &path) {
  if (path.empty()) return;
  std::lock_guard<std::mutex> lock(g_active_paths_mutex);
  g_active_iso_paths.erase(path);
}

std::set<std::string> snapshot_active_paths() {
  std::lock_guard<std::mutex> lock(g_active_paths_mutex);
  return g_active_iso_paths;
}

std::string av_err_string(int errnum) {
  char buf[AV_ERROR_MAX_STRING_SIZE] = {};
  av_strerror(errnum, buf, sizeof(buf));
  return std::string(buf);
}

std::string current_timestamp_stamp() {
  const auto now = std::chrono::system_clock::now();
  const std::time_t now_time = std::chrono::system_clock::to_time_t(now);
  std::tm local_tm = {};
#ifdef _WIN32
  localtime_s(&local_tm, &now_time);
#else
  localtime_r(&now_time, &local_tm);
#endif
  std::ostringstream oss;
  oss << std::put_time(&local_tm, "%Y-%m-%d_%H-%M-%S");
  return oss.str();
}

int64_t to_microseconds(int64_t ts, AVRational tb) {
  if (ts == AV_NOPTS_VALUE || tb.den <= 0 || tb.num <= 0) {
    return kNoPts;
  }
  return av_rescale_q(ts, tb, AVRational{1, 1'000'000});
}

std::string make_unique_output_path(const std::string &output_dir,
                                    const std::string &camera_label,
                                    const std::string &session_stamp,
                                    const std::string &container,
                                    int segment_index) {
  namespace fs = std::filesystem;
  const fs::path base_dir(output_dir);
  const std::string base_name =
      format_iso_filename(camera_label, session_stamp, container, segment_index);
  fs::path candidate = base_dir / base_name;
  std::error_code ec;
  if (!fs::exists(candidate, ec)) {
    return candidate.string();
  }
  const std::string ext = "." + normalize_container(container);
  const std::string stem = candidate.stem().string();
  for (int suffix = 2; suffix <= 999; ++suffix) {
    fs::path alt = base_dir / (stem + "_" + std::to_string(suffix) + ext);
    if (!fs::exists(alt, ec)) {
      return alt.string();
    }
  }
  return candidate.string();
}

bool has_adts_header(const uint8_t *data, int size) {
  return data != nullptr && size >= 7 && data[0] == 0xFF &&
         (data[1] & 0xF0) == 0xF0;
}

}  // namespace

void IsoRecorder::StreamTemplate::clear() {
  if (video_par) {
    avcodec_parameters_free(&video_par);
    video_par = nullptr;
  }
  if (audio_par) {
    avcodec_parameters_free(&audio_par);
    audio_par = nullptr;
  }
  video_tb_num = 1;
  video_tb_den = 90000;
  audio_tb_num = 1;
  audio_tb_den = 90000;
  valid = false;
}

IsoRecorder::IsoRecorder() = default;

IsoRecorder::~IsoRecorder() {
  shutdown();
}

void IsoRecorder::ensure_writer_started_locked() {
  if (!writer_thread_.joinable() && !shutdown_requested_) {
    writer_thread_ = std::thread(&IsoRecorder::writer_loop, this);
  }
}

void IsoRecorder::clear_queue_locked() {
  for (auto &item : queue_) {
    if (item.pkt) {
      av_packet_free(&item.pkt);
    }
  }
  queue_.clear();
  queued_bytes_ = 0;
}

bool IsoRecorder::start(const OpenStreamIsoRecordConfig &config,
                        const std::string &camera_label) {
  if (config.output_dir.empty()) {
    std::lock_guard<std::mutex> lock(mutex_);
    last_error_ = "No ISO output folder configured";
    return false;
  }
  namespace fs = std::filesystem;
  std::error_code ec;
  fs::create_directories(fs::path(config.output_dir), ec);
  if (ec) {
    std::lock_guard<std::mutex> lock(mutex_);
    last_error_ = "Could not create ISO output folder: " + ec.message();
    return false;
  }

  std::lock_guard<std::mutex> lock(mutex_);
  if (shutdown_requested_) {
    return false;
  }
  config_ = config;
  config_.container = normalize_container(config_.container);
  camera_label_ = camera_label.empty() ? "Camera" : camera_label;
  session_stamp_ = current_timestamp_stamp();
  segment_index_ = 0;
  last_error_.clear();
  current_file_.clear();
  clear_queue_locked();
  ++generation_;
  bytes_written_.store(0, std::memory_order_release);
  duration_ms_.store(0, std::memory_order_release);
  dropped_packets_.store(0, std::memory_order_release);
  waiting_for_keyframe_.store(true, std::memory_order_release);
  skip_hidden_decode_.store(config_.skip_hidden_decode, std::memory_order_release);
  armed_.store(true, std::memory_order_release);
  ensure_writer_started_locked();
  cv_.notify_one();
  return true;
}

void IsoRecorder::stop() {
  std::lock_guard<std::mutex> lock(mutex_);
  if (!armed_.exchange(false, std::memory_order_acq_rel)) {
    return;
  }
  waiting_for_keyframe_.store(false, std::memory_order_release);
  config_.timeline.reset();
  ++generation_;
  cv_.notify_one();
}

void IsoRecorder::shutdown() {
  std::thread to_join;
  {
    std::lock_guard<std::mutex> lock(mutex_);
    armed_.store(false, std::memory_order_release);
    waiting_for_keyframe_.store(false, std::memory_order_release);
    config_.timeline.reset();
    shutdown_requested_ = true;
    ++generation_;
    clear_queue_locked();
    if (writer_thread_.joinable()) {
      to_join = std::move(writer_thread_);
    }
  }
  cv_.notify_all();
  if (to_join.joinable()) {
    to_join.join();
  }
  std::lock_guard<std::mutex> lock(mutex_);
  stream_template_.clear();
}

void IsoRecorder::on_stream_opened(const AVStream *video_stream,
                                   const AVStream *audio_stream) {
  std::lock_guard<std::mutex> lock(mutex_);
  stream_template_.clear();
  if (!video_stream || !video_stream->codecpar) {
    return;
  }
  stream_template_.video_par = avcodec_parameters_alloc();
  if (!stream_template_.video_par ||
      avcodec_parameters_copy(stream_template_.video_par,
                              video_stream->codecpar) < 0) {
    stream_template_.clear();
    return;
  }
  stream_template_.video_tb_num =
      video_stream->time_base.num > 0 ? video_stream->time_base.num : 1;
  stream_template_.video_tb_den =
      video_stream->time_base.den > 0 ? video_stream->time_base.den : 90000;

  if (audio_stream && audio_stream->codecpar) {
    stream_template_.audio_par = avcodec_parameters_alloc();
    if (stream_template_.audio_par &&
        avcodec_parameters_copy(stream_template_.audio_par,
                                audio_stream->codecpar) >= 0) {
      stream_template_.audio_tb_num =
          audio_stream->time_base.num > 0 ? audio_stream->time_base.num : 1;
      stream_template_.audio_tb_den =
          audio_stream->time_base.den > 0 ? audio_stream->time_base.den : 90000;
    } else if (stream_template_.audio_par) {
      avcodec_parameters_free(&stream_template_.audio_par);
      stream_template_.audio_par = nullptr;
    }
  }
  const auto rate = video_stream->avg_frame_rate.num > 0
                        ? video_stream->avg_frame_rate : video_stream->r_frame_rate;
  stream_template_.fps_num = rate.num;
  stream_template_.fps_den = rate.den;
  stream_template_.valid = true;
  if (armed_.load(std::memory_order_acquire)) {
    ++generation_;
    waiting_for_keyframe_.store(true, std::memory_order_release);
    ensure_writer_started_locked();
    cv_.notify_one();
  }
}

void IsoRecorder::on_stream_closed() {
  std::lock_guard<std::mutex> lock(mutex_);
  stream_template_.clear();
  ++generation_;
  if (armed_.load(std::memory_order_acquire)) {
    waiting_for_keyframe_.store(true, std::memory_order_release);
  }
  cv_.notify_one();
}

void IsoRecorder::push_packet(const AVPacket *packet, bool is_video) {
  if (!packet || !armed_.load(std::memory_order_acquire)) {
    return;
  }
  if ((packet->flags & AV_PKT_FLAG_CORRUPT) != 0) {
    return;
  }
  std::lock_guard<std::mutex> lock(mutex_);
  if (!armed_.load(std::memory_order_relaxed) || !stream_template_.valid) {
    return;
  }
  if (!is_video && !config_.include_audio) {
    return;
  }
  const size_t pkt_size = packet->size > 0 ? static_cast<size_t>(packet->size) : 0;
  if (queue_.size() >= kMaxQueuedPackets ||
      queued_bytes_ + pkt_size > kMaxQueuedBytes) {
    dropped_packets_.fetch_add(1, std::memory_order_relaxed);
    return;
  }
  AVPacket *cloned = av_packet_alloc();
  if (!cloned) {
    dropped_packets_.fetch_add(1, std::memory_order_relaxed);
    return;
  }
  if (av_packet_ref(cloned, packet) < 0) {
    av_packet_free(&cloned);
    dropped_packets_.fetch_add(1, std::memory_order_relaxed);
    return;
  }
  const auto offset_us = config_.timeline && is_video && (packet->flags & AV_PKT_FLAG_KEY)
                             ? config_.timeline->elapsed(SessionClock::now()) : 0;
  queue_.push_back(QueuedPacket{cloned, is_video, generation_, offset_us});
  queued_bytes_ += pkt_size;
  cv_.notify_one();
}

OpenStreamIsoRecordStatus IsoRecorder::status() const {
  OpenStreamIsoRecordStatus st;
  st.recording = armed_.load(std::memory_order_acquire);
  st.waiting_for_keyframe =
      st.recording && waiting_for_keyframe_.load(std::memory_order_acquire);
  st.bytes_written = bytes_written_.load(std::memory_order_acquire);
  st.duration_ms = duration_ms_.load(std::memory_order_acquire);
  st.dropped_packets = dropped_packets_.load(std::memory_order_acquire);
  std::lock_guard<std::mutex> lock(mutex_);
  st.current_file = current_file_;
  st.last_error = last_error_;
  return st;
}

void IsoRecorder::prune_storage_if_needed(const std::string &output_dir,
                                          int max_storage_gb) {
  if (max_storage_gb <= 0 || output_dir.empty()) {
    return;
  }
  namespace fs = std::filesystem;
  const uint64_t max_bytes =
      static_cast<uint64_t>(max_storage_gb) * 1024ULL * 1024ULL * 1024ULL;
  std::vector<IsoStorageEntry> entries;
  std::error_code ec;
  for (const auto &item : fs::directory_iterator(fs::path(output_dir), ec)) {
    if (ec) break;
    if (!item.is_regular_file(ec)) continue;
    const std::string filename = item.path().filename().string();
    if (!is_openstream_iso_filename(filename)) continue;
    const uint64_t file_size = item.file_size(ec);
    if (ec) continue;
    const auto ftime = item.last_write_time(ec);
    int64_t epoch_sec = 0;
    if (!ec) {
      epoch_sec = static_cast<int64_t>(
          std::chrono::duration_cast<std::chrono::seconds>(
              ftime.time_since_epoch())
              .count());
    }
    entries.push_back(
        IsoStorageEntry{item.path().string(), file_size, epoch_sec});
  }
  const auto protected_paths = snapshot_active_paths();
  const auto to_delete =
      plan_storage_pruning(std::move(entries), max_bytes, protected_paths);
  for (const std::string &path : to_delete) {
    std::error_code rm_ec;
    fs::remove(fs::path(path), rm_ec);
  }
}

void IsoRecorder::close_output_file_writer() {
  int trailer_result = 0;
  int close_result = 0;
  if (aac_bsf_) {
    av_bsf_free(&aac_bsf_);
    aac_bsf_ = nullptr;
  }
  if (out_ctx_) {
    if (rebaser_.is_anchored()) {
      prior_segments_duration_ms_ += rebaser_.duration_ms();
      trailer_result = av_write_trailer(out_ctx_);
    }
    if (out_ctx_->oformat && !(out_ctx_->oformat->flags & AVFMT_NOFILE) &&
        out_ctx_->pb) {
      close_result = avio_closep(&out_ctx_->pb);
    }
    avformat_free_context(out_ctx_);
    out_ctx_ = nullptr;
  }
  if (trailer_result < 0 || close_result < 0) {
    std::lock_guard<std::mutex> lock(mutex_);
    last_error_ = "Could not finalize ISO file: " +
                  av_err_string(trailer_result < 0 ? trailer_result : close_result);
  }
  if (active_timeline_)
    active_timeline_->finish_clip(std::move(active_clip_), trailer_result, close_result);
  active_timeline_.reset();
  active_clip_ = {};
  if (!active_output_path_.empty()) {
    unregister_active_path(active_output_path_);
    active_output_path_.clear();
  }
  out_video_index_ = -1;
  out_audio_index_ = -1;
  active_generation_ = 0;
  last_out_video_dts_ = kNoPts;
  last_out_audio_dts_ = kNoPts;
  rebaser_.reset();
}

bool IsoRecorder::open_output_file_locked_writer(
    const OpenStreamIsoRecordConfig &cfg,
    const std::string &camera_label,
    const std::string &session_stamp,
    int segment_index,
    const StreamTemplate &tmpl,
    uint64_t generation) {
  close_output_file_writer();
  if (segment_index == 0) {
    prior_segments_duration_ms_ = 0;
  }
  if (!tmpl.valid || !tmpl.video_par) {
    return false;
  }

  prune_storage_if_needed(cfg.output_dir, cfg.max_storage_gb);

  const std::string container = normalize_container(cfg.container);
  const std::string output_path = make_unique_output_path(
      cfg.output_dir, camera_label, session_stamp, container, segment_index);
  const char *format_name = (container == "mp4") ? "mp4" : "matroska";

  AVFormatContext *ctx = nullptr;
  int ret = avformat_alloc_output_context2(&ctx, nullptr, format_name,
                                           output_path.c_str());
  if (ret < 0 || !ctx) {
    std::lock_guard<std::mutex> lock(mutex_);
    last_error_ = "Could not create muxer: " + av_err_string(ret);
    return false;
  }

  AVStream *out_video = avformat_new_stream(ctx, nullptr);
  if (!out_video) {
    avformat_free_context(ctx);
    std::lock_guard<std::mutex> lock(mutex_);
    last_error_ = "Could not allocate video output stream";
    return false;
  }
  ret = avcodec_parameters_copy(out_video->codecpar, tmpl.video_par);
  if (ret < 0) {
    avformat_free_context(ctx);
    std::lock_guard<std::mutex> lock(mutex_);
    last_error_ = "Could not copy video parameters: " + av_err_string(ret);
    return false;
  }
  out_video->codecpar->codec_tag = 0;
  out_video->time_base = AVRational{tmpl.video_tb_num, tmpl.video_tb_den};
  out_video_index_ = out_video->index;

  out_audio_index_ = -1;
  if (cfg.include_audio && tmpl.audio_par) {
    AVStream *out_audio = avformat_new_stream(ctx, nullptr);
    if (out_audio &&
        avcodec_parameters_copy(out_audio->codecpar, tmpl.audio_par) >= 0) {
      out_audio->codecpar->codec_tag = 0;
      out_audio->time_base = AVRational{tmpl.audio_tb_num, tmpl.audio_tb_den};
      out_audio_index_ = out_audio->index;

      // Convert ADTS AAC from MPEG-TS to raw ASC when muxing into MP4.
      if (container == "mp4" &&
          out_audio->codecpar->codec_id == AV_CODEC_ID_AAC) {
        const AVBitStreamFilter *bsf = av_bsf_get_by_name("aac_adtstoasc");
        if (bsf && av_bsf_alloc(bsf, &aac_bsf_) >= 0) {
          if (avcodec_parameters_copy(aac_bsf_->par_in, out_audio->codecpar) <
                  0 ||
              av_bsf_init(aac_bsf_) < 0) {
            av_bsf_free(&aac_bsf_);
            aac_bsf_ = nullptr;
          }
        }
      }
    }
  }

  if (!(ctx->oformat->flags & AVFMT_NOFILE)) {
    ret = avio_open(&ctx->pb, output_path.c_str(), AVIO_FLAG_WRITE);
    if (ret < 0) {
      if (aac_bsf_) {
        av_bsf_free(&aac_bsf_);
        aac_bsf_ = nullptr;
      }
      avformat_free_context(ctx);
      std::lock_guard<std::mutex> lock(mutex_);
      last_error_ = "Could not open output file: " + av_err_string(ret);
      return false;
    }
  }

  AVDictionary *mux_opts = nullptr;
  if (container == "mp4") {
    av_dict_set(&mux_opts, "movflags",
                "+frag_keyframe+empty_moov+default_base_moof", 0);
  }
  ret = avformat_write_header(ctx, &mux_opts);
  av_dict_free(&mux_opts);
  if (ret < 0) {
    if (aac_bsf_) {
      av_bsf_free(&aac_bsf_);
      aac_bsf_ = nullptr;
    }
    if (!(ctx->oformat->flags & AVFMT_NOFILE) && ctx->pb) {
      avio_closep(&ctx->pb);
    }
    avformat_free_context(ctx);
    std::lock_guard<std::mutex> lock(mutex_);
    last_error_ = "Could not write container header: " + av_err_string(ret);
    return false;
  }

  out_ctx_ = ctx;
  active_generation_ = generation;
  active_output_path_ = output_path;
  register_active_path(active_output_path_);
  rebaser_.reset();
  {
    std::lock_guard<std::mutex> lock(mutex_);
    current_file_ = output_path;
    last_error_.clear();
  }
  return true;
}

void IsoRecorder::write_packet_writer(AVPacket *pkt, int64_t offset_us,
                                      bool is_video,
                                      const OpenStreamIsoRecordConfig &cfg,
                                      const std::string &camera_label,
                                      const std::string &session_stamp,
                                      const StreamTemplate &tmpl,
                                      uint64_t generation) {
  if (!pkt) return;

  const bool is_keyframe = is_video && ((pkt->flags & AV_PKT_FLAG_KEY) != 0);

  // Segment rollover on a clean video keyframe when segment_minutes > 0.
  if (out_ctx_ && is_keyframe && cfg.segment_minutes > 0 &&
      rebaser_.is_anchored()) {
    const uint64_t limit_ms =
        static_cast<uint64_t>(cfg.segment_minutes) * 60ULL * 1000ULL;
    if (rebaser_.duration_ms() >= limit_ms) {
      int next_seg = 0;
      {
        std::lock_guard<std::mutex> lock(mutex_);
        next_seg = ++segment_index_;
      }
      if (!open_output_file_locked_writer(cfg, camera_label, session_stamp,
                                          next_seg, tmpl, generation)) {
        av_packet_free(&pkt);
        return;
      }
    }
  }

  if (!out_ctx_) {
    // Wait for a clean video keyframe before creating the output file so we
    // never leave empty or unplayable files on disk.
    if (!is_keyframe) {
      av_packet_free(&pkt);
      return;
    }
    int seg = 0;
    {
      std::lock_guard<std::mutex> lock(mutex_);
      seg = segment_index_;
    }
    if (!open_output_file_locked_writer(cfg, camera_label, session_stamp, seg,
                                        tmpl, generation)) {
      av_packet_free(&pkt);
      return;
    }
  }

  if (cfg.timeline && !active_timeline_) {
    active_timeline_ = cfg.timeline;
    active_clip_ = {camera_label, active_output_path_, offset_us, 0, out_audio_index_ >= 0,
                    tmpl.video_par->width, tmpl.video_par->height, tmpl.fps_num, tmpl.fps_den};
  }
  const int out_index = is_video ? out_video_index_ : out_audio_index_;
  if (out_index < 0) {
    av_packet_free(&pkt);
    return;
  }

  const AVRational in_tb =
      is_video ? AVRational{tmpl.video_tb_num, tmpl.video_tb_den}
               : AVRational{tmpl.audio_tb_num, tmpl.audio_tb_den};
  const int64_t pts_us = to_microseconds(pkt->pts, in_tb);
  const int64_t dts_us = to_microseconds(pkt->dts, in_tb);
  const auto rebased = is_video
                           ? rebaser_.rebase_video(pts_us, dts_us, is_keyframe)
                           : rebaser_.rebase_audio(pts_us, dts_us);
  if (!rebased.accept) {
    av_packet_free(&pkt);
    return;
  }

  if (is_video) {
    waiting_for_keyframe_.store(false, std::memory_order_release);
  }

  AVStream *out_stream = out_ctx_->streams[out_index];
  pkt->stream_index = out_index;
  int64_t out_pts = av_rescale_q(rebased.pts_us, AVRational{1, 1'000'000},
                                 out_stream->time_base);
  int64_t out_dts = av_rescale_q(rebased.dts_us, AVRational{1, 1'000'000},
                                 out_stream->time_base);
  int64_t &last_out_dts = is_video ? last_out_video_dts_ : last_out_audio_dts_;
  if (last_out_dts != kNoPts && out_dts <= last_out_dts) {
    out_dts = last_out_dts + 1;
  }
  if (out_pts < out_dts) {
    out_pts = out_dts;
  }
  last_out_dts = out_dts;
  pkt->pts = out_pts;
  pkt->dts = out_dts;
  if (pkt->duration > 0) {
    pkt->duration = av_rescale_q(pkt->duration, in_tb, out_stream->time_base);
  }
  pkt->pos = -1;

  const uint64_t pkt_bytes =
      pkt->size > 0 ? static_cast<uint64_t>(pkt->size) : 0;

  // Apply ADTS-to-ASC filter for AAC audio in MP4 containers when needed.
  if (!is_video && aac_bsf_ && has_adts_header(pkt->data, pkt->size)) {
    if (av_bsf_send_packet(aac_bsf_, pkt) == 0) {
      av_packet_unref(pkt);
      while (av_bsf_receive_packet(aac_bsf_, pkt) == 0) {
        const uint64_t out_bytes =
            pkt->size > 0 ? static_cast<uint64_t>(pkt->size) : 0;
        pkt->stream_index = out_index;
        const int write_ret = av_interleaved_write_frame(out_ctx_, pkt);
        if (write_ret < 0) {
          std::lock_guard<std::mutex> lock(mutex_);
          last_error_ = "Write error: " + av_err_string(write_ret);
          break;
        }
        bytes_written_.fetch_add(out_bytes, std::memory_order_relaxed);
      }
    }
    av_packet_free(&pkt);
    duration_ms_.store(prior_segments_duration_ms_ + rebaser_.duration_ms(),
                       std::memory_order_relaxed);
    return;
  }

  // av_interleaved_write_frame consumes the packet, including its duration.
  const auto frame_us = is_video && active_timeline_
                            ? to_microseconds(pkt->duration, out_stream->time_base) : 0;
  const int write_ret = av_interleaved_write_frame(out_ctx_, pkt);
  av_packet_free(&pkt);
  if (write_ret < 0) {
    std::lock_guard<std::mutex> lock(mutex_);
    last_error_ = "Write error: " + av_err_string(write_ret);
    return;
  }
  if (is_video && active_timeline_) {
    const auto &fmt = active_timeline_->format;
    const auto fallback = tmpl.fps_num > 0 && tmpl.fps_den > 0
                              ? 1'000'000LL * tmpl.fps_den / tmpl.fps_num
                              : 1'000'000LL * fmt.fps_den / fmt.fps_num;
    active_clip_.duration_us = std::max<int64_t>(
        active_clip_.duration_us, rebased.pts_us + (frame_us > 0 ? frame_us : fallback));
  }
  bytes_written_.fetch_add(pkt_bytes, std::memory_order_relaxed);
  duration_ms_.store(prior_segments_duration_ms_ + rebaser_.duration_ms(),
                     std::memory_order_relaxed);
}

void IsoRecorder::writer_loop() {
  StreamTemplate local_tmpl;
  uint64_t local_tmpl_gen = 0;

  while (true) {
    QueuedPacket item;
    OpenStreamIsoRecordConfig cfg_copy;
    std::string label_copy;
    std::string stamp_copy;
    uint64_t current_gen = 0;
    bool armed_now = false;
    bool shutdown_now = false;

    {
      std::unique_lock<std::mutex> lock(mutex_);
      cv_.wait(lock, [&] {
        return shutdown_requested_ || !queue_.empty() ||
               (out_ctx_ != nullptr &&
                (!armed_.load(std::memory_order_relaxed) ||
                 generation_ != active_generation_));
      });
      shutdown_now = shutdown_requested_;
      armed_now = armed_.load(std::memory_order_relaxed);
      current_gen = generation_;
      cfg_copy = config_;
      label_copy = camera_label_;
      stamp_copy = session_stamp_;

      if (!shutdown_now && armed_now && stream_template_.valid &&
          local_tmpl_gen != current_gen) {
        local_tmpl.clear();
        if (stream_template_.video_par) {
          local_tmpl.video_par = avcodec_parameters_alloc();
          if (local_tmpl.video_par &&
              avcodec_parameters_copy(local_tmpl.video_par,
                                      stream_template_.video_par) >= 0) {
            local_tmpl.video_tb_num = stream_template_.video_tb_num;
            local_tmpl.video_tb_den = stream_template_.video_tb_den;
            local_tmpl.fps_num = stream_template_.fps_num;
            local_tmpl.fps_den = stream_template_.fps_den;
            local_tmpl.valid = true;
          }
        }
        if (local_tmpl.valid && stream_template_.audio_par) {
          local_tmpl.audio_par = avcodec_parameters_alloc();
          if (local_tmpl.audio_par &&
              avcodec_parameters_copy(local_tmpl.audio_par,
                                      stream_template_.audio_par) >= 0) {
            local_tmpl.audio_tb_num = stream_template_.audio_tb_num;
            local_tmpl.audio_tb_den = stream_template_.audio_tb_den;
          } else if (local_tmpl.audio_par) {
            avcodec_parameters_free(&local_tmpl.audio_par);
            local_tmpl.audio_par = nullptr;
          }
        }
        local_tmpl_gen = current_gen;
      }

      if (!queue_.empty()) {
        item = queue_.front();
        queue_.pop_front();
        const size_t sz = (item.pkt && item.pkt->size > 0)
                              ? static_cast<size_t>(item.pkt->size)
                              : 0;
        queued_bytes_ = (sz <= queued_bytes_) ? (queued_bytes_ - sz) : 0;
      }
    }

    if (shutdown_now) {
      if (item.pkt) av_packet_free(&item.pkt);
      close_output_file_writer();
      local_tmpl.clear();
      return;
    }

    if (out_ctx_ && (!armed_now || active_generation_ != current_gen)) {
      close_output_file_writer();
      if (!armed_now) {
        prior_segments_duration_ms_ = 0;
      }
    }

    if (!item.pkt) {
      continue;
    }

    if (!armed_now || item.generation != current_gen || !local_tmpl.valid) {
      av_packet_free(&item.pkt);
      continue;
    }

    write_packet_writer(item.pkt, item.offset_us, item.is_video, cfg_copy, label_copy,
                        stamp_copy, local_tmpl, current_gen);
  }
}

}  // namespace openstream::iso
