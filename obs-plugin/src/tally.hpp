#pragma once

#include <atomic>
#include <optional>

enum class Tally { Off, Preview, Program };

constexpr Tally scene_tally(bool program, bool preview) {
  return program ? Tally::Program : preview ? Tally::Preview : Tally::Off;
}

constexpr const char *tally_name(Tally state) {
  return state == Tally::Program ? "program" : state == Tally::Preview ? "preview" : "off";
}

// One instance per media connection. The caller serializes submissions.
// While busy, only the control worker touches reset_pending and confirmed.
struct TallyState {
  std::atomic<Tally> desired{Tally::Off};
  std::atomic<bool> busy{false};
  bool reset_pending = true;
  std::optional<Tally> confirmed;

  template <typename Post>
  void flush(Post post) {
    if (busy || confirmed == desired.load()) return;
    busy = true;
    if (!post()) busy = false;  // Queue full. Retry on the next dock refresh.
  }

  template <typename Send>
  void deliver(Send send) {
    if (reset_pending && send(Tally::Off)) {
      reset_pending = false;
      confirmed = Tally::Off;
    }
    const Tally target = desired.load();
    if (!reset_pending && confirmed != target) {
      // A lost response may mean the phone applied the change. Invalidate
      // the old confirmation even if the scene switches back before retry.
      confirmed.reset();
      if (send(target)) confirmed = target;
    }
    busy = false;
  }
};
