#include "../src/tally.hpp"
#include "contract_helpers.hpp"

static_assert(scene_tally(true, true) == Tally::Program);
static_assert(scene_tally(true, false) == Tally::Program);
static_assert(scene_tally(false, true) == Tally::Preview);
static_assert(scene_tally(false, false) == Tally::Off);

int main() {
  TallyState tally;
  tally.desired = Tally::Preview;
  tally.flush([] { return false; });  // Queue full.
  check(!tally.busy && !tally.confirmed);

  auto submit = [&] {
    bool posted = false;
    tally.flush([&] { return posted = true; });
    return posted;
  };
  check(submit());
  check(!submit());  // Still in flight.
  tally.deliver([](Tally state) {
    check(state == Tally::Off);
    return false;
  });
  check(!tally.confirmed && submit());
  int calls = 0;
  tally.deliver([&](Tally state) {
    check(state == (calls++ == 0 ? Tally::Off : Tally::Preview));
    return true;
  });
  check(calls == 2 && tally.confirmed == Tally::Preview && !submit());

  tally.desired = Tally::Program;
  check(submit());
  tally.deliver([](Tally state) {
    check(state == Tally::Program);
    return false;  // HTTP failure after successful queue admission.
  });
  check(!tally.confirmed && submit());
  tally.deliver([](Tally state) { return state == Tally::Program; });
  check(tally.confirmed == Tally::Program && !submit());

  tally.desired = Tally::Preview;
  check(submit());
  tally.deliver([&](Tally) {
    tally.desired = Tally::Program;  // Scene changed during a lost response.
    return false;
  });
  check(submit());
  tally.deliver([](Tally state) { return state == Tally::Program; });
  check(!submit());

  TallyState reconnect;
  reconnect.desired = tally.desired.load();
  reconnect.flush([] { return true; });
  calls = 0;
  reconnect.deliver([&](Tally state) {
    check(state == (calls++ == 0 ? Tally::Off : Tally::Program));
    return true;
  });
  check(calls == 2 && reconnect.confirmed == Tally::Program);
}
