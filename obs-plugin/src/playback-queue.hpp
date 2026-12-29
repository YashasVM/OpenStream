#pragma once

#include <algorithm>
#include <chrono>
#include <condition_variable>
#include <cstdint>
#include <deque>
#include <mutex>
#include <optional>
#include <utility>

namespace openstream {

// One demuxer, one decoder. Backpressure never advances a playback deadline.
// EOF drains the FIFO at its original pace. Explicit shutdown cancels both waits.
template <class Packet>
class PlaybackQueue {
 public:
  struct Item {
    Packet packet;
    uint64_t arrival_ns;
    uint64_t delay_ns;
    std::size_t bytes;
  };

  template <class Stopped>
  bool push(Item item, Stopped stopped) {
    std::unique_lock lock(mutex_);
    while (!stopped() && !closed_ &&
           (items_.size() >= 256 || bytes_ >= 32 * 1024 * 1024))
      changed_.wait_for(lock, kStopPoll);
    if (stopped() || closed_) return false;
    bytes_ += item.bytes;
    items_.push_back(std::move(item));
    changed_.notify_one();
    return true;
  }

  template <class Now, class Stopped>
  std::optional<Item> take(Now now, Stopped stopped) {
    std::unique_lock lock(mutex_);
    while (!stopped()) {
      if (items_.empty()) {
        if (closed_) break;
        changed_.wait_for(lock, kStopPoll);
        continue;
      }
      const auto &front = items_.front();
      const uint64_t deadline = front.arrival_ns + front.delay_ns;
      const uint64_t current = now();
      if (current < deadline) {
        changed_.wait_for(lock, std::min(kStopPoll, std::chrono::nanoseconds(deadline - current)));
        continue;
      }
      Item ready = std::move(items_.front());
      items_.pop_front();
      bytes_ -= ready.bytes;
      changed_.notify_one();
      return ready;
    }
    return std::nullopt;
  }

  void close() {
    std::lock_guard lock(mutex_);
    closed_ = true;
    changed_.notify_all();
  }

 private:
  static constexpr std::chrono::nanoseconds kStopPoll = std::chrono::milliseconds(20);
  std::mutex mutex_;
  std::condition_variable changed_;
  std::deque<Item> items_;
  std::size_t bytes_ = 0;
  bool closed_ = false;
};

}  // namespace openstream
