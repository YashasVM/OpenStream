// Tests steady-state dock repaint avoidance, in-place ISO rows, preview
// transitions, and source ref release on scene collection switch and exit.
#include "openstream-control-api.hpp"
#include "obs-automation.hpp"

#include <obs.h>
#include <obs-frontend-api.h>

#include <QApplication>
#include <QDockWidget>
#include <QEvent>
#include <QJsonDocument>
#include <QJsonObject>
#include <QLabel>
#include <QSettings>
#include <QTabWidget>
#include <QTemporaryDir>
#include <QTimer>
#include <QTimerEvent>

#include "contract_helpers.hpp"

#include <cstring>
#include <string>
#include <vector>

struct obs_source {
  std::string name;
  std::string uuid;
  int refs = 0;
  OpenStreamConnectionStatus status;
  OpenStreamSyncStatus alignment;
  CameraSafety safety;
  QJsonObject pro_state;
  OpenStreamIsoRecordStatus iso_status;
  Tally tally = Tally::Off;
  uint64_t preview_gen = 0;
  std::vector<uint8_t> preview_rgba = std::vector<uint8_t>(32 * 18 * 4, 128);
};

namespace {
std::vector<obs_source *> g_sources;
obs_source g_scene{"Main Scene", "scene-1"};
QDockWidget *g_dock_widget = nullptr;
QWidget *g_dock_inner = nullptr;
obs_frontend_event_cb g_frontend_cb = nullptr;
void *g_frontend_data = nullptr;
bool g_in_program = true;

struct {
  int req_status = 0;
  int style_changes = 0;
  int paints = 0;
  int child_added = 0;
  void reset() { *this = {}; }
} g_cnt;

struct EventSpy final : QObject {
  void watch(QObject *obj) {
    if (!obj) return;
    obj->removeEventFilter(this);
    obj->installEventFilter(this);
    for (QObject *child : obj->children()) watch(child);
  }
  bool eventFilter(QObject *obj, QEvent *ev) override {
    if (ev->type() == QEvent::StyleChange) ++g_cnt.style_changes;
    else if (ev->type() == QEvent::Paint) ++g_cnt.paints;
    else if (ev->type() == QEvent::ChildAdded) {
      ++g_cnt.child_added;
      if (auto *child = static_cast<QChildEvent *>(ev)->child()) watch(child);
    }
    return QObject::eventFilter(obj, ev);
  }
};

void fire(QTimer *t) {
  if (!t || !t->isActive()) return;
  QTimerEvent ev(t->timerId());
  QCoreApplication::sendEvent(t, &ev);
}

void settle(QApplication &app, QTimer *t) {
  fire(t);
  app.sendPostedEvents();
  app.processEvents();
  if (g_dock_widget && g_dock_widget->isVisible()) (void)g_dock_widget->grab();
  app.sendPostedEvents();
  app.processEvents();
}

QTimer *findTimer(QWidget *root, int ms) {
  for (QTimer *t : root->findChildren<QTimer *>())
    if (t->interval() == ms) return t;
  return nullptr;
}
}  // namespace

extern "C" {
void obs_enum_sources(bool (*cb)(void *, obs_source_t *), void *p) {
  for (obs_source *s : g_sources) if (!cb(p, s)) break;
}
obs_source_t *obs_source_get_ref(obs_source_t *s) { if (s) ++s->refs; return s; }
void obs_source_release(obs_source_t *s) { if (s && s != &g_scene) --s->refs; }
const char *obs_source_get_name(const obs_source_t *s) { return s ? s->name.c_str() : ""; }
void obs_source_set_name(obs_source_t *s, const char *n) { if (s && n) s->name = n; }
const char *obs_source_get_uuid(const obs_source_t *s) { return s ? s->uuid.c_str() : ""; }
const char *obs_source_get_unversioned_id(const obs_source_t *) { return "shin_phone_source"; }
uint32_t obs_source_get_output_flags(const obs_source_t *) { return OBS_SOURCE_ASYNC_VIDEO; }
obs_source_t *obs_get_source_by_uuid(const char *) { return nullptr; }
void obs_source_enum_active_tree(obs_source_t *, obs_source_enum_proc_t proc, void *p) {
  if (!g_in_program) return;
  for (obs_source *s : g_sources) proc(&g_scene, s, p);
}
obs_scene_t *obs_scene_from_source(const obs_source_t *) { return nullptr; }
void obs_scene_enum_items(obs_scene_t *, bool (*)(obs_scene_t *, obs_sceneitem_t *, void *), void *) {}
bool obs_sceneitem_visible(const obs_sceneitem_t *) { return true; }
obs_source_t *obs_sceneitem_get_source(const obs_sceneitem_t *) { return nullptr; }
bool obs_sceneitem_is_group(obs_sceneitem_t *) { return false; }
obs_scene_t *obs_sceneitem_group_get_scene(const obs_sceneitem_t *) { return nullptr; }
bool obs_get_video_info(struct obs_video_info *v) { std::memset(v, 0, sizeof(*v)); return false; }
obs_module_t *obs_current_module(void) { return nullptr; }
char *obs_module_get_config_path(obs_module_t *, const char *) { return nullptr; }
void bfree(void *p) { std::free(p); }
void blog(int, const char *, ...) {}

bool obs_frontend_add_dock_by_id(const char *id, const char *title, void *w) {
  g_dock_inner = static_cast<QWidget *>(w);
  g_dock_widget = new QDockWidget(QString::fromUtf8(title));
  g_dock_widget->setObjectName(QString::fromUtf8(id));
  g_dock_widget->setWidget(g_dock_inner);
  return true;
}
void obs_frontend_remove_dock(const char *) { delete g_dock_widget; g_dock_widget = nullptr; g_dock_inner = nullptr; }
void obs_frontend_add_event_callback(obs_frontend_event_cb cb, void *d) { g_frontend_cb = cb; g_frontend_data = d; }
void obs_frontend_remove_event_callback(obs_frontend_event_cb, void *) { g_frontend_cb = nullptr; g_frontend_data = nullptr; }
obs_source_t *obs_frontend_get_current_scene(void) { return &g_scene; }
obs_source_t *obs_frontend_get_current_preview_scene(void) { return nullptr; }
bool obs_frontend_preview_program_mode_active(void) { return false; }
void obs_frontend_get_scenes(struct obs_frontend_source_list *list) {
  if (list) list->sources = {};
}
char *obs_frontend_get_current_scene_collection(void) { return nullptr; }
char *obs_frontend_get_current_record_output_path(void) { return nullptr; }
void obs_frontend_open_source_properties(obs_source_t *) {}
}

void openstream_register_automation() {}
void openstream_unregister_automation() {}
void openstream_camera_action(obs_source_t *, automation::Action) {}
bool openstream_is_camera_source(obs_source_t *s) { return s && s != &g_scene; }
void openstream_set_tally(obs_source_t *s, Tally t) { if (s) s->tally = t; }
bool openstream_post_camera_command(obs_source_t *, const char *, const char *) { return true; }
bool openstream_request_camera_status(obs_source_t *) { ++g_cnt.req_status; return true; }
size_t openstream_camera_lens_count(obs_source_t *) { return 1; }
const char *openstream_camera_lens_label(obs_source_t *, size_t) { return "1x"; }
const char *openstream_camera_current_lens(obs_source_t *) { return "1x"; }
void openstream_camera_zoom_state(obs_source_t *, double *z, double *lo, double *hi) { *z = 1; *lo = 1; *hi = 5; }
void openstream_camera_torch_state(obs_source_t *, bool *a, bool *e) { *a = true; *e = false; }
bool openstream_start_camera_source(obs_source_t *s) { return s->status.enabled = true; }
bool openstream_stop_camera_source(obs_source_t *s) { s->status = {}; return true; }
size_t openstream_camera_phone_count(obs_source_t *) { return 0; }
const char *openstream_camera_phone_id(obs_source_t *, size_t) { return ""; }
const char *openstream_camera_phone_name(obs_source_t *, size_t) { return ""; }
bool openstream_select_camera_phone(obs_source_t *, const char *) { return true; }
bool openstream_set_camera_label(obs_source_t *, const char *) { return true; }
const char *openstream_camera_phones_json(obs_source_t *) { return "[]"; }
bool openstream_set_camera_transport(obs_source_t *, const char *) { return true; }
OpenStreamConnectionStatus openstream_camera_connection_status(obs_source_t *s) { return s ? s->status : OpenStreamConnectionStatus{}; }
OpenStreamSyncStatus openstream_camera_alignment(obs_source_t *s) { return s ? s->alignment : OpenStreamSyncStatus{}; }
void openstream_set_camera_alignment(obs_source_t *, bool, int) {}
QJsonObject openstream_camera_pro_state(obs_source_t *s) { return s ? s->pro_state : QJsonObject{}; }
CameraSafety openstream_camera_safety(obs_source_t *s) { return s ? s->safety : CameraSafety{}; }
CameraLink openstream_camera_link(obs_source_t *) { return {}; }
void openstream_set_bitrate_limit(obs_source_t *, int) {}
bool openstream_calibrate_external_mic_sync(obs_source_t *, const char *) { return false; }
const char *openstream_camera_sync_status(obs_source_t *) { return R"({"active":false,"measuredLatencyMs":90.0,"message":"Idle"})"; }
bool openstream_start_iso_recording(obs_source_t *, const OpenStreamIsoRecordConfig &) { return true; }
bool openstream_stop_iso_recording(obs_source_t *) { return true; }
OpenStreamIsoRecordStatus openstream_iso_recording_status(obs_source_t *s) { return s ? s->iso_status : OpenStreamIsoRecordStatus{}; }
int openstream_start_all_iso_recordings(const OpenStreamIsoRecordConfig &) { return 0; }
int openstream_stop_all_iso_recordings() { return 0; }
bool openstream_camera_preview_frame(obs_source_t *s, int *w, int *h,
                                     std::vector<uint8_t> *rgba, uint64_t *gen) {
  if (!s || !s->status.receiving || s->preview_gen == 0) return false;
  if (w) *w = 32;
  if (h) *h = 18;
  if (gen && *gen == s->preview_gen) return true;
  if (rgba) *rgba = s->preview_rgba;
  if (gen) *gen = s->preview_gen;
  return true;
}
QFuture<QJsonObject> openstream_capture_preset(obs_source_t *) { return {}; }
std::optional<QFuture<camera_presets::ApplyResult>> openstream_apply_preset(
    obs_source_t *, const QJsonObject &, camera_presets::Scope, camera_presets::Generation::Ticket) {
  return std::nullopt;
}
std::optional<QFuture<camera_presets::ApplyReport>> openstream_apply_preset_detailed(
    obs_source_t *, const QJsonObject &, camera_presets::Scope, camera_presets::Generation::Ticket) {
  return std::nullopt;
}

int main(int argc, char **argv) {
  QTemporaryDir cfg;
  QSettings::setPath(QSettings::NativeFormat, QSettings::UserScope, cfg.path());
  QSettings("OpenStream", "OpenStreamOBS").setValue("updates/enabled", false);

  QApplication app(argc, argv);
  obs_source cam{"Phone Cam 1", "cam-1"};
  cam.status = {true, true, false, "Live 1080p30", "Pixel 8", "auto", "wifi"};
  cam.alignment = {true, 0, 92.0, 0.0, true};
  cam.safety.tier = "nominal";
  cam.safety.temperature = 35.0;
  cam.pro_state = QJsonDocument::fromJson(
      R"({"whiteBalanceModes":[0,1,2],"whiteBalanceMode":1,"exposureMin":-6,"exposureMax":6})")
                      .object();
  g_sources = {&cam};

  openstream_register_dock();
  g_dock_widget->resize(340, 720);
  g_dock_widget->show();
  app.processEvents();

  auto *tabs = g_dock_inner->findChild<QTabWidget *>("openstreamDockTabs");
  auto *refresh = findTimer(g_dock_inner, 1500);
  auto *preview = findTimer(g_dock_inner, 200);
  check(tabs && refresh && preview);

  EventSpy spy;
  spy.watch(g_dock_widget);

  // 1. Steady-state live dock triggers no style reparses or redundant paints.
  settle(app, refresh);
  g_cnt.reset();
  for (int i = 0; i < 10; ++i) {
    fire(refresh);
    app.processEvents();
  }
  check(g_cnt.style_changes == 0);
  check(g_cnt.paints == 0);

  // 2. ISO recording updates rows in place without recreating widgets or restyling.
  cam.iso_status.recording = true;
  cam.iso_status.bytes_written = 1024 * 1024;
  tabs->setCurrentIndex(1);
  settle(app, refresh);
  g_cnt.reset();
  for (int i = 0; i < 5; ++i) {
    cam.iso_status.bytes_written += 1024 * 1024;
    cam.iso_status.duration_ms += 1500;
    fire(refresh);
    app.processEvents();
  }
  check(g_cnt.child_added == 0);
  check(g_cnt.style_changes == 0);

  // 3. Preview transitions placeholder -> picture -> placeholder cleanly,
  // and steady placeholder / unchanged-frame ticks cause 0 paints.
  auto *preview_label = g_dock_inner->findChild<QLabel *>("openstreamIsoPreview");
  check(preview_label != nullptr);
  cam.iso_status.recording = false;
  cam.status.receiving = false;
  settle(app, preview);
  check(preview_label->text().contains("Not connected"));
  g_cnt.reset();
  for (int i = 0; i < 5; ++i) {
    fire(preview);
    app.processEvents();
  }
  check(g_cnt.paints == 0);

  cam.status.receiving = true;
  cam.preview_gen = 1;
  settle(app, preview);
  check(!preview_label->pixmap().isNull() && preview_label->text().isEmpty());
  g_cnt.reset();
  for (int i = 0; i < 5; ++i) {
    fire(preview);
    app.processEvents();
  }
  check(g_cnt.paints == 0);

  cam.status.receiving = false;
  settle(app, preview);
  check(preview_label->pixmap().isNull() && preview_label->text().contains("Not connected"));

  // 4. Scene collection cleanup releases refs, collection change reloads promptly,
  // and exit releases refs and stops timers.
  cam.status.receiving = true;
  g_dock_widget->hide();
  app.processEvents();
  g_in_program = false;
  fire(refresh);
  check(cam.tally == Tally::Off);

  check(cam.refs == 1);
  g_frontend_cb(OBS_FRONTEND_EVENT_SCENE_COLLECTION_CLEANUP, g_frontend_data);
  check(cam.refs == 0);
  g_frontend_cb(OBS_FRONTEND_EVENT_SCENE_COLLECTION_CHANGED, g_frontend_data);
  app.processEvents();
  check(cam.refs == 1);
  g_frontend_cb(OBS_FRONTEND_EVENT_EXIT, g_frontend_data);
  check(cam.refs == 0);
  check(!refresh->isActive());
  check(!preview->isActive());
  check(g_frontend_cb == nullptr);

  openstream_unregister_dock();
  return 0;
}
