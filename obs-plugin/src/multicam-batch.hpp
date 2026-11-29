#pragma once

#include <QByteArray>
#include <QJsonArray>
#include <QJsonDocument>
#include <QJsonObject>
#include <QString>

#include <algorithm>
#include <cmath>
#include <vector>

namespace openstream {

inline bool json_array_contains_int(const QJsonArray &array, int target) {
  for (const QJsonValue &entry : array) {
    if (entry.isDouble()) {
      const double number = entry.toDouble();
      if (std::isfinite(number) && std::trunc(number) == number &&
          static_cast<int>(number) == target) {
        return true;
      }
    }
  }
  return false;
}

inline int map_exposure_compensation_steps(const QJsonObject &ref_state,
                                           const QJsonObject &target_state) {
  const int ref_steps = ref_state.value("exposureCompensation").toInt(0);
  const double ref_step = ref_state.value("exposureStep").toDouble(0.0);
  const double target_step = target_state.value("exposureStep").toDouble(0.0);
  const int target_min = target_state.value("exposureMin").toInt(0);
  const int target_max = target_state.value("exposureMax").toInt(0);
  if (target_min >= target_max) return 0;

  int mapped = ref_steps;
  if (std::isfinite(ref_step) && ref_step > 0.0 &&
      std::isfinite(target_step) && target_step > 0.0) {
    const double ref_ev = static_cast<double>(ref_steps) * ref_step;
    mapped = static_cast<int>(std::lround(ref_ev / target_step));
  }
  return std::clamp(mapped, target_min, target_max);
}

// Builds ordered /camera JSON payloads to match white balance, EV exposure,
// and AE/AWB lock state from ref_state onto target_state.
//
// Ordering matters: Android's setWhiteBalance() clears awbLocked, so
// whiteBalance is always emitted before awbLock. Exposure compensation is
// emitted before aeLock so AE locks at the matched compensation target.
inline std::vector<QByteArray> build_batch_wb_exposure_match_commands(
    const QJsonObject &ref_state, const QJsonObject &target_state) {
  std::vector<QByteArray> commands;
  if (ref_state.isEmpty() || target_state.isEmpty()) return commands;

  auto push = [&](const QJsonObject &body) {
    commands.push_back(QJsonDocument(body).toJson(QJsonDocument::Compact));
  };

  if (ref_state.contains("whiteBalanceMode")) {
    const int ref_wb = ref_state.value("whiteBalanceMode").toInt(-1);
    const QJsonArray target_modes = target_state.value("whiteBalanceModes").toArray();
    if (ref_wb >= 0 && json_array_contains_int(target_modes, ref_wb)) {
      push({{"command", "whiteBalance"}, {"mode", ref_wb}});
    }
  }

  const int target_min = target_state.value("exposureMin").toInt(0);
  const int target_max = target_state.value("exposureMax").toInt(0);
  if (target_min < target_max && ref_state.contains("exposureCompensation")) {
    const int target_steps = map_exposure_compensation_steps(ref_state, target_state);
    push({{"command", "exposure"}, {"value", target_steps}});
  }

  if (target_state.value("aeLock").toBool(false)) {
    const bool ref_ae_locked = ref_state.value("aeLocked").toBool(false);
    push({{"command", "aeLock"}, {"enabled", ref_ae_locked}});
  }

  if (target_state.value("awbLock").toBool(false)) {
    const bool ref_awb_locked = ref_state.value("awbLocked").toBool(false);
    push({{"command", "awbLock"}, {"enabled", ref_awb_locked}});
  }

  return commands;
}

// Builds /camera JSON payloads to lock or unlock AE and AWB on a target camera,
// respecting its reported capabilities.
inline std::vector<QByteArray> build_batch_lock_ae_awb_commands(
    const QJsonObject &target_state, bool lock) {
  std::vector<QByteArray> commands;
  if (target_state.isEmpty()) return commands;

  auto push = [&](const QJsonObject &body) {
    commands.push_back(QJsonDocument(body).toJson(QJsonDocument::Compact));
  };

  if (target_state.value("aeLock").toBool(false)) {
    push({{"command", "aeLock"}, {"enabled", lock}});
  }
  if (target_state.value("awbLock").toBool(false)) {
    push({{"command", "awbLock"}, {"enabled", lock}});
  }
  return commands;
}

// Returns true if at least one camera supports AE or AWB lock and every
// supported lock across all provided camera states is currently enabled.
inline bool all_cameras_ae_awb_locked(const std::vector<QJsonObject> &states) {
  bool any_lock_capability = false;
  for (const QJsonObject &state : states) {
    if (state.value("aeLock").toBool(false)) {
      any_lock_capability = true;
      if (!state.value("aeLocked").toBool(false)) return false;
    }
    if (state.value("awbLock").toBool(false)) {
      any_lock_capability = true;
      if (!state.value("awbLocked").toBool(false)) return false;
    }
  }
  return any_lock_capability;
}

inline QString format_transport_badge(const QString &transport, bool has_active_phone) {
  if (!has_active_phone || transport.isEmpty()) return QStringLiteral("--");
  if (transport.compare(QStringLiteral("usb"), Qt::CaseInsensitive) == 0) {
    return QStringLiteral("USB");
  }
  if (transport.compare(QStringLiteral("wifi"), Qt::CaseInsensitive) == 0) {
    return QStringLiteral("Wi-Fi");
  }
  return transport.toUpper();
}

inline QString format_bitrate_metric(double bitrate_mbps) {
  if (!std::isfinite(bitrate_mbps) || bitrate_mbps < 0.0) {
    return QStringLiteral("-- Mbps");
  }
  return QString::number(bitrate_mbps, 'f', 1) + QStringLiteral(" Mbps");
}

inline QString format_srt_metrics(double rtt_ms, double loss_percent) {
  const QString rtt = (std::isfinite(rtt_ms) && rtt_ms >= 0.0)
                          ? QString::number(rtt_ms, 'f', 0) + QStringLiteral(" ms")
                          : QStringLiteral("-- ms");
  const QString loss = (std::isfinite(loss_percent) && loss_percent >= 0.0)
                           ? QString::number(loss_percent, 'f', 1) + QStringLiteral("%")
                           : QStringLiteral("--%");
  return QStringLiteral("RTT ") + rtt + QStringLiteral(" · Loss ") + loss;
}

inline QString format_battery_metrics(int battery_percent, double temperature_c) {
  const bool has_pct = battery_percent >= 0 && battery_percent <= 100;
  const bool has_temp = std::isfinite(temperature_c);
  if (!has_pct && !has_temp) return QStringLiteral("Battery: --");
  if (has_pct && has_temp) {
    return QStringLiteral("Battery: %1% · %2 °C")
        .arg(battery_percent)
        .arg(QString::number(temperature_c, 'f', 1));
  }
  if (has_pct) {
    return QStringLiteral("Battery: %1%").arg(battery_percent);
  }
  return QStringLiteral("Battery: %1 °C").arg(QString::number(temperature_c, 'f', 1));
}

}  // namespace openstream
