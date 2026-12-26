#pragma once

#include <atomic>
#include <cstdint>
#include <memory>

namespace camera_presets {

// Only the dock owns the counter. Removing a name or destroying the dock
// invalidates outstanding tickets even if the same preset is created again.
class Generation {
  std::shared_ptr<std::atomic<uint64_t>> counter_ = std::make_shared<std::atomic<uint64_t>>(1);

 public:
  struct Ticket {
    std::weak_ptr<std::atomic<uint64_t>> counter;
    uint64_t expected = 0;

    bool current() const {
      if (!expected) return true;  // Manual actions have no scene dependency.
      auto live = counter.lock();
      return live && live->load() == expected;
    }
  };

  Ticket advance() { return {counter_, ++*counter_}; }
};

}  // namespace camera_presets
