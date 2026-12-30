#pragma once

#include <cstdint>

namespace openstream {

// Keeps phone video live when this computer cannot process every frame in time.
//
// Every packet has to be decoded, because later frames refer to earlier ones,
// but copying a decoded frame back from the GPU and handing it to OBS costs far
// more than decoding it. Three limits keep a slow computer from falling behind:
// - Frames that arrive faster than OBS renders are decoded but not copied. OBS
//   could never show them.
// - While decoding is late, only an occasional frame is copied, so the picture
//   keeps moving while the backlog is worked off.
// - If that is not enough, video skips ahead to a new keyframe. Without this the
//   delay would grow for as long as the phone stays connected, and audio, which
//   shares the queue, would be thrown away as late.
class VideoLoad {
 public:
  static constexpr uint64_t kCatchUpLagNs = 50'000'000ULL;
  static constexpr uint64_t kCatchUpIntervalNs = 100'000'000ULL;
  static constexpr uint64_t kSkipAheadLagNs = 400'000'000ULL;
  static constexpr uint64_t kResumeLagNs = 100'000'000ULL;

  // lag_ns is how far past its playback deadline the packet is. Returns true
  // when the packet should be thrown away. Once video skips ahead, everything
  // goes until the backlog is gone, and the caller waits for a new keyframe.
  bool drop_packet(uint64_t lag_ns) {
    if (skipping_ahead_ && lag_ns <= kResumeLagNs) skipping_ahead_ = false;
    if (lag_ns > kSkipAheadLagNs) skipping_ahead_ = true;
    return skipping_ahead_;
  }

  // Whether a decoded frame is worth copying and showing. canvas_period_ns is
  // the time between two OBS frames, or 0 when unknown.
  bool show_frame(int64_t source_ns, uint64_t now_ns, uint64_t lag_ns, uint64_t canvas_period_ns) {
    if (!on_canvas_cadence(source_ns, static_cast<int64_t>(canvas_period_ns))) return false;
    if (lag_ns > kCatchUpLagNs && last_shown_ns_ != 0 && now_ns >= last_shown_ns_ &&
        now_ns - last_shown_ns_ < kCatchUpIntervalNs) {
      ++late_frames_;
      return false;
    }
    last_shown_ns_ = now_ns;
    return true;
  }

  // Frames skipped because decoding was late, since the last call.
  uint64_t take_late_frames() {
    const uint64_t count = late_frames_;
    late_frames_ = 0;
    return count;
  }

 private:
  static constexpr int kCadenceSamples = 8;
  static constexpr int64_t kMaxCadenceGapNs = 250'000'000LL;

  bool on_canvas_cadence(int64_t source_ns, int64_t period_ns) {
    if (source_ns < 0 || period_ns <= 0) return true;
    const int64_t gap = source_ns - last_source_ns_;
    const bool continuous = last_source_ns_ >= 0 && gap > 0 && gap < kMaxCadenceGapNs;
    last_source_ns_ = source_ns;
    if (!continuous) {
      samples_ = 0;
      interval_ns_ = 0;
      next_due_ns_ = 0;
      return true;
    }
    interval_ns_ = samples_ == 0 ? gap : interval_ns_ + (gap - interval_ns_) / 8;
    if (samples_ < kCadenceSamples) ++samples_;
    // Only a clearly faster camera is thinned out. A 30 fps camera with jitter,
    // or one a little faster than the canvas, keeps every frame.
    if (samples_ < kCadenceSamples || interval_ns_ * 4 >= period_ns * 3) {
      next_due_ns_ = 0;
      return true;
    }
    if (next_due_ns_ != 0 && source_ns + period_ns / 4 < next_due_ns_) return false;
    next_due_ns_ = next_due_ns_ == 0 || source_ns > next_due_ns_ + period_ns
                       ? source_ns + period_ns
                       : next_due_ns_ + period_ns;
    return true;
  }

  bool skipping_ahead_ = false;
  uint64_t last_shown_ns_ = 0;
  uint64_t late_frames_ = 0;
  int64_t last_source_ns_ = -1;
  int64_t interval_ns_ = 0;
  int64_t next_due_ns_ = 0;
  int samples_ = 0;
};

}  // namespace openstream
