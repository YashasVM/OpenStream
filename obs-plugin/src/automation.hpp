#pragma once

#include <QJsonArray>
#include <QJsonObject>
#include <QUuid>
#include <algorithm>
#include <cmath>

namespace automation {
enum class Action {
  List, Status, Lens, Zoom, Torch, Lock, Identify, StartIso, StopIso,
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
};

inline QJsonObject error(const char *reason) {
  return {{"ok", false}, {"error", reason}};
}

template<class Backend>
QJsonObject dispatch(Action action, const QJsonObject &args, Backend &backend) {
  if (action == Action::List || action == Action::StartIso || action == Action::StopIso) {
    if (!args.isEmpty()) return error("Unexpected parameters");
    return backend.global(action);
  }
  const QString uuid = args.value("sourceUuid").toString();
  if (uuid.size() != 36 || QUuid(uuid).isNull())
    return error("Expected sourceUuid");
  if (args.size() != (action == Action::Status || action == Action::Identify ? 1 : 2))
    return error("Unexpected or missing parameters");
  return backend.camera(uuid, action, args);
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
      double value = args.value("zoom").toDouble();
      if (low <= 0 || high < low) return error("Zoom unavailable");
      if (action != Action::Zoom)
        value = std::clamp(state.value("zoom").toDouble() +
                           (action == Action::ZoomIn ? 0.1 : -0.1), low, high);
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
    case Action::Identify:
      accepted = post("/identify", QJsonObject{{"label", "OBS"}});
      break;
    default:
      return error("Unknown action");
  }
  return accepted ? QJsonObject{{"ok", true}} : error("Camera command not queued");
}
}  // namespace automation
