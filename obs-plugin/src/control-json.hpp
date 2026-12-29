#pragma once

#include "camera-safety.hpp"

#include <QJsonArray>
#include <QStringList>
#include <QJsonDocument>
#include <QJsonObject>
#include <QJsonValue>
#include <cmath>
#include <limits>
#include <optional>
#include <string>
#include <string_view>

// Control/discovery payloads are bounded by their transport before parsing.
// Use Qt's existing JSON parser so types, escaping, nesting and malformed
// packets cannot make a field consume digits or keys from another value.
inline QJsonObject parse_control_json(std::string_view json) {
  if (json.size() > 8192) return {};
  return QJsonDocument::fromJson(QByteArray::fromRawData(json.data(), json.size())).object();
}

inline std::optional<std::string> json_string_value(const QJsonObject &json, const char *key) {
  const auto value = json.value(QLatin1String(key));
  if (!value.isString()) return std::nullopt;
  return value.toString().toUtf8().toStdString();
}

inline std::optional<int> json_int_value(const QJsonObject &json, const char *key) {
  const auto value = json.value(QLatin1String(key));
  if (!value.isDouble()) return std::nullopt;
  const double number = value.toDouble();
  if (!std::isfinite(number) || std::trunc(number) != number ||
      number < (std::numeric_limits<int>::min)() ||
      number > (std::numeric_limits<int>::max)()) return std::nullopt;
  return static_cast<int>(number);
}

inline std::optional<bool> json_bool_value(const QJsonObject &json, const char *key) {
  const auto value = json.value(QLatin1String(key));
  if (!value.isBool()) return std::nullopt;
  return value.toBool();
}

inline bool frame_controls_supported(const QJsonObject &state) {
  const auto mode = state.value("orientationLock").toString();
  return state.value("frameTransformSupported").toBool() && state.value("mirror").isBool() &&
         (mode == "auto" || mode == "0" || mode == "90" || mode == "180" || mode == "270");
}

inline CameraSafety parse_camera_safety(const QJsonObject &json) {
  CameraSafety state;
  const auto tier = json_string_value(json, "thermalTier").value_or("");
  if (tier == "nominal" || tier == "warm" || tier == "hot" || tier == "critical")
    state.tier = tier;
  const auto temp = json.value("batteryTemperatureC");
  if (temp.isDouble()) state.temperature = temp.toDouble();
  const auto percent = json_int_value(json, "batteryPercent");
  if (percent && *percent >= 0 && *percent <= 100) state.percent = percent;
  state.charging = json_bool_value(json, "charging");
  const auto cap = json_int_value(json, "bitrateCapBps");
  if (cap && *cap > 0) state.cap_bps = cap;
  state.dimmed = json_bool_value(json, "autoDimmed").value_or(false);
  state.rejected = json_bool_value(json, "capRejected").value_or(false);
  state.enabled = json_bool_value(json, "safetyEnabled").value_or(true);
  const auto warning = json_string_value(json, "safetyWarning").value_or("");
  if (warning.size() <= 100) state.warning = warning;
  return state;
}

inline QStringList stabilization_modes(const QJsonObject &state) {
  QStringList modes;
  for (const auto value : state.value("stabilizationModes").toArray()) {
    const auto mode = value.toString();
    if ((mode == "auto" || mode == "off" || mode == "ois" || mode == "eis") && !modes.contains(mode))
      modes.append(mode);
  }
  return modes;
}
