#include "obs-automation.hpp"
#include "openstream-control-api.hpp"
#include "vendor-request-gate.hpp"

#include <obs-frontend-api.h>
#include <obs-module.h>
#include <util/config-file.h>
#include <QCoreApplication>
#include <QJsonDocument>

namespace {
using namespace automation;

struct Hotkey {
  const char *name;
  const char *description;
  Action action;
  obs_hotkey_id id = OBS_INVALID_HOTKEY_ID;
};

Hotkey keys[] = {
    {"OpenStream.NextLens", "OpenStream: Next lens", Action::NextLens},
    {"OpenStream.Flip", "OpenStream: Switch front/back", Action::Flip},
    {"OpenStream.ZoomIn", "OpenStream: Zoom in", Action::ZoomIn},
    {"OpenStream.ZoomOut", "OpenStream: Zoom out", Action::ZoomOut},
    {"OpenStream.ToggleTorch", "OpenStream: Toggle torch", Action::ToggleTorch},
    {"OpenStream.ToggleLock", "OpenStream: Toggle AF/AE lock", Action::ToggleLock},
    {"OpenStream.Identify", "OpenStream: Identify phone", Action::Identify},
    {"OpenStream.ToggleIso", "OpenStream: Toggle ISO recording", Action::ToggleIso},
};

VendorRequestGate gate;

bool queueDockAction(Action action) {
  return gate.isOpen() && QMetaObject::invokeMethod(QCoreApplication::instance(), [action] {
    if (gate.isOpen()) openstream_dock_action(action);
  }, Qt::QueuedConnection);
}

void hotkey(void *data, obs_hotkey_id, obs_hotkey_t *, bool pressed) {
  if (pressed) queueDockAction(static_cast<Hotkey *>(data)->action);
}

// OBS Settings saves frontend bindings in the active profile's Hotkeys section.
void loadBindings() {
  config_t *profile = obs_frontend_get_profile_config();
  if (!profile) return;
  for (const auto &key : keys) {
    if (key.id == OBS_INVALID_HOTKEY_ID) continue;
    const char *json = config_get_string(profile, "Hotkeys", key.name);
    obs_data_t *data = json ? obs_data_create_from_json(json) : nullptr;
    obs_data_array_t *bindings = obs_data_get_array(data, "bindings");
    obs_hotkey_load(key.id, bindings);
    obs_data_array_release(bindings);
    obs_data_release(data);
  }
}

QJsonObject identity(obs_source_t *source) {
  return {{"sourceUuid", obs_source_get_uuid(source)}, {"name", obs_source_get_name(source)}};
}

QJsonObject snapshot(obs_source_t *source) {
  QJsonObject state = identity(source);
  QJsonArray lenses;
  const auto count = openstream_camera_lens_count(source);
  for (size_t i = 0; i < count; ++i)
    lenses.append(QString::fromUtf8(openstream_camera_lens_label(source, i)));
  state["lenses"] = lenses;
  state["lens"] = openstream_camera_current_lens(source);
  double zoom = 0, low = 0, high = 0;
  openstream_camera_zoom_state(source, &zoom, &low, &high);
  state["zoom"] = zoom;
  state["zoomMin"] = low;
  state["zoomMax"] = high;
  bool available = false, torch = false;
  openstream_camera_torch_state(source, &available, &torch);
  state["torchAvailable"] = available;
  state["torch"] = torch;
  const auto pro = QJsonDocument::fromJson(openstream_camera_pro_state(source)).object();
  for (const auto *key : {"focusLock", "aeLock", "focusLocked", "aeLocked"})
    state[key] = pro.value(key).toBool();
  return state;
}

QJsonObject runCamera(obs_source_t *source, Action action, const QJsonObject &args) {
  if (!openstream_is_camera_source(source) || obs_source_removed(source))
    return error("Unknown OpenStream source");
  auto state = snapshot(source);
  if (action == Action::Status) {
    // obs_data arrays can only contain objects.
    QJsonArray labels;
    for (const auto &label : state.value("lenses").toArray())
      labels.append(QJsonObject{{"label", label}});
    state["lenses"] = labels;
    state["receiving"] = openstream_camera_connection_status(source).receiving;
    state["recording"] = openstream_iso_recording_status(source).recording;
    state["ok"] = true;
    openstream_request_camera_status(source);
    return state;
  }
  auto result = control(action, args, state, [source](const char *path, const QJsonObject &body) {
    const auto json = QJsonDocument(body).toJson(QJsonDocument::Compact);
    return openstream_post_camera_command(source, path, json.constData());
  });
  openstream_request_camera_status(source);
  return result;
}

struct Backend {
  QJsonObject global(Action action) {
    if (action != Action::List)
      return queueDockAction(action) ? QJsonObject{{"ok", true}} : error("Dock unavailable");
    QJsonArray cameras;
    obs_enum_sources([](void *data, obs_source_t *source) {
      if (openstream_is_camera_source(source) && !obs_source_removed(source))
        static_cast<QJsonArray *>(data)->append(identity(source));
      return true;
    }, &cameras);
    return {{"ok", true}, {"cameras", cameras}};
  }

  QJsonObject camera(const QString &uuid, Action action, const QJsonObject &args) {
    obs_source_t *source = obs_get_source_by_uuid(uuid.toUtf8().constData());
    auto result = runCamera(source, action, args);
    obs_source_release(source);
    return result;
  }
};

void vendorRequest(obs_data_t *input, obs_data_t *output, void *data) {
  VendorRequestGate::RequestGuard guard(gate);
  if (!guard) {
    obs_data_set_bool(output, "ok", false);
    obs_data_set_string(output, "error", "OpenStream is shutting down");
    return;
  }
  const auto action = static_cast<const Request *>(data)->action;
  const auto args = QJsonDocument::fromJson(input ? obs_data_get_json(input) : "{}");
  Backend backend;
  const auto result = args.isObject() ? dispatch(action, args.object(), backend)
                                      : error("Expected request object");
  const auto json = QJsonDocument(result).toJson(QJsonDocument::Compact);
  obs_data_t *response = obs_data_create_from_json(json.constData());
  obs_data_apply(output, response);
  obs_data_release(response);
}

// obs-websocket 5.x lib/obs-websocket-api.h ABI. The proc handler copies
// this pair at registration. No WebSocket SDK or import library is required.
struct Callback {
  void (*callback)(obs_data_t *, obs_data_t *, void *);
  void *priv_data;
};
proc_handler_t *handler = nullptr;
void *vendor = nullptr;

void vendorRequests(bool add) {
  if (!vendor) return;
  for (const auto &request : requests) {
    Callback callback{vendorRequest, const_cast<Request *>(&request)};
    calldata_t cd{};
    calldata_set_ptr(&cd, "vendor", vendor);
    calldata_set_string(&cd, "type", request.name);
    if (add) calldata_set_ptr(&cd, "callback", &callback);
    const char *proc = add ? "vendor_request_register" : "vendor_request_unregister";
    if (!proc_handler_call(handler, proc, &cd) || !calldata_bool(&cd, "success"))
      blog(LOG_WARNING, "[OpenStream] %s failed for %s", proc, request.name);
    calldata_free(&cd);
  }
}

void frontendEvent(enum obs_frontend_event event, void *) {
  if (event == OBS_FRONTEND_EVENT_PROFILE_CHANGED) loadBindings();
  if (event == OBS_FRONTEND_EVENT_EXIT) openstream_unregister_automation();
}
}  // namespace

void openstream_camera_action(obs_source_t *source, automation::Action action) {
  runCamera(source, action, {});
}

void openstream_register_automation() {
  for (auto &key : keys)
    key.id = obs_hotkey_register_frontend(key.name, key.description, hotkey, &key);
  loadBindings();
  obs_frontend_add_event_callback(frontendEvent, nullptr);
  gate.open();
}

// Wait until all modules have loaded, regardless of plugin discovery order.
void obs_module_post_load(void) {
  if (!gate.isOpen()) return;
  calldata_t lookup{};
  if (proc_handler_call(obs_get_proc_handler(), "obs_websocket_api_get_ph", &lookup))
    handler = static_cast<proc_handler_t *>(calldata_ptr(&lookup, "ph"));
  calldata_free(&lookup);
  if (!handler) return;
  calldata_t cd{};
  calldata_set_string(&cd, "name", "openstream");
  if (proc_handler_call(handler, "vendor_register", &cd))
    vendor = calldata_ptr(&cd, "vendor");
  calldata_free(&cd);
  vendorRequests(true);
}

void openstream_unregister_automation() {
  // obs-websocket can invoke an already copied callback after unregistration.
  // Close admission first and never hold the gate mutex across OBS calls.
  if (!gate.beginShutdown()) return;
  obs_frontend_remove_event_callback(frontendEvent, nullptr);
  vendorRequests(false);
  gate.drain();
  vendor = nullptr;
  handler = nullptr;
  for (auto &key : keys) {
    if (key.id != OBS_INVALID_HOTKEY_ID) obs_hotkey_unregister(key.id);
    key.id = OBS_INVALID_HOTKEY_ID;
  }
  gate.finishShutdown();
}
