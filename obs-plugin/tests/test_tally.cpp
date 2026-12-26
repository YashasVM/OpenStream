#include "../src/tally.hpp"

static_assert(scene_tally(true, true) == Tally::Program);
static_assert(scene_tally(true, false) == Tally::Program);
static_assert(scene_tally(false, true) == Tally::Preview);
static_assert(scene_tally(false, false) == Tally::Off);

int main() {
  TallyState tally;
  constexpr Tally expected[] = {Tally::Off, Tally::Preview, Tally::Program,
                                Tally::Off, Tally::Program, Tally::Off};
  constexpr unsigned count = sizeof(expected) / sizeof(expected[0]);
  unsigned sent = 0;
  bool matched = true;
  auto send = [&](Tally state) {
    if (sent >= count || expected[sent] != state) matched = false;
    ++sent;
    return true;
  };

  tally.desired = Tally::Preview;
  tally.flush([](Tally) { return false; });  // Queue full during reset.
  tally.flush(send);
  tally.flush(send);  // No change.
  tally.desired = Tally::Program;
  tally.flush([](Tally) { return false; });  // Retry on the next refresh.
  tally.flush(send);
  tally.reset_pending = true;  // Reconnect while still on Program.
  tally.flush(send);
  tally.desired = Tally::Off;
  tally.flush(send);
  return matched && sent == count ? 0 : 1;
}
