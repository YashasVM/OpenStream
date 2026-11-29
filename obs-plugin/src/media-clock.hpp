#pragma once

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <limits>
#include <map>
#include <mutex>
#include <optional>
#include <string>

// Maps the phone's shared media clock into OBS's monotonic clock. The mapping
// preserves the audio/video offset carried by MPEG-TS instead of replacing it
// with the time at which a frame happened to arrive on the receiver thread.
// One instance belongs to one receiver session, so reconnects start cleanly.
//
// Discontinuity policy (AGENTS.md: every recording gap must be surfaced and
// logged; never replace source timestamps with arrival time):
// - If the mapped timestamp jumps more than kMaxJumpNs (2 s) ahead of the OBS
//   arrival clock, or a stream rewinds by that amount, the origin is
//   re-anchored to (source_ns, obs_now_ns). Forward source gaps are surfaced
//   but retain their source-derived mapping. The caller logs every event.
// - Re-anchoring preserves subsequent source offsets instead of freezing a
//   stale origin forever. Stale/backlog drops remain the caller's job.
// - This header stays OBS-free so obs-plugin/tests/test_contracts.cpp can
//   build without libobs; logging lives with the caller. gap_count() exposes
//   the event count for tests and telemetry.
// - One shared origin preserves the A/V offset carried by MPEG-TS. Per-stream
//   observations detect gaps without replacing that common epoch.
// - Multi-cam sync offsets are applied on top of the raw mapped timestamp via
//   bounded smooth slewing (<= 10% of elapsed OBS time, <= 20 ms per step) so
//   A/V lip-sync stays locked, timestamps stay monotonic when offsets shrink,
//   and sync adjustments never trigger false discontinuities or frame freezes.
class MediaClock {
 public:
  static constexpr int64_t kMaxJumpNs = 2'000'000'000LL;
  static constexpr int64_t kMinSyncOffsetNs = -250'000'000LL;
  static constexpr int64_t kMaxSyncOffsetNs = 1'000'000'000LL;
  // Slew at most 10% of elapsed OBS time (capped at 4 ms per step, well below
  // 60/120 fps frame intervals and audio packet durations) so downward offset
  // adjustments never move timestamps backwards even after bursty arrival
  // jitter, and audio continuity remains smooth.
  static constexpr int64_t kSlewDivisor = 10;
  static constexpr int64_t kMaxSlewStepNs = 4'000'000LL;
  enum class Stream : std::size_t { Generic = 0, Video = 1, Audio = 2 };

  void set_target_sync_offset_ns(int64_t offset_ns) {
    target_sync_offset_ns_ =
        std::clamp(offset_ns, kMinSyncOffsetNs, kMaxSyncOffsetNs);
    if (!source_origin_ns_) {
      current_sync_offset_ns_ = target_sync_offset_ns_;
    }
  }

  int64_t target_sync_offset_ns() const { return target_sync_offset_ns_; }
  int64_t current_sync_offset_ns() const { return current_sync_offset_ns_; }

  // Checks backlog staleness against the unshifted (raw) mapped timestamp so
  // negative manual sync offsets do not cause false stale-frame drops and
  // positive auto-align offsets do not hide genuine network backlog.
  bool is_mapped_stale(uint64_t mapped_ns, uint64_t obs_now_ns,
                       uint64_t max_backlog_ns) const {
    const auto raw = apply_offset(mapped_ns, -current_sync_offset_ns_);
    if (!raw.has_value()) return false;
    return *raw < obs_now_ns && obs_now_ns - *raw > max_backlog_ns;
  }

  static std::optional<uint64_t> apply_offset(uint64_t base_ns,
                                              int64_t offset_ns) {
    if (offset_ns < 0) {
      const uint64_t magnitude =
          static_cast<uint64_t>(-(offset_ns + 1)) + 1u;
      if (magnitude > base_ns) return std::nullopt;
      return base_ns - magnitude;
    }
    const uint64_t add = static_cast<uint64_t>(offset_ns);
    if (add > (std::numeric_limits<uint64_t>::max)() - base_ns) {
      return std::nullopt;
    }
    return base_ns + add;
  }

  std::optional<uint64_t> map(int64_t source_ns, uint64_t obs_now_ns,
                              bool *discontinuity_out = nullptr,
                              Stream stream = Stream::Generic) {
    if (discontinuity_out) *discontinuity_out = false;
    if (source_ns < 0) return std::nullopt;
    const std::size_t stream_index = static_cast<std::size_t>(stream);
    if (!source_origin_ns_) {
      source_origin_ns_ = source_ns;
      obs_origin_ns_ = obs_now_ns;
      last_slew_obs_ns_ = obs_now_ns;
      current_sync_offset_ns_ = target_sync_offset_ns_;
      last_source_ns_[stream_index] = source_ns;
      return apply_offset(obs_now_ns, current_sync_offset_ns_);
    }

    const int64_t delta = source_ns - *source_origin_ns_;
    std::optional<uint64_t> mapped = apply_offset(obs_origin_ns_, delta);
    if (!mapped.has_value()) return std::nullopt;

    // Discontinuity detector: compare the raw unshifted mapped timestamp
    // against the OBS arrival clock so sync-offset changes never trigger false
    // discontinuities. A large divergence means the phone clock restarted, the
    // encoder re-based timestamps, or a multi-second gap occurred. Stale
    // (mapped far behind now) is left to the caller's backlog drop; only
    // re-anchor when the jump would otherwise freeze or teleport the timeline
    // by more than kMaxJumpNs.
    const uint64_t mapped_ns = *mapped;
    bool source_rewound = false;
    const bool mapped_ahead = mapped_ns > obs_now_ns &&
                              mapped_ns - obs_now_ns >
                                  static_cast<uint64_t>(kMaxJumpNs);
    bool source_gap = false;
    if (last_source_ns_[stream_index].has_value()) {
      const int64_t last = *last_source_ns_[stream_index];
      source_gap = source_ns > last &&
                   static_cast<uint64_t>(source_ns) -
                           static_cast<uint64_t>(last) >
                       static_cast<uint64_t>(kMaxJumpNs);
      source_rewound = source_ns < last &&
                       static_cast<uint64_t>(last) -
                               static_cast<uint64_t>(source_ns) >
                           static_cast<uint64_t>(kMaxJumpNs);
    }
    if (source_rewound || mapped_ahead || source_gap) {
      ++gap_count_;
      if (discontinuity_out) *discontinuity_out = true;

      // A rewind or timestamp that would land far in the future indicates an
      // epoch reset. A real-time forward gap is already correctly represented
      // by the source timestamp, so surface it without replacing the epoch.
      if (source_rewound || mapped_ahead) {
        source_origin_ns_ = source_ns;
        obs_origin_ns_ = obs_now_ns;
        last_slew_obs_ns_ = obs_now_ns;
        current_sync_offset_ns_ = target_sync_offset_ns_;
        last_source_ns_.fill(std::nullopt);
        last_source_ns_[stream_index] = source_ns;
        return apply_offset(obs_now_ns, current_sync_offset_ns_);
      }
    }

    slew_sync_offset(obs_now_ns);
    last_source_ns_[stream_index] = source_ns;
    return apply_offset(mapped_ns, current_sync_offset_ns_);
  }

  uint64_t reanchor(int64_t source_ns, uint64_t obs_now_ns,
                    Stream stream = Stream::Generic) {
    source_origin_ns_ = source_ns;
    obs_origin_ns_ = obs_now_ns;
    last_slew_obs_ns_ = obs_now_ns;
    current_sync_offset_ns_ = target_sync_offset_ns_;
    last_source_ns_.fill(std::nullopt);
    last_source_ns_[static_cast<std::size_t>(stream)] = source_ns;
    ++gap_count_;
    return apply_offset(obs_now_ns, current_sync_offset_ns_).value_or(obs_now_ns);
  }

  uint64_t gap_count() const { return gap_count_; }

 private:
  void slew_sync_offset(uint64_t obs_now_ns) {
    if (obs_now_ns <= last_slew_obs_ns_) return;
    const uint64_t elapsed_u64 = obs_now_ns - last_slew_obs_ns_;
    last_slew_obs_ns_ = obs_now_ns;
    if (current_sync_offset_ns_ == target_sync_offset_ns_) return;

    const int64_t elapsed_ns =
        elapsed_u64 > static_cast<uint64_t>((std::numeric_limits<int64_t>::max)())
            ? (std::numeric_limits<int64_t>::max)()
            : static_cast<int64_t>(elapsed_u64);
    const int64_t max_step =
        (std::min)(kMaxSlewStepNs, elapsed_ns / kSlewDivisor);
    if (max_step <= 0) return;

    const int64_t diff = target_sync_offset_ns_ - current_sync_offset_ns_;
    if (diff > 0) {
      current_sync_offset_ns_ += (std::min)(diff, max_step);
    } else {
      current_sync_offset_ns_ -= (std::min)(-diff, max_step);
    }
  }

  std::optional<int64_t> source_origin_ns_;
  uint64_t obs_origin_ns_ = 0;
  uint64_t last_slew_obs_ns_ = 0;
  int64_t target_sync_offset_ns_ = 0;
  int64_t current_sync_offset_ns_ = 0;
  std::array<std::optional<int64_t>, 3> last_source_ns_{};
  uint64_t gap_count_ = 0;
};

// Shared cross-camera latency measurement and alignment coordinator.
// Tracks each active OpenStream source's effective end-to-end latency
// (SRT latency + RTT/2 + phone pipeline/queue + OBS decode offset) and
// computes per-source sync offsets so mixed USB + Wi-Fi cameras stay aligned
// without exceeding a safe bounded ceiling.
class MultiCamSyncCoordinator {
 public:
  static constexpr double kMaxAutoAlignCeilingMs = 500.0;
  static constexpr double kMaxMeasuredLatencyMs = 2000.0;
  static constexpr double kMinManualOffsetMs = -250.0;
  static constexpr double kMaxManualOffsetMs = 500.0;
  static constexpr double kMinTotalOffsetMs = -250.0;
  static constexpr double kMaxTotalOffsetMs = 1000.0;
  static constexpr double kEmaAlpha = 0.25;
  static constexpr std::size_t kMaxSources = 32;

  struct SourceLatencyInput {
    std::string label;
    std::string transport = "wifi";
    double srt_latency_ms = 120.0;
    double srt_rtt_ms = 0.0;
    double pipeline_latency_ms = 0.0;
    double decode_offset_ms = 0.0;
    bool active = true;
  };

  struct SourceSyncSnapshot {
    bool active = false;
    bool auto_align_enabled = true;
    std::size_t active_source_count = 0;
    double measured_latency_ms = 0.0;
    double target_latency_ms = 0.0;
    double auto_offset_ms = 0.0;
    double manual_offset_ms = 0.0;
    double applied_offset_ms = 0.0;

    int64_t applied_offset_ns() const {
      return static_cast<int64_t>(std::llround(applied_offset_ms * 1'000'000.0));
    }
  };

  static MultiCamSyncCoordinator &shared() {
    static MultiCamSyncCoordinator instance;
    return instance;
  }

  static double sanitize_non_negative(double value, double ceiling) {
    if (!std::isfinite(value) || value < 0.0) return 0.0;
    return (std::min)(value, ceiling);
  }

  static double clamp_manual_offset_ms(double offset_ms) {
    if (!std::isfinite(offset_ms)) return 0.0;
    return std::clamp(offset_ms, kMinManualOffsetMs, kMaxManualOffsetMs);
  }

  static double compute_effective_latency_ms(const SourceLatencyInput &input) {
    const double srt = sanitize_non_negative(input.srt_latency_ms, kMaxMeasuredLatencyMs);
    const double one_way_rtt =
        sanitize_non_negative(input.srt_rtt_ms, kMaxMeasuredLatencyMs) * 0.5;
    const double pipeline =
        sanitize_non_negative(input.pipeline_latency_ms, kMaxMeasuredLatencyMs);
    const double decode =
        sanitize_non_negative(input.decode_offset_ms, kMaxMeasuredLatencyMs);
    return (std::min)(srt + one_way_rtt + pipeline + decode, kMaxMeasuredLatencyMs);
  }

  void set_auto_align_enabled(bool enabled) {
    std::lock_guard<std::mutex> lock(mutex_);
    auto_align_enabled_ = enabled;
  }

  bool auto_align_enabled() const {
    std::lock_guard<std::mutex> lock(mutex_);
    return auto_align_enabled_;
  }

  void update_source(const std::string &source_id,
                     const SourceLatencyInput &input) {
    if (source_id.empty()) return;
    const double sample_ms = compute_effective_latency_ms(input);
    std::lock_guard<std::mutex> lock(mutex_);
    auto it = sources_.find(source_id);
    if (it == sources_.end()) {
      if (sources_.size() >= kMaxSources) {
        evict_inactive_locked();
        if (sources_.size() >= kMaxSources) return;
      }
      Entry entry;
      entry.label = input.label;
      entry.transport = input.transport;
      entry.active = input.active;
      entry.has_measurement = input.active;
      entry.measured_latency_ms = input.active ? sample_ms : 0.0;
      sources_.emplace(source_id, std::move(entry));
      return;
    }

    Entry &entry = it->second;
    if (!input.label.empty()) entry.label = input.label;
    if (!input.transport.empty()) entry.transport = input.transport;
    const bool becoming_active = input.active && !entry.active;
    entry.active = input.active;
    if (input.active) {
      if (!entry.has_measurement || becoming_active) {
        entry.measured_latency_ms = sample_ms;
        entry.has_measurement = true;
      } else {
        entry.measured_latency_ms =
            entry.measured_latency_ms * (1.0 - kEmaAlpha) +
            sample_ms * kEmaAlpha;
      }
    }
  }

  void set_source_manual_offset_ms(const std::string &source_id,
                                   double offset_ms) {
    if (source_id.empty()) return;
    const double clamped = clamp_manual_offset_ms(offset_ms);
    std::lock_guard<std::mutex> lock(mutex_);
    auto it = sources_.find(source_id);
    if (it == sources_.end()) {
      if (sources_.size() >= kMaxSources) {
        evict_inactive_locked();
        if (sources_.size() >= kMaxSources) return;
      }
      Entry entry;
      entry.manual_offset_ms = clamped;
      sources_.emplace(source_id, std::move(entry));
      return;
    }
    it->second.manual_offset_ms = clamped;
  }

  void mark_source_inactive(const std::string &source_id) {
    if (source_id.empty()) return;
    std::lock_guard<std::mutex> lock(mutex_);
    auto it = sources_.find(source_id);
    if (it != sources_.end()) {
      it->second.active = false;
      it->second.has_measurement = false;
      it->second.measured_latency_ms = 0.0;
    }
  }

  void unregister_source(const std::string &source_id) {
    if (source_id.empty()) return;
    std::lock_guard<std::mutex> lock(mutex_);
    sources_.erase(source_id);
  }

  SourceSyncSnapshot snapshot_for(const std::string &source_id) const {
    std::lock_guard<std::mutex> lock(mutex_);
    SourceSyncSnapshot snap;
    snap.auto_align_enabled = auto_align_enabled_;

    double max_active_latency = 0.0;
    std::size_t active_count = 0;
    for (const auto &kv : sources_) {
      if (kv.second.active && kv.second.has_measurement) {
        ++active_count;
        if (kv.second.measured_latency_ms > max_active_latency) {
          max_active_latency = kv.second.measured_latency_ms;
        }
      }
    }

    snap.active_source_count = active_count;
    snap.target_latency_ms =
        active_count > 0
            ? (std::min)(max_active_latency, kMaxAutoAlignCeilingMs)
            : 0.0;

    const auto it = sources_.find(source_id);
    if (it == sources_.end()) {
      return snap;
    }
    const Entry &entry = it->second;
    snap.active = entry.active && entry.has_measurement;
    snap.measured_latency_ms = snap.active ? entry.measured_latency_ms : 0.0;
    snap.manual_offset_ms = entry.manual_offset_ms;
    if (auto_align_enabled_ && snap.active && active_count >= 2) {
      snap.auto_offset_ms =
          (std::max)(0.0, snap.target_latency_ms - snap.measured_latency_ms);
    } else {
      snap.auto_offset_ms = 0.0;
    }
    snap.applied_offset_ms = std::clamp(
        snap.auto_offset_ms + snap.manual_offset_ms,
        kMinTotalOffsetMs,
        kMaxTotalOffsetMs);
    return snap;
  }

  double target_latency_ms() const {
    std::lock_guard<std::mutex> lock(mutex_);
    double max_active_latency = 0.0;
    bool any = false;
    for (const auto &kv : sources_) {
      if (kv.second.active && kv.second.has_measurement) {
        any = true;
        if (kv.second.measured_latency_ms > max_active_latency) {
          max_active_latency = kv.second.measured_latency_ms;
        }
      }
    }
    return any ? (std::min)(max_active_latency, kMaxAutoAlignCeilingMs) : 0.0;
  }

  std::size_t active_source_count() const {
    std::lock_guard<std::mutex> lock(mutex_);
    std::size_t count = 0;
    for (const auto &kv : sources_) {
      if (kv.second.active && kv.second.has_measurement) ++count;
    }
    return count;
  }

 private:
  struct Entry {
    std::string label;
    std::string transport;
    bool active = false;
    bool has_measurement = false;
    double measured_latency_ms = 0.0;
    double manual_offset_ms = 0.0;
  };

  void evict_inactive_locked() {
    for (auto it = sources_.begin(); it != sources_.end(); ++it) {
      if (!it->second.active) {
        sources_.erase(it);
        return;
      }
    }
  }

  mutable std::mutex mutex_;
  bool auto_align_enabled_ = true;
  std::map<std::string, Entry> sources_;
};
