// Runs the real "All cameras" widget against stand-in cameras.
#include "camera-overview.hpp"
#include "openstream-control-api.hpp"
#include "contract_helpers.hpp"

#include <QApplication>
#include <QComboBox>
#include <QLabel>
#include <QPushButton>
#include <QSettings>
#include <QSpinBox>
#include <QTemporaryDir>
#include <string>
#include <vector>

struct obs_source {
  std::string name;
  OpenStreamConnectionStatus status;
  CameraLink link;
  CameraSafety safety;
  int limit = -1;
  int status_requests = 0;
  int identify_requests = 0;
};

namespace {
std::vector<obs_source_t *> cameras;

QString text_of(const CameraOverview &view, const char *name) {
  for (auto *label : view.findChildren<QLabel *>())
    if (label->text().contains(name)) return label->text();
  return {};
}
}  // namespace

extern "C" {
const char *obs_source_get_name(const obs_source_t *source) { return source->name.c_str(); }
const char *obs_source_get_uuid(const obs_source_t *source) { return source->name.c_str(); }
void obs_enum_sources(bool (*visit)(void *, obs_source_t *), void *param) {
  for (auto *camera : cameras)
    if (!visit(param, camera)) return;
}
}
bool openstream_is_camera_source(obs_source_t *) { return true; }
OpenStreamConnectionStatus openstream_camera_connection_status(obs_source_t *source) { return source->status; }
CameraLink openstream_camera_link(obs_source_t *source) { return source->link; }
CameraSafety openstream_camera_safety(obs_source_t *source) { return source->safety; }
void openstream_set_bitrate_limit(obs_source_t *source, int kbps) { source->limit = kbps; }
bool openstream_request_camera_status(obs_source_t *source) { return ++source->status_requests > 0; }
bool openstream_post_camera_command(obs_source_t *source, const char *path, const char *) {
  if (source && path && std::string(path) == "/identify") ++source->identify_requests;
  return source != nullptr;
}
bool openstream_start_camera_source(obs_source_t *source) { return source->status.enabled = true; }
bool openstream_stop_camera_source(obs_source_t *source) {
  source->status = {};
  return true;
}

int main(int argc, char **argv) {
  QTemporaryDir config;  // Keep the user's real settings out of the test.
  QSettings::setPath(QSettings::NativeFormat, QSettings::UserScope, config.path());
  QApplication app(argc, argv);

  const auto live = [](const char *name, const char *phone, const char *transport) {
    obs_source camera{name};
    camera.status.enabled = camera.status.receiving = true;
    camera.status.phone = phone;
    camera.status.phone_transport = transport;
    return camera;
  };
  auto wide = live("Wide", "Pixel <8>", "usb");
  auto side = live("Side", "Galaxy", "wifi");
  auto roam = live("Roaming", "Moto", "hotspot");
  obs_source idle{"Idle"};
  side.link = {4.2, 7.94, 0.4};
  side.safety.percent = 82;
  side.safety.temperature = 36.5;
  roam.safety.tier = "hot";
  cameras = {&wide, &side, &roam, &idle};

  CameraOverview view(nullptr);
  view.resize(320, 480);
  auto *connect_all = view.findChild<QPushButton *>("openstreamConnectAll");
  auto *disconnect_all = view.findChild<QPushButton *>("openstreamDisconnectAll");
  auto *budget = view.findChild<QSpinBox *>("openstreamWifiBudget");
  auto *match_ref = view.findChild<QComboBox *>("openstreamMatchReference");
  auto *match_identify = view.findChild<QPushButton *>("openstreamMatchIdentify");
  auto *match_all = view.findChild<QPushButton *>("openstreamMatchAll");
  auto *match_notice = view.findChild<QLabel *>("openstreamMatchNotice");
  auto *match_summary = view.findChild<QLabel *>("openstreamMatchSummary");
  check(match_ref && match_identify && match_all && match_notice && match_summary);
  check(match_notice->text().contains("does not calibrate colour"));

  QString matched_ref;
  view.setMatchHandler([&](const QString &uuid) { matched_ref = uuid; });

  view.refresh(cameras, true);
  check(match_ref->count() == 3);
  check(match_identify->isEnabled() && match_all->isEnabled());
  match_ref->setCurrentIndex(1);  // Side
  match_identify->click();
  check(side.identify_requests == 1 && wide.identify_requests == 0);
  match_all->click();
  check(matched_ref == "Side");
  view.showMatchSummary("Matched WB & exposure from Side\nWide: Applied");
  check(match_summary->isVisible() && match_summary->text().contains("Wide: Applied"));
  view.showMatchSummary({});
  check(!match_summary->isVisible());
  check(side.limit == 0 && roam.limit == 0 && wide.limit == 0);
  check(side.status_requests == 1 && idle.status_requests == 0);
  check(text_of(view, "Side").contains("7.9 Mbps") && text_of(view, "Side").contains("Loss 0.4%"));
  check(text_of(view, "Side").contains("Battery 82%") && text_of(view, "Side").contains("Wi-Fi"));
  check(text_of(view, "Wide").contains("USB") && text_of(view, "Wide").contains("Pixel &lt;8&gt;"));
  check(text_of(view, "Roaming").contains("Hotspot") && text_of(view, "Roaming").contains("Too hot"));
  check(text_of(view, "Idle").contains("Not connected"));

  budget->setValue(20);
  view.refresh(cameras, true);
  check(side.limit == 9000 && roam.limit == 9000);
  check(wide.limit == 0 && idle.limit == 0);
  if (argc > 1) view.grab().save(argv[1]);

  // A camera leaving Wi-Fi gives its share back.
  roam.status.phone_transport = "usb";
  view.refresh(cameras, false);
  check(side.limit == 18000 && roam.limit == 0);
  check(text_of(view, "Roaming").contains("Hotspot"));
  view.refresh(cameras, true);
  check(text_of(view, "Roaming").contains("USB"));

  connect_all->click();
  check(idle.status.enabled);
  view.refresh(cameras, true);
  check(!connect_all->isEnabled() && disconnect_all->isEnabled());
  disconnect_all->click();
  view.refresh(cameras, true);
  for (auto *camera : cameras) check(!camera->status.enabled && camera->limit == 0);
  check(connect_all->isEnabled() && !disconnect_all->isEnabled());

  cameras.clear();
  view.refresh(cameras, true);
  check(text_of(view, "Side").isEmpty() && !connect_all->isEnabled());
}
