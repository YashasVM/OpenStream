#pragma once

#include "control-json.hpp"

#include <algorithm>
#include <cstdint>
#include <optional>
#include <string>

// Running totals reported by the phone. It owns the SRT socket statistics;
// FFmpeg does not expose the receiving side's.
struct LinkSample {
  int64_t session = 0;
  int64_t at_ms = 0;
  int64_t bytes = 0;
  int64_t packets = 0;
  int64_t lost = 0;
  double rtt_ms = 0.0;
};

struct CameraLink {
  std::optional<double> rtt_ms;
  std::optional<double> mbps;
  std::optional<double> loss_percent;
};

inline std::optional<LinkSample> parse_link_sample(const std::string &json) {
  const auto link = control_json_value(json, "link").toObject();
  for (const char *key : {"session", "atMs", "bytes", "packets", "lost", "rttMs"})
    if (!link.value(key).isDouble() || link.value(key).toDouble() < 0) return std::nullopt;
  return LinkSample{link.value("session").toInteger(), link.value("atMs").toInteger(),
                    link.value("bytes").toInteger(),   link.value("packets").toInteger(),
                    link.value("lost").toInteger(),    link.value("rttMs").toDouble()};
}

// Keeps the last two samples. Reads closer together than a second are too noisy
// to measure, so they only refresh the round trip time.
struct LinkMeter {
  std::optional<LinkSample> base;
  CameraLink link;

  void add(const std::optional<LinkSample> &sample) {
    if (!sample) {
      *this = {};
      return;
    }
    link.rtt_ms = sample->rtt_ms;
    if (!base || base->session != sample->session || sample->at_ms < base->at_ms ||
        sample->bytes < base->bytes || sample->packets < base->packets || sample->lost < base->lost) {
      base = sample;
      link.mbps.reset();
      link.loss_percent.reset();
      return;
    }
    const auto elapsed = sample->at_ms - base->at_ms;
    if (elapsed < 1000) return;
    const auto packets = sample->packets - base->packets;
    link.mbps = static_cast<double>(sample->bytes - base->bytes) * 8.0 / 1000.0 / static_cast<double>(elapsed);
    link.loss_percent = packets > 0
        ? std::min(100.0, 100.0 * static_cast<double>(sample->lost - base->lost) / static_cast<double>(packets))
        : 0.0;
    base = sample;
  }
};

// Phones refuse less than this, so it is also what they report back.
constexpr int kMinSharedKbps = 250;

// Video limit for each wireless phone, or 0 for none. A tenth of the budget is
// left for audio and transport overhead.
inline int shared_video_kbps(int budget_mbps, int wireless_cameras) {
  if (budget_mbps <= 0 || wireless_cameras <= 0) return 0;
  return std::max(kMinSharedKbps, budget_mbps * 900 / wireless_cameras);
}
