#pragma once

#include <algorithm>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <map>
#include <mutex>
#include <optional>
#include <sstream>
#include <string>
#include <vector>

namespace openstream {

struct WifiBudgetCameraInput {
  std::string source_id;
  std::string label;
  bool streaming = false;
  bool usb_verified = false;
  bool abr_enabled = true;
  int requested_kbps = 12000;
  int min_kbps = 3000;
  int max_kbps = 12000;
  bool congested = false;
  double packet_loss_ratio = 0.0;
  double rtt_ms = 0.0;
  double send_buffer_ms = 0.0;
};

struct WifiBudgetAllocation {
  std::string source_id;
  std::string label;
  bool streaming = false;
  bool usb_verified = false;
  bool abr_enabled = true;
  bool exempt = false;
  std::string exempt_reason;
  bool congested = false;
  int allocated_kbps = 0;  // 0 means uncapped (no budget cap applied)
  int requested_kbps = 0;
  int min_kbps = 0;
  int max_kbps = 0;
};

struct WifiBudgetSnapshot {
  bool enabled = true;
  bool active = false;  // True when enabled and >= 2 Wi-Fi cameras are streaming
  int configured_total_mbps = 0;  // 0 = Auto (sensible 2/3/4+ defaults)
  int effective_total_kbps = 0;
  size_t active_wifi_count = 0;
  size_t active_usb_count = 0;
  size_t congested_wifi_count = 0;
  std::vector<WifiBudgetAllocation> allocations;
};

struct WifiBudgetCapUpdate {
  std::string source_id;
  std::optional<int> cap_bps;  // std::nullopt means clear external cap
};

// Process-wide shared LAN/Wi-Fi bandwidth budget coordinator.
// Header-only and free of libobs/Qt dependencies so CTest can exercise every
// allocation, USB-exemption, connect/disconnect, and congestion rule directly.
class WifiBandwidthBudgetCoordinator {
 public:
  static constexpr int kAutoBudgetMbps = 0;
  static constexpr int kMinTotalBudgetMbps = 8;
  static constexpr int kMaxTotalBudgetMbps = 100;
  static constexpr int kDefaultTwoCamTotalMbps = 24;
  static constexpr int kDefaultThreeCamTotalMbps = 30;
  static constexpr int kDefaultFourPlusCamTotalMbps = 32;
  static constexpr int kHardFloorKbps = 250;
  static constexpr int kRoundingStepKbps = 100;
  static constexpr int kHysteresisKbps = 250;

  static int default_total_mbps_for_wifi_count(size_t wifi_count) {
    if (wifi_count <= 1) return 0;
    if (wifi_count == 2) return kDefaultTwoCamTotalMbps;
    if (wifi_count == 3) return kDefaultThreeCamTotalMbps;
    return kDefaultFourPlusCamTotalMbps;
  }

  static int sanitize_total_mbps(int total_mbps) {
    if (total_mbps <= 0) return kAutoBudgetMbps;
    return std::clamp(total_mbps, kMinTotalBudgetMbps, kMaxTotalBudgetMbps);
  }

  static bool is_camera_congested(const WifiBudgetCameraInput &cam) {
    return cam.congested ||
           (std::isfinite(cam.packet_loss_ratio) && cam.packet_loss_ratio >= 0.02) ||
           (std::isfinite(cam.send_buffer_ms) && cam.send_buffer_ms >= 120.0);
  }

  bool enabled() const {
    std::lock_guard<std::mutex> lock(mutex_);
    return enabled_;
  }

  void set_enabled(bool enabled) {
    std::lock_guard<std::mutex> lock(mutex_);
    enabled_ = enabled;
  }

  int total_budget_mbps() const {
    std::lock_guard<std::mutex> lock(mutex_);
    return configured_total_mbps_;
  }

  void set_total_budget_mbps(int total_mbps) {
    std::lock_guard<std::mutex> lock(mutex_);
    configured_total_mbps_ = sanitize_total_mbps(total_mbps);
  }

  WifiBudgetSnapshot last_snapshot() const {
    std::lock_guard<std::mutex> lock(mutex_);
    return last_snapshot_;
  }

  // Recomputes per-camera Wi-Fi caps and returns only the cameras whose target
  // cap changed beyond hysteresis (or transitioned between capped and uncapped).
  std::vector<WifiBudgetCapUpdate> recompute(
      const std::vector<WifiBudgetCameraInput> &inputs,
      WifiBudgetSnapshot *snapshot_out = nullptr) {
    std::lock_guard<std::mutex> lock(mutex_);

    WifiBudgetSnapshot snap;
    snap.enabled = enabled_;
    snap.configured_total_mbps = configured_total_mbps_;
    snap.allocations.reserve(inputs.size());

    struct AdjustableEntry {
      size_t alloc_index = 0;
      int min_kbps = kHardFloorKbps;
      int max_kbps = 12000;
      int ceiling_kbps = 12000;
      int allocated_kbps = 0;
      double weight = 1.0;
      bool congested = false;
    };

    std::vector<AdjustableEntry> adjustable;
    int fixed_wifi_kbps = 0;

    for (const auto &cam : inputs) {
      WifiBudgetAllocation alloc;
      alloc.source_id = cam.source_id;
      alloc.label = cam.label;
      alloc.streaming = cam.streaming;
      alloc.usb_verified = cam.usb_verified;
      alloc.abr_enabled = cam.abr_enabled;
      const int sanitized_req = std::max(kHardFloorKbps, cam.requested_kbps);
      const int sanitized_max =
          cam.max_kbps > 0 ? std::max(kHardFloorKbps, std::min(cam.max_kbps, sanitized_req))
                           : sanitized_req;
      const int sanitized_min =
          cam.min_kbps > 0 ? std::clamp(cam.min_kbps, kHardFloorKbps, sanitized_max)
                           : std::max(kHardFloorKbps, sanitized_max / 4);
      alloc.requested_kbps = sanitized_req;
      alloc.min_kbps = sanitized_min;
      alloc.max_kbps = sanitized_max;
      alloc.congested = cam.streaming && !cam.usb_verified && is_camera_congested(cam);

      if (!cam.streaming) {
        alloc.exempt = true;
        alloc.exempt_reason = "Offline";
      } else if (cam.usb_verified) {
        // Verified USB-tethered cameras are always exempt so wired 4K/HDR
        // feeds are never throttled by wireless multi-cam contention.
        alloc.exempt = true;
        alloc.exempt_reason = "USB";
        ++snap.active_usb_count;
      } else {
        ++snap.active_wifi_count;
        if (alloc.congested) {
          ++snap.congested_wifi_count;
        }
      }
      snap.allocations.push_back(std::move(alloc));
    }

    const int effective_mbps =
        snap.configured_total_mbps > 0
            ? snap.configured_total_mbps
            : default_total_mbps_for_wifi_count(snap.active_wifi_count);
    snap.active = snap.enabled && snap.active_wifi_count >= 2 && effective_mbps > 0;
    snap.effective_total_kbps = snap.active ? effective_mbps * 1000 : 0;

    for (size_t i = 0; i < snap.allocations.size(); ++i) {
      auto &alloc = snap.allocations[i];
      if (!alloc.streaming || alloc.usb_verified) continue;

      if (!snap.enabled) {
        alloc.exempt = true;
        alloc.exempt_reason = "Budget off";
        continue;
      }
      if (snap.active_wifi_count < 2) {
        alloc.exempt = true;
        alloc.exempt_reason = "Single Wi-Fi";
        continue;
      }
      if (!alloc.abr_enabled) {
        // Respect ABR opt-out: do not throttle fixed-bitrate cameras, but
        // account for their Wi-Fi airtime in the remaining budget pool.
        alloc.exempt = true;
        alloc.exempt_reason = "Fixed bitrate";
        fixed_wifi_kbps += alloc.requested_kbps;
        continue;
      }

      AdjustableEntry entry;
      entry.alloc_index = i;
      entry.min_kbps = alloc.min_kbps;
      entry.max_kbps = alloc.max_kbps;
      entry.ceiling_kbps = alloc.max_kbps;
      entry.congested = alloc.congested;
      if (alloc.congested) {
        const double loss =
            std::isfinite(inputs[i].packet_loss_ratio) ? inputs[i].packet_loss_ratio : 0.0;
        entry.weight = loss >= 0.05 ? 0.50 : 0.65;
      } else {
        entry.weight = 1.0;
      }
      adjustable.push_back(entry);
    }

    if (snap.active && !adjustable.empty()) {
      int pool_kbps = std::max(0, snap.effective_total_kbps - fixed_wifi_kbps);

      const bool all_adjustable_congested = std::all_of(
          adjustable.begin(), adjustable.end(),
          [](const AdjustableEntry &entry) { return entry.congested; });
      if (all_adjustable_congested) {
        // When every Wi-Fi camera is experiencing SRT congestion, back off the
        // shared pool by 25% (while still respecting each camera's floor) to
        // relieve shared Wi-Fi airtime saturation.
        pool_kbps = (pool_kbps * 3) / 4;
      }

      const int fair_share_kbps =
          pool_kbps / static_cast<int>(adjustable.size());
      int sum_min_kbps = 0;
      for (auto &entry : adjustable) {
        if (entry.congested && !all_adjustable_congested) {
          // Back off congested links below their fair share so retransmissions
          // subside and healthy Wi-Fi cameras can utilize remaining headroom.
          const int congested_cap = (fair_share_kbps * 3) / 4;
          entry.ceiling_kbps = std::clamp(congested_cap, entry.min_kbps, entry.max_kbps);
        }
        entry.allocated_kbps = entry.min_kbps;
        sum_min_kbps += entry.min_kbps;
      }

      int surplus = std::max(0, pool_kbps - sum_min_kbps);
      // Bounded water-filling: at most adjustable.size() + 1 iterations.
      for (size_t iter = 0; iter <= adjustable.size() && surplus > 0; ++iter) {
        double active_weight = 0.0;
        for (const auto &entry : adjustable) {
          if (entry.allocated_kbps < entry.ceiling_kbps) {
            active_weight += entry.weight;
          }
        }
        if (active_weight <= 0.0) break;

        int distributed = 0;
        for (auto &entry : adjustable) {
          if (entry.allocated_kbps >= entry.ceiling_kbps) continue;
          const int room = entry.ceiling_kbps - entry.allocated_kbps;
          const int share = std::max(
              1, static_cast<int>(std::floor(
                     static_cast<double>(surplus) * (entry.weight / active_weight))));
          const int grant = std::min(room, std::min(share, surplus - distributed));
          if (grant > 0) {
            entry.allocated_kbps += grant;
            distributed += grant;
          }
          if (distributed >= surplus) break;
        }
        if (distributed <= 0) break;
        surplus -= distributed;
      }

      for (const auto &entry : adjustable) {
        int rounded = ((entry.allocated_kbps + kRoundingStepKbps / 2) / kRoundingStepKbps) *
                      kRoundingStepKbps;
        rounded = std::clamp(rounded, entry.min_kbps, entry.ceiling_kbps);
        snap.allocations[entry.alloc_index].allocated_kbps = rounded;
      }
    }

    // Determine which connected cameras need a live /bitrate control update.
    std::vector<WifiBudgetCapUpdate> updates;
    std::map<std::string, std::optional<int>> next_sent_caps;
    for (const auto &alloc : snap.allocations) {
      if (!alloc.streaming) continue;
      const std::optional<int> target_cap_bps =
          (!alloc.exempt && alloc.allocated_kbps > 0)
              ? std::optional<int>(alloc.allocated_kbps * 1000)
              : std::nullopt;

      const auto prev = last_sent_caps_.find(alloc.source_id);
      const bool had_prev = prev != last_sent_caps_.end();
      const std::optional<int> prev_cap_bps = had_prev ? prev->second : std::nullopt;

      bool should_send = false;
      if (target_cap_bps.has_value() != prev_cap_bps.has_value()) {
        // Send when entering a cap or clearing an active cap.
        // Avoid sending a spurious clear for a brand-new uncapped/USB camera.
        should_send = target_cap_bps.has_value() || prev_cap_bps.has_value();
      } else if (target_cap_bps.has_value() && prev_cap_bps.has_value()) {
        const int delta_kbps = std::abs(*target_cap_bps - *prev_cap_bps) / 1000;
        should_send = delta_kbps >= kHysteresisKbps;
      }

      if (should_send) {
        updates.push_back(WifiBudgetCapUpdate{alloc.source_id, target_cap_bps});
        next_sent_caps[alloc.source_id] = target_cap_bps;
      } else if (had_prev) {
        next_sent_caps[alloc.source_id] = prev_cap_bps;
      } else {
        next_sent_caps[alloc.source_id] = std::nullopt;
      }
    }

    last_sent_caps_ = std::move(next_sent_caps);
    last_snapshot_ = snap;
    if (snapshot_out) {
      *snapshot_out = snap;
    }
    return updates;
  }

  void forget_source(const std::string &source_id) {
    std::lock_guard<std::mutex> lock(mutex_);
    last_sent_caps_.erase(source_id);
  }

  static std::string snapshot_to_json(const WifiBudgetSnapshot &snap) {
    std::ostringstream out;
    out << "{"
        << "\"enabled\":" << (snap.enabled ? "true" : "false") << ","
        << "\"active\":" << (snap.active ? "true" : "false") << ","
        << "\"configuredTotalMbps\":" << snap.configured_total_mbps << ","
        << "\"effectiveTotalKbps\":" << snap.effective_total_kbps << ","
        << "\"activeWifiCount\":" << snap.active_wifi_count << ","
        << "\"activeUsbCount\":" << snap.active_usb_count << ","
        << "\"congestedWifiCount\":" << snap.congested_wifi_count << ","
        << "\"allocations\":[";
    for (size_t i = 0; i < snap.allocations.size(); ++i) {
      const auto &a = snap.allocations[i];
      if (i > 0) out << ",";
      out << "{"
          << "\"sourceId\":\"" << escape_json(a.source_id) << "\","
          << "\"label\":\"" << escape_json(a.label) << "\","
          << "\"streaming\":" << (a.streaming ? "true" : "false") << ","
          << "\"usbVerified\":" << (a.usb_verified ? "true" : "false") << ","
          << "\"abrEnabled\":" << (a.abr_enabled ? "true" : "false") << ","
          << "\"exempt\":" << (a.exempt ? "true" : "false") << ","
          << "\"exemptReason\":\"" << escape_json(a.exempt_reason) << "\","
          << "\"congested\":" << (a.congested ? "true" : "false") << ","
          << "\"allocatedKbps\":" << a.allocated_kbps << ","
          << "\"requestedKbps\":" << a.requested_kbps
          << "}";
    }
    out << "]}";
    return out.str();
  }

 private:
  static std::string escape_json(const std::string &value) {
    std::string escaped;
    escaped.reserve(value.size());
    for (const char ch : value) {
      switch (ch) {
        case '\\': escaped += "\\\\"; break;
        case '"': escaped += "\\\""; break;
        case '\n': escaped += "\\n"; break;
        case '\r': escaped += "\\r"; break;
        case '\t': escaped += "\\t"; break;
        default: escaped += ch; break;
      }
    }
    return escaped;
  }

  mutable std::mutex mutex_;
  bool enabled_ = true;
  int configured_total_mbps_ = kAutoBudgetMbps;
  std::map<std::string, std::optional<int>> last_sent_caps_;
  WifiBudgetSnapshot last_snapshot_;
};

}  // namespace openstream
