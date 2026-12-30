#pragma once

#include "iso-recorder-utils.hpp"
#include "iso-timeline.hpp"
#include "iso-video-params.hpp"
#include "openstream-control-api.hpp"

#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <deque>
#include <mutex>
#include <string>
#include <thread>

struct AVBSFContext;
struct AVCodecParameters;
struct AVFormatContext;
struct AVPacket;
struct AVStream;

namespace openstream::iso {

// Zero-CPU stream-copy ISO recorder for a single OpenStream camera source.
//
// Captures compressed H.264/HEVC + AAC AVPackets straight from the SRT MPEG-TS
// demuxer via zero-copy av_packet_ref() and writes them on a dedicated
// background writer thread using a bounded queue so slow disk I/O can never
// stall the live OBS stream.
class IsoRecorder {
 public:
  IsoRecorder();
  ~IsoRecorder();

  IsoRecorder(const IsoRecorder &) = delete;
  IsoRecorder &operator=(const IsoRecorder &) = delete;

  // Arm recording for this camera. If a stream is already open, recording
  // begins on the next clean video keyframe with known dimensions and
  // complete codec parameter sets. Thread-safe (may be called from UI or
  // lifecycle threads).
  bool start(const OpenStreamIsoRecordConfig &config,
             const std::string &camera_label);

  // Stop recording and finalize the container cleanly. Non-blocking for the
  // live decode thread; joins the writer thread only if shutdown() is called
  // on teardown.
  void stop();

  // Finalize and join the writer thread (called from openstream_destroy).
  void shutdown();

  // Called by the SRT worker thread when a stream opens / closes.
  void on_stream_opened(const AVStream *video_stream,
                        const AVStream *audio_stream);
  void on_stream_closed();

  // Optional fallback dimensions / audio format observed by the decoders when
  // the MPEG-TS demuxer opened before stream probing saw parameters.
  void on_video_dimensions(int width, int height);
  void on_audio_format(int sample_rate, int channels);

  // Called by decode_packets() right after av_read_frame(). Never blocks on
  // disk I/O: drops recording packets if the bounded queue is full.
  void push_packet(const AVPacket *packet, bool is_video);

  bool is_recording() const { return armed_.load(std::memory_order_acquire); }
  bool should_skip_hidden_decode() const {
    return armed_.load(std::memory_order_acquire) &&
           skip_hidden_decode_.load(std::memory_order_acquire);
  }

  OpenStreamIsoRecordStatus status() const;

 private:
  struct QueuedPacket {
    AVPacket *pkt = nullptr;
    bool is_video = false;
    uint64_t generation = 0;
    int64_t offset_us = 0;
  };

  struct StreamTemplate {
    AVCodecParameters *video_par = nullptr;
    AVCodecParameters *audio_par = nullptr;
    int video_tb_num = 1;
    int video_tb_den = 90000;
    int audio_tb_num = 1;
    int audio_tb_den = 90000;
    int fps_num = 0;
    int fps_den = 0;
    bool valid = false;

    void clear();
    bool copy_from(const StreamTemplate &src);
  };

  struct DrainSnapshot {
    OpenStreamIsoRecordConfig config;
    std::string camera_label, session_stamp;
    uint64_t generation = 0, session_id = 0;
    StreamTemplate tmpl;
    bool active = false;
    void clear() { config = {}; tmpl.clear(); active = false; }
  };

  void ensure_writer_started_locked();
  void snapshot_drain_locked(bool move_template);
  void writer_loop();
  bool open_output_file_locked_writer(const OpenStreamIsoRecordConfig &cfg,
                                      const std::string &camera_label,
                                      const std::string &session_stamp,
                                      int segment_index,
                                      const StreamTemplate &tmpl,
                                      uint64_t generation);
  void close_output_file_writer(bool increment_segment_if_written = false);
  void reset_writer_stream_state();
  void init_writer_params_from_template(const StreamTemplate &tmpl);
  bool has_audio_params_writer(const StreamTemplate &tmpl) const;
  void write_packet_writer(AVPacket *pkt, int64_t offset_us,
                           bool is_video,
                           const OpenStreamIsoRecordConfig &cfg,
                           const std::string &camera_label,
                           const std::string &session_stamp,
                           const StreamTemplate &tmpl,
                           uint64_t generation);
  void prune_storage_if_needed(const std::string &output_dir,
                               int max_storage_gb);
  void clear_queue_locked();

  static constexpr size_t kMaxQueuedPackets = 512;
  static constexpr size_t kMaxQueuedBytes = 32 * 1024 * 1024;
  static constexpr int64_t kMaxBackwardTimestampJumpUs = -1'000'000LL;
  static constexpr int64_t kShutdownDrainTimeoutNs = 3'000'000'000LL;

  mutable std::mutex mutex_;
  std::condition_variable cv_;
  std::thread writer_thread_;
  bool shutdown_requested_ = false;

  std::atomic<bool> armed_{false};
  std::atomic<bool> skip_hidden_decode_{true};
  std::atomic<bool> waiting_for_keyframe_{false};
  std::atomic<uint64_t> bytes_written_{0};
  std::atomic<uint64_t> duration_ms_{0};
  std::atomic<uint64_t> dropped_packets_{0};
  std::atomic<int> fallback_video_width_{0};
  std::atomic<int> fallback_video_height_{0};
  std::atomic<int> fallback_audio_sample_rate_{0};
  std::atomic<int> fallback_audio_channels_{0};

  OpenStreamIsoRecordConfig config_;
  std::string camera_label_ = "Camera";
  std::string session_stamp_;
  std::string current_file_;
  std::string last_error_;
  uint64_t generation_ = 0;
  uint64_t session_id_ = 0;
  int segment_index_ = 0;
  bool drop_until_keyframe_ = false;

  StreamTemplate stream_template_;
  DrainSnapshot drain_;
  std::deque<QueuedPacket> queue_;
  size_t queued_bytes_ = 0;

  // Writer-thread-only FFmpeg muxer state.
  AVFormatContext *out_ctx_ = nullptr;
  AVBSFContext *aac_bsf_ = nullptr;
  int out_video_index_ = -1;
  int out_audio_index_ = -1;
  int active_width_ = 0;
  int active_height_ = 0;
  uint64_t active_generation_ = 0;
  uint64_t active_session_id_ = 0;
  uint64_t active_video_packets_written_ = 0;
  uint64_t prior_segments_duration_ms_ = 0;
  int64_t last_out_video_dts_ = kNoPts;
  int64_t last_out_audio_dts_ = kNoPts;
  int64_t last_raw_video_dts_us_ = kNoPts;
  int64_t last_raw_audio_dts_us_ = kNoPts;
  std::string active_output_path_;
  IsoTimestampRebaser rebaser_;
  VideoStreamParams local_video_params_;
  AdtsAudioParams local_audio_params_;
  bool pending_resolution_split_ = false;
  bool pending_audio_split_ = false;
  int64_t audio_wait_start_us_ = kNoPts;
  int64_t audio_wait_start_steady_ns_ = 0;
  IsoOpenBackoff open_backoff_;
  std::shared_ptr<IsoTimeline> active_timeline_;
  IsoClip active_clip_;
};

}  // namespace openstream::iso
