#pragma once

#include "preset-generation.hpp"
#include <QJsonArray>
#include <QJsonDocument>
#include <QJsonObject>
#include <QMap>
#include <QStringList>
#include <algorithm>
#include <array>
#include <cmath>
#include <optional>
#include <utility>

namespace camera_presets {

inline QString white_balance_mode_name(int mode) {
  switch (mode) {
    case 0: return QStringLiteral("Off");
    case 1: return QStringLiteral("Auto");
    case 2: return QStringLiteral("Incandescent");
    case 3: return QStringLiteral("Fluorescent");
    case 4: return QStringLiteral("Warm fluorescent");
    case 5: return QStringLiteral("Daylight");
    case 6: return QStringLiteral("Cloudy");
    case 7: return QStringLiteral("Twilight");
    case 8: return QStringLiteral("Shade");
    default: return QString::number(mode);
  }
}

// Nearest supported manual white balance preset in approximate colour-temperature
// order. Never silently substitutes Auto (1) for a manual preset so cameras that
// only expose Auto are reported as skipping WB rather than clobbering it.
inline std::optional<int> nearest_white_balance_mode(int requested, const QJsonArray &supported,
                                                     bool *clamped = nullptr) {
  if (clamped) *clamped = false;
  if (supported.contains(requested)) return requested;
  if (requested < 2) return std::nullopt;
  static constexpr std::array<int, 7> kTempOrder = {2, 4, 3, 5, 6, 7, 8};
  auto pos = [&](int mode) -> int {
    for (int i = 0; i < static_cast<int>(kTempOrder.size()); ++i)
      if (kTempOrder[i] == mode) return i;
    return -1;
  };
  const int req_pos = pos(requested);
  int best_mode = -1;
  int best_dist = 1000;
  for (const auto &entry : supported) {
    if (!entry.isDouble()) continue;
    const int candidate = entry.toInt(-1);
    if (candidate < 2) continue;
    const int cand_pos = pos(candidate);
    const int dist = (req_pos >= 0 && cand_pos >= 0) ? std::abs(cand_pos - req_pos)
                                                     : std::abs(candidate - requested);
    if (dist < best_dist) {
      best_dist = dist;
      best_mode = candidate;
    }
  }
  if (best_mode < 0) return std::nullopt;
  if (clamped) *clamped = true;
  return best_mode;
}

inline qint64 max_exposure_time_for_fps(qint64 sensor_min_ns, qint64 sensor_max_ns,
                                        int target_fps, bool *fps_capped = nullptr) {
  if (fps_capped) *fps_capped = false;
  if (target_fps > 0) {
    const qint64 frame_period_ns = 1'000'000'000LL / target_fps;
    if (sensor_max_ns > frame_period_ns) {
      if (fps_capped) *fps_capped = true;
      return (std::max)(sensor_min_ns, frame_period_ns);
    }
  }
  return sensor_max_ns;
}

inline QString format_shutter_ms(qint64 ns) {
  return QString::number(static_cast<double>(ns) / 1'000'000.0, 'f', 1) + QStringLiteral(" ms");
}

// Keep automatic settings (explicit JSON null) distinct from missing fields.
// Store only controls, never the rest of the phone's status or its capabilities.
inline QJsonObject snapshot(const QJsonObject &status) {
  const auto state = status.value("cameraControls").toObject();
  QJsonObject result{{"lens", status.value("currentLens")}, {"zoom", status.value("zoom")}};
  for (const auto key : {"exposureCompensation", "exposureStep", "exposureTimeNs",
                         "sensitivityIso", "whiteBalanceMode", "awbLocked", "aeLocked",
                         "focusLocked", "focusDiopters"})
    result.insert(key, state.value(key));
  return result;
}

inline bool valid(const QJsonObject &p) {
  const auto time = p.value("exposureTimeNs");
  const auto iso = p.value("sensitivityIso");
  const auto focus = p.value("focusDiopters");
  const auto compensation = p.value("exposureCompensation");
  return !p.value("lens").toString().isEmpty() && p.value("zoom").toDouble() > 0 &&
         compensation == QJsonValue(compensation.toInt()) && p.value("exposureStep").toDouble(-1) >= 0 &&
         p.value("whiteBalanceMode").toInt(-1) >= 0 && p.value("awbLocked").isBool() &&
         p.value("aeLocked").isBool() && p.value("focusLocked").isBool() &&
         (focus.isNull() || focus.toDouble(-1) >= 0) &&
         ((time.isNull() && iso.isNull()) || (time.toInteger() > 0 && iso.toInt() > 0));
}

struct Library {
  QMap<QString, QJsonObject> presets;
  QMap<QString, QMap<QString, QString>> scenes;  // scene name -> source UUID -> preset
  QMap<QString, QString> scene_uuids;            // scene UUID -> last known scene name

  QString lookup(const QString &scene, const QString &uuid) const {
    return scenes.value(scene).value(uuid);
  }

  QStringList scenes_for_source(const QString &uuid) const {
    QStringList names;
    for (auto it = scenes.cbegin(); it != scenes.cend(); ++it)
      if (it.value().contains(uuid)) names.append(it.key());
    return names;
  }

  void track_scene(const QString &scene_uuid, const QString &scene_name) {
    if (!scene_uuid.isEmpty() && !scene_name.isEmpty())
      scene_uuids.insert(scene_uuid, scene_name);
  }

  void remove(const QString &name) {
    presets.remove(name);
    for (auto scene = scenes.begin(); scene != scenes.end();) {
      auto &links = scene.value();
      for (auto link = links.begin(); link != links.end();) {
        if (link.value() == name) link = links.erase(link);
        else ++link;
      }
      if (links.isEmpty()) {
        const QString empty_name = scene.key();
        scene = scenes.erase(scene);
        for (auto u = scene_uuids.begin(); u != scene_uuids.end();) {
          if (u.value() == empty_name) u = scene_uuids.erase(u);
          else ++u;
        }
      } else {
        ++scene;
      }
    }
  }

  QByteArray serialize() const {
    QJsonObject values, bindings;
    for (auto it = presets.begin(); it != presets.end(); ++it)
      values.insert(it.key(), it.value());
    for (auto it = scenes.begin(); it != scenes.end(); ++it) {
      QJsonObject links;
      for (auto link = it->begin(); link != it->end(); ++link)
        links.insert(link.key(), link.value());
      bindings.insert(it.key(), links);
    }
    QJsonObject root{{"version", 1}, {"presets", values}, {"scenes", bindings}};
    if (!scene_uuids.isEmpty()) {
      QJsonObject uuids;
      for (auto it = scene_uuids.begin(); it != scene_uuids.end(); ++it)
        if (scenes.contains(it.value())) uuids.insert(it.key(), it.value());
      if (!uuids.isEmpty()) root.insert("sceneUuids", uuids);
    }
    return QJsonDocument(root).toJson();
  }

  bool load(const QByteArray &bytes) {
    const auto root = QJsonDocument::fromJson(bytes).object();
    if (root.value("version") != 1 || !root.value("presets").isObject() ||
        !root.value("scenes").isObject()) return false;
    Library parsed;
    const auto values = root.value("presets").toObject();
    for (auto it = values.begin(); it != values.end(); ++it) {
      if (it.key().trimmed().isEmpty() || !valid(it.value().toObject())) return false;
      parsed.presets.insert(it.key(), it.value().toObject());
    }
    const auto bindings = root.value("scenes").toObject();
    for (auto it = bindings.begin(); it != bindings.end(); ++it) {
      if (it.key().isEmpty() || !it.value().isObject()) return false;
      const auto links = it.value().toObject();
      for (auto link = links.begin(); link != links.end(); ++link) {
        if (link.key().isEmpty() || !parsed.presets.contains(link.value().toString())) return false;
        parsed.scenes[it.key()][link.key()] = link.value().toString();
      }
    }
    if (root.contains("sceneUuids")) {
      if (!root.value("sceneUuids").isObject()) return false;
      const auto uuids = root.value("sceneUuids").toObject();
      for (auto it = uuids.begin(); it != uuids.end(); ++it) {
        const QString name = it.value().toString();
        if (!it.key().isEmpty() && parsed.scenes.contains(name))
          parsed.scene_uuids.insert(it.key(), name);
      }
    }
    *this = std::move(parsed);
    return true;
  }
};

enum class Scope { Full, Match };

struct CommandDetails {
  QStringList planned;
  QStringList clamped;
  QStringList skipped;
  bool reference_auto_exposure = false;
  bool reference_auto_wb = false;
  bool has_manual_exposure = false;
  bool has_manual_control = false;
};

inline QList<QJsonObject> commands(const QJsonObject &p, const QJsonObject &caps, Scope scope,
                                   int target_fps = 0, CommandDetails *details = nullptr) {
  QList<QJsonObject> result;
  if (details) *details = {};
  if (!valid(p)) return result;

  const auto wb_modes = caps.value("whiteBalanceModes").toArray();
  const int low = caps.value("exposureMin").toInt(), high = caps.value("exposureMax").toInt();
  const bool has_ev = low < high && caps.value("exposureMin").isDouble() && caps.value("exposureMax").isDouble();
  const auto minNs = caps.value("exposureTimeMinNs").toInteger();
  const auto maxNs = caps.value("exposureTimeMaxNs").toInteger();
  const int minIso = caps.value("isoMin").toInt(), maxIso = caps.value("isoMax").toInt();
  const bool has_manual_exposure = minNs > 0 && maxNs >= minNs && minIso > 0 && maxIso >= minIso;
  bool has_manual_wb = false;
  for (const auto &entry : wb_modes)
    if (entry.isDouble() && entry.toInt(-1) >= 2) has_manual_wb = true;
  const bool has_locks = caps.value("awbLock").toBool() || caps.value("aeLock").toBool();
  const bool has_manual_control = has_manual_exposure || has_ev || has_manual_wb || has_locks;

  const int mode_int = p.value("whiteBalanceMode").toInt(-1);
  const bool automatic = p.value("exposureTimeNs").isNull();
  if (details) {
    details->reference_auto_exposure = automatic;
    details->reference_auto_wb = (mode_int == 1);
    details->has_manual_exposure = has_manual_exposure;
    details->has_manual_control = has_manual_control;
  }

  // In Match scope, skip cameras that expose no manual WB, exposure, EV, or lock controls.
  if (scope != Scope::Full && !has_manual_control) {
    if (details) details->skipped.append(QStringLiteral("no manual WB/exposure controls"));
    return result;
  }

  bool wb_clamped = false;
  if (const auto chosen_wb = nearest_white_balance_mode(mode_int, wb_modes, &wb_clamped)) {
    result.append(QJsonObject{{"command", "whiteBalance"}, {"mode", *chosen_wb}});
    if (details) {
      details->planned.append(QStringLiteral("WB"));
      if (wb_clamped)
        details->clamped.append(QStringLiteral("WB %1\u2192%2")
                                    .arg(white_balance_mode_name(mode_int),
                                         white_balance_mode_name(*chosen_wb)));
    }
  } else if (details && mode_int >= 0) {
    details->skipped.append(QStringLiteral("WB %1 unsupported").arg(white_balance_mode_name(mode_int)));
  }

  if (caps.value("awbLock").toBool()) {
    result.append(QJsonObject{{"command", "awbLock"}, {"enabled", p.value("awbLocked")}});
    if (details) details->planned.append(QStringLiteral("AWB lock"));
  } else if (details && p.value("awbLocked").toBool()) {
    details->skipped.append(QStringLiteral("AWB lock unsupported"));
  }

  const double from = p.value("exposureStep").toDouble(), to = caps.value("exposureStep").toDouble();
  if (has_ev) {
    double steps = p.value("exposureCompensation").toInt();
    if (from > 0 && to > 0) steps = std::round(steps * from / to);
    const double clamped_ev = std::clamp(steps, double(low), double(high));
    result.append(QJsonObject{{"command", "exposure"}, {"value", clamped_ev}});
    if (details) {
      details->planned.append(QStringLiteral("EV"));
      if (clamped_ev != steps)
        details->clamped.append(QStringLiteral("EV %1\u2192%2").arg(steps, 0, 'f', 0).arg(clamped_ev, 0, 'f', 0));
    }
  } else if (details && p.value("exposureCompensation").toInt() != 0) {
    details->skipped.append(QStringLiteral("EV unsupported"));
  }

  if (has_manual_exposure) {
    QJsonValue time, iso;
    if (!automatic) {
      bool fps_capped = false;
      const qint64 effective_max = (scope != Scope::Full)
                                       ? max_exposure_time_for_fps(minNs, maxNs, target_fps, &fps_capped)
                                       : maxNs;
      const qint64 req_time = p.value("exposureTimeNs").toInteger();
      const int req_iso = p.value("sensitivityIso").toInt();
      const qint64 clamped_time = std::clamp(req_time, minNs, effective_max);
      const int clamped_iso = std::clamp(req_iso, minIso, maxIso);
      time = clamped_time;
      iso = clamped_iso;
      if (details) {
        details->planned.append(QStringLiteral("ISO/shutter"));
        if (clamped_time != req_time) {
          QString note = QStringLiteral("shutter %1\u2192%2")
                             .arg(format_shutter_ms(req_time), format_shutter_ms(clamped_time));
          if (fps_capped && clamped_time == effective_max)
            note += QStringLiteral(" (%1 fps)").arg(target_fps);
          details->clamped.append(note);
        }
        if (clamped_iso != req_iso)
          details->clamped.append(QStringLiteral("ISO %1\u2192%2").arg(req_iso).arg(clamped_iso));
      }
    } else if (details) {
      details->planned.append(QStringLiteral("auto exposure"));
    }
    result.append(QJsonObject{{"command", "manualExposure"}, {"exposureTimeNs", time},
                              {"sensitivityIso", iso}});
  } else if (details && !automatic) {
    details->skipped.append(QStringLiteral("manual ISO/shutter unsupported"));
  }

  // Android clears each lock when changing its corresponding manual setting.
  if (caps.value("aeLock").toBool()) {
    result.append(QJsonObject{{"command", "aeLock"}, {"enabled", automatic && p.value("aeLocked").toBool()}});
    if (details && automatic) details->planned.append(QStringLiteral("AE lock"));
  } else if (details && automatic && p.value("aeLocked").toBool()) {
    details->skipped.append(QStringLiteral("AE lock unsupported"));
  }
  if (scope == Scope::Match) return result;

  const auto focus = p.value("focusDiopters");
  const double limit = caps.value("focusMaxDiopters").toDouble();
  if (limit > 0)
    result.append(QJsonObject{{"command", "manualFocus"},
                              {"diopters", focus.isNull() ? focus : QJsonValue((std::min)(focus.toDouble(), limit))}});
  if (caps.value("focusLock").toBool() && focus.isNull())
    result.append(QJsonObject{{"command", "focusLock"}, {"enabled", p.value("focusLocked")}});
  return result;
}

enum class ApplyResult { Complete, Partial, Failed, Cancelled };
enum class CameraOutcome { Applied, Clamped, Partial, Skipped, Failed, Cancelled };

struct ApplyReport {
  ApplyResult status = ApplyResult::Failed;
  CameraOutcome outcome = CameraOutcome::Failed;
  QStringList applied;
  QStringList clamped;
  QStringList skipped;
  QStringList failed;
  QString reason;
};

template <typename Target, typename Wait>
ApplyReport apply_detailed(const Target &target, const QJsonObject &preset, Scope scope,
                           const Generation::Ticket &ticket, Wait wait, int target_fps = 0) {
  ApplyReport report;
  if (!ticket.current()) {
    report.status = ApplyResult::Cancelled;
    report.outcome = CameraOutcome::Cancelled;
    return report;
  }
  auto current = target.status();
  if (current.isEmpty()) {
    report.status = ApplyResult::Failed;
    report.outcome = CameraOutcome::Failed;
    report.reason = QStringLiteral("camera did not respond");
    return report;
  }
  bool applied = false, failed = false;
  if (scope == Scope::Full) {
    const auto lens = preset.value("lens");
    if (current.value("currentLens") != lens) {
      if (!ticket.current()) {
        report.status = ApplyResult::Cancelled;
        report.outcome = CameraOutcome::Cancelled;
        return report;
      }
      if (current.value("availableLenses").toArray().contains(lens) &&
          target.post("/lens", {{"lens", lens}})) {
        // Android may acknowledge before switching, or refuse on the UI thread.
        // Keep the last known ranges if a status poll fails.
        for (int attempt = 0; attempt < 5; ++attempt) {
          wait();
          if (!ticket.current()) {
            report.status = ApplyResult::Cancelled;
            report.outcome = CameraOutcome::Cancelled;
            return report;
          }
          auto refreshed = target.status();
          if (!refreshed.isEmpty()) current = refreshed;
          if (current.value("currentLens") == lens) break;
        }
      }
      applied = current.value("currentLens") == lens;
      failed = !applied;
      if (applied) report.applied.append(QStringLiteral("lens"));
      else report.failed.append(QStringLiteral("lens"));
    }
    const auto low = current.value("zoomMin").toDouble();
    const auto high = current.value("zoomMax").toDouble();
    if (low > 0 && high >= low) {
      if (!ticket.current()) {
        report.status = ApplyResult::Cancelled;
        report.outcome = CameraOutcome::Cancelled;
        return report;
      }
      if (target.post("/zoom", {{"value", std::clamp(preset.value("zoom").toDouble(), low, high)}})) {
        applied = true;
        report.applied.append(QStringLiteral("zoom"));
      } else {
        failed = true;
        report.failed.append(QStringLiteral("zoom"));
      }
    }
  }

  CommandDetails details;
  const auto plan = commands(preset, current.value("cameraControls").toObject(), scope, target_fps, &details);
  report.clamped = details.clamped;
  report.skipped = details.skipped;

  if (scope == Scope::Match && plan.isEmpty()) {
    report.status = ApplyResult::Failed;
    report.outcome = CameraOutcome::Skipped;
    report.reason = !details.has_manual_control
                        ? QStringLiteral("no manual WB/exposure controls")
                        : (!details.skipped.isEmpty() ? details.skipped.join(QStringLiteral(", "))
                                                      : QStringLiteral("no matching controls available"));
    return report;
  }

  for (const auto &command : plan) {
    if (!ticket.current()) {
      report.status = ApplyResult::Cancelled;
      report.outcome = CameraOutcome::Cancelled;
      return report;
    }
    const QString cmd_name = command.value("command").toString();
    if (target.post("/camera", command)) {
      applied = true;
      if (!cmd_name.isEmpty()) report.applied.append(cmd_name);
    } else {
      failed = true;
      if (!cmd_name.isEmpty()) report.failed.append(cmd_name);
    }
  }
  if (!applied) {
    report.status = ApplyResult::Failed;
    report.outcome = CameraOutcome::Failed;
    report.reason = QStringLiteral("camera rejected settings");
    return report;
  }
  report.status = failed ? ApplyResult::Partial : ApplyResult::Complete;
  if (failed || !report.skipped.isEmpty())
    report.outcome = CameraOutcome::Partial;
  else if (!report.clamped.isEmpty())
    report.outcome = CameraOutcome::Clamped;
  else
    report.outcome = CameraOutcome::Applied;
  return report;
}

template <typename Target, typename Wait>
ApplyResult apply(const Target &target, const QJsonObject &preset, Scope scope,
                  const Generation::Ticket &ticket, Wait wait, int target_fps = 0) {
  return apply_detailed(target, preset, scope, ticket, wait, target_fps).status;
}

}  // namespace camera_presets
