#include "automation.hpp"
#include "vendor-request-gate.hpp"
#include "contract_helpers.hpp"
#include <QJsonDocument>
#include <limits>
#include <vector>

using namespace automation;

struct Fake {
  QJsonObject state{
      {"lenses", QJsonArray{"Wide", QStringLiteral("1\u00d7"), "Front"}},
      {"lens", "Front"},
      {"zoomMin", 0.5},
      {"zoomMax", 2},
      {"zoom", 2},
      {"torchAvailable", true},
      {"torch", true},
      {"focusLock", true},
      {"aeLock", true},
      {"awbLock", true},
      {"exposureMin", -6},
      {"exposureMax", 6},
      {"exposureStep", 0.5},
      {"exposureCompensation", 0},
      {"exposureTimeMinNs", 100'000LL},
      {"exposureTimeMaxNs", 33'333'333LL},
      {"isoMin", 100},
      {"isoMax", 3200},
      {"fps", 60},
      {"manualExposure", false},
      {"whiteBalanceModes", QJsonArray{1, 2, 5, 6}},
      {"whiteBalanceMode", 1},
      {"frameTransformSupported", true},
      {"orientationLock", "auto"},
      {"mirror", false},
  };
  std::vector<std::pair<QString, QJsonObject>> sent;
  Action last = Action::Status;
  QJsonObject last_args;
  bool ready = true;

  QJsonObject global(Action action, const QJsonObject &args = {}) {
    last = action;
    last_args = args;
    return {{"ok", true}};
  }
  QJsonObject camera(const QString &, Action action, const QJsonObject &args) {
    if (action == Action::Status || action == Action::Connect || action == Action::Disconnect ||
        action == Action::ApplyPreset || action == Action::SavePreset ||
        action == Action::LinkScenePreset || action == Action::UnlinkScenePreset ||
        action == Action::MatchCameras) {
      return global(action, args);
    }
    return control(action, args, state, [&](const char *path, const QJsonObject &body) {
      sent.emplace_back(path, body);
      return ready;
    });
  }
};

int main() {
  Fake fake;
  auto call = [&](const QString &name, QJsonObject args = {}) -> QJsonObject {
    for (const auto &entry : requests)
      if (name == entry.name) return dispatch(entry.action, args, fake);
    return error("Unknown request");
  };
  auto request = [&](const QString &name, QJsonObject args = {}) {
    return call(name, args).value("ok").toBool();
  };

  // Existing requests keep their behaviour.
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

  // Non-finite numbers and unknown fields are rejected strictly.
  const double nan_val = std::numeric_limits<double>::quiet_NaN();
  const double inf_val = std::numeric_limits<double>::infinity();
  check(!request("SetZoom", {{"sourceUuid", target["sourceUuid"]}, {"zoom", nan_val}}));
  check(!request("SetZoom", {{"sourceUuid", target["sourceUuid"]}, {"zoom", inf_val}}));
  check(!request("GetStatus", {{"sourceUuid", target["sourceUuid"]}, {"extra", true}}));
  check(!request("SetLens", {{"sourceUuid", target["sourceUuid"]}, {"lens", "Wide"}, {"extra", 1}}));

  // Presets & batch matching requests + strict rejection cases.
  check(request("ListPresets") && fake.last == Action::ListPresets);
  check(!request("ListPresets", {{"extra", 1}}));

  check(camera("ApplyPreset", R"({"preset":"Interview"})") && fake.last == Action::ApplyPreset);
  check(!camera("ApplyPreset", R"({"preset":""})"));
  check(!camera("ApplyPreset", R"({"preset":123})"));
  check(!camera("ApplyPreset", R"({"preset":"Bad\nName"})"));
  check(!camera("ApplyPreset", R"({"preset":"Interview","extra":true})"));
  check(!request("ApplyPreset", {{"preset", "Interview"}}));

  check(camera("SavePreset", R"({"preset":"Studio"})") && fake.last == Action::SavePreset);
  check(!camera("SavePreset", R"({"preset":"   "})"));

  check(request("DeletePreset", {{"preset", "Studio"}}) && fake.last == Action::DeletePreset);
  check(!request("DeletePreset", {}));
  check(!request("DeletePreset", {{"preset", "Studio"}, {"extra", 1}}));
  check(!request("DeletePreset", {{"preset", ""}}));

  check(camera("LinkScenePreset", R"({"scene":"Main","preset":"Interview"})") &&
        fake.last == Action::LinkScenePreset);
  check(camera("LinkScenePreset", R"({"scene":" Main ","preset":"Interview"})") &&
        fake.last == Action::LinkScenePreset && fake.last_args.value("scene").toString() == " Main ");
  check(!camera("LinkScenePreset", R"({"scene":"","preset":"Interview"})"));
  check(!camera("LinkScenePreset", R"({"scene":"Main","preset":""})"));
  check(!camera("LinkScenePreset", R"({"scene":"Main","preset":"Interview","extra":1})"));

  check(camera("UnlinkScenePreset", R"({"scene":"Main"})") && fake.last == Action::UnlinkScenePreset);
  check(camera("UnlinkScenePreset", R"({"scene":" Main "})") &&
        fake.last == Action::UnlinkScenePreset && fake.last_args.value("scene").toString() == " Main ");
  check(!camera("UnlinkScenePreset", R"({"scene":""})"));
  check(!camera("UnlinkScenePreset", R"({"scene":"Main","extra":1})"));

  check(request("MatchCameras", target) && fake.last == Action::MatchCameras);
  check(!request("MatchCameras", {}));
  check(!request("MatchCameras", {{"sourceUuid", target["sourceUuid"]}, {"extra", 1}}));

  // ConnectCamera / DisconnectCamera + rejection cases.
  check(request("ConnectCamera", target) && fake.last == Action::Connect);
  check(request("DisconnectCamera", target) && fake.last == Action::Disconnect);
  check(!request("ConnectCamera", {}));
  check(!request("DisconnectCamera", {{"sourceUuid", "not-a-uuid"}}));
  check(!request("ConnectCamera", {{"sourceUuid", target["sourceUuid"]}, {"force", true}}));

  // SetExposure: strict validation + 60 fps cap + command ordering.
  fake.sent.clear();
  check(!request("SetExposure", target));  // missing exposure params
  check(!camera("SetExposure", R"({"unknown":1})"));
  check(!camera("SetExposure", R"({"mode":"hdr"})"));
  check(!camera("SetExposure", R"({"mode":"manual"})"));  // missing time/ISO
  check(!camera("SetExposure", R"({"exposureTimeNs":10000000})"));  // missing ISO
  check(!camera("SetExposure", R"({"sensitivityIso":400})"));  // missing time
  check(!camera("SetExposure", R"({"mode":"auto","exposureTimeNs":10000000,"sensitivityIso":400})"));
  check(!camera("SetExposure", R"({"mode":"manual","exposureTimeNs":20000000,"sensitivityIso":400})"));  // exceeds 60 fps cap (16.67ms)
  check(!camera("SetExposure", R"({"mode":"manual","exposureTimeNs":10000000,"sensitivityIso":50})"));  // ISO below 100
  check(!camera("SetExposure", R"({"mode":"manual","exposureTimeNs":10000000,"sensitivityIso":400,"aeLocked":true})"));
  check(!camera("SetExposure", R"({"exposureCompensation":99})"));
  check(!camera("SetExposure", R"({"exposureCompensation":1.5})"));
  check(!camera("SetExposure", R"({"exposureCompensation":"1"})"));
  check(!camera("SetExposure", R"({"aeLocked":"true"})"));
  check(!request("SetExposure", {{"sourceUuid", target["sourceUuid"]}, {"exposureCompensation", nan_val}}));
  check(!request("SetExposure", {{"sourceUuid", target["sourceUuid"]}, {"exposureTimeNs", inf_val}, {"sensitivityIso", 400}}));
  check(fake.sent.empty());

  check(camera("SetExposure", R"({"mode":"manual","exposureTimeNs":16000000,"sensitivityIso":400})"));
  check(fake.sent.size() == 1);
  check(fake.sent[0].second.value("command") == "manualExposure");
  check(fake.sent[0].second.value("exposureTimeNs").toInteger() == 16'000'000LL);
  check(fake.sent[0].second.value("sensitivityIso").toInt() == 400);

  fake.sent.clear();
  check(camera("SetExposure", R"({"mode":"auto","exposureCompensation":-2,"aeLocked":true})"));
  check(fake.sent.size() == 3);
  check(fake.sent[0].second.value("command") == "manualExposure" &&
        fake.sent[0].second.value("exposureTimeNs").isNull());
  check(fake.sent[1].second.value("command") == "exposure" &&
        fake.sent[1].second.value("value").toInt() == -2);
  check(fake.sent[2].second.value("command") == "aeLock" &&
        fake.sent[2].second.value("enabled").toBool());

  // SetWhiteBalance: strict validation + mode sent before awbLock.
  fake.sent.clear();
  check(!request("SetWhiteBalance", target));
  check(!camera("SetWhiteBalance", R"({"mode":"daylight"})"));
  check(!camera("SetWhiteBalance", R"({"mode":5.5})"));
  check(!camera("SetWhiteBalance", R"({"mode":8})"));  // not in [1, 2, 5, 6]
  check(!camera("SetWhiteBalance", R"({"awbLocked":1})"));
  check(!camera("SetWhiteBalance", R"({"mode":5,"extra":true})"));
  check(!request("SetWhiteBalance", {{"sourceUuid", target["sourceUuid"]}, {"mode", nan_val}}));
  check(fake.sent.empty());

  check(camera("SetWhiteBalance", R"({"mode":5,"awbLocked":true})"));
  check(fake.sent.size() == 2);
  check(fake.sent[0].second.value("command") == "whiteBalance" &&
        fake.sent[0].second.value("mode").toInt() == 5);
  check(fake.sent[1].second.value("command") == "awbLock" &&
        fake.sent[1].second.value("enabled").toBool());

  // SetOrientation: strict validation + mirror & orientationLock.
  fake.sent.clear();
  check(!request("SetOrientation", target));
  check(!camera("SetOrientation", R"({"orientationLock":"45"})"));
  check(!camera("SetOrientation", R"({"orientationLock":90})"));
  check(!camera("SetOrientation", R"({"mirror":"true"})"));
  check(!camera("SetOrientation", R"({"mirror":true,"extra":1})"));
  check(fake.sent.empty());

  check(camera("SetOrientation", R"({"orientationLock":"90","mirror":true})"));
  check(fake.sent.size() == 2);
  check(fake.sent[0].second.value("command") == "orientationLock" &&
        fake.sent[0].second.value("orientationLock") == "90");
  check(fake.sent[1].second.value("command") == "mirror" &&
        fake.sent[1].second.value("mirror").toBool());

  // Capability rejection when camera lacks orientation or manual exposure.
  fake.state["frameTransformSupported"] = false;
  check(!camera("SetOrientation", R"({"orientationLock":"0"})"));
  fake.state["exposureTimeMinNs"] = 0;
  check(!camera("SetExposure", R"({"mode":"manual","exposureTimeNs":10000000,"sensitivityIso":400})"));
  fake.state["awbLock"] = false;
  check(!camera("SetWhiteBalance", R"({"awbLocked":true})"));

  // Existing hotkey actions keep working.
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

  // VendorRequestGate denies requests during shutdown.
  VendorRequestGate test_gate;
  test_gate.open();
  {
    VendorRequestGate::RequestGuard g(test_gate);
    check(static_cast<bool>(g));
  }
  check(test_gate.beginShutdown());
  {
    VendorRequestGate::RequestGuard g(test_gate);
    check(!static_cast<bool>(g));
  }
  test_gate.drain();
  test_gate.finishShutdown();
}
