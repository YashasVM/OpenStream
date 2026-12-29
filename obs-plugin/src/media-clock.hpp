#pragma once

#include <algorithm>
#include <array>
#include <cstdint>
#include <limits>
#include <optional>

// Maps the phone's shared media clock into OBS's monotonic clock. The mapping
// preserves the audio/video offset carried by MPEG-TS instead of replacing it
// with the time at which a frame happened to arrive on the receiver thread.
// One instance belongs to one receiver session, so reconnects start cleanly.
//
// Stall / burst / drift policy:
// - Normal playback with modest jitter stays on the exact shared origin with
//   zero drops and zero clicks.
// - Slow steady clock drift beyond a click-free deadband (+/-25 ms) is tracked
//   by slewing the shared origin at <=0.5% (5 ms/s), preserving A/V sync and
//   strict monotonicity without discontinuities.
// - For A/V streams, frames whose mapped timestamp falls more than kMaxLateNs
//   (100 ms) behind obs_now_ns are dropped instead of feeding old timestamps
//   that cause OBS to permanently grow audio buffering.
// - Re-anchoring audio and video together requires sustained persistence
//   (kReanchorHoldNs + kReanchorMinSamples) while lag is no longer shrinking
//   (so post-stall bursts drain cleanly instead of re-anchoring on old burst
//   packets) and the sibling stream is not still healthy on the current origin.
// - Emitted A/V timestamps are strictly monotonically increasing (never go
//   backwards) and stay bounded near obs_now_ns.
// - Generic mappings retain immediate re-anchoring on >kMaxJumpNs jumps/rewinds.
class MediaClock {
 public:
  static constexpr int64_t kMaxJumpNs = 2'000'000'000LL;
  static constexpr int64_t kMaxLateNs = 100'000'000LL;
  static constexpr int64_t kMaxAheadNs = 250'000'000LL;
  static constexpr uint64_t kReanchorHoldNs = 150'000'000ULL;
  static constexpr unsigned kReanchorMinSamples = 3;
  static constexpr uint64_t kBurstProgressMarginNs = 15'000'000ULL;
  static constexpr uint64_t kSiblingHealthyWindowNs = 120'000'000ULL;
  static constexpr int64_t kDriftDeadbandNs = 25'000'000LL;
  static constexpr int64_t kMaxDriftSlewDivisor = 200;  // 0.5% max slew (5 ms/s)
  static constexpr uint64_t kMinMonotonicStepNs = 1'000'000ULL;

  enum class Stream : std::size_t { Generic = 0, Video = 1, Audio = 2 };

  std::optional<uint64_t> map(int64_t source_ns, uint64_t obs_now_ns,
                              bool *discontinuity_out = nullptr,
                              Stream stream = Stream::Generic) {
    if (discontinuity_out) *discontinuity_out = false;
    if (source_ns < 0) return std::nullopt;
    const std::size_t stream_index = static_cast<std::size_t>(stream);
    if (!source_origin_ns_) {
      source_origin_ns_ = source_ns;
      obs_origin_ns_ = obs_now_ns;
      last_source_ns_[stream_index] = source_ns;
      if (stream != Stream::Generic) {
        last_emitted_ns_[stream_index] = obs_now_ns;
        last_healthy_obs_ns_[stream_index] = obs_now_ns;
        last_drift_obs_ns_ = obs_now_ns;
      }
      return obs_now_ns;
    }

    const auto mapped = compute_mapped(source_ns);
    if (!mapped) return std::nullopt;
    const uint64_t mapped_ns = *mapped;

    bool source_rewound = false;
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

    if (stream == Stream::Generic) {
      const bool mapped_ahead =
          mapped_ns > obs_now_ns &&
          mapped_ns - obs_now_ns > static_cast<uint64_t>(kMaxJumpNs);
      if (source_rewound || mapped_ahead) {
        if (discontinuity_out) *discontinuity_out = true;
        return reanchor(source_ns, obs_now_ns, stream);
      }
      if (source_gap) {
        ++gap_count_;
        if (discontinuity_out) *discontinuity_out = true;
      }
      last_source_ns_[stream_index] = source_ns;
      return mapped_ns;
    }

    const std::size_t other_index = (stream == Stream::Video) ? 2u : 1u;
    const bool is_late =
        mapped_ns < obs_now_ns &&
        obs_now_ns - mapped_ns > static_cast<uint64_t>(kMaxLateNs);
    const bool is_ahead =
        mapped_ns > obs_now_ns &&
        mapped_ns - obs_now_ns > static_cast<uint64_t>(kMaxAheadNs);

    if (source_rewound || is_late || is_ahead) {
      const bool sibling_healthy =
          last_healthy_obs_ns_[other_index].has_value() &&
          obs_now_ns >= *last_healthy_obs_ns_[other_index] &&
          (obs_now_ns - *last_healthy_obs_ns_[other_index]) <
              kSiblingHealthyWindowNs;
      if (sibling_healthy) {
        return std::nullopt;
      }

      const OutlierKind kind = source_rewound
                                   ? OutlierKind::Rewind
                                   : (is_late ? OutlierKind::Late
                                              : OutlierKind::Ahead);
      if (pending_kind_ != kind || pending_samples_ == 0) {
        pending_kind_ = kind;
        pending_start_obs_ns_ = obs_now_ns;
        pending_samples_ = 1;
        pending_min_late_ns_ = is_late ? (obs_now_ns - mapped_ns) : 0;
        return std::nullopt;
      }

      ++pending_samples_;
      if (kind == OutlierKind::Late) {
        const uint64_t late_ns = obs_now_ns - mapped_ns;
        if (late_ns + kBurstProgressMarginNs <= pending_min_late_ns_) {
          // A post-stall burst is still draining toward real time; keep
          // dropping stale frames instead of re-anchoring on old burst data.
          pending_min_late_ns_ = late_ns;
          pending_start_obs_ns_ = obs_now_ns;
          return std::nullopt;
        }
      }

      const bool held =
          obs_now_ns >= pending_start_obs_ns_ &&
          (obs_now_ns - pending_start_obs_ns_) >= kReanchorHoldNs;
      if (!held || pending_samples_ < kReanchorMinSamples) {
        return std::nullopt;
      }

      uint64_t anchor_obs = obs_now_ns;
      for (std::size_t s : {std::size_t{1}, std::size_t{2}}) {
        if (last_emitted_ns_[s].has_value()) {
          const uint64_t floor_ns =
              *last_emitted_ns_[s] <=
                      (std::numeric_limits<uint64_t>::max)() -
                          kMinMonotonicStepNs
                  ? *last_emitted_ns_[s] + kMinMonotonicStepNs
                  : (std::numeric_limits<uint64_t>::max)();
          if (floor_ns > anchor_obs) {
            anchor_obs = floor_ns;
          }
        }
      }
      if (anchor_obs > obs_now_ns + static_cast<uint64_t>(kMaxAheadNs)) {
        return std::nullopt;
      }

      source_origin_ns_ = source_ns;
      obs_origin_ns_ = anchor_obs;
      clear_pending_outlier();
      drift_ewma_ns_ = 0;
      last_drift_obs_ns_ = obs_now_ns;
      last_source_ns_.fill(std::nullopt);
      last_source_ns_[stream_index] = source_ns;
      last_healthy_obs_ns_.fill(std::nullopt);
      last_healthy_obs_ns_[stream_index] = obs_now_ns;
      last_emitted_ns_[stream_index] = anchor_obs;
      last_gap_obs_ns_ = obs_now_ns;
      ++gap_count_;
      if (discontinuity_out) *discontinuity_out = true;
      return anchor_obs;
    }

    // Strict per-stream monotonicity: drop duplicate or backwards timestamps.
    if (last_emitted_ns_[stream_index].has_value() &&
        mapped_ns <= *last_emitted_ns_[stream_index]) {
      return std::nullopt;
    }

    clear_pending_outlier();
    if (source_gap) {
      const bool recent_gap =
          last_gap_obs_ns_.has_value() && obs_now_ns >= *last_gap_obs_ns_ &&
          (obs_now_ns - *last_gap_obs_ns_) <= kSiblingHealthyWindowNs;
      if (!recent_gap) {
        ++gap_count_;
        last_gap_obs_ns_ = obs_now_ns;
        if (discontinuity_out) *discontinuity_out = true;
      }
    }

    last_source_ns_[stream_index] = source_ns;
    last_healthy_obs_ns_[stream_index] = obs_now_ns;
    last_emitted_ns_[stream_index] = mapped_ns;
    track_steady_drift(mapped_ns, obs_now_ns);
    return mapped_ns;
  }

  uint64_t reanchor(int64_t source_ns, uint64_t obs_now_ns,
                    Stream stream = Stream::Generic) {
    source_origin_ns_ = source_ns;
    obs_origin_ns_ = obs_now_ns;
    clear_pending_outlier();
    drift_ewma_ns_ = 0;
    last_drift_obs_ns_ = obs_now_ns;
    last_source_ns_.fill(std::nullopt);
    last_emitted_ns_.fill(std::nullopt);
    last_healthy_obs_ns_.fill(std::nullopt);
    const std::size_t idx = static_cast<std::size_t>(stream);
    last_source_ns_[idx] = source_ns;
    if (stream != Stream::Generic) {
      last_emitted_ns_[idx] = obs_now_ns;
      last_healthy_obs_ns_[idx] = obs_now_ns;
    }
    ++gap_count_;
    return obs_now_ns;
  }

  // Presentation delay never participates in gap detection or reanchoring.
  static uint64_t present(uint64_t mapped_ns, uint64_t delay_ns) {
    constexpr auto maximum = (std::numeric_limits<uint64_t>::max)();
    return delay_ns > maximum - mapped_ns ? maximum : mapped_ns + delay_ns;
  }

  uint64_t gap_count() const { return gap_count_; }

 private:
  enum class OutlierKind { None, Late, Ahead, Rewind };

  std::optional<uint64_t> compute_mapped(int64_t source_ns) const {
    const int64_t delta = source_ns - *source_origin_ns_;
    if (delta < 0) {
      const uint64_t magnitude = static_cast<uint64_t>(-(delta + 1)) + 1u;
      if (magnitude > obs_origin_ns_) return std::nullopt;
      return obs_origin_ns_ - magnitude;
    }
    const uint64_t offset = static_cast<uint64_t>(delta);
    if (offset > (std::numeric_limits<uint64_t>::max)() - obs_origin_ns_) {
      return std::nullopt;
    }
    return obs_origin_ns_ + offset;
  }

  void clear_pending_outlier() {
    pending_kind_ = OutlierKind::None;
    pending_start_obs_ns_ = 0;
    pending_min_late_ns_ = 0;
    pending_samples_ = 0;
  }

  void track_steady_drift(uint64_t mapped_ns, uint64_t obs_now_ns) {
    const int64_t error_ns =
        mapped_ns <= obs_now_ns
            ? static_cast<int64_t>(obs_now_ns - mapped_ns)
            : -static_cast<int64_t>(mapped_ns - obs_now_ns);
    drift_ewma_ns_ = (drift_ewma_ns_ * 15 + error_ns) / 16;
    if (obs_now_ns <= last_drift_obs_ns_) return;

    const uint64_t dt_ns =
        std::min<uint64_t>(obs_now_ns - last_drift_obs_ns_, 100'000'000ULL);
    int64_t excess = 0;
    if (drift_ewma_ns_ > kDriftDeadbandNs) {
      excess = drift_ewma_ns_ - kDriftDeadbandNs;
    } else if (drift_ewma_ns_ < -kDriftDeadbandNs) {
      excess = drift_ewma_ns_ + kDriftDeadbandNs;
    }
    if (excess != 0) {
      const int64_t max_step = std::max<int64_t>(
          1, static_cast<int64_t>(dt_ns / kMaxDriftSlewDivisor));
      const int64_t slew = std::clamp(excess, -max_step, max_step);
      if (slew > 0) {
        const uint64_t step = static_cast<uint64_t>(slew);
        if (obs_origin_ns_ <= (std::numeric_limits<uint64_t>::max)() - step) {
          obs_origin_ns_ += step;
          drift_ewma_ns_ -= slew;
        }
      } else {
        const uint64_t step = static_cast<uint64_t>(-slew);
        if (obs_origin_ns_ >= step) {
          obs_origin_ns_ -= step;
          drift_ewma_ns_ -= slew;
        }
      }
    }
    last_drift_obs_ns_ = obs_now_ns;
  }

  std::optional<int64_t> source_origin_ns_;
  uint64_t obs_origin_ns_ = 0;
  std::array<std::optional<int64_t>, 3> last_source_ns_{};
  std::array<std::optional<uint64_t>, 3> last_emitted_ns_{};
  std::array<std::optional<uint64_t>, 3> last_healthy_obs_ns_{};
  OutlierKind pending_kind_ = OutlierKind::None;
  uint64_t pending_start_obs_ns_ = 0;
  uint64_t pending_min_late_ns_ = 0;
  unsigned pending_samples_ = 0;
  int64_t drift_ewma_ns_ = 0;
  uint64_t last_drift_obs_ns_ = 0;
  std::optional<uint64_t> last_gap_obs_ns_;
  uint64_t gap_count_ = 0;
};
