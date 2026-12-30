#pragma once

#include <algorithm>
#include <array>
#include <cstdint>
#include <cstdlib>
#include <limits>
#include <optional>
#include <utility>

// Maps the phone's shared media clock into OBS's monotonic clock. The mapping
// preserves the audio/video offset carried by MPEG-TS instead of replacing it
// with the time at which a frame happened to arrive on the receiver thread.
// One instance belongs to one receiver session, so reconnects start cleanly.
//
// Stall / burst / steady-offset / drift policy:
// - Normal playback with modest jitter stays on the exact shared origin with
//   zero drops and zero clicks.
// - A steady inter-stream offset between audio and video (for example +/-150,
//   300, or 1000 ms due to capture/encode pipeline latency) is separated from
//   lateness: the shared origin anchors to the slower stream while the faster
//   stream carries a positive stream_lead_ns_, so neither stream falls behind
//   obs_now_ns and neither healthy stream is ever dropped continuously, while
//   preserving exact A/V sync (mapped_audio - mapped_video == pts_audio - pts_video).
// - The slower stream sets the pace. Video leaves the phone later than audio,
//   has to be decoded, and appears one canvas frame after OBS receives it, so a
//   clock that suits audio alone plays sound ahead of the picture. Set
//   expect_video() so audio waits for the picture instead.
// - Slow steady clock drift beyond a click-free deadband (+/-25 ms relative to
//   each stream's expected lead) is tracked by slewing the shared origin at
//   <=0.5% (5 ms/s), preserving A/V sync and strict monotonicity without clicks.
// - A new session, or one that had to re-anchor, starts from a guess, often
//   while OBS is still busy. For kSettleNs after that, once the timing has been
//   steady for half a second, a larger error is fixed in one step. OBS needs
//   help to follow a step, see take_step().
// - For A/V streams, frames that fall more than kMaxLateNs (100 ms) behind
//   their expected position (and therefore behind obs_now_ns) are dropped
//   instead of feeding old timestamps that permanently grow OBS audio buffering.
// - Re-anchoring audio and video together requires sustained persistence
//   (kReanchorHoldNs + kReanchorMinSamples) while lag is no longer shrinking
//   (so post-stall bursts drain cleanly) and the sibling stream is not still
//   healthy on the current origin.
// - Emitted A/V timestamps are strictly monotonically increasing (never go
//   backwards) and stay bounded near obs_now_ns + stream_lead_ns_.
// - Generic mappings retain immediate re-anchoring on >kMaxJumpNs jumps/rewinds.
class MediaClock {
 public:
  static constexpr int64_t kMaxJumpNs = 2'000'000'000LL;
  static constexpr int64_t kMaxLateNs = 100'000'000LL;
  static constexpr int64_t kMaxAheadNs = 250'000'000LL;
  static constexpr uint64_t kMaxStreamOffsetNs = 2'000'000'000ULL;
  static constexpr uint64_t kMaxUntimedAudioAheadNs = 80'000'000ULL;
  static constexpr uint64_t kReanchorHoldNs = 150'000'000ULL;
  static constexpr unsigned kReanchorMinSamples = 3;
  static constexpr uint64_t kBurstProgressMarginNs = 15'000'000ULL;
  static constexpr uint64_t kSiblingHealthyWindowNs = 120'000'000ULL;
  static constexpr uint64_t kUnseenOffsetHoldNs = 40'000'000ULL;
  static constexpr uint64_t kOffsetStabilityToleranceNs = 60'000'000ULL;
  static constexpr int64_t kDriftDeadbandNs = 25'000'000LL;
  static constexpr int64_t kMaxDriftSlewDivisor = 200;  // 0.5% max slew (5 ms/s)
  static constexpr uint64_t kMinMonotonicStepNs = 1'000'000ULL;

  // How much later than audio a phone's video is usually ready to show, before
  // this session has measured it.
  static constexpr uint64_t kTypicalVideoLagNs = 90'000'000ULL;
  static constexpr uint64_t kMaxLearnedVideoLagNs = 250'000'000ULL;
  static constexpr uint64_t kPictureTimeoutNs = 1'000'000'000ULL;

  static constexpr uint64_t kSettleNs = 30'000'000'000ULL;
  static constexpr uint64_t kSettleSteadyNs = 500'000'000ULL;
  static constexpr int64_t kSettleSpreadNs = 30'000'000LL;
  static constexpr int64_t kSettleErrorNs = 40'000'000LL;
  static constexpr int64_t kSettleMarginNs = 10'000'000LL;

  enum class Stream : std::size_t { Generic = 0, Video = 1, Audio = 2 };

  // Call before the first map() when the session has video. display_ns is how
  // long OBS takes to show a frame once it has it: one canvas frame.
  void expect_video(uint64_t display_ns) {
    video_expected_ = true;
    video_display_ns_ = display_ns;
    video_lag_ns_ = kTypicalVideoLagNs;
  }

  // The OBS frame rate changed, or became known.
  void set_display_time(uint64_t display_ns) { video_display_ns_ = display_ns; }

  // How far ahead of now audio is normally stamped to wait for the picture.
  uint64_t audio_lead_ns() const {
    if (!video_expected_) return 0;
    const auto &late_ns = stream_late_ns_[static_cast<std::size_t>(Stream::Audio)];
    return late_ns ? static_cast<uint64_t>(std::max<int64_t>(0, -*late_ns)) : video_lag_ns_;
  }

  // Computes the OBS timestamp for an audio frame without a source PTS.
  // Snaps forward if a stall left audio_clock_ns stale (>kMaxLateNs behind
  // now_ns), and returns std::nullopt to drop excess backlog frames if
  // draining after a stall would push untimed audio >kMaxUntimedAudioAheadNs
  // further ahead of now_ns than lead_ns, its usual lead.
  static std::optional<uint64_t> next_untimed_audio_ns(
      uint64_t audio_clock_ns, uint64_t now_ns,
      uint64_t arrival_plus_delay_ns, uint64_t lead_ns = 0) {
    uint64_t candidate =
        audio_clock_ns ? audio_clock_ns : std::max(arrival_plus_delay_ns, now_ns);
    if (now_ns > candidate &&
        now_ns - candidate > static_cast<uint64_t>(kMaxLateNs)) {
      candidate = now_ns;
    }
    if (candidate > now_ns &&
        candidate - now_ns > kMaxUntimedAudioAheadNs + lead_ns) {
      return std::nullopt;
    }
    return candidate;
  }

  std::optional<uint64_t> map(int64_t source_ns, uint64_t obs_now_ns,
                              bool *discontinuity_out = nullptr,
                              Stream stream = Stream::Generic) {
    if (discontinuity_out) *discontinuity_out = false;
    if (source_ns < 0) return std::nullopt;
    const std::size_t stream_index = static_cast<std::size_t>(stream);
    if (!source_origin_ns_) {
      source_origin_ns_ = source_ns;
      settle_until_ns_ = obs_now_ns + kSettleNs;
      obs_origin_ns_ = obs_now_ns + picture_wait_ns(stream);
      last_source_ns_[stream_index] = source_ns;
      if (stream != Stream::Generic) {
        stream_seen_[stream_index] = true;
        stream_lead_ns_[stream_index] = 0;
        last_emitted_ns_[stream_index] = obs_origin_ns_;
        last_healthy_obs_ns_[stream_index] = obs_now_ns;
        last_drift_obs_ns_ = obs_now_ns;
      }
      return obs_origin_ns_;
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

    // First frame of the sibling stream: if it leads obs_now_ns by a bounded
    // steady A/V pipeline offset (up to kMaxStreamOffsetNs), record that lead
    // immediately so the faster stream is accepted from frame 1 without drops.
    if (!stream_seen_[stream_index] && mapped_ns > obs_now_ns &&
        mapped_ns - obs_now_ns <= kMaxStreamOffsetNs) {
      stream_lead_ns_[stream_index] = mapped_ns - obs_now_ns;
      stream_seen_[stream_index] = true;
      clear_offset_candidate(stream_index);
      last_source_ns_[stream_index] = source_ns;
      last_healthy_obs_ns_[stream_index] = obs_now_ns;
      last_emitted_ns_[stream_index] = mapped_ns;
      return mapped_ns;
    }

    const uint64_t expected_ns =
        obs_now_ns <= (std::numeric_limits<uint64_t>::max)() -
                          stream_lead_ns_[stream_index]
            ? obs_now_ns + stream_lead_ns_[stream_index]
            : (std::numeric_limits<uint64_t>::max)();

    const bool is_late =
        mapped_ns < expected_ns &&
        expected_ns - mapped_ns > static_cast<uint64_t>(kMaxLateNs);
    const bool is_ahead =
        mapped_ns > expected_ns &&
        mapped_ns - expected_ns > static_cast<uint64_t>(kMaxAheadNs);

    if (source_rewound || is_late || is_ahead) {
      const bool sibling_healthy =
          last_healthy_obs_ns_[other_index].has_value() &&
          obs_now_ns >= *last_healthy_obs_ns_[other_index] &&
          (obs_now_ns - *last_healthy_obs_ns_[other_index]) <
              kSiblingHealthyWindowNs;
      if (sibling_healthy) {
        if (!source_rewound) {
          if (auto adopted = try_adopt_steady_stream_offset(
                  stream_index, other_index, source_ns, mapped_ns,
                  expected_ns, obs_now_ns, is_late)) {
            return adopted;
          }
        } else {
          clear_offset_candidate(stream_index);
        }
        return std::nullopt;
      }
      clear_offset_candidate(stream_index);

      const OutlierKind kind = source_rewound
                                   ? OutlierKind::Rewind
                                   : (is_late ? OutlierKind::Late
                                              : OutlierKind::Ahead);
      if (pending_kind_ != kind || pending_samples_ == 0) {
        pending_kind_ = kind;
        pending_start_obs_ns_ = obs_now_ns;
        pending_samples_ = 1;
        pending_min_late_ns_ = is_late ? (expected_ns - mapped_ns) : 0;
        return std::nullopt;
      }

      ++pending_samples_;
      if (kind == OutlierKind::Late) {
        const uint64_t late_ns = expected_ns - mapped_ns;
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

      if (kind == OutlierKind::Rewind) {
        stream_lead_ns_.fill(0);
        stream_seen_.fill(false);
      }

      const uint64_t target_lead = stream_lead_ns_[stream_index];
      uint64_t anchor_obs =
          obs_now_ns <= (std::numeric_limits<uint64_t>::max)() - target_lead
              ? obs_now_ns + std::max(target_lead, picture_wait_ns(stream))
              : (std::numeric_limits<uint64_t>::max)();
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
      const uint64_t max_anchor =
          obs_now_ns <= (std::numeric_limits<uint64_t>::max)() -
                            target_lead - static_cast<uint64_t>(kMaxAheadNs)
              ? obs_now_ns + target_lead + static_cast<uint64_t>(kMaxAheadNs)
              : (std::numeric_limits<uint64_t>::max)();
      if (anchor_obs > max_anchor) {
        return std::nullopt;
      }

      source_origin_ns_ = source_ns;
      obs_origin_ns_ = anchor_obs;
      settle_until_ns_ = obs_now_ns + kSettleNs;
      clear_pending_outlier();
      clear_all_offset_candidates();
      reset_drift(obs_now_ns);
      last_source_ns_.fill(std::nullopt);
      last_source_ns_[stream_index] = source_ns;
      last_healthy_obs_ns_.fill(std::nullopt);
      last_healthy_obs_ns_[stream_index] = obs_now_ns;
      stream_seen_[stream_index] = true;
      last_emitted_ns_[stream_index] = anchor_obs;
      last_gap_obs_ns_ = obs_now_ns;
      ++gap_count_;
      if (discontinuity_out) *discontinuity_out = true;
      return anchor_obs;
    }

    clear_offset_candidate(stream_index);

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

    stream_seen_[stream_index] = true;
    last_source_ns_[stream_index] = source_ns;
    last_healthy_obs_ns_[stream_index] = obs_now_ns;
    last_emitted_ns_[stream_index] = mapped_ns;
    track_steady_drift(stream_index, mapped_ns, expected_ns, obs_now_ns);
    return mapped_ns;
  }

  uint64_t reanchor(int64_t source_ns, uint64_t obs_now_ns,
                    Stream stream = Stream::Generic) {
    source_origin_ns_ = source_ns;
    obs_origin_ns_ = obs_now_ns;
    clear_pending_outlier();
    clear_all_offset_candidates();
    stream_lead_ns_.fill(0);
    stream_seen_.fill(false);
    reset_drift(obs_now_ns);
    last_source_ns_.fill(std::nullopt);
    last_emitted_ns_.fill(std::nullopt);
    last_healthy_obs_ns_.fill(std::nullopt);
    const std::size_t idx = static_cast<std::size_t>(stream);
    last_source_ns_[idx] = source_ns;
    if (stream != Stream::Generic) {
      stream_seen_[idx] = true;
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

  // True once per stream after both were moved in one step.
  bool take_step(Stream stream) { return std::exchange(stepped_[static_cast<std::size_t>(stream)], false); }

 private:
  enum class OutlierKind { None, Late, Ahead, Rewind };

  struct OffsetCandidate {
    bool active = false;
    bool is_late = false;
    uint64_t first_delta_ns = 0;
    uint64_t start_obs_ns = 0;
    unsigned samples = 0;
  };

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

  void clear_offset_candidate(std::size_t idx) { offset_candidates_[idx] = {}; }

  void clear_all_offset_candidates() { offset_candidates_ = {}; }

  // Separates a stable inter-stream offset (e.g. steady +/-150..1000 ms
  // audio-vs-video pipeline latency) from transient lateness or bursts.
  // When the sibling stream is healthy and this stream shows a steady offset
  // (not shrinking like a burst) for >=kReanchorMinSamples across the hold
  // window, shifts the shared obs_origin_ns_ forward (never backwards) so
  // both streams emit >=obs_now_ns - kMaxLateNs with exact A/V sync.
  std::optional<uint64_t> try_adopt_steady_stream_offset(
      std::size_t stream_index, std::size_t other_index, int64_t source_ns,
      uint64_t mapped_ns, uint64_t expected_ns, uint64_t obs_now_ns,
      bool is_late) {
    const uint64_t delta_ns =
        is_late ? (expected_ns - mapped_ns) : (mapped_ns - expected_ns);
    if (delta_ns > kMaxStreamOffsetNs) {
      clear_offset_candidate(stream_index);
      return std::nullopt;
    }

    auto &cand = offset_candidates_[stream_index];
    const uint64_t diff =
        cand.active ? (delta_ns > cand.first_delta_ns
                           ? delta_ns - cand.first_delta_ns
                           : cand.first_delta_ns - delta_ns)
                    : 0;
    if (!cand.active || cand.is_late != is_late ||
        diff > kOffsetStabilityToleranceNs) {
      cand.active = true;
      cand.is_late = is_late;
      cand.first_delta_ns = delta_ns;
      cand.start_obs_ns = obs_now_ns;
      cand.samples = 1;
      return std::nullopt;
    }

    ++cand.samples;
    const uint64_t required_hold =
        stream_seen_[stream_index] ? kReanchorHoldNs : kUnseenOffsetHoldNs;
    if (cand.samples < kReanchorMinSamples || obs_now_ns < cand.start_obs_ns ||
        (obs_now_ns - cand.start_obs_ns) < required_hold) {
      return std::nullopt;
    }

    if (is_late) {
      uint64_t remaining = delta_ns;
      if (stream_lead_ns_[stream_index] > 0) {
        const uint64_t reduce = std::min(stream_lead_ns_[stream_index], remaining);
        stream_lead_ns_[stream_index] -= reduce;
        remaining -= reduce;
      }
      if (remaining > 0) {
        if (obs_origin_ns_ > (std::numeric_limits<uint64_t>::max)() - remaining ||
            stream_lead_ns_[other_index] > kMaxStreamOffsetNs - remaining) {
          clear_offset_candidate(stream_index);
          return std::nullopt;
        }
        obs_origin_ns_ += remaining;
        stream_lead_ns_[other_index] += remaining;
        stepped_.fill(true);
      }
    } else {
      if (stream_lead_ns_[stream_index] > kMaxStreamOffsetNs - delta_ns) {
        clear_offset_candidate(stream_index);
        return std::nullopt;
      }
      stream_lead_ns_[stream_index] += delta_ns;
    }

    const auto adjusted = compute_mapped(source_ns);
    clear_offset_candidate(stream_index);
    if (!adjusted) return std::nullopt;
    if (last_emitted_ns_[stream_index].has_value() &&
        *adjusted <= *last_emitted_ns_[stream_index]) {
      return std::nullopt;
    }
    reset_drift(obs_now_ns);
    stream_seen_[stream_index] = true;
    last_source_ns_[stream_index] = source_ns;
    last_healthy_obs_ns_[stream_index] = obs_now_ns;
    last_emitted_ns_[stream_index] = *adjusted;
    return *adjusted;
  }

  // How far ahead of now this stream has to be stamped for the picture that
  // belongs to it to be on screen in time.
  uint64_t picture_wait_ns(Stream stream) const {
    if (!video_expected_) return 0;
    if (stream == Stream::Audio) return video_lag_ns_;
    return stream == Stream::Video ? video_display_ns_ : 0;
  }

  void reset_drift(uint64_t obs_now_ns) {
    drift_ewma_ns_ = 0;
    stream_late_ns_.fill(std::nullopt);
    steady_since_ns_ = 0;
    slewed_ns_ = 0;
    last_drift_obs_ns_ = obs_now_ns;
  }

  // Early in a session: fixes audio that is clearly ahead of or behind the picture.
  void settle(uint64_t obs_now_ns) {
    if (steady_since_ns_ != 0) {
      steady_min_ns_ = std::min(steady_min_ns_, drift_ewma_ns_);
      steady_max_ns_ = std::max(steady_max_ns_, drift_ewma_ns_);
    }
    if (steady_since_ns_ == 0 || steady_max_ns_ - steady_min_ns_ > kSettleSpreadNs) {
      steady_since_ns_ = obs_now_ns;
      steady_min_ns_ = steady_max_ns_ = drift_ewma_ns_;
      return;
    }
    if (obs_now_ns - steady_since_ns_ < kSettleSteadyNs) return;
    steady_since_ns_ = 0;
    if (steady_min_ns_ >= kSettleErrorNs) {  // Audio plays ahead of the picture.
      const uint64_t step = static_cast<uint64_t>(steady_min_ns_);
      if (obs_origin_ns_ > (std::numeric_limits<uint64_t>::max)() - step) return;
      obs_origin_ns_ += step;
      note_slew(static_cast<int64_t>(step));
      stream_lead_ns_[static_cast<std::size_t>(Stream::Audio)] += step;
    } else if (steady_max_ns_ <= -kSettleErrorNs) {  // Audio waits too long.
      const uint64_t step = static_cast<uint64_t>(-steady_max_ns_ - kSettleMarginNs);
      if (obs_origin_ns_ < step) return;
      obs_origin_ns_ -= step;
      note_slew(-static_cast<int64_t>(step));
      for (auto &lead_ns : stream_lead_ns_) lead_ns -= std::min(lead_ns, step);
      // OBS shows video by the time between frames, so its timestamps may step back.
      last_emitted_ns_[static_cast<std::size_t>(Stream::Video)].reset();
    } else if (std::llabs(slewed_ns_) >= kSettleErrorNs) {
      // The slew below fixed it, but OBS did not follow such small changes.
      slewed_ns_ = 0;
      stepped_[static_cast<std::size_t>(Stream::Audio)] = true;
      return;
    } else {
      return;
    }
    slewed_ns_ = 0;
    stepped_.fill(true);
  }

  static int64_t late_by(uint64_t mapped_ns, uint64_t due_ns) {
    return mapped_ns <= due_ns ? static_cast<int64_t>(due_ns - mapped_ns)
                               : -static_cast<int64_t>(mapped_ns - due_ns);
  }

  void track_steady_drift(std::size_t stream_index, uint64_t mapped_ns,
                          uint64_t expected_ns, uint64_t obs_now_ns) {
    if (video_expected_) {
      const bool is_video = stream_index == static_cast<std::size_t>(Stream::Video);
      const int64_t late_ns = late_by(mapped_ns, obs_now_ns) +
                              (is_video ? static_cast<int64_t>(video_display_ns_) : 0);
      auto &average = stream_late_ns_[stream_index];
      average = average ? (*average * 15 + late_ns) / 16 : late_ns;
      // The lead a stream started with shrinks as the clock follows the picture.
      // Measuring lateness against the old lead would drop healthy audio.
      const int64_t lead_ns = (is_video ? static_cast<int64_t>(video_display_ns_) : 0) - *average;
      stream_lead_ns_[stream_index] = std::min(
          stream_lead_ns_[stream_index], static_cast<uint64_t>(std::max<int64_t>(0, lead_ns)));
      auto &video = stream_late_ns_[static_cast<std::size_t>(Stream::Video)];
      const auto &audio = stream_late_ns_[static_cast<std::size_t>(Stream::Audio)];
      const auto &video_seen = last_healthy_obs_ns_[static_cast<std::size_t>(Stream::Video)];
      if (video && (!video_seen || obs_now_ns - *video_seen > kPictureTimeoutNs)) video.reset();
      if (video && audio) {
        const int64_t lag_ns = std::clamp<int64_t>(
            *video - *audio, 0, static_cast<int64_t>(kMaxLearnedVideoLagNs));
        video_lag_ns_ = static_cast<uint64_t>(
            (static_cast<int64_t>(video_lag_ns_) * 63 + lag_ns) / 64);
      }
      // With no picture, for example while the camera is hidden, audio keeps the
      // offset it had so sync is right when the picture returns.
      if (video) {
        drift_ewma_ns_ = audio ? std::max(*video, *audio) : *video;
      } else if (audio) {
        drift_ewma_ns_ = *audio + static_cast<int64_t>(video_lag_ns_);
      } else {
        return;
      }
      if (video && obs_now_ns < settle_until_ns_) {
        settle(obs_now_ns);
      }
    } else {
      drift_ewma_ns_ = (drift_ewma_ns_ * 15 + late_by(mapped_ns, expected_ns)) / 16;
    }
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
          note_slew(slew);
        }
      } else {
        const uint64_t step = static_cast<uint64_t>(-slew);
        if (obs_origin_ns_ >= step) {
          obs_origin_ns_ -= step;
          note_slew(slew);
        }
      }
    }
    last_drift_obs_ns_ = obs_now_ns;
  }

  void note_slew(int64_t slew_ns) {
    drift_ewma_ns_ -= slew_ns;
    slewed_ns_ += slew_ns;
    for (auto &late_ns : stream_late_ns_) {
      if (late_ns) *late_ns -= slew_ns;
    }
  }

  std::optional<int64_t> source_origin_ns_;
  uint64_t obs_origin_ns_ = 0;
  std::array<std::optional<int64_t>, 3> last_source_ns_{};
  std::array<std::optional<uint64_t>, 3> last_emitted_ns_{};
  std::array<std::optional<uint64_t>, 3> last_healthy_obs_ns_{};
  std::array<uint64_t, 3> stream_lead_ns_{};
  std::array<bool, 3> stream_seen_{};
  std::array<OffsetCandidate, 3> offset_candidates_{};
  OutlierKind pending_kind_ = OutlierKind::None;
  uint64_t pending_start_obs_ns_ = 0;
  uint64_t pending_min_late_ns_ = 0;
  unsigned pending_samples_ = 0;
  int64_t drift_ewma_ns_ = 0;
  std::array<std::optional<int64_t>, 3> stream_late_ns_{};
  bool video_expected_ = false;
  uint64_t video_display_ns_ = 0;
  uint64_t video_lag_ns_ = 0;
  uint64_t last_drift_obs_ns_ = 0;
  uint64_t settle_until_ns_ = 0;
  uint64_t steady_since_ns_ = 0;
  int64_t steady_min_ns_ = 0;
  int64_t steady_max_ns_ = 0;
  int64_t slewed_ns_ = 0;  // Since OBS last followed.
  std::array<bool, 3> stepped_{};
  std::optional<uint64_t> last_gap_obs_ns_;
  uint64_t gap_count_ = 0;
};
