#pragma once

#include "preset-generation.hpp"
#include <QJsonArray>
#include <QJsonDocument>
#include <QJsonObject>
#include <QMap>
#include <algorithm>
#include <cmath>
#include <utility>

namespace camera_presets {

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

  QString lookup(const QString &scene, const QString &uuid) const {
    return scenes.value(scene).value(uuid);
  }

  void remove(const QString &name) {
    presets.remove(name);
    for (auto scene = scenes.begin(); scene != scenes.end();) {
      auto &links = scene.value();
      for (auto link = links.begin(); link != links.end();) {
        if (link.value() == name) link = links.erase(link);
        else ++link;
      }
      if (links.isEmpty()) scene = scenes.erase(scene);
      else ++scene;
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
    return QJsonDocument(QJsonObject{{"version", 1}, {"presets", values}, {"scenes", bindings}}).toJson();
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
    *this = std::move(parsed);
    return true;
  }
};

enum class Scope { Full, Match };

inline QList<QJsonObject> commands(const QJsonObject &p, const QJsonObject &caps, Scope scope) {
  QList<QJsonObject> result;
  if (!valid(p)) return result;
  const auto mode = p.value("whiteBalanceMode");
  if (caps.value("whiteBalanceModes").toArray().contains(mode))
    result.append(QJsonObject{{"command", "whiteBalance"}, {"mode", mode}});
  if (caps.value("awbLock").toBool())
    result.append(QJsonObject{{"command", "awbLock"}, {"enabled", p.value("awbLocked")}});

  const int low = caps.value("exposureMin").toInt(), high = caps.value("exposureMax").toInt();
  const double from = p.value("exposureStep").toDouble(), to = caps.value("exposureStep").toDouble();
  if (low < high && caps.value("exposureMin").isDouble() && caps.value("exposureMax").isDouble()) {
    double steps = p.value("exposureCompensation").toInt();
    if (from > 0 && to > 0) steps = std::round(steps * from / to);
    result.append(QJsonObject{{"command", "exposure"},
                              {"value", std::clamp(steps, double(low), double(high))}});
  }

  const auto minNs = caps.value("exposureTimeMinNs").toInteger();
  const auto maxNs = caps.value("exposureTimeMaxNs").toInteger();
  const int minIso = caps.value("isoMin").toInt(), maxIso = caps.value("isoMax").toInt();
  const bool automatic = p.value("exposureTimeNs").isNull();
  if (minNs > 0 && maxNs >= minNs && minIso > 0 && maxIso >= minIso) {
    QJsonValue time, iso;
    if (!automatic) {
      time = std::clamp(p.value("exposureTimeNs").toInteger(), minNs, maxNs);
      iso = std::clamp(p.value("sensitivityIso").toInt(), minIso, maxIso);
    }
    result.append(QJsonObject{{"command", "manualExposure"}, {"exposureTimeNs", time},
                              {"sensitivityIso", iso}});
  }
  // Android clears each lock when changing its corresponding manual setting.
  if (caps.value("aeLock").toBool())
    result.append(QJsonObject{{"command", "aeLock"}, {"enabled", automatic && p.value("aeLocked").toBool()}});
  if (scope == Scope::Match) return result;

  const auto focus = p.value("focusDiopters");
  const double limit = caps.value("focusMaxDiopters").toDouble();
  if (limit > 0)
    result.append(QJsonObject{{"command", "manualFocus"},
                              {"diopters", focus.isNull() ? focus : QJsonValue(std::min(focus.toDouble(), limit))}});
  if (caps.value("focusLock").toBool() && focus.isNull())
    result.append(QJsonObject{{"command", "focusLock"}, {"enabled", p.value("focusLocked")}});
  return result;
}

enum class ApplyResult { Complete, Partial, Failed, Cancelled };

template <typename Target, typename Wait>
ApplyResult apply(const Target &target, const QJsonObject &preset, Scope scope,
                  const Generation::Ticket &ticket, Wait wait) {
  if (!ticket.current()) return ApplyResult::Cancelled;
  auto current = target.status();
  if (current.isEmpty()) return ApplyResult::Failed;
  bool applied = false, failed = false;
  if (scope == Scope::Full) {
    const auto lens = preset.value("lens");
    if (current.value("currentLens") != lens) {
      if (!ticket.current()) return ApplyResult::Cancelled;
      if (current.value("availableLenses").toArray().contains(lens) &&
          target.post("/lens", {{"lens", lens}})) {
        // Android may acknowledge before switching, or refuse on the UI thread.
        // Keep the last known ranges if a status poll fails.
        for (int attempt = 0; attempt < 5; ++attempt) {
          wait();
          if (!ticket.current()) return ApplyResult::Cancelled;
          auto refreshed = target.status();
          if (!refreshed.isEmpty()) current = refreshed;
          if (current.value("currentLens") == lens) break;
        }
      }
      applied = current.value("currentLens") == lens;
      failed = !applied;
    }
    const auto low = current.value("zoomMin").toDouble();
    const auto high = current.value("zoomMax").toDouble();
    if (low > 0 && high >= low) {
      if (!ticket.current()) return ApplyResult::Cancelled;
      if (target.post("/zoom", {{"value", std::clamp(preset.value("zoom").toDouble(), low, high)}}))
        applied = true;
      else
        failed = true;
    }
  }
  for (const auto &command : commands(preset, current.value("cameraControls").toObject(), scope)) {
    if (!ticket.current()) return ApplyResult::Cancelled;
    if (target.post("/camera", command))
      applied = true;
    else
      failed = true;
  }
  if (!applied) return ApplyResult::Failed;
  return failed ? ApplyResult::Partial : ApplyResult::Complete;
}

}  // namespace camera_presets
