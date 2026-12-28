#include "automation.hpp"
#include "contract_helpers.hpp"
#include <QJsonDocument>
#include <vector>

using namespace automation;

struct Fake {
  QJsonObject state{{"lenses", QJsonArray{"Wide", QStringLiteral("1\u00d7"), "Front"}}, {"lens", "Front"},
                    {"zoomMin", 0.5}, {"zoomMax", 2}, {"zoom", 2},
                    {"torchAvailable", true}, {"torch", true},
                    {"focusLock", true}, {"aeLock", true}};
  std::vector<std::pair<QString, QJsonObject>> sent;
  Action last = Action::Status;
  bool ready = true;

  QJsonObject global(Action action) {
    last = action;
    return {{"ok", true}};
  }
  QJsonObject camera(const QString &, Action action, const QJsonObject &args) {
    if (action == Action::Status) return global(action);
    return control(action, args, state, [&](const char *path, const QJsonObject &body) {
      sent.emplace_back(path, body);
      return ready;
    });
  }
};

int main() {
  Fake fake;
  auto request = [&](const QString &name, QJsonObject args = {}) {
    for (const auto &entry : requests)
      if (name == entry.name) return dispatch(entry.action, args, fake).value("ok").toBool();
    return false;
  };
  check(request("ListCameras") && fake.last == Action::List);
  check(request("StartIsoRecording") && fake.last == Action::StartIso);
  check(request("StopIsoRecording") && fake.last == Action::StopIso);
  check(!request("StartIsoRecording", {{"outputDir", "somewhere"}}));
  check(!request("IdentifyCamera"));
  check(!request("GetStatus", {{"sourceUuid", "bad"}}));
  const QJsonObject target{{"sourceUuid", "11111111-1111-4111-8111-111111111111"}};
  check(request("GetStatus", target) && fake.last == Action::Status);
  auto camera = [&](const char *name, const char *json) {
    auto args = QJsonDocument::fromJson(json).object();
    args["sourceUuid"] = target.value("sourceUuid");
    return request(name, args);
  };
  check(!camera("SetZoom", R"({"zoom":"1"})"));
  check(!camera("SetZoom", R"({"zoom":2.1})"));
  check(!camera("SetTorch", R"({"enabled":1})"));
  check(!camera("SetFocusExposureLock", R"({"enabled":"false"})"));
  check(!camera("SetLens", R"({"lens":"missing"})"));
  check(fake.sent.empty());
  check(camera("SetLens", R"({"lens":"Wide"})"));
  check(fake.sent.back().first == "/lens" && fake.sent.back().second.value("lens") == "Wide");
  check(camera("SetZoom", R"({"zoom":1.25})"));
  check(fake.sent.back().first == "/zoom" && fake.sent.back().second.value("value") == 1.25);
  check(camera("SetTorch", R"({"enabled":false})"));
  check(fake.sent.back().first == "/torch" && fake.sent.back().second.value("enabled") == false);
  check(camera("SetFocusExposureLock", R"({"enabled":true})"));
  check(fake.sent[3].second.value("command") == "focusLock");
  check(fake.sent[4].second.value("command") == "aeLock");
  check(request("IdentifyCamera", target) && fake.sent.back().first == "/identify");

  auto press = [&](Action action) { return fake.camera({}, action, {}).value("ok").toBool(); };
  check(press(Action::NextLens) && fake.sent.back().second.value("lens") == "Wide");
  check(press(Action::Flip) && fake.sent.back().second.value("lens") == QStringLiteral("1\u00d7"));
  check(press(Action::ZoomIn) && fake.sent.back().second.value("value") == 2.0);
  check(press(Action::ZoomOut) && fake.sent.back().second.value("value") == 1.9);
  check(press(Action::ToggleTorch) && fake.sent.back().second.value("enabled") == false);
  check(press(Action::ToggleLock) && fake.sent.back().second.value("enabled") == true);
  fake.state["aeLock"] = false;
  check(!press(Action::ToggleLock));
  fake.ready = false;
  check(!request("IdentifyCamera", target));
}
