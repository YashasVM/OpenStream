#pragma once

#include <cstdint>

// Decides when OBS may pace phone video by timestamp ("buffered") and when it
// must show the newest frame at once ("unbuffered").
//
// Unbuffered playback samples the newest frame on every compositor tick. The
// phone and OBS both run at 30 fps but with unrelated phases, so ordinary
// arrival jitter makes some ticks see two new frames and others none, which
// shows up as judder. Buffered playback removes that, but OBS never shrinks the
// delay it builds up, so a network stall would leave the video late for good.
//
// Video is therefore buffered only while frames keep arriving steadily. Any
// hiccup switches back to the newest frame, which drops the accumulated delay.
// Gaps up to kHiccupNs stay buffered, so the added delay is bounded by it.
class SmoothPlayout {
 public:
  static constexpr uint64_t kHiccupNs = 100'000'000ULL;
  static constexpr uint64_t kSteadyNs = 500'000'000ULL;

  // Call once per video frame, before handing it to OBS. Returns true when the
  // source should be buffered for this frame.
  bool on_frame(uint64_t now_ns, uint64_t timestamp_ns) {
    const bool hiccup = last_now_ns_ == 0 || now_ns < last_now_ns_ ||
                        now_ns - last_now_ns_ > kHiccupNs ||
                        timestamp_ns < last_timestamp_ns_ ||
                        timestamp_ns - last_timestamp_ns_ > kHiccupNs;
    if (hiccup) steady_since_ns_ = now_ns;
    last_now_ns_ = now_ns;
    last_timestamp_ns_ = timestamp_ns;
    return now_ns - steady_since_ns_ >= kSteadyNs;
  }

  // Treat the next frame as the first after a hiccup.
  void restart() { last_now_ns_ = 0; }

 private:
  uint64_t last_now_ns_ = 0;
  uint64_t last_timestamp_ns_ = 0;
  uint64_t steady_since_ns_ = 0;
};
