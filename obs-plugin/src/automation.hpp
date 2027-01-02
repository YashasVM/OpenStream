#pragma once

#include "camera-presets.hpp"
#include <QJsonArray>
#include <QJsonObject>
#include <QUuid>
#include <algorithm>
#include <cmath>
#include <initializer_list>
#include <limits>
#include <optional>
#include <type_traits>

namespace automation {
enum class Action {
  List, Status, Lens, Zoom, Torch, Lock, Identify, StartIso, StopIso,
  ListPresets, ApplyPreset, SavePreset, DeletePreset, LinkScenePreset, UnlinkScenePreset,
  MatchCameras, SetExposure, SetWhiteBalance, SetOrientation, Connect, Disconnect,
  NextLens, Flip, ZoomIn, ZoomOut, ToggleTorch, ToggleLock, ToggleIso
};

struct Request {
  const char *name;
  Action action;
};
inline constexpr Request requests[] = {
    {"ListCameras", Action::List}, {"GetStatus", Action::Status},
    {"SetLens", Action::Lens}, {"SetZoom", Action::Zoom},
    {"SetTorch", Action::Torch}, {"SetFocusExposureLock", Action::Lock},
    {"IdentifyCamera", Action::Identify}, {"StartIsoRecording", Action::StartIso},
    {"StopIsoRecording", Action::StopIso},
    {"ListPresets", Action::ListPresets}, {"ApplyPreset", Action::ApplyPreset},
    {"SavePreset", Action::SavePreset}, {"DeletePreset", Action::DeletePreset},
    {"LinkScenePreset", Action::LinkScenePreset}, {"UnlinkScenePreset", Action::UnlinkScenePreset},
    {"MatchCameras", Action::MatchCameras},
    {"SetExposure", Action::SetExposure}, {"SetWhiteBalance", Action::SetWhiteBalance},
    {"SetOrientation", Action::SetOrientation},
    {"ConnectCamera", Action::Connect}, {"DisconnectCamera", Action::Disconnect},
};

inline QJsonObject error(const char *reason) {
  return {{"ok", false}, {"error", reason}};
}

namespace detail {
inline bool has_only_keys(const QJsonObject &obj, std::initializer_list<const char *> allowed) {
  for (auto it = obj.constBegin(); it != obj.constEnd(); ++it) {
    bool found = false;
    for (const char *key : allowed) {
      if (it.key() == QLatin1String(key)) {
        found = true;
        break;
      }
    }
    if (!found) return false;
  }
  return true;
}

inline bool valid_name(const QJsonValue &v, int max_len = 128) {
  if (!v.isString()) return false;
  const QString s = v.toString().trimmed();
  if (s.isEmpty() || s.size() > max_len) return false;
  for (QChar ch : s) {
    if (ch.unicode() < 0x20 || ch.unicode() == 0x7f) return false;
  }
  return true;
}

// OBS permits leading and trailing spaces in scene names; validate without trimming.
inline bool valid_scene_name(const QJsonValue &v, int max_len = 256) {
  if (!v.isString()) return false;
  const QString s = v.toString();
  if (s.isEmpty() || s.size() > max_len) return false;
  for (QChar ch : s) {
    if (ch.unicode() < 0x20 || ch.unicode() == 0x7f) return false;
  }
  return true;
}

inline std::optional<double> strict_double(const QJsonValue &v) {
  if (!v.isDouble()) return std::nullopt;
  const double d = v.toDouble();
  if (!std::isfinite(d)) return std::nullopt;
  return d;
}

inline std::optional<int> strict_int(const QJsonValue &v, int lo, int hi) {
  const auto d = strict_double(v);
  if (!d || std::trunc(*d) != *d || *d < double(lo) || *d > double(hi)) return std::nullopt;
  return static_cast<int>(*d);
}

inline std::optional<qint64> strict_int64(const QJsonValue &v, qint64 lo, qint64 hi) {
  const auto d = strict_double(v);
  if (!d || std::trunc(*d) != *d || *d < -9007199254740992.0 || *d > 9007199254740992.0)
    return std::nullopt;
  const qint64 n = v.toInteger();
  if (n < lo || n > hi) return std::nullopt;
  return n;
}

inline bool valid_orientation(const QString &value) {
  return value == "auto" || value == "0" || value == "90" || value == "180" || value == "270";
}

template <class Backend>
QJsonObject call_global(Backend &backend, Action action, const QJsonObject &args) {
  if constexpr (requires { backend.global(action, args); }) {
    return backend.global(action, args);
  } else {
    return backend.global(action);
  }
}
}  // namespace detail

template<class Backend>
QJsonObject dispatch(Action action, const QJsonObject &args, Backend &backend) {
  if (action == Action::List || action == Action::StartIso ||
      action == Action::StopIso || action == Action::ListPresets) {
    if (!args.isEmpty()) return error("Unexpected parameters");
    return detail::call_global(backend, action, args);
  }
  if (action == Action::DeletePreset) {
    if (!detail::has_only_keys(args, {"preset"})) return error("Unexpected parameters");
    if (!detail::valid_name(args.value("preset"))) return error("Expected preset name");
    return detail::call_global(backend, action, args);
  }

  const QJsonValue raw_uuid = args.value("sourceUuid");
  const QString uuid = raw_uuid.isString() ? raw_uuid.toString() : QString();
  if (uuid.size() != 36 || QUuid(uuid).isNull())
    return error("Expected sourceUuid");

  switch (action) {
    case Action::Status:
    case Action::Identify:
    case Action::Connect:
    case Action::Disconnect:
    case Action::MatchCameras:
      if (!detail::has_only_keys(args, {"sourceUuid"}))
        return error("Unexpected or missing parameters");
      return backend.camera(uuid, action, args);
    case Action::Lens:
      if (args.size() != 2 || !detail::has_only_keys(args, {"sourceUuid", "lens"}))
        return error("Unexpected or missing parameters");
      if (!args.value("lens").isString()) return error("Unknown lens");
      return backend.camera(uuid, action, args);
    case Action::Zoom:
      if (args.size() != 2 || !detail::has_only_keys(args, {"sourceUuid", "zoom"}))
        return error("Unexpected or missing parameters");
      if (!detail::strict_double(args.value("zoom"))) return error("Invalid zoom");
      return backend.camera(uuid, action, args);
    case Action::Torch:
    case Action::Lock:
      if (args.size() != 2 || !detail::has_only_keys(args, {"sourceUuid", "enabled"}))
        return error("Unexpected or missing parameters");
      if (!args.value("enabled").isBool()) return error("Expected enabled");
      return backend.camera(uuid, action, args);
    case Action::ApplyPreset:
    case Action::SavePreset:
      if (args.size() != 2 || !detail::has_only_keys(args, {"sourceUuid", "preset"}))
        return error("Unexpected or missing parameters");
      if (!detail::valid_name(args.value("preset"))) return error("Expected preset name");
      return backend.camera(uuid, action, args);
    case Action::LinkScenePreset:
      if (args.size() != 3 || !detail::has_only_keys(args, {"scene", "sourceUuid", "preset"}))
        return error("Unexpected or missing parameters");
      if (!detail::valid_scene_name(args.value("scene"))) return error("Expected scene name");
      if (!detail::valid_name(args.value("preset"))) return error("Expected preset name");
      return backend.camera(uuid, action, args);
    case Action::UnlinkScenePreset:
      if (args.size() != 2 || !detail::has_only_keys(args, {"scene", "sourceUuid"}))
        return error("Unexpected or missing parameters");
      if (!detail::valid_scene_name(args.value("scene"))) return error("Expected scene name");
      return backend.camera(uuid, action, args);
    case Action::SetExposure:
      if (!detail::has_only_keys(args, {"sourceUuid", "mode", "exposureCompensation",
                                        "exposureTimeNs", "sensitivityIso", "aeLocked"}))
        return error("Unexpected parameters");
      if (args.size() < 2) return error("Missing exposure parameters");
      return backend.camera(uuid, action, args);
    case Action::SetWhiteBalance:
      if (!detail::has_only_keys(args, {"sourceUuid", "mode", "awbLocked"}))
        return error("Unexpected parameters");
      if (args.size() < 2) return error("Missing white balance parameters");
      return backend.camera(uuid, action, args);
    case Action::SetOrientation:
      if (!detail::has_only_keys(args, {"sourceUuid", "orientationLock", "mirror"}))
        return error("Unexpected parameters");
      if (args.size() < 2) return error("Missing orientation parameters");
      return backend.camera(uuid, action, args);
    default:
      return error("Unknown action");
  }
}

// Both input paths use the same capability checks and camera protocol.
template<class Post>
QJsonObject control(Action action, const QJsonObject &args, const QJsonObject &state, Post post) {
  const auto lenses = state.value("lenses").toArray();
  const auto current = state.value("lens").toString();
  const double low = state.value("zoomMin").toDouble();
  const double high = state.value("zoomMax").toDouble();
  bool accepted = false;
  switch (action) {
    case Action::NextLens:
    case Action::Flip:
    case Action::Lens: {
      QString lens = args.value("lens").toString();
      if (action == Action::NextLens && !lenses.isEmpty()) {
        lens = lenses.first().toString();
        for (qsizetype i = 0; i < lenses.size(); ++i)
          if (lenses.at(i) == current) lens = lenses.at((i + 1) % lenses.size()).toString();
      } else if (action == Action::Flip) {
        lens = current == "Front" ? QStringLiteral("1\u00d7") : QStringLiteral("Front");
      }
      if (lens.isEmpty() || !lenses.contains(lens)) return error("Unknown lens");
      accepted = post("/lens", QJsonObject{{"lens", lens}});
      break;
    }
    case Action::ZoomIn:
    case Action::ZoomOut:
    case Action::Zoom: {
      if (low <= 0 || high < low) return error("Zoom unavailable");
      double value = 0;
      if (action == Action::Zoom) {
        const auto parsed = detail::strict_double(args.value("zoom"));
        if (!parsed) return error("Invalid zoom");
        value = *parsed;
      } else {
        value = std::clamp(state.value("zoom").toDouble() +
                           (action == Action::ZoomIn ? 0.1 : -0.1), low, high);
      }
      if (!std::isfinite(value) || value < low || value > high) return error("Invalid zoom");
      accepted = post("/zoom", QJsonObject{{"value", value}});
      break;
    }
    case Action::ToggleTorch:
    case Action::Torch: {
      if (!state.value("torchAvailable").toBool()) return error("Torch unavailable");
      if (action == Action::Torch && !args.value("enabled").isBool()) return error("Expected enabled");
      const bool enabled = action == Action::Torch ? args.value("enabled").toBool()
                                                   : !state.value("torch").toBool();
      accepted = post("/torch", QJsonObject{{"enabled", enabled}});
      break;
    }
    case Action::ToggleLock:
    case Action::Lock: {
      if (!state.value("focusLock").toBool() || !state.value("aeLock").toBool())
        return error("AF/AE lock unavailable");
      if (action == Action::Lock && !args.value("enabled").isBool()) return error("Expected enabled");
      const bool enabled = action == Action::Lock ? args.value("enabled").toBool()
          : !(state.value("focusLocked").toBool() && state.value("aeLocked").toBool());
      accepted = post("/camera", QJsonObject{{"command", "focusLock"}, {"enabled", enabled}}) &&
                 post("/camera", QJsonObject{{"command", "aeLock"}, {"enabled", enabled}});
      break;
    }
    case Action::SetExposure: {
      const bool has_mode = args.contains("mode");
      QString mode;
      if (has_mode) {
        if (!args.value("mode").isString()) return error("Invalid exposure mode");
        mode = args.value("mode").toString();
        if (mode != "auto" && mode != "manual") return error("Invalid exposure mode");
      }
      const bool has_time = args.contains("exposureTimeNs");
      const bool has_iso = args.contains("sensitivityIso");
      if (has_time != has_iso)
        return error("Manual exposure requires both exposureTimeNs and sensitivityIso");
      if (has_mode && mode == "auto" && has_time)
        return error("Auto exposure cannot include exposureTimeNs or sensitivityIso");
      if (has_mode && mode == "manual" && !has_time)
        return error("Manual exposure requires both exposureTimeNs and sensitivityIso");

      const bool to_manual = has_time;
      const bool to_auto = (has_mode && mode == "auto");
      std::optional<qint64> time_ns;
      std::optional<int> iso;
      if (to_manual) {
        const qint64 min_ns = state.value("exposureTimeMinNs").toInteger();
        const qint64 max_ns = state.value("exposureTimeMaxNs").toInteger();
        const int min_iso = state.value("isoMin").toInt();
        const int max_iso = state.value("isoMax").toInt();
        if (min_ns <= 0 || max_ns < min_ns || min_iso <= 0 || max_iso < min_iso)
          return error("Manual exposure unavailable");
        const int fps = state.value("fps").toInt(0);
        const qint64 effective_max = camera_presets::max_exposure_time_for_fps(min_ns, max_ns, fps);
        time_ns = detail::strict_int64(args.value("exposureTimeNs"), min_ns, effective_max);
        if (!time_ns) return error("exposureTimeNs out of range");
        iso = detail::strict_int(args.value("sensitivityIso"), min_iso, max_iso);
        if (!iso) return error("sensitivityIso out of range");
      }

      std::optional<int> ev;
      if (args.contains("exposureCompensation")) {
        const int ev_min = state.value("exposureMin").toInt();
        const int ev_max = state.value("exposureMax").toInt();
        if (ev_min >= ev_max || !state.value("exposureMin").isDouble() ||
            !state.value("exposureMax").isDouble())
          return error("Exposure compensation unavailable");
        ev = detail::strict_int(args.value("exposureCompensation"), ev_min, ev_max);
        if (!ev) return error("exposureCompensation out of range");
      }

      std::optional<bool> ae_locked;
      if (args.contains("aeLocked")) {
        if (!args.value("aeLocked").isBool()) return error("Expected aeLocked boolean");
        if (!state.value("aeLock").toBool()) return error("AE lock unavailable");
        ae_locked = args.value("aeLocked").toBool();
        const bool will_be_manual = to_manual || (!to_auto && state.value("manualExposure").toBool());
        if (*ae_locked && will_be_manual)
          return error("AE lock cannot be enabled in manual exposure");
      }

      accepted = true;
      if (to_auto) {
        accepted = accepted && post("/camera", QJsonObject{{"command", "manualExposure"},
                                                           {"exposureTimeNs", QJsonValue::Null},
                                                           {"sensitivityIso", QJsonValue::Null}});
      } else if (to_manual) {
        accepted = accepted && post("/camera", QJsonObject{{"command", "manualExposure"},
                                                           {"exposureTimeNs", *time_ns},
                                                           {"sensitivityIso", *iso}});
      }
      if (ev) {
        accepted = accepted && post("/camera", QJsonObject{{"command", "exposure"}, {"value", *ev}});
      }
      if (ae_locked) {
        accepted = accepted && post("/camera", QJsonObject{{"command", "aeLock"}, {"enabled", *ae_locked}});
      }
      break;
    }
    case Action::SetWhiteBalance: {
      std::optional<int> mode;
      if (args.contains("mode")) {
        mode = detail::strict_int(args.value("mode"), 0, 100);
        if (!mode) return error("Invalid white balance mode");
        const auto supported = state.value("whiteBalanceModes").toArray();
        if (!supported.contains(*mode)) return error("Unsupported white balance mode");
      }
      std::optional<bool> awb_locked;
      if (args.contains("awbLocked")) {
        if (!args.value("awbLocked").isBool()) return error("Expected awbLocked boolean");
        if (!state.value("awbLock").toBool()) return error("AWB lock unavailable");
        awb_locked = args.value("awbLocked").toBool();
      }
      accepted = true;
      // Android clears awbLocked when changing white balance mode, so send mode first.
      if (mode) {
        accepted = accepted && post("/camera", QJsonObject{{"command", "whiteBalance"}, {"mode", *mode}});
      }
      if (awb_locked) {
        accepted = accepted && post("/camera", QJsonObject{{"command", "awbLock"}, {"enabled", *awb_locked}});
      }
      break;
    }
    case Action::SetOrientation: {
      if (!state.value("frameTransformSupported").toBool())
        return error("Orientation controls unavailable");
      std::optional<QString> orientation;
      if (args.contains("orientationLock")) {
        if (!args.value("orientationLock").isString()) return error("Invalid orientationLock");
        const QString val = args.value("orientationLock").toString();
        if (!detail::valid_orientation(val)) return error("Invalid orientationLock");
        orientation = val;
      }
      std::optional<bool> mirror;
      if (args.contains("mirror")) {
        if (!args.value("mirror").isBool()) return error("Expected mirror boolean");
        mirror = args.value("mirror").toBool();
      }
      accepted = true;
      if (orientation) {
        accepted = accepted && post("/camera", QJsonObject{{"command", "orientationLock"},
                                                           {"orientationLock", *orientation}});
      }
      if (mirror) {
        accepted = accepted && post("/camera", QJsonObject{{"command", "mirror"}, {"mirror", *mirror}});
      }
      break;
    }
    case Action::Identify:
      accepted = post("/identify", QJsonObject{{"label", "OBS"}});
      break;
    default:
      return error("Unknown action");
  }
  return accepted ? QJsonObject{{"ok", true}} : error("Camera command not queued");
}
}  // namespace automation
