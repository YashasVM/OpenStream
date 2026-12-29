#pragma once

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

  bool push(Item item) {
    std::unique_lock lock(mutex_);
    space_.wait(lock, [&] {
      return cancelled_ || closed_ || (items_.size() < 256 && bytes_ < 32 * 1024 * 1024);
    });
    if (cancelled_ || closed_) return false;
    const bool was_empty = items_.empty();
    bytes_ += item.bytes;
    items_.push_back(std::move(item));
    if (was_empty) ready_.notify_one();
    return true;
  }

  template <class Now>
  std::optional<Item> take(Now now) {
    std::unique_lock lock(mutex_);
    for (;;) {
      ready_.wait(lock, [&] { return cancelled_ || closed_ || !items_.empty(); });
      if (cancelled_ || items_.empty()) return std::nullopt;
      const auto &front = items_.front();
      const uint64_t deadline = front.arrival_ns + front.delay_ns;
      const uint64_t current = now();
      if (current < deadline) {
        // The FIFO head cannot move until this consumer takes it. Only
        // cancellation interrupts the deadline, even when ingress closes.
        ready_.wait_for(lock, std::chrono::nanoseconds(deadline - current),
                        [&] { return cancelled_; });
        continue;
      }
      Item ready = std::move(items_.front());
      items_.pop_front();
      bytes_ -= ready.bytes;
      space_.notify_one();
      return ready;
    }
  }

  void close() {
    std::lock_guard lock(mutex_);
    closed_ = true;
    ready_.notify_one();
    space_.notify_one();
  }

  void cancel() {
    std::lock_guard lock(mutex_);
    cancelled_ = true;
    ready_.notify_one();
    space_.notify_one();
  }

 private:
  std::mutex mutex_;
  std::condition_variable ready_;
  std::condition_variable space_;
  std::deque<Item> items_;
  std::size_t bytes_ = 0;
  bool closed_ = false;
  bool cancelled_ = false;
};

}  // namespace openstream
