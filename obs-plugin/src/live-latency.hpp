#pragma once

#include <algorithm>
#include <cstddef>
#include <cstdint>
#include <deque>
#include <vector>

namespace openstream {

// Learns at the start of a session how long the camera's pictures and sound take
// to get here.
//
// Packets pile up while the stream is being opened and are then read all at
// once. Their delay shrinks from frame to frame. It says something about the
// connection only once it stays about the same.
class LiveLatency {
 public:
  // latency_ns: arrival minus camera time, in any epoch. Returns true once
  // enough is known.
  bool add(bool video, int64_t latency_ns) {
    auto &samples = video ? video_ : audio_;
    samples.push_back(latency_ns);
    if (samples.size() > kFrames) samples.pop_front();
    if (!video) return false;
    ++frames_;
    if (samples.size() < kFrames) return false;
    const auto [least, most] = std::minmax_element(samples.begin(), samples.end());
    return *most - *least <= kSteadyNs || frames_ >= kMaxFrames;
  }

  int64_t video() const { return median(video_); }
  // Without sound, the same as for pictures.
  int64_t audio() const { return median(audio_.empty() ? video_ : audio_); }

 private:
  static constexpr std::size_t kFrames = 9;
  static constexpr int kMaxFrames = 30;
  static constexpr int64_t kSteadyNs = 40'000'000LL;

  static int64_t median(const std::deque<int64_t> &samples) {
    std::vector<int64_t> sorted(samples.begin(), samples.end());
    std::sort(sorted.begin(), sorted.end());
    return sorted[sorted.size() / 2];
  }

  std::deque<int64_t> video_, audio_;
  int frames_ = 0;
};

}  // namespace openstream
