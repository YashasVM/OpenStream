#include "video-pacer.hpp"

#include <cmath>
#include <cstdlib>
#include <iostream>
#include <random>

namespace {

void require(bool condition, const char *message) {
  if (!condition) {
    std::cerr << message << '\n';
    std::exit(1);
  }
}

void simulate(double fps, int phase, int timestamp_bias_ms, bool jitter) {
  constexpr int ticks = 18'000;
  constexpr uint64_t period = 1'000'000'000 / 30;
  constexpr uint64_t latency = 80'000'000;
  const uint64_t origin = 1'000'000'000 + period * phase / 32;
  const auto source_time = [=](int frame) {
    // MPEG-TS rounds the source clock to a 90 kHz time base.
    const uint64_t pts = std::llround(frame * 90'000.0 / fps);
    return origin + pts * 1'000'000'000 / 90'000 + latency;
  };
  std::mt19937 random(phase);
  std::uniform_int_distribution<int> arrival_jitter(-8'000'000, 8'000'000);
  const auto arrival_delay = [&] { return jitter ? arrival_jitter(random) : 0; };
  openstream::VideoPacer<int> pacer;
  int input = 0;
  int last = -1;
  int repeats = 0;
  int skips = 0;
  uint64_t arrival = source_time(input) + arrival_delay();
  for (int tick = 0; tick < ticks; ++tick) {
    const uint64_t now = 1'000'000'000 + tick * period;
    while (arrival <= now) {
      pacer.push(source_time(input) + timestamp_bias_ms * 1'000'000LL, input);
      arrival = source_time(++input) + arrival_delay();
    }
    const auto frame = pacer.take(now);
    if (!frame) {
      repeats += last >= 0;
      continue;
    }
    if (last >= 0) {
      if (fps == 60) {
        require(*frame - last == 2, "60 → 30 should choose alternate pictures");
      } else {
        skips += *frame - last - 1;
      }
    }
    require(now <= source_time(*frame) + period + 24'000'000,
            "presentation exceeded its jitter reserve plus one compositor tick");
    last = *frame;
  }
  require(last > 0, "no video was presented");
  const int drift = static_cast<int>(std::ceil(ticks * std::abs(fps - 30) / 30));
  require(repeats <= (fps < 30 ? drift : 0), "video repeated beyond clock drift");
  require(skips <= (fps > 30 ? drift : 0), "video skipped beyond clock drift");
}

}  // namespace

int main() {
  for (const double rate : {29.97, 30.0, 30.03, 60.0}) {
    for (int phase = 0; phase < 32; ++phase) {
      simulate(rate, phase, 0, false);
      simulate(rate, phase, -8, true);
      simulate(rate, phase, 8, true);
    }
  }

  openstream::VideoPacer<int> first, delayed;
  constexpr uint64_t time = 1'000'000'000;
  constexpr uint64_t sync_offset = 120'000'000;
  first.push(time, 42);
  delayed.push(time + sync_offset, 42);
  const uint64_t tick = time + openstream::VideoPacer<int>::kJitterReserveNs;
  require(first.take(tick) == 42 && !delayed.take(tick), "sync offset was lost");
  require(delayed.take(tick + sync_offset) == 42, "delayed frame missed its deadline");
  first.push(time, 43);
  first.clear();
  require(!first.take(tick), "pending frame survived a reset");
  for (int i = 0; i < 30; ++i) first.push(time + i, i);
  require(!first.take(tick + 23), "overflow retained an expired frame");
  require(first.take(tick + 29) == 29, "pacer failed to catch up after a stall");
}
