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
    std::weak_ptr<std::atomic<uint64_t>> secondary;
    uint64_t secondary_expected = 0;

    bool current() const {
      if (expected) {
        auto live = counter.lock();
        if (!live || live->load() != expected) return false;
      }
      if (secondary_expected) {
        auto live = secondary.lock();
        if (!live || live->load() != secondary_expected) return false;
      }
      return true;
    }

    Ticket combined(const Ticket &other) const {
      Ticket merged = *this;
      merged.secondary = other.counter;
      merged.secondary_expected = other.expected;
      return merged;
    }
  };

  Ticket advance() { return {counter_, ++*counter_, {}, 0}; }
  Ticket current_ticket() const { return {counter_, counter_->load(), {}, 0}; }
};

}  // namespace camera_presets
