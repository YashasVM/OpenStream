#include "../src/preset-generation.hpp"
#include <map>
#include "../src/async-control-client.hpp"
#include "../src/iso-recorder-utils.hpp"
#include "../src/iso-video-params.hpp"
#include "../src/media-clock.hpp"
#include "../src/smooth-playout.hpp"
#include "../src/audio-join.hpp"
#include "../src/video-load.hpp"
#include "../src/camera-sync.hpp"
#include "../src/playback-queue.hpp"
#include "../src/vendor-request-gate.hpp"
#include "contract_helpers.hpp"

#include <algorithm>
#include <array>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <functional>
#include <future>
#include <iostream>
#include <memory>
#include <vector>

int main() {
  {
    using namespace std::chrono;
    const auto now = [] {
      return uint64_t(duration_cast<nanoseconds>(steady_clock::now().time_since_epoch()).count());
    };
    openstream::PlaybackQueue<std::unique_ptr<int>> queue;
    const auto start = now();
    check(queue.push({std::make_unique<int>(1), start, 30'000'000, 1}));
    check(queue.push({std::make_unique<int>(2), start, 80'000'000, 1}));
    // No subsequent ingress or EOF notification can wake the first packet.
    auto playback = std::async(std::launch::async, [&] { return queue.take(now); });
    check(playback.wait_for(seconds(1)) == std::future_status::ready);
    const auto first = playback.get();
    check(first && *first->packet == 1);
    check(now() >= start + 30'000'000);
    queue.close();
    const auto second = queue.take(now);
    check(second && *second->packet == 2);
    check(now() >= start + 80'000'000);
    check(!queue.take(now));
  }

  {
    using namespace std::chrono;
    openstream::PlaybackQueue<int> queue;
    check(queue.push({1, 0, 10'000'000'000, 32 * 1024 * 1024}));
    std::promise<void> deadline_read;
    auto started = deadline_read.get_future();
    std::atomic<int> reads{0};
    auto consumer = std::async(std::launch::async, [&] {
      return queue.take([&] {
        if (++reads == 1) deadline_read.set_value();
        return uint64_t{0};
      });
    });
    auto producer = std::async(std::launch::async, [&] { return queue.push({2, 0, 0, 1}); });
    check(started.wait_for(seconds(1)) == std::future_status::ready);
    check(producer.wait_for(milliseconds(100)) == std::future_status::timeout);
    check(reads == 1);
    queue.cancel();
    check(consumer.wait_for(seconds(1)) == std::future_status::ready && !consumer.get());
    check(producer.wait_for(seconds(1)) == std::future_status::ready && !producer.get());
  }

  {
    using namespace std::chrono;
    openstream::PlaybackQueue<int> queue;
    auto consumer = std::async(std::launch::async, [&] { return queue.take([] { return 0; }); });
    check(consumer.wait_for(milliseconds(20)) == std::future_status::timeout);
    check(queue.push({3, 0, 0, 1}));
    check(consumer.wait_for(seconds(1)) == std::future_status::ready && consumer.get()->packet == 3);
  }

  {
    using namespace std::chrono;
    openstream::PlaybackQueue<int> queue;
    check(queue.push({4, 0, 0, 32 * 1024 * 1024}));
    std::promise<void> pushing;
    auto started = pushing.get_future();
    auto producer = std::async(std::launch::async, [&] {
      pushing.set_value();
      return queue.push({5, 0, 0, 1});
    });
    check(started.wait_for(seconds(1)) == std::future_status::ready);
    check(producer.wait_for(milliseconds(100)) == std::future_status::timeout);
    check(queue.take([] { return 0; })->packet == 4);
    check(producer.wait_for(seconds(1)) == std::future_status::ready && producer.get());
    queue.close();
    check(!queue.push({6, 0, 0, 1}));
    check(queue.take([] { return 0; })->packet == 5);
    check(!queue.take([] { return 0; }));
  }

  for (auto stream : {MediaClock::Stream::Video, MediaClock::Stream::Audio}) {
    using Stream = MediaClock::Stream;
    const auto other = stream == Stream::Video ? Stream::Audio : Stream::Video;
    MediaClock clock;
    constexpr uint64_t ms = 1'000'000;
    constexpr uint64_t origin = 10'000 * ms;
    check(clock.map(3000 * ms, origin, nullptr, stream) == origin);
    // Even a multi-second rewind must not bypass stale-frame rejection.
    uint64_t t = 0;
    for (int pts : {2700, 100, 2700}) {
      t += 40;
      check(!clock.map(pts * ms, origin + t * ms, nullptr, stream));
      check(clock.map((3000 + static_cast<int>(t)) * ms, origin + (t + 5) * ms, nullptr, other) ==
            origin + t * ms);
      check(clock.map((3010 + static_cast<int>(t)) * ms, origin + (t + 15) * ms, nullptr, stream) ==
            origin + (t + 10) * ms);
    }
    check(clock.gap_count() == 0);
    // Late frames while the sibling stream is still healthy on the current
    // origin (or before the hysteresis hold elapses) must be dropped without
    // re-anchoring.
    const uint64_t base_t = t + 100;
    check(!clock.map(2800 * ms, origin + base_t * ms, nullptr, stream));
    check(!clock.map(2820 * ms, origin + (base_t + 20) * ms, nullptr, stream));
    check(clock.map((3000 + static_cast<int>(base_t + 30)) * ms, origin + (base_t + 35) * ms,
                    nullptr, other) == origin + (base_t + 30) * ms);
    check(!clock.map(2840 * ms, origin + (base_t + 40) * ms, nullptr, stream));
    check(clock.gap_count() == 0);

    // Once both streams stop producing healthy frames on the old origin and
    // lateness persists across kReanchorHoldNs (150 ms), audio and video
    // re-anchor together once and preserve their relative offset.
    const uint64_t shift_t = base_t + 200;
    check(!clock.map(2800 * ms, origin + shift_t * ms, nullptr, stream));
    check(!clock.map(2850 * ms, origin + (shift_t + 50) * ms, nullptr, stream));
    check(!clock.map(2900 * ms, origin + (shift_t + 100) * ms, nullptr, stream));
    check(clock.gap_count() == 0);
    bool gap = false;
    const auto reanchored =
        clock.map(2960 * ms, origin + (shift_t + 160) * ms, &gap, stream);
    check(reanchored && *reanchored == origin + (shift_t + 160) * ms);
    check(gap && clock.gap_count() == 1);
    check(clock.map(2970 * ms, origin + (shift_t + 175) * ms, nullptr, other) ==
          origin + (shift_t + 170) * ms);
  }

  {
    // Deterministic stall + burst tests (0.3 s, 1 s, and 3 s stalls) and
    // steady clock drift tests: timestamps given to OBS never fall more than
    // kMaxLateNs (100 ms) behind now, never go backwards, stay in A/V sync,
    // and have zero drops/discontinuities in normal jittered playback.
    using Stream = MediaClock::Stream;
    constexpr uint64_t ms = 1'000'000ULL;
    constexpr int64_t kAvOffsetNs = 12'000'000LL;  // audio leads video by 12 ms

    // 1. Normal playback with +/-40 ms deterministic Wi-Fi jitter: zero drops,
    // zero discontinuities, exact A/V sync.
    {
      MediaClock clock;
      uint64_t obs_base = 100'000 * ms;
      uint64_t last_v = 0, last_a = 0;
      const int64_t jitter_pattern[] = {-35, 25, -15, 40, -20, 30, -40, 10};
      for (int i = 0; i < 300; ++i) {
        const int64_t pts = static_cast<int64_t>(i) * 20 * static_cast<int64_t>(ms);
        const int64_t jitter = jitter_pattern[i % 8] * static_cast<int64_t>(ms);
        const uint64_t now = static_cast<uint64_t>(static_cast<int64_t>(obs_base) + pts + jitter);
        bool gap_v = false, gap_a = false;
        const auto v = clock.map(pts, now, &gap_v, Stream::Video);
        const auto a = clock.map(pts + kAvOffsetNs, now, &gap_a, Stream::Audio);
        check(v.has_value() && a.has_value());
        check(!gap_v && !gap_a);
        check(*v > last_v && *a > last_a);
        const int64_t av_diff = static_cast<int64_t>(*a) - static_cast<int64_t>(*v);
        check(std::abs(av_diff - kAvOffsetNs) <= 500'000LL);
        check(*v + static_cast<uint64_t>(MediaClock::kMaxLateNs) >= now);
        check(*a + static_cast<uint64_t>(MediaClock::kMaxLateNs) >= now);
        last_v = *v;
        last_a = *a;
      }
      check(clock.gap_count() == 0);
    }

    // 2. Stalls of 0.3 s, 1.0 s, and 3.0 s followed by a fast burst (phone PTS
    // kept real-time pace during stall): late burst audio/video dropped, zero
    // premature re-anchors, timestamps bounded behind now, strictly monotonic.
    for (int stall_ms : {300, 1000, 3000}) {
      MediaClock clock;
      const uint64_t obs_base = 100'000 * ms;
      uint64_t last_v = 0, last_a = 0;
      auto emit = [&](int64_t pts, uint64_t now, Stream s) -> std::optional<uint64_t> {
        auto out = clock.map(pts, now, nullptr, s);
        if (out) {
          uint64_t &last = (s == Stream::Video) ? last_v : last_a;
          check(*out > last);
          check(*out + static_cast<uint64_t>(MediaClock::kMaxLateNs) >= now);
          check(*out <= now + static_cast<uint64_t>(MediaClock::kMaxAheadNs));
          last = *out;
        }
        return out;
      };

      // 2 s of steady playback before the stall.
      int64_t t_ms = 0;
      for (; t_ms < 2000; t_ms += 20) {
        const auto v = emit(t_ms * ms, obs_base + t_ms * ms, Stream::Video);
        const auto a = emit(t_ms * ms + kAvOffsetNs, obs_base + t_ms * ms, Stream::Audio);
        check(v.has_value() && a.has_value());
      }
      check(clock.gap_count() == 0);

      // Network stalls for stall_ms, then flushes all buffered packets in a
      // 15 ms burst.
      const int64_t stall_end_ms = t_ms + stall_ms;
      const int burst_steps = stall_ms / 20;
      int dropped_audio_in_burst = 0;
      for (int i = 0; i < burst_steps; ++i) {
        const int64_t pts_ms = t_ms + i * 20;
        const uint64_t arrival =
            obs_base + static_cast<uint64_t>(stall_end_ms) * ms +
            static_cast<uint64_t>((i * 15) / std::max(1, burst_steps)) * ms;
        emit(pts_ms * ms, arrival, Stream::Video);
        if (!emit(pts_ms * ms + kAvOffsetNs, arrival, Stream::Audio)) {
          ++dropped_audio_in_burst;
        }
      }
      check(dropped_audio_in_burst > 0);

      // Live playback resumes after the burst: A/V sync must still hold!
      int resumed_pairs = 0;
      for (int i = 1; i <= 50; ++i) {
        const int64_t live_ms = stall_end_ms + i * 20;
        const auto v = emit(live_ms * ms, obs_base + live_ms * ms, Stream::Video);
        const auto a = emit(live_ms * ms + kAvOffsetNs, obs_base + live_ms * ms, Stream::Audio);
        if (v && a) {
          check(*a - *v == static_cast<uint64_t>(kAvOffsetNs));
          ++resumed_pairs;
        }
      }
      check(resumed_pairs == 50);
      // 0.3 s and 1 s stalls have 0 discontinuities; 3 s (>2 s source_gap)
      // surfaces at most 1 gap for the whole episode.
      check(clock.gap_count() <= (stall_ms > 2000 ? 1u : 0u));
    }

    // 3. Stalls of 0.3 s, 1.0 s, and 3.0 s followed by a burst AND a permanent
    // +350 ms shift (e.g., SRT buffer expansion / paused encoder clock):
    // stale burst dropped, re-anchors audio & video together ONCE with
    // hysteresis, A/V stays synced, strictly monotonic, bounded behind now.
    for (int stall_ms : {300, 1000, 3000}) {
      MediaClock clock;
      const uint64_t obs_base = 200'000 * ms;
      uint64_t last_v = 0, last_a = 0;
      auto emit = [&](int64_t pts, uint64_t now, Stream s) -> std::optional<uint64_t> {
        auto out = clock.map(pts, now, nullptr, s);
        if (out) {
          uint64_t &last = (s == Stream::Video) ? last_v : last_a;
          check(*out > last);
          check(*out + static_cast<uint64_t>(MediaClock::kMaxLateNs) >= now);
          check(*out <= now + static_cast<uint64_t>(MediaClock::kMaxAheadNs));
          last = *out;
        }
        return out;
      };

      int64_t pts_ms = 0;
      for (; pts_ms < 2000; pts_ms += 20) {
        check(emit(pts_ms * ms, obs_base + pts_ms * ms, Stream::Video).has_value());
        check(emit(pts_ms * ms + kAvOffsetNs, obs_base + pts_ms * ms, Stream::Audio).has_value());
      }

      // Stall for stall_ms; phone paused PTS during 350 ms of the stall (or
      // permanent +350 ms network queue), and bursts the rest over 20 ms.
      const int64_t permanent_shift_ms = 350;
      const int64_t obs_after_stall_ms = pts_ms + stall_ms;
      const int64_t burst_end_pts_ms =
          std::max(pts_ms, obs_after_stall_ms - permanent_shift_ms);
      const int burst_steps = static_cast<int>((burst_end_pts_ms - pts_ms) / 20);
      for (int i = 0; i < burst_steps; ++i) {
        const int64_t p = pts_ms + i * 20;
        const uint64_t arrival =
            obs_base + static_cast<uint64_t>(obs_after_stall_ms) * ms +
            static_cast<uint64_t>((i * 20) / std::max(1, burst_steps)) * ms;
        emit(p * ms, arrival, Stream::Video);
        emit(p * ms + kAvOffsetNs, arrival, Stream::Audio);
      }

      // Post-burst live packets arrive at real-time pace, permanently 350 ms
      // behind the old origin -> must re-anchor ONCE after hysteresis!
      int64_t p = burst_end_pts_ms;
      uint64_t obs_ms = static_cast<uint64_t>(obs_after_stall_ms + 20);
      int synced_after = 0;
      for (int i = 0; i < 60; ++i, p += 20, obs_ms += 20) {
        const auto v = emit(p * ms, obs_base + obs_ms * ms, Stream::Video);
        const auto a = emit(p * ms + kAvOffsetNs, obs_base + obs_ms * ms, Stream::Audio);
        if (v && a) {
          check(*a - *v == static_cast<uint64_t>(kAvOffsetNs));
          ++synced_after;
        }
      }
      check(clock.gap_count() == 1);
      check(synced_after >= 45);
    }

    // 4. Slow-draining burst (3x real-time) after a 3 s stall: never prematurely
    // re-anchors mid-burst, never shoots ahead, never goes backwards.
    {
      MediaClock clock;
      const uint64_t obs_base = 300'000 * ms;
      uint64_t last_v = 0, last_a = 0;
      for (int t = 0; t < 1000; t += 20) {
        auto v = clock.map(t * ms, obs_base + t * ms, nullptr, Stream::Video);
        auto a = clock.map(t * ms + kAvOffsetNs, obs_base + t * ms, nullptr, Stream::Audio);
        check(v && a);
        last_v = *v;
        last_a = *a;
      }
      // 3 s stall followed by 1.5 s of 3x catch-up burst (pts advances 60 ms
      // every 20 ms of wall clock) until catching up to live at t=5500 ms.
      int64_t pts_ms = 1000;
      uint64_t obs_ms = 4000;
      for (; pts_ms < static_cast<int64_t>(obs_ms); pts_ms += 60, obs_ms += 20) {
        for (int sub = 0; sub < 3; ++sub) {
          const int64_t p = pts_ms + sub * 20;
          const uint64_t now = obs_base + (obs_ms + static_cast<uint64_t>(sub * 6)) * ms;
          if (auto v = clock.map(p * ms, now, nullptr, Stream::Video)) {
            check(*v > last_v && *v + static_cast<uint64_t>(MediaClock::kMaxLateNs) >= now &&
                  *v <= now + static_cast<uint64_t>(MediaClock::kMaxAheadNs));
            last_v = *v;
          }
          if (auto a = clock.map(p * ms + kAvOffsetNs, now, nullptr, Stream::Audio)) {
            check(*a > last_a && *a + static_cast<uint64_t>(MediaClock::kMaxLateNs) >= now &&
                  *a <= now + static_cast<uint64_t>(MediaClock::kMaxAheadNs));
            last_a = *a;
          }
        }
      }
      check(clock.gap_count() <= 1);
    }

    // 5. Steady clock drift in BOTH directions (-1000 ppm slower and +1000 ppm
    // faster over 300 s = 300 ms cumulative drift, plus extreme +/-8000 ppm):
    // timestamps stay tightly bounded near now, never go backwards, keep A/V
    // sync, and realistic +/-1000 ppm drift produces zero drops/discontinuities.
    for (int drift_us_per_sec : {-1000, 1000, -8000, 8000}) {
      MediaClock clock;
      const uint64_t obs_base = 500'000 * ms;
      uint64_t last_v = 0, last_a = 0;
      const int total_steps = 15'000;  // 300 s at 20 ms cadence
      int dropped_a = 0;
      for (int i = 0; i < total_steps; ++i) {
        const uint64_t wall_ns = static_cast<uint64_t>(i) * 20 * ms;
        const int64_t drift_ns =
            (static_cast<int64_t>(i) * 20LL * drift_us_per_sec);
        const int64_t pts_ns = static_cast<int64_t>(wall_ns) + drift_ns;
        const uint64_t now = obs_base + wall_ns;
        const auto v = clock.map(pts_ns, now, nullptr, Stream::Video);
        const auto a = clock.map(pts_ns + kAvOffsetNs, now, nullptr, Stream::Audio);
        if (v) {
          check(*v > last_v);
          check(*v + static_cast<uint64_t>(MediaClock::kMaxLateNs) >= now);
          check(*v <= now + static_cast<uint64_t>(MediaClock::kMaxAheadNs));
          last_v = *v;
        }
        if (a) {
          check(*a > last_a);
          check(*a + static_cast<uint64_t>(MediaClock::kMaxLateNs) >= now);
          check(*a <= now + static_cast<uint64_t>(kAvOffsetNs) +
                          static_cast<uint64_t>(MediaClock::kMaxAheadNs));
          last_a = *a;
        } else {
          ++dropped_a;
        }
        if (v && a) {
          const int64_t av_diff = static_cast<int64_t>(*a) - static_cast<int64_t>(*v);
          check(std::abs(av_diff - kAvOffsetNs) <= 2'000'000LL);
        }
      }
      if (std::abs(drift_us_per_sec) <= 1000) {
        check(dropped_a == 0);
        check(clock.gap_count() == 0);
      }
    }

    // 6. Steady inter-stream offsets of +/-50, 150, 300, and 1000 ms, started
    // by audio first and by video first: neither healthy stream is ever
    // dropped continuously, timestamps stay monotonic and >= now - kMaxLateNs,
    // and A/V sync matches the steady offset.
    for (int offset_ms : {-1000, -300, -150, -50, 50, 150, 300, 1000}) {
      for (bool audio_first : {true, false}) {
        MediaClock clock;
        const uint64_t obs_base = 700'000 * ms;
        const int64_t pts_base = 10'000 * static_cast<int64_t>(ms);
        const int64_t offset_ns = static_cast<int64_t>(offset_ms) * static_cast<int64_t>(ms);
        uint64_t last_v = 0, last_a = 0;
        int emitted_v = 0, emitted_a = 0, synced_pairs = 0;

        for (int i = 0; i < 200; ++i) {
          const uint64_t wall_ns = static_cast<uint64_t>(i) * 20 * ms;
          const uint64_t now = obs_base + wall_ns;
          const int64_t pts_v = pts_base + static_cast<int64_t>(wall_ns);
          const int64_t pts_a = pts_v + offset_ns;

          std::optional<uint64_t> v, a;
          if (audio_first) {
            a = clock.map(pts_a, now, nullptr, Stream::Audio);
            v = clock.map(pts_v, now, nullptr, Stream::Video);
          } else {
            v = clock.map(pts_v, now, nullptr, Stream::Video);
            a = clock.map(pts_a, now, nullptr, Stream::Audio);
          }
          if (v) {
            check(*v > last_v);
            check(*v + static_cast<uint64_t>(MediaClock::kMaxLateNs) >= now);
            last_v = *v;
            ++emitted_v;
          }
          if (a) {
            check(*a > last_a);
            check(*a + static_cast<uint64_t>(MediaClock::kMaxLateNs) >= now);
            last_a = *a;
            ++emitted_a;
          }
          if (v && a && i >= 3) {
            const int64_t av_diff = static_cast<int64_t>(*a) - static_cast<int64_t>(*v);
            check(std::abs(av_diff - offset_ns) <= 1'000'000LL);
            ++synced_pairs;
          }
        }
        check(emitted_v >= 195);
        check(emitted_a >= 195);
        check(synced_pairs >= 195);
        check(clock.gap_count() == 0);
      }
    }

    // 7. Stall + permanent shift on top of a steady +/-300 ms A/V offset:
    // re-anchors once and keeps exact +/-300 ms A/V sync without dropping
    // either stream afterwards.
    for (int offset_ms : {-300, 300}) {
      MediaClock clock;
      const uint64_t obs_base = 800'000 * ms;
      const int64_t pts_base = 10'000 * static_cast<int64_t>(ms);
      const int64_t offset_ns = static_cast<int64_t>(offset_ms) * static_cast<int64_t>(ms);
      uint64_t last_v = 0, last_a = 0;
      int64_t t_ms = 0;
      for (; t_ms < 1000; t_ms += 20) {
        const uint64_t now = obs_base + static_cast<uint64_t>(t_ms) * ms;
        const int64_t pts_v = pts_base + t_ms * static_cast<int64_t>(ms);
        if (auto v = clock.map(pts_v, now, nullptr, Stream::Video)) {
          check(*v > last_v && *v + static_cast<uint64_t>(MediaClock::kMaxLateNs) >= now);
          last_v = *v;
        }
        if (auto a = clock.map(pts_v + offset_ns, now, nullptr, Stream::Audio)) {
          check(*a > last_a && *a + static_cast<uint64_t>(MediaClock::kMaxLateNs) >= now);
          last_a = *a;
        }
      }
      // 1 s stall with permanent +400 ms shift.
      int synced_after = 0;
      for (int i = 0; i < 60; ++i) {
        const uint64_t now = obs_base + static_cast<uint64_t>(t_ms + 1000 + i * 20) * ms;
        const int64_t pts_v = pts_base + (t_ms + 600 + i * 20) * static_cast<int64_t>(ms);
        const auto v = clock.map(pts_v, now, nullptr, Stream::Video);
        const auto a = clock.map(pts_v + offset_ns, now, nullptr, Stream::Audio);
        if (v) {
          check(*v > last_v && *v + static_cast<uint64_t>(MediaClock::kMaxLateNs) >= now);
          last_v = *v;
        }
        if (a) {
          check(*a > last_a && *a + static_cast<uint64_t>(MediaClock::kMaxLateNs) >= now);
          last_a = *a;
        }
        if (v && a) {
          const int64_t av_diff = static_cast<int64_t>(*a) - static_cast<int64_t>(*v);
          check(std::abs(av_diff - offset_ns) <= 1'000'000LL);
          ++synced_after;
        }
      }
      check(clock.gap_count() == 1);
      check(synced_after >= 45);
    }

    // 8. Untimed audio fallback draining after a 0.3/1/3 s stall: snaps out
    // of staleness, drops excess backlog frames so timestamps never run more
    // than kMaxUntimedAudioAheadNs ahead of now, never goes backwards, and
    // resumes click-free in normal playback.
    for (int stall_ms : {300, 1000, 3000}) {
      constexpr uint64_t kFrameNs = 21'333'333ULL;
      uint64_t audio_clock_ns = 0;
      uint64_t last_out = 0;
      uint64_t now = 900'000 * ms;
      for (int i = 0; i < 50; ++i) {
        const auto ts = MediaClock::next_untimed_audio_ns(audio_clock_ns, now, now);
        check(ts.has_value());
        check(*ts > last_out);
        check(*ts + static_cast<uint64_t>(MediaClock::kMaxLateNs) >= now);
        check(*ts <= now + MediaClock::kMaxUntimedAudioAheadNs);
        last_out = *ts;
        audio_clock_ns = *ts + kFrameNs;
        now += kFrameNs;
      }
      // Stall followed by a burst of backlog frames arriving in 5 ms.
      now += static_cast<uint64_t>(stall_ms) * ms;
      const int burst_frames = stall_ms / 20;
      int dropped = 0;
      for (int i = 0; i < burst_frames; ++i) {
        const uint64_t burst_now =
            now + static_cast<uint64_t>((i * 5) / std::max(1, burst_frames)) * ms;
        const auto ts = MediaClock::next_untimed_audio_ns(audio_clock_ns, burst_now, burst_now);
        if (ts) {
          check(*ts > last_out);
          check(*ts + static_cast<uint64_t>(MediaClock::kMaxLateNs) >= burst_now);
          check(*ts <= burst_now + MediaClock::kMaxUntimedAudioAheadNs);
          last_out = *ts;
          audio_clock_ns = *ts + kFrameNs;
        } else {
          ++dropped;
        }
      }
      check(dropped > 0);
      // Normal cadence resumes cleanly with zero drops once wall clock passes.
      now += 100 * ms;
      for (int i = 0; i < 30; ++i) {
        const auto ts = MediaClock::next_untimed_audio_ns(audio_clock_ns, now, now);
        check(ts.has_value());
        check(*ts > last_out);
        check(*ts + static_cast<uint64_t>(MediaClock::kMaxLateNs) >= now);
        check(*ts <= now + MediaClock::kMaxUntimedAudioAheadNs);
        last_out = *ts;
        audio_clock_ns = *ts + kFrameNs;
        now += kFrameNs;
      }
    }
  }

  {
    using namespace openstream;
    CameraSync sync;
    int usb, wifi;
    uint64_t now = 10'000 * kNsPerMs;
    check(sync.update(&usb, now, 40, true, true, 0).delay_ns == 0);
    check(sync.update(&wifi, now, 180, true, true, 0).delay_ns == 0);
    for (int i = 1; i <= 30; ++i) {
      now += 100 * kNsPerMs;
      sync.update(&wifi, now, 180, true, true, 0);
      const auto fast = sync.update(&usb, now, 40, true, true, 0);
      check(fast.delay_ns == std::min(140, i * 5) * kNsPerMs);
    }
    check(sync.status(&usb, now).latency_ms + 140 == sync.status(&wifi, now).latency_ms);
    for (int i = 0; i < 40; ++i) {
      now += 10 * kNsPerMs;
      sync.update(&wifi, now, 183, true, true, 0);
      check(sync.update(&usb, now, 40, true, true, 0).delay_ns == 140 * kNsPerMs);
    }
    sync.remove(&wifi);
    check(sync.status(&wifi, now).latency_ms == 0);
    for (int i = 0; i < 3; ++i)
      sync.update(&usb, now += 1000 * kNsPerMs, 40, true, true, 0);
    check(sync.status(&usb, now).delay_ns == 0);
    sync.remove(&usb);
    sync.update(&wifi, now, 1800, false, true, 0);
    check(sync.update(&usb, now, 40, true, true, 0).delay_ns == 500 * kNsPerMs);
    now += 2000 * kNsPerMs;
    check(sync.status(&wifi, now).latency_ms == 0);
    check(sync.update(&usb, now, 40, true, true, 0).delay_ns == 0);
    sync.remove(&usb);
    sync.update(&wifi, now, 180, true, true, 0);
    check(sync.update(&usb, now, 40, true, true, -15).delay_ns == 125 * kNsPerMs);
    sync.remove(&usb);
    check(sync.update(&usb, now, 40, true, false, 17).delay_ns == 17 * kNsPerMs);
    sync.remove(&usb);
    check(sync.update(&usb, now, 40, true, false, -1000).delay_ns == 0);
    sync.remove(&usb);
    check(sync.update(&usb, now, 40, true, false, 1000).delay_ns == 500 * kNsPerMs);
  }

  {
    using Stream = MediaClock::Stream;
    MediaClock clock;
    const uint64_t now = 10'000'000'000ULL;
    for (int i = 0; i < 1000; ++i) {
      const int64_t pts = i * 20'000'000LL;
      const uint64_t delay = std::min(i, 500) * 1'000'000ULL;
      auto video = clock.map(pts, now + pts, nullptr, Stream::Video);
      auto audio = clock.map(pts + 8'000'000, now + pts, nullptr, Stream::Audio);
      check(MediaClock::present(*audio, delay) - MediaClock::present(*video, delay) == 8'000'000);
    }
    check(clock.gap_count() == 0);
    const auto base = clock.reanchor(0, now, Stream::Video);
    const auto audio = clock.map(8'000'000, now, nullptr, Stream::Audio);
    check(MediaClock::present(*audio, 140'000'000) == base + 148'000'000);
    check(clock.gap_count() == 1);
    check(MediaClock::present(UINT64_MAX - 1, 2) == UINT64_MAX);
  }

  {
    using camera_presets::Generation;
    Generation scene;
    const auto first = scene.advance();
    check(first.current());
    const auto second = scene.advance();
    check(!first.current() && second.current());
    scene.advance();  // Unlinked scene, no replacement job.
    check(!second.current() && Generation::Ticket{}.current());

    std::map<int, Generation> saves;
    const auto pending = saves[1].advance();
    const auto unrelated = saves[2].advance();
    saves.erase(1);
    const auto recreated = saves[1].advance();
    check(!pending.current() && recreated.current() && unrelated.current());
    saves[1].advance();
    check(!recreated.current());
  }

  {
    using namespace std::chrono_literals;
    using Gate = automation::VendorRequestGate;
    Gate gate;
    check(!Gate::RequestGuard(gate));
    gate.open();
    std::future<void> drained;
    {
      Gate::RequestGuard first(gate);
      check(first && gate.isOpen());
      {
        Gate::RequestGuard second(gate);
        check(second && gate.beginShutdown());
        std::promise<void> started;
        auto ready = started.get_future();
        drained = std::async(std::launch::async, [&gate, signal = std::move(started)]() mutable {
          signal.set_value();
          gate.drain();
        });
        ready.wait();
        check(!gate.isOpen());
        check(!Gate::RequestGuard(gate));
        check(drained.wait_for(20ms) == std::future_status::timeout);
      }
      check(drained.wait_for(20ms) == std::future_status::timeout);
    }
    check(drained.wait_for(5s) == std::future_status::ready);
    drained.get();
    // The first caller is still cleaning up hotkeys, with no requests left.
    std::promise<void> starting;
    auto concurrent = std::async(std::launch::async, [&] {
      starting.set_value();
      return gate.beginShutdown();
    });
    starting.get_future().wait();
    check(concurrent.wait_for(50ms) == std::future_status::timeout);
    check(!Gate::RequestGuard(gate));
    gate.finishShutdown();
    check(concurrent.wait_for(5s) == std::future_status::ready);
    check(!concurrent.get());
    check(!gate.beginShutdown());
  }

  {
    MediaClock clock;
    const uint64_t origin = 10'000'000'000ULL;
    check(clock.map(1'000'000, origin).value() == origin);
    check(clock.map(1'033'333, origin + 33'333).value() == origin + 33'333);
    check(!clock.map(-1, origin).has_value());
  }

  {
    AsyncControlClient client;
    std::promise<void> started;
    std::promise<void> release;
    const auto release_signal = release.get_future().share();
    check(client.post([&] {
      started.set_value();
      release_signal.wait();
    }));
    started.get_future().wait();

    for (int i = 0; i < 16; ++i) {
      check(client.post([] {}));
    }
    check(!client.post([] {}));
    release.set_value();

    int urgent_runs = 0;
    check(client.post_urgent([&] {
      ++urgent_runs;
      return true;
    }));
    check(client.post_urgent([&] {
      ++urgent_runs;
      return true;
    }));
    client.stop();
    // stop() retains the newest pending urgent release. If the worker already
    // dequeued the first release before stop acquired the lock, that in-flight
    // command also completes; pending work must never exceed those two calls.
    check(urgent_runs >= 1 && urgent_runs <= 2);
    check(!client.post([] {}));
  }

  {
    // Prove the normal three-attempt policy without racing stop() against the
    // worker. Teardown has separate semantics and is tested below.
    AsyncControlClient client;
    std::atomic<int> attempts{0};
    std::promise<void> completed;
    check(client.post_urgent([&] {
      const int current = ++attempts;
      if (current == 3) {
        completed.set_value();
        return true;
      }
      return false;
    }));
    completed.get_future().wait();
    client.stop();
    check(attempts.load() == 3);
  }

  {
    // Once destruction starts, retry backoff must wake immediately instead of
    // draining the normal three-attempt lifecycle-critical release policy.
    AsyncControlClient client;
    std::atomic<int> attempts{0};
    std::promise<void> first_attempt;
    check(client.post_urgent([&] {
      const int current = ++attempts;
      if (current == 1) first_attempt.set_value();
      return false;
    }));
    first_attempt.get_future().wait();
    client.stop();
    check(attempts.load() == 1);
  }

  {
    // Urgent queue is bounded (kUrgentCapacity=4, drop-newest). Fill it while
    // the worker is blocked on a normal command; the 5th urgent must be
    // rejected so a disconnected phone cannot build an unbounded backlog.
    AsyncControlClient client;
    std::promise<void> started;
    std::promise<void> release;
    const auto release_signal = release.get_future().share();
    check(client.post([&] {
      started.set_value();
      release_signal.wait();
    }));
    started.get_future().wait();

    std::atomic<int> urgent_runs{0};
    std::promise<void> last_urgent_done;
    for (int i = 0; i < 4; ++i) {
      const bool is_last = (i == 3);
      check(client.post_urgent([&, is_last] {
        ++urgent_runs;
        if (is_last) last_urgent_done.set_value();
        return true;
      }));
    }
    check(!client.post_urgent([&] {
      ++urgent_runs;
      return true;
    }));
    release.set_value();
    last_urgent_done.get_future().wait();
    client.stop();
    check(urgent_runs.load() == 4);
  }

  {
    // Queue overflow policy: both queues are bounded drop-newest (reject the
    // newcomer, caller logs the warning). Normal capacity is 16, urgent is 4.
    AsyncControlClient client;
    std::promise<void> started;
    std::promise<void> release;
    const auto release_signal = release.get_future().share();
    check(client.post([&] {
      started.set_value();
      release_signal.wait();
    }));
    started.get_future().wait();
    for (int i = 0; i < 16; ++i) {
      check(client.post([] {}));
    }
    check(!client.post([] {}));
    for (int i = 0; i < 4; ++i) {
      check(client.post_urgent([] { return true; }));
    }
    check(!client.post_urgent([] { return true; }));
    release.set_value();
    client.stop();
    check(!client.post([] {}));
    check(!client.post_urgent([] { return true; }));
  }

  {
    // MediaClock discontinuity: a >2 s jump re-anchors the origin and counts
    // a surfaced gap instead of teleporting OBS timestamps forever.
    MediaClock clock;
    const uint64_t origin = 10'000'000'000ULL;
    check(clock.map(1'000'000, origin).value() == origin);
    check(clock.map(1'033'333, origin + 33'333).value() == origin + 33'333);
    check(clock.gap_count() == 0);

    bool reanchored = false;
    const auto jumped =
        clock.map(1'000'000 + 5'000'000'000LL, origin + 66'666, &reanchored);
    check(reanchored);
    check(jumped.has_value() && jumped.value() == origin + 66'666);
    check(clock.gap_count() == 1);

    bool steady = false;
    check(clock.map(1'000'000 + 5'000'000'000LL + 33'333, origin + 99'999, &steady).value() ==
          origin + 99'999);
    check(!steady);
    check(clock.gap_count() == 1);

    bool rewound = false;
    const auto back = clock.map(1'000'000, origin + 200'000, &rewound);
    check(rewound);
    check(back.has_value() && back.value() == origin + 200'000);
    check(clock.gap_count() == 2);
  }

  {
    // Audio and video retain their source-clock offset even when their first
    // decoded frames arrive at different times.
    MediaClock clock;
    const uint64_t obs_origin = 10'000'000'000ULL;
    check(clock.map(1'000'000'000LL, obs_origin, nullptr,
                    MediaClock::Stream::Video).value() == obs_origin);
    check(clock.map(980'000'000LL, obs_origin + 10'000'000ULL, nullptr,
                    MediaClock::Stream::Audio).value() ==
          obs_origin - 20'000'000ULL);
  }

  {
    // A real-time multi-second source gap must be surfaced even when the OBS
    // arrival clock advances by the same amount. Its mapped timestamp remains
    // source-derived rather than being replaced with arrival time.
    MediaClock clock;
    const uint64_t obs_origin = 20'000'000'000ULL;
    check(clock.map(1'000'000'000LL, obs_origin, nullptr,
                    MediaClock::Stream::Video).value() == obs_origin);
    bool discontinuity = false;
    const auto after_gap = clock.map(6'000'000'000LL,
                                     obs_origin + 5'000'000'000ULL,
                                     &discontinuity,
                                     MediaClock::Stream::Video);
    check(discontinuity);
    check(after_gap.value() == obs_origin + 5'000'000'000ULL);
    check(clock.gap_count() == 1);
  }

  {
    // ISO filename sanitization: strips invalid path chars, trims dots/spaces,
    // guards Windows reserved device names, and formats segments cleanly.
    using namespace openstream::iso;
    check(sanitize_filename_component("Cam 1: Wide/Front?") == "Cam_1_Wide_Front");
    check(sanitize_filename_component("   ...  ") == "Camera");
    check(sanitize_filename_component("CON") == "Cam_CON");
    check(sanitize_filename_component("nul") == "Cam_nul");
    check(sanitize_filename_component("COM3") == "Cam_COM3");
    check(normalize_container("MP4") == "mp4");
    check(normalize_container("avi") == "mkv");
    check(format_iso_filename("Cam B", "2026-12-26_01-52-00", "mkv", 0) ==
          "OpenStream_ISO_2026-12-26_01-52-00_Cam_B.mkv");
    check(format_iso_filename("Cam B", "2026-12-26_01-52-00", "mp4", 1) ==
          "OpenStream_ISO_2026-12-26_01-52-00_Cam_B_part02.mp4");
    check(is_openstream_iso_filename("OpenStream_ISO_2026-12-26_01-52-00_Cam_B.mkv"));
    check(!is_openstream_iso_filename("other_video.mkv"));
  }

  {
    // Storage pruning: deletes oldest completed ISO files first while never
    // touching protected (currently active) recordings.
    using namespace openstream::iso;
    std::vector<IsoStorageEntry> entries = {
        {"/iso/old_done.mkv", 400, 100},
        {"/iso/active_cam1.mkv", 500, 90},
        {"/iso/mid_done.mkv", 350, 200},
        {"/iso/newest_done.mkv", 300, 300},
    };
    const std::set<std::string> protected_paths = {"/iso/active_cam1.mkv"};
    // Total = 1550, cap = 900 -> must prune old_done (400) + mid_done (350) -> remaining 800.
    const auto pruned = plan_storage_pruning(entries, 900, protected_paths);
    check(pruned.size() == 2);
    check(pruned[0] == "/iso/old_done.mkv");
    check(pruned[1] == "/iso/mid_done.mkv");
  }

  {
    // Timestamp rebaser: ignores pre-keyframe video & audio, anchors on first
    // IDR keyframe, and enforces monotonic DTS per stream.
    using namespace openstream::iso;
    IsoTimestampRebaser rebaser;
    check(!rebaser.is_anchored());
    check(!rebaser.rebase_video(1'000'000, 1'000'000, false).accept);
    check(!rebaser.rebase_audio(1'000'000, 1'000'000).accept);

    const auto kf = rebaser.rebase_video(5'000'000, 5'000'000, true);
    check(kf.accept && kf.pts_us == 0 && kf.dts_us == 0);
    check(rebaser.is_anchored());

    // Pre-anchor audio (>50 ms earlier than keyframe) is dropped cleanly.
    check(!rebaser.rebase_audio(4'900'000, 4'900'000).accept);

    // Duplicate/rewound video DTS is clamped monotonically.
    const auto dup = rebaser.rebase_video(5'000'000, 5'000'000, false);
    check(dup.accept && dup.dts_us == 1 && dup.pts_us >= dup.dts_us);

    const auto next_v = rebaser.rebase_video(5'033'333, 5'033'333, false);
    check(next_v.accept && next_v.dts_us == 33'333);
    check(rebaser.duration_ms() == 33);

    const auto aud = rebaser.rebase_audio(5'020'000, 5'020'000);
    check(aud.accept && aud.dts_us == 20'000 && aud.pts_us == 20'000);
  }

  {
    // ISO video parameter parsing: H.264 1920x1080 SPS with cropping (1088 -> 1080),
    // Annex-B vs avcC extradata, ADTS AAC header parsing, and open backoff.
    using namespace openstream::iso;
    // Standard H.264 High profile 1920x1080 SPS (coded 1920x1088, crop_bottom=4).
    const uint8_t h264_1080p_sps[] = {
        0x67, 0x64, 0x00, 0x28, 0xAC, 0xD9, 0x40, 0x78,
        0x02, 0x27, 0xE5, 0xC0, 0x44, 0x00, 0x00, 0x03,
        0x00, 0x04, 0x00, 0x00, 0x03, 0x00, 0xF0, 0x3C,
        0x60, 0xC6, 0x58};
    const auto d1080 = parse_h264_sps_dimensions(h264_1080p_sps, sizeof(h264_1080p_sps));
    check(d1080.width == 1920 && d1080.height == 1080);

    // Require BOTH SPS and PPS for H.264 before is_ready_to_open() is true.
    VideoStreamParams vp;
    vp.reset(VideoCodecKind::H264);
    check(!vp.is_ready_to_open());
    std::vector<uint8_t> only_sps = {0x00, 0x00, 0x00, 0x01};
    only_sps.insert(only_sps.end(), std::begin(h264_1080p_sps), std::end(h264_1080p_sps));
    const auto scan_sps = vp.ingest_packet(only_sps.data(), only_sps.size());
    check(scan_sps.is_annexb && !scan_sps.has_vcl && scan_sps.dimensions_changed);
    check(vp.dimensions().width == 1920 && vp.dimensions().height == 1080);
    check(!vp.is_ready_to_open());

    const uint8_t pps_and_idr[] = {
        0x00, 0x00, 0x00, 0x01, 0x68, 0xEB, 0xE3, 0xCB, 0x22, 0xC0,
        0x00, 0x00, 0x00, 0x01, 0x65, 0x88, 0x84, 0x00};
    const auto scan_idr = vp.ingest_packet(pps_and_idr, sizeof(pps_and_idr));
    check(scan_idr.is_annexb && scan_idr.has_vcl && scan_idr.is_idr);
    check(vp.is_ready_to_open());
    check(!vp.build_annexb_extradata().empty());

    // ADTS 48 kHz mono AAC-LC header -> 48000 Hz, 1 ch, ASC = {0x11, 0x88}.
    const uint8_t adts_hdr[7] = {0xFF, 0xF1, 0x4C, 0x40, 0x01, 0x1F, 0xFC};
    const auto adts = parse_adts_header(adts_hdr, sizeof(adts_hdr));
    check(adts.valid && adts.sample_rate == 48000 && adts.channels == 1);
    check(adts.asc[0] == 0x11 && adts.asc[1] == 0x88);

    // Exponential backoff caps at 30 s and resets cleanly.
    IsoOpenBackoff backoff;
    check(backoff.can_attempt(0));
    check(backoff.record_failure(1'000'000'000LL) == 2'000'000'000LL);
    check(!backoff.can_attempt(2'999'999'999LL));
    check(backoff.can_attempt(3'000'000'000LL));
    check(backoff.record_failure(3'000'000'000LL) == 4'000'000'000LL);
    for (int i = 0; i < 6; ++i) backoff.record_failure(10'000'000'000LL);
    check(backoff.record_failure(10'000'000'000LL) == IsoOpenBackoff::kMaxDelayNs);
    backoff.reset();
    check(backoff.can_attempt(0) && backoff.failures() == 0);
  }

  // With video expected, a viewer hears sound with the picture it belongs to.
  // This follows what OBS plays, not what the clock intends.
  {
    constexpr uint64_t ms = 1'000'000ULL;
    constexpr uint64_t display = 33 * ms;
    // libobs, source_output_audio_data(): audio is played back to back, and
    // timestamps are only followed when they are at least 70 ms off.
    struct ObsAudio {
      uint64_t next = 0;
      float last = 0.0f;
      unsigned clicks = 0;
      uint64_t play(uint64_t timestamp, const std::vector<float> &samples, uint64_t now) {
        const uint64_t off = next > timestamp ? next - timestamp : timestamp - next;
        const uint64_t at = next == 0 || off >= 70 * ms ? timestamp : next;
        if (at != next) {
          // Silence starts. When audio simply stopped arriving that can not be blended.
          if (next > now && std::fabs(last) > 0.02f) ++clicks;
          last = 0.0f;
        }
        for (const float sample : samples) {
          if (std::fabs(sample - last) > 0.02f) ++clicks;
          last = sample;
        }
        next = at + samples.size() * ms / 48;
        return at;
      }
    };
    struct Result {
      int64_t worst_ms = 0;  // Sound against picture once settled; negative is early.
      unsigned lost = 0;     // Audio frames never played.
      unsigned lost_settled = 0;
      unsigned interruptions = 0;
      unsigned clicks = 0;
      unsigned lost_video = 0;
      unsigned audio_steps = 0, video_steps = 0;  // By the frame that moved the clock.
    };
    struct Session {
      std::function<uint64_t(uint64_t)> video_lag;  // How long after audio video is ready.
      uint64_t settled_from = 2'000;
      uint64_t jitter = 0;
      uint64_t audio_from = 0;
      uint64_t stall_at = 0, stall = 0;              // Nothing arrives.
      uint64_t pause_at = 0, pause = 0;              // The phone sends no audio.
      uint64_t change_at = 0, change = 0;            // video_lag changes; 6 s more to settle.
      uint64_t length = 45'000;
      bool expect = true;
    };
    // Follows source-media.inc: map, take_step, the output checks, keep, pad, blend.
    const auto watch = [&](const Session &session) {
      MediaClock clock;
      openstream::AudioJoin join;
      ObsAudio obs;
      Result result;
      if (session.expect) clock.expect_video(display);
      uint64_t next_audio = session.audio_from, next_video = 0, random = 1, last_video_out = 0;
      int64_t origin = 0;
      bool playing = true;
      const auto wobble = [&] {
        random = random * 48'271 % 2'147'483'647;
        return session.jitter ? random % session.jitter : 0;
      };
      const auto arrive = [&](uint64_t at) {
        return session.stall && at >= session.stall_at && at < session.stall_at + session.stall
                   ? session.stall_at + session.stall : at;
      };
      const auto unsettled = [](uint64_t t, uint64_t from, uint64_t length) {
        return from != 0 && t >= from && t <= from + length;
      };
      const auto note_step = [&](std::optional<uint64_t> mapped, uint64_t source_ms, unsigned &steps) {
        if (!mapped) return;
        const int64_t now_origin = int64_t(*mapped) - int64_t(source_ms * ms);
        if (origin != 0 && std::llabs(now_origin - origin) >= int64_t(20 * ms)) ++steps;
        origin = now_origin;
      };
      for (uint64_t t = 0; t < session.length; ++t) {  // 1 ms steps
        while (arrive(next_audio) <= t) {
          if (session.pause && next_audio >= session.pause_at && next_audio < session.pause_at + session.pause) {
            next_audio += 21;
            continue;
          }
          const uint64_t now = (10'000 + t + wobble()) * ms;
          const auto mapped = clock.map(int64_t(next_audio * ms), now, nullptr, MediaClock::Stream::Audio);
          note_step(mapped, next_audio, result.audio_steps);
          const bool settled = t >= session.settled_from &&
                               !unsettled(t, session.stall_at, session.stall + 3'000) &&
                               !unsettled(t, session.pause_at, session.pause + 1'000) &&
                               !unsettled(t, session.change_at, session.change + 6'000);
          if (!mapped) join.left_out();
          if (!mapped || !join.keep(*mapped, 21 * ms, now)) {
            ++result.lost;
            if (settled) ++result.lost_settled;
            if (playing) ++result.interruptions;
            playing = false;
          } else {
            playing = true;
            if (join.pad_ns() != 0) {
              check(join.pad_ns() <= 400 * ms);
              std::vector<float> pad(join.pad_ns() * 48 / ms);
              float *plane = pad.data();
              join.fill_pad(&plane, 1, int(pad.size()));
              const uint64_t at = obs.play(join.pad_from_ns(), pad, now);
              check(std::llabs(int64_t(at) - int64_t(join.pad_from_ns())) < int64_t(ms));
              ++result.interruptions;
            }
            // A slow triangle wave: smooth, but any cut in it jumps.
            std::vector<float> samples(21 * 48);
            for (size_t i = 0; i < samples.size(); ++i) {
              const float phase = float((next_audio * 48 + i) % 6'240) / 6'240.0f;
              samples[i] = std::fabs(phase * 4.0f - 2.0f) - 1.0f;
            }
            float *plane = samples.data();
            join.blend(&plane, 1, int(samples.size()));
            const uint64_t heard = obs.play(*mapped, samples, now);
            const uint64_t shown =
                (10'000 + next_audio + session.video_lag(t) + session.jitter / 2) * ms + display;
            const int64_t apart = (int64_t(heard) - int64_t(shown)) / int64_t(ms);
            if (settled && std::llabs(apart) > std::llabs(result.worst_ms)) result.worst_ms = apart;
          }
          next_audio += 21;
        }
        while (arrive(next_video + session.video_lag(t)) <= t) {
          const uint64_t now = (10'000 + t + wobble()) * ms;
          const auto mapped = clock.map(int64_t(next_video * ms), now, nullptr, MediaClock::Stream::Video);
          note_step(mapped, next_video, result.video_steps);
          if (clock.take_step()) last_video_out = 0;
          uint64_t out = mapped.value_or(now);
          if (last_video_out != 0 && out <= last_video_out) out = last_video_out + ms;
          if (mapped && out > now + 40 * ms && out != *mapped) ++result.lost_video;
          else last_video_out = out;
          next_video += 33;
        }
      }
      result.clicks = obs.clicks;
      return result;
    };
    unsigned audio_steps = 0, video_steps = 0;
    const auto expect_good = [&](const Session &session, int64_t most_ms, unsigned most_lost,
                                 unsigned most_interruptions) {
      const auto result = watch(session);
      const bool good = std::llabs(result.worst_ms) <= most_ms && result.lost <= most_lost &&
                        result.lost_settled == 0 && result.interruptions <= most_interruptions &&
                        result.clicks == 0 && result.lost_video == 0;
      if (!good) {
        std::cerr << "lag " << session.video_lag(0) << "->" << session.video_lag(session.length)
                  << " jitter " << session.jitter << " stall " << session.stall << " pause " << session.pause
                  << " from " << session.audio_from << ": worst " << result.worst_ms << " ms, lost "
                  << result.lost << " (" << result.lost_settled << " settled), interruptions "
                  << result.interruptions << ", clicks " << result.clicks << ", video lost "
                  << result.lost_video << "\n";
      }
      check(good);
      audio_steps += result.audio_steps;
      video_steps += result.video_steps;
    };

    for (const uint64_t lag : {30, 60, 100, 115, 120, 130, 170, 250, 400}) {
      const auto steady = [lag](uint64_t) { return lag; };
      // Only audio that would have been late for its picture may be left out.
      const unsigned cut = lag < 60 ? 3 : 0;
      for (const uint64_t audio_from : {0, 7, 14}) {
        expect_good({.video_lag = steady, .audio_from = audio_from}, 35, cut, lag < 200 ? 1 : 2);
        expect_good({.video_lag = steady, .jitter = 40, .audio_from = audio_from}, 45, cut, 2);
      }
      for (const uint64_t stall : {300, 1'200}) {
        expect_good({.video_lag = steady, .stall_at = 12'000, .stall = stall}, 45, unsigned(stall / 21 + 12), 5);
      }
      expect_good({.video_lag = steady, .pause_at = 12'000, .pause = 900}, 45, cut, 3);
      // Right where a new session corrects itself.
      for (uint64_t at = 400; at <= 900; at += 100) {
        expect_good({.video_lag = steady, .pause_at = at, .pause = 700}, 45, cut + 3, 3);
      }
    }
    // What it did before: sound well ahead of the picture.
    check(watch({.video_lag = [](uint64_t) { return 60; }, .expect = false}).worst_ms < -60);

    // OBS starts slowly, so video is late at first and then catches up.
    for (const uint64_t audio_from : {0, 7, 14, 400}) {
      for (const uint64_t jitter : {0, 40}) {
        expect_good({.video_lag = [](uint64_t t) -> uint64_t {
                       return t < 5'000 ? 350 : t < 8'000 ? 350 - (t - 5'000) / 10 : 50;
                     },
                     .settled_from = 10'000, .jitter = jitter, .audio_from = audio_from}, 45, 40, 12);
        expect_good({.video_lag = [](uint64_t t) -> uint64_t { return t < 5'000 ? 350 : 50; },
                     .settled_from = 8'000, .jitter = jitter, .audio_from = audio_from}, 45, 40, 6);
      }
    }

    // Much later in a session the picture gets slower, at once or little by little.
    for (const uint64_t audio_from : {0, 7, 14}) {
      for (const auto &[from, to] : {std::pair<uint64_t, uint64_t>{90, 150}, {90, 250}, {250, 90}}) {
        expect_good({.video_lag = [from, to](uint64_t t) { return t < 60'000 ? from : to; },
                     .audio_from = audio_from, .change_at = 60'000, .length = 90'000}, 55, 15, 4);
        expect_good({.video_lag = [from, to](uint64_t t) -> uint64_t {
                       return t < 60'000 ? from : t < 100'000 ? from + int64_t(to - from) * int64_t(t - 60'000) / 40'000 : to;
                     },
                     .audio_from = audio_from, .change_at = 60'000, .change = 40'000, .length = 120'000},
                    55, 15, 12);
      }
    }
    check(audio_steps > 0 && video_steps > 0);

    // Untimed audio keeps its place when it is stamped ahead for the picture.
    {
      MediaClock clock;
      clock.expect_video(display);
      const uint64_t now = 10'000 * ms;
      uint64_t next = now + MediaClock::kTypicalVideoLagNs;
      for (int i = 0; i < 200; ++i) {
        const auto at = MediaClock::next_untimed_audio_ns(next, now + i * 21 * ms, now + i * 21 * ms,
                                                          clock.audio_lead_ns());
        check(at && *at == next);
        next = *at + 21 * ms;
      }
    }

    // The join after a cut continues from the last sample instead of clicking.
    {
      openstream::AudioJoin join;
      std::vector<float> before(1024, 0.8f), after(1024, -0.6f);
      float *plane = before.data();
      check(join.keep(1'000 * ms, 21 * ms, 950 * ms));
      join.blend(&plane, 1, 1024);
      check(!join.keep(961 * ms, 21 * ms, 971 * ms));
      check(!join.keep(982 * ms, 21 * ms, 992 * ms));
      check(!join.keep(1'003 * ms, 21 * ms, 1'013 * ms));
      check(join.keep(1'024 * ms, 21 * ms, 1'034 * ms));
      plane = after.data();
      join.blend(&plane, 1, 1024);
      float previous = 0.8f, jump = 0;
      for (const float sample : after) jump = std::max(jump, std::fabs(sample - previous)), previous = sample;
      check(jump < 0.01f && after.back() == -0.6f);
      join.blend(&plane, 1, 1024);  // Only the join itself is blended.
      check(after.front() != -0.6f && after.back() == -0.6f);

      // Missing time is filled with silence that fades in and out.
      check(join.keep(1'100 * ms, 21 * ms, 1'050 * ms));
      check(join.pad_ns() == 58 * ms && join.pad_from_ns() == 1'042 * ms);
      std::vector<float> pad(2784, 1.0f);
      plane = pad.data();
      join.fill_pad(&plane, 1, 2784);
      check(pad.front() == -0.6f && std::fabs(pad[1] - pad[0]) < 0.01f && pad.back() == 0.0f);
      std::fill(after.begin(), after.end(), 0.5f);
      plane = after.data();
      join.blend(&plane, 1, 1024);
      check(after.front() == 0.0f && after.back() == 0.5f);

      // After a pause OBS is silent already. Audio just fades in, without filling the past.
      check(join.keep(1'900 * ms, 21 * ms, 1'850 * ms) && join.pad_ns() == 0);
      std::fill(after.begin(), after.end(), 0.5f);
      join.blend(&plane, 1, 1024);
      check(after.front() == 0.0f && after.back() == 0.5f);
      // One lost frame is not worth a correction.
      check(join.keep(1'942 * ms, 21 * ms, 1'890 * ms) && join.pad_ns() == 0);
    }

    // Camera sync can move the clock's idea of now back a little.
    for (const uint64_t back : {5, 60}) {
      MediaClock clock;
      clock.expect_video(display);
      for (uint64_t i = 0; i < 400; ++i) {
        const uint64_t now = (10'000 + i * 21 - (i % 40 == 39 ? back : 0)) * ms;
        const auto video = clock.map(int64_t(i * 21 * ms), now + 57 * ms, nullptr, MediaClock::Stream::Video);
        const auto audio = clock.map(int64_t(i * 21 * ms), now, nullptr, MediaClock::Stream::Audio);
        check(video && audio && *video == *audio);
      }
      check(clock.gap_count() == 0);
    }

    // Hidden camera: audio alone, from a phone whose clock runs 100 ppm slow.
    MediaClock hidden;
    hidden.expect_video(display);
    uint64_t last = 0;
    for (uint64_t i = 0; i < 170'000; ++i) {  // About an hour.
      const uint64_t now = 10'000 * ms + i * 21'335'467ULL;
      const auto mapped = hidden.map(int64_t(i * 21'333'333ULL), now, nullptr, MediaClock::Stream::Audio);
      check(mapped && *mapped > last);
      last = *mapped;
      check(*mapped + 30 * ms >= now + MediaClock::kTypicalVideoLagNs);
    }
    check(hidden.gap_count() == 0);
  }

  // Smooth playout: newest-frame until 500 ms of steady arrivals, then buffered.
  {
    constexpr uint64_t ms = 1'000'000ULL;
    SmoothPlayout playout;
    uint64_t now = 1'000 * ms, pts = 5'000 * ms;
    check(!playout.on_frame(now, pts));
    bool buffered = false;
    for (int i = 0; i < 14; ++i) buffered = playout.on_frame(now += 33 * ms, pts += 33 * ms);
    check(!buffered);  // 462 ms in
    for (int i = 0; i < 3; ++i) buffered = playout.on_frame(now += 33 * ms, pts += 33 * ms);
    check(buffered);
    // Ordinary jitter below the hiccup limit keeps it buffered.
    check(playout.on_frame(now += 90 * ms, pts += 33 * ms));
    check(playout.on_frame(now += 1 * ms, pts += 33 * ms));
    // A stall drops back to the newest frame for its whole backlog.
    check(!playout.on_frame(now += 1'200 * ms, pts += 33 * ms));
    for (int i = 0; i < 35; ++i) check(!playout.on_frame(now += 2 * ms, pts += 33 * ms));
    for (int i = 0; i < 20; ++i) buffered = playout.on_frame(now += 33 * ms, pts += 33 * ms);
    check(buffered);
    // Lost media and timestamp rewinds also resynchronise.
    check(!playout.on_frame(now += 33 * ms, pts += 400 * ms));
    for (int i = 0; i < 20; ++i) buffered = playout.on_frame(now += 33 * ms, pts += 33 * ms);
    check(buffered);
    check(!playout.on_frame(now += 33 * ms, pts -= 1'000 * ms));
    for (int i = 0; i < 20; ++i) buffered = playout.on_frame(now += 33 * ms, pts += 33 * ms);
    check(buffered);
    playout.restart();
    check(!playout.on_frame(now += 33 * ms, pts += 33 * ms));
  }

  // Video load: a camera faster than the canvas is thinned to an even cadence.
  {
    constexpr uint64_t ms = 1'000'000ULL;
    constexpr uint64_t canvas30 = 33'333'333ULL;
    const auto shown_per_second = [&](double fps, uint64_t canvas_ns, int jitter_ms, int64_t *longest_gap) {
      openstream::VideoLoad load;
      int shown = 0;
      int64_t last = -1;
      if (longest_gap) *longest_gap = 0;
      const int frames = static_cast<int>(fps * 10);
      for (int i = 0; i < frames; ++i) {
        const int64_t pts = static_cast<int64_t>(i * 1e9 / fps) + (i * 7 % 5 - 2) * jitter_ms * int64_t(ms) / 2;
        if (!load.show_frame(std::max<int64_t>(0, pts), 1'000 * ms + pts, 0, canvas_ns)) continue;
        ++shown;
        // Leave out the first second, while the camera's rate is still being learned.
        if (longest_gap && last >= 1'000'000'000) *longest_gap = std::max(*longest_gap, pts - last);
        last = pts;
      }
      return shown / 10.0;
    };
    int64_t gap = 0;
    const double from60 = shown_per_second(60, canvas30, 0, &gap);
    check(from60 >= 29.9 && from60 <= 31.5);
    check(gap <= 34'000'000);
    const double from60_jitter = shown_per_second(60, canvas30, 4, &gap);
    check(from60_jitter >= 29.5 && from60_jitter <= 31.5);
    check(gap <= 52'000'000);
    // A camera at the canvas rate keeps every frame, whatever its jitter.
    check(shown_per_second(30, canvas30, 8, nullptr) == 30.0);
    check(shown_per_second(29.97, canvas30, 8, nullptr) >= 29.9);
    check(shown_per_second(60, 16'666'667ULL, 4, nullptr) == 60.0);
    check(shown_per_second(60, 0, 0, nullptr) == 60.0);  // No canvas known.
  }

  // Video load: OBS makes its own selection from what is left, by timestamp.
  // Thinning must not cost any frame that OBS would have shown.
  {
    // libobs, ready_async_frame() and get_closest_frame() for buffered video.
    struct ObsVideo {
      std::vector<uint64_t> frames;
      uint64_t last_frame_ts = 0, last_sys_time = 0;
      bool ready(uint64_t sys_time) {
        uint64_t next = frames[0];
        last_frame_ts += sys_time - last_sys_time;
        bool have = false;
        while (last_frame_ts > next) {
          if (have && last_frame_ts - next < 2'000'000) break;
          if (have) frames.erase(frames.begin());
          if (frames.size() == 1) return true;
          have = true;
          next = frames[1];
        }
        return have;
      }
      bool tick(uint64_t sys_time) {
        bool shown = false;
        if (!frames.empty() && (last_frame_ts == 0 || ready(sys_time))) {
          if (last_frame_ts == 0) last_frame_ts = frames[0];
          frames.erase(frames.begin());
          shown = true;
        }
        last_sys_time = sys_time;
        return shown;
      }
    };
    const auto shown_per_second = [](double camera_fps, double canvas_fps, bool thin) {
      constexpr int seconds = 20;
      constexpr uint64_t start = 5'000'000'000ULL;
      const uint64_t period = static_cast<uint64_t>(1e9 / canvas_fps);
      openstream::VideoLoad load;
      ObsVideo obs;
      int shown = 0, sent = 0;
      for (uint64_t tick = start + 3'000'000; tick < start + seconds * 1'000'000'000ULL; tick += period) {
        for (;; ++sent) {
          const uint64_t pts = start + static_cast<uint64_t>(sent * 1e9 / camera_fps);
          const uint64_t arrives = pts + static_cast<uint64_t>(sent * 7 % 5) * 1'000'000;
          if (arrives > tick) break;
          if (load.show_frame(static_cast<int64_t>(pts), arrives, 0, thin ? period : 0)) obs.frames.push_back(pts);
        }
        shown += obs.tick(tick);
      }
      return shown / double(seconds);
    };
    for (const double canvas : {25.0, 29.97, 30.0, 50.0, 60.0}) {
      for (const double camera : {24.0, 25.0, 30.0, 50.0, 60.0, 120.0}) {
        check(shown_per_second(camera, canvas, true) >= shown_per_second(camera, canvas, false) - 0.5);
      }
    }
    check(shown_per_second(50, 30, true) >= 29);
    check(shown_per_second(60, 30, true) >= 29);
    check(shown_per_second(60, 25, true) >= 24);
  }

  // Video load: while decoding is late the picture moves, but costs less.
  {
    constexpr uint64_t ms = 1'000'000ULL;
    openstream::VideoLoad load;
    uint64_t now = 1'000 * ms;
    int64_t pts = 0;
    check(load.show_frame(pts, now, 200 * ms, 0));  // Never hold back the first frame.
    int shown = 0;
    for (int i = 0; i < 100; ++i) shown += load.show_frame(pts += 33 * ms, now += 10 * ms, 200 * ms, 0);
    check(shown == 10);
    check(load.take_late_frames() == 90 && load.take_late_frames() == 0);
    check(load.show_frame(pts += 33 * ms, now += 1 * ms, 10 * ms, 0));  // Caught up.
  }

  // Video load: a decoder that cannot keep up jumps ahead instead of drifting.
  {
    constexpr uint64_t ms = 1'000'000ULL;
    openstream::VideoLoad load;
    check(!load.drop_packet(0));
    check(!load.drop_packet(400 * ms));
    check(load.drop_packet(401 * ms));
    check(load.drop_packet(250 * ms));  // Keeps dropping until the backlog is gone.
    check(!load.drop_packet(100 * ms));
    check(!load.drop_packet(250 * ms));
    // 60 fps arriving, 45 fps decoded, for ten minutes. The delay stays bounded.
    openstream::VideoLoad slow;
    uint64_t now = 0, worst = 0;
    for (uint64_t i = 0; i < 36'000; ++i) {
      const uint64_t arrival = i * 16'666'667ULL;
      now = std::max(now, arrival);
      worst = std::max(worst, now - arrival);
      now += slow.drop_packet(now - arrival) ? ms / 10 : 22'222'222ULL;
    }
    check(worst < 430 * ms);
  }
}
