#pragma once

#include <algorithm>
#include <cstddef>
#include <cstdint>
#include <vector>

namespace openstream {

// Learns at the start of a session how long the camera's pictures and sound take
// to get here.
//
// Packets pile up while the stream is being opened and are then read all at
// once. Only packets that had to be waited for say anything about the delay.
class LiveLatency {
 public:
  // waited_ns: how long reading the packet took. latency_ns: arrival minus camera
  // time, in any epoch. Returns true once enough is known.
  bool add(bool video, uint64_t waited_ns, int64_t latency_ns) {
    if (waited_ns > kWaitedNs) live_ = true;
    if (live_) (video ? video_ : audio_).push_back(latency_ns);
    return video_.size() >= kFrames;
  }

  int64_t video() { return median(video_); }
  // Without sound, the same as for pictures.
  int64_t audio() { return median(audio_.empty() ? video_ : audio_); }

 private:
  static constexpr uint64_t kWaitedNs = 3'000'000ULL;
  static constexpr std::size_t kFrames = 9;

  static int64_t median(std::vector<int64_t> &samples) {
    const auto middle = samples.begin() + static_cast<std::ptrdiff_t>(samples.size() / 2);
    std::nth_element(samples.begin(), middle, samples.end());
    return *middle;
  }

  std::vector<int64_t> video_, audio_;
  bool live_ = false;
};

}  // namespace openstream
