#pragma once

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <mutex>
#include <unordered_map>

namespace openstream {

constexpr int kMaxSyncMs = 500;
constexpr uint64_t kNsPerMs = 1'000'000;

struct CameraTiming {
  double latency_ms = 0;
  uint64_t delay_ns = 0;
  bool measured = false;
};

// Keyed by source identity only, never dereferenced. A decoder session removes
// its entry on exit. Ignore a blocked reader even before SRT times out.
class CameraSync {
 public:
  CameraTiming update(const void *id, uint64_t now, double latency_ms,
                      bool measured, bool automatic, int manual_ms) {
    std::lock_guard<std::mutex> lock(mutex_);
    auto &self = cameras_[id];
    const bool fresh = self.last_ns && !expired(self, now);
    if (!fresh) self = {};
    auto &timing = self.timing;
    const double sample = std::clamp(latency_ms, 0.0, 2000.0);
    timing.latency_ms = fresh && measured == timing.measured
                            ? (7 * timing.latency_ms + sample) / 8
                            : sample;
    timing.measured = measured;
    double target = timing.latency_ms;
    if (automatic) {
      for (const auto &entry : cameras_) {
        if (!expired(entry.second, now))
          target = std::max(target, entry.second.timing.latency_ms);
      }
    }
    const int delta = std::min(kMaxSyncMs, int(std::lround(target - timing.latency_ms)));
    if (!delta || std::abs(delta - self.auto_ms) >= 5) self.auto_ms = delta;
    const int desired = std::clamp(self.auto_ms + std::clamp(manual_ms, -kMaxSyncMs, kMaxSyncMs),
                                   0, kMaxSyncMs);
    // Slew at 50 ms/s, independent of frame rate. A decrease cannot reverse
    // packet deadlines. Start a new session directly at its initial delay.
    const int64_t step = fresh ? int64_t(now - self.last_ns) / 20 : kMaxSyncMs * kNsPerMs;
    const int64_t change = int64_t(desired * kNsPerMs) - int64_t(timing.delay_ns);
    timing.delay_ns = uint64_t(int64_t(timing.delay_ns) + std::clamp(change, -step, step));
    self.last_ns = now;
    return timing;
  }

  CameraTiming status(const void *id, uint64_t now) {
    std::lock_guard<std::mutex> lock(mutex_);
    const auto it = cameras_.find(id);
    return it == cameras_.end() || expired(it->second, now) ? CameraTiming{} : it->second.timing;
  }

  void remove(const void *id) {
    std::lock_guard<std::mutex> lock(mutex_);
    cameras_.erase(id);
  }

 private:
  struct Entry {
    CameraTiming timing;
    uint64_t last_ns = 0;
    int auto_ms = 0;
  };
  static bool expired(const Entry &entry, uint64_t now) {
    return now > entry.last_ns && now - entry.last_ns > 1500 * kNsPerMs;
  }
  std::mutex mutex_;
  std::unordered_map<const void *, Entry> cameras_;
};

}  // namespace openstream
