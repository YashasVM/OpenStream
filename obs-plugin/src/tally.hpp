#pragma once

enum class Tally { Off, Preview, Program };

constexpr Tally scene_tally(bool program, bool preview) {
  return program ? Tally::Program : preview ? Tally::Preview : Tally::Off;
}

constexpr const char *tally_name(Tally state) {
  return state == Tally::Program ? "program" : state == Tally::Preview ? "preview" : "off";
}

// A new media connection always starts with an explicit reset. Only advance
// after admission to the bounded control queue so a full queue can recover.
struct TallyState {
  Tally desired = Tally::Off;
  Tally queued = Tally::Off;
  bool reset_pending = true;

  template <typename Send>
  void flush(Send send) {
    if (reset_pending) {
      if (!send(Tally::Off)) return;
      queued = Tally::Off;
      reset_pending = false;
    }
    if (desired != queued && send(desired)) queued = desired;
  }
};
