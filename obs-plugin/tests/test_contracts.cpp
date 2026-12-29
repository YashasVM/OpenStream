#include "../src/preset-generation.hpp"
#include <map>
#include "../src/async-control-client.hpp"
#include "../src/iso-recorder-utils.hpp"
#include "../src/iso-video-params.hpp"
#include "../src/media-clock.hpp"
#include "../src/camera-sync.hpp"
#include "../src/playback-queue.hpp"
#include "../src/vendor-request-gate.hpp"
#include "contract_helpers.hpp"

#include <atomic>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <future>
#include <memory>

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
    for (int pts : {2700, 100, 2700}) {
      check(!clock.map(pts * ms, origin + 10 * ms, nullptr, stream));
      check(clock.map(3020 * ms, origin + 25 * ms, nullptr, other) == origin + 20 * ms);
      check(clock.map(3030 * ms, origin + 35 * ms, nullptr, stream) == origin + 30 * ms);
    }
    check(clock.gap_count() == 0);
    check(!clock.map(2800 * ms, origin + 100 * ms, nullptr, stream));
    check(!clock.map(2820 * ms, origin + 120 * ms, nullptr, stream));
    check(clock.map(3130 * ms, origin + 135 * ms, nullptr, other) == origin + 130 * ms);
    bool gap = false;
    check(clock.map(2840 * ms, origin + 140 * ms, &gap, stream) == origin + 140 * ms);
    check(gap && clock.gap_count() == 1);
    check(clock.map(2850 * ms, origin + 155 * ms, nullptr, other) == origin + 150 * ms);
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
}
