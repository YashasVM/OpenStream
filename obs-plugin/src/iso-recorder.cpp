#include "iso-recorder.hpp"

#include <chrono>
#include <cstring>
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
#include <libavutil/channel_layout.h>
#include <libavutil/dict.h>
#include <libavutil/error.h>
#include <libavutil/mathematics.h>
#include <libavutil/mem.h>
}

namespace openstream::iso {
namespace {

std::mutex g_active_paths_mutex;
std::set<std::string> g_active_iso_paths;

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

int64_t steady_now_ns() {
  return std::chrono::duration_cast<std::chrono::nanoseconds>(
             std::chrono::steady_clock::now().time_since_epoch())
      .count();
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
  std::lock_guard<std::mutex> lock(g_active_paths_mutex);
  std::error_code ec;
  auto claim = [&](const fs::path &p) -> std::string {
    const std::string s = p.string();
    if (g_active_iso_paths.count(s) == 0 && !fs::exists(p, ec)) {
      g_active_iso_paths.insert(s);
      return s;
    }
    return {};
  };
  if (auto claimed = claim(candidate); !claimed.empty()) {
    return claimed;
  }
  const std::string ext = "." + normalize_container(container);
  const std::string stem = candidate.stem().string();
  for (int suffix = 2; suffix <= 999; ++suffix) {
    if (auto claimed = claim(base_dir / (stem + "_" + std::to_string(suffix) + ext));
        !claimed.empty()) {
      return claimed;
    }
  }
  g_active_iso_paths.insert(candidate.string());
  return candidate.string();
}

bool has_adts_header(const uint8_t *data, int size) {
  return data != nullptr && size >= 7 && data[0] == 0xFF &&
         (data[1] & 0xF0) == 0xF0;
}

VideoCodecKind codec_kind_from_av(AVCodecID id) {
  switch (id) {
    case AV_CODEC_ID_H264:
      return VideoCodecKind::H264;
    case AV_CODEC_ID_HEVC:
      return VideoCodecKind::Hevc;
    default:
      return VideoCodecKind::Other;
  }
}

bool replace_extradata(AVCodecParameters *par, const uint8_t *data, size_t size) {
  if (!par || !data || size == 0) return false;
  auto *buf = static_cast<uint8_t *>(
      av_mallocz(size + AV_INPUT_BUFFER_PADDING_SIZE));
  if (!buf) return false;
  std::memcpy(buf, data, size);
  av_freep(&par->extradata);
  par->extradata = buf;
  par->extradata_size = static_cast<int>(size);
  return true;
}

void remove_file_quietly(const std::string &path) {
  if (path.empty()) return;
  std::error_code ec;
  std::filesystem::remove(std::filesystem::path(path), ec);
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
  fps_num = 0;
  fps_den = 0;
  valid = false;
}

bool IsoRecorder::StreamTemplate::copy_from(const StreamTemplate &src) {
  clear();
  if (!src.valid || !src.video_par) return false;
  video_par = avcodec_parameters_alloc();
  if (!video_par || avcodec_parameters_copy(video_par, src.video_par) < 0) {
    clear();
    return false;
  }
  video_tb_num = src.video_tb_num;
  video_tb_den = src.video_tb_den;
  fps_num = src.fps_num;
  fps_den = src.fps_den;
  if (src.audio_par) {
    audio_par = avcodec_parameters_alloc();
    if (audio_par && avcodec_parameters_copy(audio_par, src.audio_par) >= 0) {
      audio_tb_num = src.audio_tb_num;
      audio_tb_den = src.audio_tb_den;
    } else if (audio_par) {
      avcodec_parameters_free(&audio_par);
      audio_par = nullptr;
    }
  }
  valid = true;
  return true;
}

void IsoRecorder::snapshot_drain_locked(bool move_template) {
  if (queue_.empty() || queue_.back().generation != generation_ ||
      !stream_template_.valid) {
    return;
  }
  drain_.clear();
  drain_.config = config_;
  drain_.camera_label = camera_label_;
  drain_.session_stamp = session_stamp_;
  drain_.generation = generation_;
  drain_.session_id = session_id_;
  if (move_template) {
    drain_.tmpl = stream_template_;
    stream_template_.video_par = nullptr;
    stream_template_.audio_par = nullptr;
    stream_template_.valid = false;
  } else {
    drain_.tmpl.copy_from(stream_template_);
  }
  drain_.active = drain_.tmpl.valid;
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
  drop_until_keyframe_ = false;
  last_error_.clear();
  current_file_.clear();
  clear_queue_locked();
  drain_.clear();
  ++session_id_;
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
  snapshot_drain_locked(/*move_template=*/false);
  waiting_for_keyframe_.store(false, std::memory_order_release);
  drop_until_keyframe_ = false;
  config_.timeline.reset();
  ++generation_;
  cv_.notify_one();
}

void IsoRecorder::shutdown() {
  std::thread to_join;
  {
    std::lock_guard<std::mutex> lock(mutex_);
    snapshot_drain_locked(/*move_template=*/true);
    armed_.store(false, std::memory_order_release);
    waiting_for_keyframe_.store(false, std::memory_order_release);
    drop_until_keyframe_ = false;
    config_.timeline.reset();
    shutdown_requested_ = true;
    ++generation_;
    if (writer_thread_.joinable()) {
      to_join = std::move(writer_thread_);
    }
  }
  cv_.notify_all();
  if (to_join.joinable()) {
    to_join.join();
  }
  std::lock_guard<std::mutex> lock(mutex_);
  clear_queue_locked();
  drain_.clear();
  stream_template_.clear();
}

void IsoRecorder::on_stream_opened(const AVStream *video_stream,
                                   const AVStream *audio_stream) {
  std::lock_guard<std::mutex> lock(mutex_);
  drop_until_keyframe_ = false;
  stream_template_.clear();
  fallback_video_width_.store(0, std::memory_order_release);
  fallback_video_height_.store(0, std::memory_order_release);
  fallback_audio_sample_rate_.store(0, std::memory_order_release);
  fallback_audio_channels_.store(0, std::memory_order_release);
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
  snapshot_drain_locked(/*move_template=*/true);
  stream_template_.clear();
  drop_until_keyframe_ = false;
  fallback_video_width_.store(0, std::memory_order_release);
  fallback_video_height_.store(0, std::memory_order_release);
  fallback_audio_sample_rate_.store(0, std::memory_order_release);
  fallback_audio_channels_.store(0, std::memory_order_release);
  ++generation_;
  if (armed_.load(std::memory_order_acquire)) {
    waiting_for_keyframe_.store(true, std::memory_order_release);
  }
  cv_.notify_one();
}

void IsoRecorder::on_video_dimensions(int width, int height) {
  if (width <= 0 || height <= 0) return;
  fallback_video_width_.store(width, std::memory_order_release);
  fallback_video_height_.store(height, std::memory_order_release);
}

void IsoRecorder::on_audio_format(int sample_rate, int channels) {
  if (sample_rate <= 0 || channels <= 0) return;
  fallback_audio_sample_rate_.store(sample_rate, std::memory_order_release);
  fallback_audio_channels_.store(channels, std::memory_order_release);
}

void IsoRecorder::push_packet(const AVPacket *packet, bool is_video) {
  if (!packet || !armed_.load(std::memory_order_acquire)) {
    return;
  }
  std::lock_guard<std::mutex> lock(mutex_);
  if (!armed_.load(std::memory_order_relaxed) || !stream_template_.valid) {
    return;
  }
  if (!is_video && !config_.include_audio) {
    return;
  }
  if ((packet->flags & AV_PKT_FLAG_CORRUPT) != 0) {
    if (is_video) drop_until_keyframe_ = true;
    return;
  }
  const bool is_key = (packet->flags & AV_PKT_FLAG_KEY) != 0;
  if (is_video && drop_until_keyframe_ && !is_key) {
    dropped_packets_.fetch_add(1, std::memory_order_relaxed);
    return;
  }
  const size_t pkt_size = packet->size > 0 ? static_cast<size_t>(packet->size) : 0;
  if (queue_.size() >= kMaxQueuedPackets ||
      queued_bytes_ + pkt_size > kMaxQueuedBytes) {
    dropped_packets_.fetch_add(1, std::memory_order_relaxed);
    if (is_video) drop_until_keyframe_ = true;
    return;
  }
  AVPacket *cloned = av_packet_alloc();
  if (!cloned) {
    dropped_packets_.fetch_add(1, std::memory_order_relaxed);
    if (is_video) drop_until_keyframe_ = true;
    return;
  }
  if (av_packet_ref(cloned, packet) < 0) {
    av_packet_free(&cloned);
    dropped_packets_.fetch_add(1, std::memory_order_relaxed);
    if (is_video) drop_until_keyframe_ = true;
    return;
  }
  if (is_video && is_key) drop_until_keyframe_ = false;
  const auto offset_us = config_.timeline && is_video && is_key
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
    remove_file_quietly(path);
  }
}

void IsoRecorder::reset_writer_stream_state() {
  local_video_params_.reset();
  local_audio_params_ = {};
  pending_resolution_split_ = false;
  pending_audio_split_ = false;
  audio_wait_start_us_ = kNoPts;
  audio_wait_start_steady_ns_ = 0;
  open_backoff_.reset();
}

bool IsoRecorder::has_audio_params_writer(const StreamTemplate &tmpl) const {
  if (!tmpl.audio_par) return false;
  if (tmpl.audio_par->sample_rate > 0 &&
      tmpl.audio_par->ch_layout.nb_channels > 0) {
    return true;
  }
  if (local_audio_params_.valid && local_audio_params_.sample_rate > 0 &&
      local_audio_params_.channels > 0) {
    return true;
  }
  const int fb_sr =
      fallback_audio_sample_rate_.load(std::memory_order_acquire);
  const int fb_ch =
      fallback_audio_channels_.load(std::memory_order_acquire);
  return fb_sr > 0 && fb_ch > 0;
}

void IsoRecorder::init_writer_params_from_template(const StreamTemplate &tmpl) {
  reset_writer_stream_state();
  if (!tmpl.valid || !tmpl.video_par) return;
  local_video_params_.reset(codec_kind_from_av(tmpl.video_par->codec_id));
  if (tmpl.video_par->width > 0 && tmpl.video_par->height > 0) {
    local_video_params_.set_fallback_dimensions(tmpl.video_par->width,
                                                tmpl.video_par->height);
  }
  if (tmpl.video_par->extradata && tmpl.video_par->extradata_size > 0) {
    local_video_params_.ingest_extradata(
        tmpl.video_par->extradata,
        static_cast<size_t>(tmpl.video_par->extradata_size));
  }
  if (tmpl.audio_par && tmpl.audio_par->sample_rate > 0 &&
      tmpl.audio_par->ch_layout.nb_channels > 0) {
    local_audio_params_.sample_rate = tmpl.audio_par->sample_rate;
    local_audio_params_.channels = tmpl.audio_par->ch_layout.nb_channels;
    local_audio_params_.valid = true;
  }
}

void IsoRecorder::close_output_file_writer(bool increment_segment_if_written) {
  int trailer_result = 0;
  int close_result = 0;
  const bool had_packets = (active_video_packets_written_ > 0);
  const std::string closed_path = active_output_path_;

  if (aac_bsf_) {
    av_bsf_free(&aac_bsf_);
    aac_bsf_ = nullptr;
  }
  if (out_ctx_) {
    if (had_packets) {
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

  if (!closed_path.empty()) {
    unregister_active_path(closed_path);
    active_output_path_.clear();
  }

  if (!had_packets) {
    if (!closed_path.empty()) {
      remove_file_quietly(closed_path);
      std::lock_guard<std::mutex> lock(mutex_);
      if (current_file_ == closed_path) {
        current_file_.clear();
      }
    }
    active_timeline_.reset();
    active_clip_ = {};
  } else {
    if (trailer_result < 0 || close_result < 0) {
      std::lock_guard<std::mutex> lock(mutex_);
      last_error_ = "Could not finalize ISO file: " +
                    av_err_string(trailer_result < 0 ? trailer_result : close_result);
    }
    if (active_timeline_) {
      active_timeline_->finish_clip(std::move(active_clip_), trailer_result,
                                    close_result);
    }
    active_timeline_.reset();
    active_clip_ = {};
    if (increment_segment_if_written) {
      std::lock_guard<std::mutex> lock(mutex_);
      ++segment_index_;
    }
  }

  out_video_index_ = -1;
  out_audio_index_ = -1;
  active_width_ = 0;
  active_height_ = 0;
  active_generation_ = 0;
  active_video_packets_written_ = 0;
  last_out_video_dts_ = kNoPts;
  last_out_audio_dts_ = kNoPts;
  last_raw_video_dts_us_ = kNoPts;
  last_raw_audio_dts_us_ = kNoPts;
  rebaser_.reset();
}

bool IsoRecorder::open_output_file_locked_writer(
    const OpenStreamIsoRecordConfig &cfg,
    const std::string &camera_label,
    const std::string &session_stamp,
    int segment_index,
    const StreamTemplate &tmpl,
    uint64_t generation) {
  close_output_file_writer(/*increment_segment_if_written=*/false);
  if (!tmpl.valid || !tmpl.video_par) {
    return false;
  }

  const VideoDimensions dims = local_video_params_.dimensions();
  if (!dims.valid() || !local_video_params_.has_complete_extradata()) {
    return false;
  }

  prune_storage_if_needed(cfg.output_dir, cfg.max_storage_gb);

  const std::string container = normalize_container(cfg.container);
  const std::string output_path = make_unique_output_path(
      cfg.output_dir, camera_label, session_stamp, container, segment_index);
  const char *format_name = (container == "mp4") ? "mp4" : "matroska";

  auto fail_open = [&](const std::string &message, AVFormatContext *ctx,
                       bool remove_output) -> bool {
    if (aac_bsf_) {
      av_bsf_free(&aac_bsf_);
      aac_bsf_ = nullptr;
    }
    if (ctx) {
      if (ctx->oformat && !(ctx->oformat->flags & AVFMT_NOFILE) && ctx->pb) {
        avio_closep(&ctx->pb);
      }
      avformat_free_context(ctx);
    }
    if (remove_output) {
      remove_file_quietly(output_path);
    }
    unregister_active_path(output_path);
    open_backoff_.record_failure(steady_now_ns());
    out_video_index_ = -1;
    out_audio_index_ = -1;
    {
      std::lock_guard<std::mutex> lock(mutex_);
      last_error_ = message;
    }
    return false;
  };

  AVFormatContext *ctx = nullptr;
  int ret = avformat_alloc_output_context2(&ctx, nullptr, format_name,
                                           output_path.c_str());
  if (ret < 0 || !ctx) {
    return fail_open("Could not create muxer: " + av_err_string(ret), nullptr,
                     false);
  }

  AVStream *out_video = avformat_new_stream(ctx, nullptr);
  if (!out_video) {
    return fail_open("Could not allocate video output stream", ctx, false);
  }
  ret = avcodec_parameters_copy(out_video->codecpar, tmpl.video_par);
  if (ret < 0) {
    return fail_open("Could not copy video parameters: " + av_err_string(ret),
                     ctx, false);
  }
  out_video->codecpar->codec_tag = 0;
  out_video->codecpar->width = dims.width;
  out_video->codecpar->height = dims.height;

  // Populate Annex-B parameter-set extradata whenever the demuxer opened
  // without extradata or in-band SPS/PPS/VPS updated the active stream
  // configuration (including mid-recording resolution changes).
  if (out_video->codecpar->extradata_size <= 0 ||
      local_video_params_.has_inband_params()) {
    const auto extradata = local_video_params_.build_annexb_extradata();
    if (!extradata.empty() &&
        !replace_extradata(out_video->codecpar, extradata.data(),
                           extradata.size())) {
      return fail_open("Could not allocate video extradata", ctx, false);
    }
  }
  out_video->time_base = AVRational{tmpl.video_tb_num, tmpl.video_tb_den};
  if (tmpl.fps_num > 0 && tmpl.fps_den > 0) {
    out_video->avg_frame_rate = AVRational{tmpl.fps_num, tmpl.fps_den};
  }
  out_video_index_ = out_video->index;

  out_audio_index_ = -1;
  if (cfg.include_audio && tmpl.audio_par) {
    int audio_sr = tmpl.audio_par->sample_rate;
    int audio_ch = tmpl.audio_par->ch_layout.nb_channels;
    if ((audio_sr <= 0 || audio_ch <= 0) && local_audio_params_.valid) {
      audio_sr = local_audio_params_.sample_rate;
      audio_ch = local_audio_params_.channels;
    }
    if (audio_sr <= 0 || audio_ch <= 0) {
      const int fb_sr =
          fallback_audio_sample_rate_.load(std::memory_order_acquire);
      const int fb_ch =
          fallback_audio_channels_.load(std::memory_order_acquire);
      if (fb_sr > 0 && fb_ch > 0) {
        audio_sr = fb_sr;
        audio_ch = fb_ch;
      }
    }
    if (audio_sr > 0 && audio_ch > 0) {
      AVStream *out_audio = avformat_new_stream(ctx, nullptr);
      if (out_audio &&
          avcodec_parameters_copy(out_audio->codecpar, tmpl.audio_par) >= 0) {
        out_audio->codecpar->codec_tag = 0;
        out_audio->codecpar->sample_rate = audio_sr;
        if (out_audio->codecpar->ch_layout.nb_channels <= 0) {
          av_channel_layout_default(&out_audio->codecpar->ch_layout, audio_ch);
        }
        if (out_audio->codecpar->codec_id == AV_CODEC_ID_AAC &&
            out_audio->codecpar->frame_size <= 0) {
          out_audio->codecpar->frame_size = 1024;
        }
        // For fragmented MP4 (+empty_moov), write the 2-byte ASC into the moov
        // header up front. For Matroska, leave extradata empty when ADTS input
        // will supply NEW_EXTRADATA via aac_adtstoasc so matroskaenc reserves
        // space for its updated TrackEntry (avoids EBML overrun on trailer).
        if (container == "mp4" &&
            out_audio->codecpar->codec_id == AV_CODEC_ID_AAC &&
            out_audio->codecpar->extradata_size <= 0 &&
            local_audio_params_.valid &&
            (local_audio_params_.asc[0] != 0 ||
             local_audio_params_.asc[1] != 0)) {
          replace_extradata(out_audio->codecpar,
                            local_audio_params_.asc.data(),
                            local_audio_params_.asc.size());
        }
        out_audio->time_base = AVRational{tmpl.audio_tb_num, tmpl.audio_tb_den};
        out_audio_index_ = out_audio->index;

        // Convert ADTS AAC from MPEG-TS to raw AAC + ASC for both MP4 and MKV.
        if (out_audio->codecpar->codec_id == AV_CODEC_ID_AAC) {
          const AVBitStreamFilter *bsf = av_bsf_get_by_name("aac_adtstoasc");
          if (bsf && av_bsf_alloc(bsf, &aac_bsf_) >= 0) {
            if (avcodec_parameters_copy(aac_bsf_->par_in,
                                        out_audio->codecpar) < 0 ||
                av_bsf_init(aac_bsf_) < 0) {
              av_bsf_free(&aac_bsf_);
              aac_bsf_ = nullptr;
            }
          }
        }
      }
    }
  }

  bool file_created = false;
  if (!(ctx->oformat->flags & AVFMT_NOFILE)) {
    ret = avio_open(&ctx->pb, output_path.c_str(), AVIO_FLAG_WRITE);
    if (ret < 0) {
      return fail_open("Could not open output file: " + av_err_string(ret), ctx,
                       false);
    }
    file_created = true;
  }

  AVDictionary *mux_opts = nullptr;
  if (container == "mp4") {
    av_dict_set(&mux_opts, "movflags",
                "+frag_keyframe+empty_moov+default_base_moof", 0);
  }
  ret = avformat_write_header(ctx, &mux_opts);
  av_dict_free(&mux_opts);
  if (ret < 0) {
    return fail_open("Could not write container header: " + av_err_string(ret),
                     ctx, file_created);
  }

  out_ctx_ = ctx;
  active_generation_ = generation;
  active_width_ = dims.width;
  active_height_ = dims.height;
  active_output_path_ = output_path;
  active_video_packets_written_ = 0;
  last_raw_video_dts_us_ = kNoPts;
  last_raw_audio_dts_us_ = kNoPts;
  open_backoff_.reset();
  pending_resolution_split_ = false;
  pending_audio_split_ = false;
  audio_wait_start_us_ = kNoPts;
  audio_wait_start_steady_ns_ = 0;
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

  bool is_keyframe = false;
  if (is_video) {
    const int fb_w = fallback_video_width_.load(std::memory_order_acquire);
    const int fb_h = fallback_video_height_.load(std::memory_order_acquire);
    if (fb_w > 0 && fb_h > 0) {
      local_video_params_.set_fallback_dimensions(fb_w, fb_h);
    }

    const auto scan = local_video_params_.ingest_packet(
        pkt->data, pkt->size > 0 ? static_cast<size_t>(pkt->size) : 0);
    if (scan.params_changed && !out_ctx_) {
      // Newly received parameter sets may unblock an earlier open failure.
      open_backoff_.reset();
    }

    if (out_ctx_ && local_video_params_.has_dimensions()) {
      const auto dims = local_video_params_.dimensions();
      if (dims.width != active_width_ || dims.height != active_height_) {
        pending_resolution_split_ = true;
      }
    }

    if (scan.is_annexb) {
      if (!scan.has_vcl) {
        // Parameter-set / AUD / SEI only packet: parameter sets are now cached,
        // wait for the coded IDR access unit before opening or splitting.
        av_packet_free(&pkt);
        return;
      }
      is_keyframe = scan.is_idr || ((pkt->flags & AV_PKT_FLAG_KEY) != 0);
    } else {
      is_keyframe = (pkt->flags & AV_PKT_FLAG_KEY) != 0;
    }
  } else {
    if (pkt->size > 0 && has_adts_header(pkt->data, pkt->size) &&
        (!local_audio_params_.valid ||
         (local_audio_params_.asc[0] == 0 && local_audio_params_.asc[1] == 0))) {
      const auto parsed =
          parse_adts_header(pkt->data, static_cast<size_t>(pkt->size));
      if (parsed.valid) {
        local_audio_params_ = parsed;
      }
    }
  }

  const AVRational in_tb =
      is_video ? AVRational{tmpl.video_tb_num, tmpl.video_tb_den}
               : AVRational{tmpl.audio_tb_num, tmpl.audio_tb_den};
  const int64_t pts_us = to_microseconds(pkt->pts, in_tb);
  const int64_t dts_us = to_microseconds(pkt->dts, in_tb);
  const int64_t raw_dts_us = (dts_us != kNoPts) ? dts_us : pts_us;

  // Backward timestamp jump (encoder reset / 33-bit wrap): start a new
  // segment on the next keyframe instead of clamping frames 1 us apart.
  if (out_ctx_ && rebaser_.is_anchored() && raw_dts_us != kNoPts) {
    const int64_t last_raw =
        is_video ? last_raw_video_dts_us_ : last_raw_audio_dts_us_;
    if (last_raw != kNoPts &&
        (raw_dts_us - last_raw) < kMaxBackwardTimestampJumpUs) {
      close_output_file_writer(/*increment_segment_if_written=*/true);
      waiting_for_keyframe_.store(true, std::memory_order_release);
    }
  }

  // If the current segment opened video-only while audio parameters were still
  // unknown and audio parameters have now arrived, roll over to a new segment
  // on the next clean video keyframe so sound is included.
  if (out_ctx_ && out_audio_index_ < 0 && cfg.include_audio && tmpl.audio_par &&
      has_audio_params_writer(tmpl)) {
    pending_audio_split_ = true;
  }

  // Mid-recording resolution change: finalize the current segment and start a
  // new segment on the first keyframe carrying complete parameter sets for the
  // new resolution. Drop non-keyframes while waiting for that split point so
  // frames from the new resolution are never mixed into the old container.
  // Audio keeps going to the current segment until then.
  if (out_ctx_ && is_video && pending_resolution_split_) {
    if (!is_keyframe || !local_video_params_.is_ready_to_open()) {
      av_packet_free(&pkt);
      return;
    }
    if (!open_backoff_.can_attempt(steady_now_ns())) {
      av_packet_free(&pkt);
      return;
    }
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

  // Deferred audio arrival: keep writing video into the current segment until
  // the next clean keyframe, then start a new segment with both video & audio.
  if (out_ctx_ && pending_audio_split_ && is_video && is_keyframe &&
      local_video_params_.is_ready_to_open()) {
    if (open_backoff_.can_attempt(steady_now_ns())) {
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

  // Segment rollover on a clean video keyframe when segment_minutes > 0.
  if (out_ctx_ && is_keyframe && cfg.segment_minutes > 0 &&
      rebaser_.is_anchored()) {
    const uint64_t limit_ms =
        static_cast<uint64_t>(cfg.segment_minutes) * 60ULL * 1000ULL;
    if (rebaser_.duration_ms() >= limit_ms) {
      if (!open_backoff_.can_attempt(steady_now_ns())) {
        av_packet_free(&pkt);
        return;
      }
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
    // Wait for a clean, timed video keyframe with known dimensions and
    // complete parameter sets before creating any file on disk.
    if (!is_keyframe || raw_dts_us == kNoPts ||
        !local_video_params_.is_ready_to_open()) {
      av_packet_free(&pkt);
      return;
    }
    // When audio is requested and the programme declares an audio stream whose
    // parameters have not arrived yet, wait up to 2 s of media before opening
    // video-only so we don't permanently omit sound when video starts first.
    if (cfg.include_audio && tmpl.audio_par && !has_audio_params_writer(tmpl)) {
      constexpr int64_t kMaxAudioWaitMediaUs = 2'000'000LL;
      constexpr int64_t kMaxAudioWaitSteadyNs = 2'500'000'000LL;
      const AVRational vtb{tmpl.video_tb_num, tmpl.video_tb_den};
      const int64_t ts_us =
          to_microseconds(pkt->dts != AV_NOPTS_VALUE ? pkt->dts : pkt->pts, vtb);
      const int64_t now_ns = steady_now_ns();
      if (audio_wait_start_steady_ns_ == 0) {
        audio_wait_start_steady_ns_ = now_ns;
      }
      if (audio_wait_start_us_ == kNoPts && ts_us != kNoPts) {
        audio_wait_start_us_ = ts_us;
      }
      const bool media_timed_out =
          audio_wait_start_us_ != kNoPts && ts_us != kNoPts &&
          ts_us >= audio_wait_start_us_ &&
          (ts_us - audio_wait_start_us_) >= kMaxAudioWaitMediaUs;
      const bool steady_timed_out =
          (now_ns - audio_wait_start_steady_ns_) >= kMaxAudioWaitSteadyNs;
      if (!media_timed_out && !steady_timed_out) {
        av_packet_free(&pkt);
        return;
      }
    }
    if (!open_backoff_.can_attempt(steady_now_ns())) {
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
    active_clip_ = {camera_label, active_output_path_, offset_us, 0,
                    out_audio_index_ >= 0, active_width_, active_height_,
                    tmpl.fps_num, tmpl.fps_den};
  }
  const int out_index = is_video ? out_video_index_ : out_audio_index_;
  if (out_index < 0) {
    av_packet_free(&pkt);
    return;
  }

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

  auto handle_write_error = [&](int write_ret) {
    const std::string err = "Write error: " + av_err_string(write_ret);
    close_output_file_writer(/*increment_segment_if_written=*/true);
    open_backoff_.record_failure(steady_now_ns());
    waiting_for_keyframe_.store(true, std::memory_order_release);
    std::lock_guard<std::mutex> lock(mutex_);
    last_error_ = err;
  };

  // Apply ADTS-to-ASC filter for AAC audio in MP4 containers when needed.
  if (!is_video && aac_bsf_ && has_adts_header(pkt->data, pkt->size)) {
    bool wrote_audio = false;
    if (av_bsf_send_packet(aac_bsf_, pkt) == 0) {
      av_packet_unref(pkt);
      while (av_bsf_receive_packet(aac_bsf_, pkt) == 0) {
        const uint64_t out_bytes =
            pkt->size > 0 ? static_cast<uint64_t>(pkt->size) : 0;
        pkt->stream_index = out_index;
        const int write_ret = av_interleaved_write_frame(out_ctx_, pkt);
        if (write_ret < 0) {
          handle_write_error(write_ret);
          break;
        }
        wrote_audio = true;
        bytes_written_.fetch_add(out_bytes, std::memory_order_relaxed);
      }
    }
    av_packet_free(&pkt);
    if (wrote_audio && raw_dts_us != kNoPts) {
      last_raw_audio_dts_us_ = raw_dts_us;
    }
    if (out_ctx_) {
      duration_ms_.store(prior_segments_duration_ms_ + rebaser_.duration_ms(),
                         std::memory_order_relaxed);
    }
    return;
  }

  // av_interleaved_write_frame consumes the packet, including its duration.
  const auto frame_us = is_video && active_timeline_
                            ? to_microseconds(pkt->duration, out_stream->time_base) : 0;
  const int write_ret = av_interleaved_write_frame(out_ctx_, pkt);
  av_packet_free(&pkt);
  if (write_ret < 0) {
    handle_write_error(write_ret);
    return;
  }
  if (is_video) {
    ++active_video_packets_written_;
    if (raw_dts_us != kNoPts) last_raw_video_dts_us_ = raw_dts_us;
  } else if (raw_dts_us != kNoPts) {
    last_raw_audio_dts_us_ = raw_dts_us;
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
  OpenStreamIsoRecordConfig local_cfg;
  std::string local_label;
  std::string local_stamp;
  uint64_t local_session_id = 0;
  int64_t shutdown_deadline_ns = 0;

  while (true) {
    QueuedPacket item;
    uint64_t current_gen = 0;
    uint64_t current_session = 0;
    bool armed_now = false;
    bool shutdown_now = false;
    bool template_reloaded = false;

    {
      std::unique_lock<std::mutex> lock(mutex_);
      cv_.wait(lock, [&] {
        const bool armed = armed_.load(std::memory_order_relaxed);
        return shutdown_requested_ || !queue_.empty() ||
               (local_tmpl_gen != 0 && !armed) ||
               (out_ctx_ != nullptr &&
                (!armed || generation_ != active_generation_));
      });
      shutdown_now = shutdown_requested_;
      armed_now = armed_.load(std::memory_order_relaxed);
      current_gen = generation_;
      current_session = session_id_;
      if (shutdown_now && shutdown_deadline_ns == 0) {
        shutdown_deadline_ns = steady_now_ns() + kShutdownDrainTimeoutNs;
      }

      if (!queue_.empty() &&
          (!shutdown_now || steady_now_ns() < shutdown_deadline_ns)) {
        item = queue_.front();
        queue_.pop_front();
        const size_t sz = (item.pkt && item.pkt->size > 0)
                              ? static_cast<size_t>(item.pkt->size)
                              : 0;
        queued_bytes_ = (sz <= queued_bytes_) ? (queued_bytes_ - sz) : 0;

        if (item.generation != local_tmpl_gen) {
          if (drain_.active && item.generation == drain_.generation) {
            local_tmpl.clear();
            local_tmpl = drain_.tmpl;
            drain_.tmpl.video_par = nullptr;
            drain_.tmpl.audio_par = nullptr;
            drain_.tmpl.valid = false;
            local_cfg = std::move(drain_.config);
            local_label = std::move(drain_.camera_label);
            local_stamp = std::move(drain_.session_stamp);
            local_tmpl_gen = drain_.generation;
            local_session_id = drain_.session_id;
            drain_.active = false;
            template_reloaded = true;
          } else if (!shutdown_now && armed_now &&
                     item.generation == current_gen &&
                     local_tmpl.copy_from(stream_template_)) {
            local_cfg = config_;
            local_label = camera_label_;
            local_stamp = session_stamp_;
            local_tmpl_gen = current_gen;
            local_session_id = current_session;
            template_reloaded = true;
          }
        }
      }
    }

    if (item.pkt) {
      if (item.generation != local_tmpl_gen || !local_tmpl.valid) {
        av_packet_free(&item.pkt);
        continue;
      }
      if (out_ctx_ && active_generation_ != item.generation) {
        close_output_file_writer(
            /*increment_segment_if_written=*/active_session_id_ == local_session_id);
      }
      if (active_session_id_ != local_session_id) {
        prior_segments_duration_ms_ = 0;
        active_session_id_ = local_session_id;
      }
      if (template_reloaded) {
        init_writer_params_from_template(local_tmpl);
      }
      write_packet_writer(item.pkt, item.offset_us, item.is_video, local_cfg,
                          local_label, local_stamp, local_tmpl, item.generation);
      continue;
    }

    const bool new_session = (active_session_id_ != current_session);
    if (out_ctx_ &&
        (shutdown_now || !armed_now || active_generation_ != current_gen)) {
      const bool mid_session_reconnect =
          !shutdown_now && armed_now && !new_session;
      close_output_file_writer(
          /*increment_segment_if_written=*/mid_session_reconnect);
      if (shutdown_now || !armed_now || new_session) {
        prior_segments_duration_ms_ = 0;
        active_session_id_ = (!shutdown_now && armed_now) ? current_session : 0;
      }
      reset_writer_stream_state();
      local_tmpl.clear();
      local_tmpl_gen = 0;
      local_cfg.timeline.reset();
    } else if (shutdown_now || !armed_now) {
      prior_segments_duration_ms_ = 0;
      active_session_id_ = 0;
      reset_writer_stream_state();
      local_tmpl.clear();
      local_tmpl_gen = 0;
      local_cfg.timeline.reset();
    }
    if (shutdown_now) return;
  }
}

}  // namespace openstream::iso
