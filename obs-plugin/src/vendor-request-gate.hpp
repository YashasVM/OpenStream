#pragma once

#include <condition_variable>
#include <cstddef>
#include <mutex>

namespace automation {

class VendorRequestGate {
  mutable std::mutex mutex_;
  std::condition_variable drained_;
  bool open_ = false;
  std::size_t inFlight_ = 0;

 public:
  class RequestGuard {
    VendorRequestGate &gate_;
    bool admitted_;

   public:
    explicit RequestGuard(VendorRequestGate &gate) : gate_(gate) {
      std::lock_guard lock(gate_.mutex_);
      admitted_ = gate_.open_;
      if (admitted_) ++gate_.inFlight_;
    }
    RequestGuard(const RequestGuard &) = delete;
    RequestGuard &operator=(const RequestGuard &) = delete;
    explicit operator bool() const { return admitted_; }

    ~RequestGuard() {
      if (!admitted_) return;
      std::lock_guard lock(gate_.mutex_);
      if (--gate_.inFlight_ == 0) gate_.drained_.notify_all();
    }
  };

  void open() {
    std::lock_guard lock(mutex_);
    open_ = true;
  }

  bool isOpen() const {
    std::lock_guard lock(mutex_);
    return open_;
  }

  bool close() {
    std::lock_guard lock(mutex_);
    const bool wasOpen = open_;
    open_ = false;
    return wasOpen;
  }

  void drain() {
    std::unique_lock lock(mutex_);
    drained_.wait(lock, [this] { return inFlight_ == 0; });
  }
};

}  // namespace automation
