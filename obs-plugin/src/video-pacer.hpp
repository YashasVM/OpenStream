#pragma once

#include <cstddef>
#include <cstdint>
#include <deque>
#include <optional>
#include <utility>

namespace openstream {

// Work a tick behind the packet deadline when necessary to absorb arrival
// jitter. The timestamp stays on the shared media clock, including the
// receiver's sync delay. Re-anchoring it to decode completion would let each
// camera drift by a different amount.
template <typename Frame>
class VideoPacer {
 public:
  static constexpr size_t kCapacity = 6;
  static constexpr uint64_t kJitterReserveNs = 16'000'000;

  void push(uint64_t timestamp, Frame frame) {
    if (queue_.size() == kCapacity) queue_.pop_front();
    queue_.push_back({timestamp, std::move(frame)});
  }

  std::optional<Frame> take(uint64_t tick) {
    if (tick < kJitterReserveNs) return std::nullopt;
    const uint64_t deadline = tick - kJitterReserveNs;
    // Progress through all frames due on this tick. At 60 into 30 this
    // selects every second picture without consuming the next tick's frame.
    while (queue_.size() > 1 && queue_[1].timestamp <= deadline) {
      queue_.pop_front();
    }
    if (queue_.empty() || queue_.front().timestamp > deadline) return std::nullopt;
    Frame frame = std::move(queue_.front().frame);
    queue_.pop_front();
    return frame;
  }

  void clear() { queue_.clear(); }

 private:
  struct Entry {
    uint64_t timestamp;
    Frame frame;
  };
  std::deque<Entry> queue_;
};

}  // namespace openstream
