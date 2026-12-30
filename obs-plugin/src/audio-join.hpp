#pragma once

#include <algorithm>
#include <array>
#include <cstdint>

namespace openstream {

// Makes OBS follow a sync correction exactly. OBS plays audio frames back to
// back and ignores timestamp changes below 70 ms, so moving the clock is not
// enough: surplus audio has to be left out, and missing time filled with
// silence. Both ends are blended so the correction cannot click.
class AudioJoin {
 public:
  static constexpr uint64_t kObsSmoothingNs = 70'000'000ULL;
  static constexpr uint64_t kMaxPadNs = 1'000'000'000ULL;
  static constexpr int kBlendSamples = 240;  // 5 ms at 48 kHz
  static constexpr int kMaxChannels = 8;

  // The clock was corrected. Bring playback in line with the next frame.
  void follow_clock() { following_ = true; }

  // Returns false when this frame should be left out.
  bool keep(uint64_t timestamp_ns, uint64_t duration_ns) {
    pad_ns_ = 0;
    if (following_ && next_ns_ != 0) {
      if (next_ns_ >= timestamp_ns + duration_ns / 2) {
        left_out_ = true;
        return false;
      }
      if (timestamp_ns > next_ns_ + duration_ns / 2 && timestamp_ns - next_ns_ <= kMaxPadNs) {
        pad_ns_ = timestamp_ns - next_ns_;
        pad_from_ns_ = next_ns_;
        next_ns_ = timestamp_ns;
      }
      blend_ = left_out_ || pad_ns_ != 0;
    }
    following_ = false;
    left_out_ = false;
    const uint64_t apart = next_ns_ > timestamp_ns ? next_ns_ - timestamp_ns : timestamp_ns - next_ns_;
    if (apart >= kObsSmoothingNs) next_ns_ = timestamp_ns;
    next_ns_ += duration_ns;
    return true;
  }

  // Silence to play before the frame that was just kept, and when it starts.
  uint64_t pad_ns() const { return pad_ns_; }
  uint64_t pad_from_ns() const { return pad_from_ns_; }

  // Fills that silence with a short fade from the last sample.
  void fill_pad(float *const *planes, int channels, int samples) {
    for (int c = 0; c < std::min(channels, kMaxChannels); ++c) {
      for (int i = 0; i < samples; ++i) planes[c][i] = i < kBlendSamples ? last_[c] * fade(i, kBlendSamples) : 0.0f;
      if (samples > 0) last_[c] = planes[c][samples - 1];
    }
  }

  // Call for every kept frame of planar float audio.
  void blend(float *const *planes, int channels, int samples) {
    if (samples <= 0) return;
    const int length = blend_ ? std::min(samples, kBlendSamples) : 0;
    for (int c = 0; c < std::min(channels, kMaxChannels); ++c) {
      const float step = last_[c] - planes[c][0];
      for (int i = 0; i < length; ++i) planes[c][i] += step * fade(i, length);
      last_[c] = planes[c][samples - 1];
    }
    blend_ = false;
  }

 private:
  static float fade(int i, int length) { return static_cast<float>(length - i) / static_cast<float>(length); }

  uint64_t next_ns_ = 0;  // When OBS plays the next frame, if it follows on directly.
  uint64_t pad_ns_ = 0;
  uint64_t pad_from_ns_ = 0;
  bool following_ = false;
  bool left_out_ = false;
  bool blend_ = false;
  std::array<float, kMaxChannels> last_{};
};

}  // namespace openstream
