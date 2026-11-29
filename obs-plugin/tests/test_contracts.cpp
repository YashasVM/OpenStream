#include "../src/async-control-client.hpp"
#include "../src/media-clock.hpp"
#include "../src/network-routing.hpp"
#include "contract_helpers.hpp"

#include <atomic>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <future>
#include <thread>
#include <vector>

int main() {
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
    // Multi-USB adapter selection: two simultaneously tethered Android phones on
    // distinct USB RNDIS subnets alongside Wi-Fi must each pin to their own
    // adapter and interface index.
    const std::vector<openstream::LocalAdapter> adapters = {
        {"192.168.1.50", 24, 3, false},     // Wi-Fi
        {"192.168.42.10", 24, 11, true},    // USB Phone 1
        {"192.168.43.10", 24, 14, true},    // USB Phone 2
        {"127.0.0.1", 8, 1, false},         // Loopback (must never match)
    };
    const auto phone1 = openstream::select_local_adapter_for_peer("192.168.42.129", adapters);
    const auto phone2 = openstream::select_local_adapter_for_peer("192.168.43.129", adapters);
    const auto wifi_phone = openstream::select_local_adapter_for_peer("192.168.1.99", adapters);
    check(phone1.has_value() && phone1->address == "192.168.42.10" && phone1->ifindex == 11);
    check(phone2.has_value() && phone2->address == "192.168.43.10" && phone2->ifindex == 14);
    check(wifi_phone.has_value() && wifi_phone->address == "192.168.1.50" && wifi_phone->ifindex == 3);
    // Self IP, loopback, and unrelated subnets must not match.
    check(!openstream::select_local_adapter_for_peer("192.168.42.10", adapters).has_value());
    check(!openstream::select_local_adapter_for_peer("127.0.0.2", adapters).has_value());
    check(!openstream::select_local_adapter_for_peer("10.0.0.5", adapters).has_value());
    // Longest prefix wins, and USB hint wins ties.
    const std::vector<openstream::LocalAdapter> overlapping = {
        {"192.168.0.1", 16, 2, false},
        {"192.168.42.2", 24, 8, false},
        {"192.168.42.3", 24, 9, true},
    };
    const auto chosen = openstream::select_local_adapter_for_peer("192.168.42.129", overlapping);
    check(chosen.has_value() && chosen->address == "192.168.42.3" && chosen->ifindex == 9);
  }

  {
    // Manual listener port collision detection for multi-camera setups.
    const std::vector<std::pair<std::string, int>> active = {
        {"cam-a", 9100},
        {"cam-b", 9102},
    };
    check(openstream::has_manual_port_collision(9100, "cam-c", active));
    check(!openstream::has_manual_port_collision(9100, "cam-a", active));
    check(!openstream::has_manual_port_collision(9104, "cam-c", active));
  }

  {
    // SRT encryption validation and URL secret redaction.
    check(openstream::is_valid_srt_passphrase("0123456789"));
    check(openstream::is_valid_srt_passphrase(std::string(79, 'k')));
    check(!openstream::is_valid_srt_passphrase(""));
    check(!openstream::is_valid_srt_passphrase("123456789"));
    check(!openstream::is_valid_srt_passphrase(std::string(80, 'k')));
    std::string with_nul = "1234567890";
    with_nul[5] = '\0';
    check(!openstream::is_valid_srt_passphrase(with_nul));
    check(openstream::is_valid_srt_pbkeylen(16));
    check(openstream::is_valid_srt_pbkeylen(24));
    check(openstream::is_valid_srt_pbkeylen(32));
    check(!openstream::is_valid_srt_pbkeylen(0));
    check(!openstream::is_valid_srt_pbkeylen(20));

    const std::string secret_url =
        "srt://192.168.42.129:9100?mode=caller&passphrase=super-secret-key&pbkeylen=32";
    const std::string redacted = openstream::redact_srt_url(secret_url);
    check(redacted == "srt://192.168.42.129:9100?[redacted]");
    check(redacted.find("super-secret-key") == std::string::npos);
    check(openstream::redact_srt_url("srt://192.168.42.129:9100") ==
          "srt://192.168.42.129:9100");
  }

  {
    // Multi-cam cross-camera alignment: mixed USB (low latency) + Wi-Fi
    // (higher latency). Verify target latency, smooth slewing convergence,
    // strict timestamp monotonicity (including when Wi-Fi disconnects and
    // USB offset drops back to 0), A/V offset preservation, and zero false
    // discontinuities.
    MultiCamSyncCoordinator coord;
    MultiCamSyncCoordinator::SourceLatencyInput usb_in;
    usb_in.label = "CAM A (USB)";
    usb_in.transport = "usb";
    usb_in.srt_latency_ms = 80.0;
    usb_in.srt_rtt_ms = 2.0;          // 1 ms one-way
    usb_in.pipeline_latency_ms = 16.0;
    usb_in.decode_offset_ms = 2.0;    // total = 99 ms
    usb_in.active = true;

    MultiCamSyncCoordinator::SourceLatencyInput wifi_in;
    wifi_in.label = "CAM B (Wi-Fi)";
    wifi_in.transport = "wifi";
    wifi_in.srt_latency_ms = 120.0;
    wifi_in.srt_rtt_ms = 30.0;        // 15 ms one-way
    wifi_in.pipeline_latency_ms = 40.0;
    wifi_in.decode_offset_ms = 5.0;   // total = 180 ms
    wifi_in.active = true;

    coord.update_source("cam-usb", usb_in);
    // Single active camera should not add auto offset.
    auto usb_solo = coord.snapshot_for("cam-usb");
    check(usb_solo.active && usb_solo.active_source_count == 1);
    check(std::abs(usb_solo.measured_latency_ms - 99.0) < 0.01);
    check(std::abs(usb_solo.auto_offset_ms) < 0.01);

    // Wi-Fi camera joins: target becomes 180 ms, USB gets +81 ms, Wi-Fi gets 0 ms.
    coord.update_source("cam-wifi", wifi_in);
    auto usb_snap = coord.snapshot_for("cam-usb");
    auto wifi_snap = coord.snapshot_for("cam-wifi");
    check(usb_snap.active_source_count == 2);
    check(std::abs(usb_snap.target_latency_ms - 180.0) < 0.01);
    check(std::abs(usb_snap.auto_offset_ms - 81.0) < 0.01);
    check(std::abs(wifi_snap.auto_offset_ms) < 0.01);

    // Drive two MediaClocks (USB starts solo at 0 offset, then Wi-Fi joins).
    MediaClock usb_clock;
    MediaClock wifi_clock;
    const uint64_t t0 = 50'000'000'000ULL;
    const int64_t frame_step_ns = 33'333'333LL;  // ~30 fps
    const int64_t av_delta_ns = 15'000'000LL;    // audio 15 ms behind video

    // Frame 0 on USB before Wi-Fi joins (arrives at t0 + 99 ms).
    uint64_t prev_usb_video = usb_clock.map(0, t0 + 99'000'000ULL, nullptr,
                                            MediaClock::Stream::Video).value();
    uint64_t prev_usb_audio = usb_clock.map(-av_delta_ns + 100'000'000LL,
                                            t0 + 99'000'000ULL, nullptr,
                                            MediaClock::Stream::Audio).value();
    (void)prev_usb_audio;

    // Now apply coordinator offsets: USB target +81 ms, Wi-Fi target 0 ms.
    usb_clock.set_target_sync_offset_ns(usb_snap.applied_offset_ns());
    wifi_clock.set_target_sync_offset_ns(wifi_snap.applied_offset_ns());

    uint64_t last_usb_video = prev_usb_video;
    uint64_t last_wifi_video = 0;
    for (int i = 1; i <= 45; ++i) {
      const int64_t physical_pts = i * frame_step_ns;
      const uint64_t usb_arrival = t0 + 99'000'000ULL + static_cast<uint64_t>(physical_pts);
      const uint64_t wifi_arrival = t0 + 180'000'000ULL + static_cast<uint64_t>(physical_pts);

      bool usb_disc = false;
      bool wifi_disc = false;
      const uint64_t usb_v =
          usb_clock.map(physical_pts, usb_arrival, &usb_disc, MediaClock::Stream::Video).value();
      const uint64_t usb_a =
          usb_clock.map(physical_pts - av_delta_ns, usb_arrival, nullptr, MediaClock::Stream::Audio).value();
      const uint64_t wifi_v =
          wifi_clock.map(physical_pts, wifi_arrival, &wifi_disc, MediaClock::Stream::Video).value();

      check(!usb_disc && !wifi_disc);
      check(usb_v > last_usb_video);
      check(usb_v - usb_a == static_cast<uint64_t>(av_delta_ns));
      if (i > 1) check(wifi_v > last_wifi_video);
      last_usb_video = usb_v;
      last_wifi_video = wifi_v;
    }
    // After 45 frames (~1.5 s), USB offset has fully converged to +81 ms so
    // both cameras emit the exact same OBS timestamp for the same physical instant.
    check(usb_clock.current_sync_offset_ns() == usb_snap.applied_offset_ns());
    check(last_usb_video == last_wifi_video);
    check(usb_clock.gap_count() == 0 && wifi_clock.gap_count() == 0);

    // Wi-Fi camera disconnects: USB target drops back to 0 ms.
    // Downward slewing MUST remain strictly monotonic (no backwards jump).
    coord.mark_source_inactive("cam-wifi");
    usb_snap = coord.snapshot_for("cam-usb");
    check(usb_snap.active_source_count == 1);
    check(std::abs(usb_snap.auto_offset_ms) < 0.01);
    usb_clock.set_target_sync_offset_ns(usb_snap.applied_offset_ns());

    for (int i = 46; i <= 90; ++i) {
      const int64_t physical_pts = i * frame_step_ns;
      const uint64_t usb_arrival = t0 + 99'000'000ULL + static_cast<uint64_t>(physical_pts);
      bool disc = false;
      const uint64_t usb_v =
          usb_clock.map(physical_pts, usb_arrival, &disc, MediaClock::Stream::Video).value();
      check(!disc);
      check(usb_v > last_usb_video);
      last_usb_video = usb_v;
    }
    check(usb_clock.current_sync_offset_ns() == 0);
    check(usb_clock.gap_count() == 0);
  }

  {
    // Bounded ceiling, manual fine-tune offset, toggle off, and reanchor.
    MultiCamSyncCoordinator coord;
    MultiCamSyncCoordinator::SourceLatencyInput usb_in;
    usb_in.srt_latency_ms = 80.0;
    usb_in.pipeline_latency_ms = 10.0;  // 90 ms
    MultiCamSyncCoordinator::SourceLatencyInput lagging_wifi;
    lagging_wifi.srt_latency_ms = 200.0;
    lagging_wifi.srt_rtt_ms = 400.0;       // 200 ms one-way
    lagging_wifi.pipeline_latency_ms = 400.0;  // total = 800 ms (> 500 ms ceiling)

    coord.update_source("usb", usb_in);
    coord.update_source("wifi", lagging_wifi);

    auto usb_snap = coord.snapshot_for("usb");
    auto wifi_snap = coord.snapshot_for("wifi");
    check(std::abs(usb_snap.target_latency_ms - MultiCamSyncCoordinator::kMaxAutoAlignCeilingMs) < 0.01);
    check(std::abs(usb_snap.auto_offset_ms - 410.0) < 0.01);
    check(std::abs(wifi_snap.auto_offset_ms) < 0.01);

    // Manual offset combines with auto offset and clamps safely.
    coord.set_source_manual_offset_ms("usb", 25.0);
    usb_snap = coord.snapshot_for("usb");
    check(std::abs(usb_snap.applied_offset_ms - 435.0) < 0.01);

    // Disabling auto-align zeroes auto offset while retaining manual offset.
    coord.set_auto_align_enabled(false);
    usb_snap = coord.snapshot_for("usb");
    check(!usb_snap.auto_align_enabled);
    check(std::abs(usb_snap.auto_offset_ms) < 0.01);
    check(std::abs(usb_snap.applied_offset_ms - 25.0) < 0.01);

    // MediaClock::reanchor preserves target sync offset and increments gap_count.
    MediaClock clock;
    clock.set_target_sync_offset_ns(120'000'000LL);
    const uint64_t origin = 30'000'000'000ULL;
    check(clock.map(1'000'000, origin, nullptr, MediaClock::Stream::Video).value() ==
          origin + 120'000'000ULL);
    const uint64_t reanchored =
        clock.reanchor(5'000'000, origin + 500'000'000ULL, MediaClock::Stream::Video);
    check(reanchored == origin + 500'000'000ULL + 120'000'000ULL);
    check(clock.gap_count() == 1);

    // Negative manual offset (-250 ms) must not trigger false stale-backlog drops,
    // while positive auto offset (+300 ms) must not hide a genuine 300 ms backlog.
    MediaClock neg_clock;
    neg_clock.set_target_sync_offset_ns(-250'000'000LL);
    const uint64_t neg_mapped =
        neg_clock.map(0, origin, nullptr, MediaClock::Stream::Video).value();
    check(!neg_clock.is_mapped_stale(neg_mapped, origin + 5'000'000ULL, 250'000'000ULL));

    MediaClock pos_clock;
    pos_clock.set_target_sync_offset_ns(300'000'000LL);
    const uint64_t pos_first =
        pos_clock.map(0, origin, nullptr, MediaClock::Stream::Video).value();
    check(!pos_clock.is_mapped_stale(pos_first, origin, 250'000'000ULL));
    // Frame arriving 300 ms late in raw timeline must still be detected as stale.
    const uint64_t pos_late =
        pos_clock.map(33'000'000LL, origin + 333'000'000ULL, nullptr, MediaClock::Stream::Video).value();
    check(pos_clock.is_mapped_stale(pos_late, origin + 333'000'000ULL, 250'000'000ULL));

    // Downward slew after a 500 ms arrival stall on a 60 fps stream remains monotonic.
    MediaClock fps60_clock;
    fps60_clock.set_target_sync_offset_ns(100'000'000LL);
    const uint64_t f0 =
        fps60_clock.map(0, origin, nullptr, MediaClock::Stream::Video).value();
    fps60_clock.set_target_sync_offset_ns(0);
    const uint64_t f1 =
        fps60_clock.map(16'666'667LL, origin + 500'000'000ULL, nullptr, MediaClock::Stream::Video).value();
    check(f1 > f0);
  }

  {
    // Concurrent thread-safety stress test on MultiCamSyncCoordinator.
    MultiCamSyncCoordinator coord;
    std::vector<std::thread> threads;
    for (int t = 0; t < 4; ++t) {
      threads.emplace_back([&, t] {
        const std::string id = "cam-" + std::to_string(t);
        for (int i = 0; i < 200; ++i) {
          MultiCamSyncCoordinator::SourceLatencyInput in;
          in.srt_latency_ms = 80.0 + (t * 25.0);
          in.srt_rtt_ms = static_cast<double>((i % 40) + 2);
          in.pipeline_latency_ms = 20.0;
          in.active = (i % 15) != 0;
          coord.update_source(id, in);
          coord.set_source_manual_offset_ms(id, static_cast<double>((i % 20) - 10));
          if (i % 30 == 0) coord.set_auto_align_enabled((i / 30) % 2 == 0);
          const auto snap = coord.snapshot_for(id);
          check(std::isfinite(snap.measured_latency_ms));
          check(std::isfinite(snap.applied_offset_ms));
          check(snap.target_latency_ms <= MultiCamSyncCoordinator::kMaxAutoAlignCeilingMs + 0.01);
        }
        coord.unregister_source(id);
      });
    }
    for (auto &th : threads) th.join();
    check(coord.active_source_count() == 0);
  }
}
