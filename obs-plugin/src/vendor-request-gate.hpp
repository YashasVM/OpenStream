#pragma once

#include <condition_variable>
#include <cstddef>
#include <mutex>

namespace automation {

class VendorRequestGate {
  mutable std::mutex mutex_;
  std::condition_variable drained_;
  std::condition_variable shutdownComplete_;
  enum class State { Closed, Open, Closing };
  State state_ = State::Closed;
  std::size_t inFlight_ = 0;

 public:
  class RequestGuard {
    VendorRequestGate &gate_;
    bool admitted_;

   public:
    explicit RequestGuard(VendorRequestGate &gate) : gate_(gate) {
      std::lock_guard lock(gate_.mutex_);
      admitted_ = gate_.state_ == State::Open;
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
    state_ = State::Open;
  }

  bool isOpen() const {
    std::lock_guard lock(mutex_);
    return state_ == State::Open;
  }

  // Only the caller returning true owns cleanup and must call finishShutdown().
  bool beginShutdown() {
    std::unique_lock lock(mutex_);
    if (state_ != State::Open) {
      shutdownComplete_.wait(lock, [this] { return state_ != State::Closing; });
      return false;
    }
    state_ = State::Closing;
    return true;
  }

  void finishShutdown() {
    std::lock_guard lock(mutex_);
    state_ = State::Closed;
    shutdownComplete_.notify_all();
  }

  void drain() {
    std::unique_lock lock(mutex_);
    drained_.wait(lock, [this] { return inFlight_ == 0; });
  }
};

}  // namespace automation
