#pragma once

#include <algorithm>
#include <cstddef>
#include <cstdint>
#include <deque>
#include <mutex>
#include <optional>
#include <utility>

namespace openstream {

// Holds decoded camera frames until their display time and gives each OBS frame
// the one that belongs to it.
//
// The camera and OBS run at similar rates but unrelated phases. When frame times
// happen to fall close to OBS's ticks, a millisecond of jitter decides whether a
// tick sees no new frame or two. So the comparison is shifted until frames fall
// midway between ticks, by at most half a frame either way. When the clocks have
// drifted past that, it moves on by one frame: a single repeat or skip.
template <class Frame>
class FrameQueue {
 public:
  static constexpr std::size_t kMaxFrames = 12;

  void push(Frame frame, uint64_t time_ns) {
    std::lock_guard lock(mutex_);
    if (last_ns_ && time_ns > last_ns_ && time_ns - last_ns_ < kMaxGapNs) {
      const auto gap = static_cast<int64_t>(time_ns - last_ns_);
      // Late frames shown in a hurry say nothing about the camera's rate.
      if (gap >= kMinGapNs) interval_ns_ = interval_ns_ ? interval_ns_ + (gap - interval_ns_) / 8 : gap;
    }
    last_ns_ = time_ns;
    frames_.push_back({std::move(frame), time_ns});
    // Each frame occupies the decoder's memory.
    if (frames_.size() > kMaxFrames) frames_.pop_front();
  }

  // Call for each frame. When the last 30 were all due later than the queue can
  // hold them, returns by how much.
  uint64_t excess_ns(uint64_t time_ns, uint64_t now_ns) {
    std::lock_guard lock(mutex_);
    const int64_t room = static_cast<int64_t>(kMaxFrames - 2) * interval_ns_;
    const int64_t excess = static_cast<int64_t>(time_ns - now_ns) - room;
    if (!interval_ns_ || excess <= 0) {
      excess_count_ = 0;
      return 0;
    }
    least_excess_ns_ = excess_count_ ? std::min(least_excess_ns_, excess) : excess;
    if (++excess_count_ < 30) return 0;
    excess_count_ = 0;
    return static_cast<uint64_t>(least_excess_ns_);
  }

  // The frame for the OBS frame at tick_ns, or nothing to keep the current one.
  std::optional<Frame> take(uint64_t tick_ns, uint64_t period_ns) {
    std::lock_guard lock(mutex_);
    const int64_t target = static_cast<int64_t>(tick_ns) + shift_ns_;
    std::size_t due = 0;
    while (due < frames_.size() && static_cast<int64_t>(frames_[due].time_ns) <= target) ++due;
    // Almost full: show one early at each tick, until frames are due in time or
    // half are gone. Stopping any sooner would show every other one.
    if (frames_.size() + 1 >= kMaxFrames) early_ = true;
    if (due > 0 || frames_.size() <= kMaxFrames / 2) early_ = false;
    if (early_) due = 1;
    if (due == 0) return std::nullopt;
    const int64_t period = static_cast<int64_t>(period_ns);
    const int64_t spacing = interval_ns_ ? std::min(period, interval_ns_) : period;
    const int64_t age = target - static_cast<int64_t>(frames_[due - 1].time_ns);
    if (age >= 0 && age < spacing) {
      shift_ns_ += (spacing / 2 - age) / (locked_ ? 16 : 1);
      locked_ = true;
      const int64_t error = shift_ns_ - spacing / 2;
      if (error > spacing / 2 + kSlackNs) shift_ns_ -= spacing;
      if (error < -spacing / 2 - kSlackNs) shift_ns_ += spacing;
    }
    Frame frame = std::move(frames_[due - 1].frame);
    frames_.erase(frames_.begin(), frames_.begin() + static_cast<std::ptrdiff_t>(due));
    return frame;
  }

  void clear() {
    std::lock_guard lock(mutex_);
    frames_.clear();
    last_ns_ = 0;
    interval_ns_ = shift_ns_ = 0;
    locked_ = early_ = false;
    excess_count_ = 0;
  }

 private:
  static constexpr uint64_t kMaxGapNs = 250'000'000ULL;
  static constexpr int64_t kMinGapNs = 5'000'000LL;
  static constexpr int64_t kSlackNs = 3'000'000LL;

  struct Item {
    Frame frame;
    uint64_t time_ns;
  };
  std::mutex mutex_;
  std::deque<Item> frames_;
  uint64_t last_ns_ = 0;
  int64_t interval_ns_ = 0;
  int64_t shift_ns_ = 0;
  bool locked_ = false;
  bool early_ = false;
  int64_t least_excess_ns_ = 0;
  int excess_count_ = 0;
};

}  // namespace openstream
