#pragma once

#include <algorithm>
#include <array>
#include <cstdint>

namespace openstream {

// Makes OBS play audio when its timestamps say. OBS plays audio frames back to
// back and ignores timestamp changes below 70 ms, so sound would slowly move
// away from the picture, or not follow a sync correction at all. Surplus audio
// is left out and missing time is filled with silence. Both ends are blended so
// a correction cannot click.
class AudioJoin {
 public:
  static constexpr uint64_t kObsSmoothingNs = 70'000'000ULL;
  static constexpr int64_t kMaxApartNs = 25'000'000LL;  // More than one lost AAC frame.
  static constexpr uint64_t kRanOutNs = 100'000'000ULL;
  static constexpr int kBlendSamples = 240;  // 5 ms at 48 kHz
  static constexpr int kMaxChannels = 8;

  // Returns false when this frame should be left out.
  bool keep(uint64_t timestamp_ns, uint64_t duration_ns, uint64_t now_ns) {
    pad_ns_ = 0;
    if (next_ns_ == 0) next_ns_ = timestamp_ns;
    const int64_t apart_ns = static_cast<int64_t>(timestamp_ns - next_ns_);
    const int64_t half_ns = static_cast<int64_t>(duration_ns / 2);
    if (apart_ns >= kMaxApartNs || apart_ns <= -kMaxApartNs) correcting_ = true;
    if (correcting_ && apart_ns <= -half_ns) {
      left_out();
      return false;
    }
    if (correcting_ && apart_ns >= half_ns) {
      const uint64_t missing_ns = static_cast<uint64_t>(apart_ns);
      if (missing_ns >= kObsSmoothingNs && next_ns_ + kRanOutNs < now_ns) {
        last_.fill(0.0f);  // OBS ran out of audio, so silence is already playing.
      } else {
        pad_ns_ = missing_ns;
        pad_from_ns_ = next_ns_;
      }
      next_ns_ = timestamp_ns;
      blend_ = true;
    }
    correcting_ = false;
    next_ns_ += duration_ns;
    return true;
  }

  // A frame was not played. The next one has to be blended in.
  void left_out() { blend_ = true; }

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
  bool correcting_ = false;
  bool blend_ = true;  // The first frame fades in.
  std::array<float, kMaxChannels> last_{};
};

}  // namespace openstream
