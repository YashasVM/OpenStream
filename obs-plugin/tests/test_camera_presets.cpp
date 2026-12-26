#include <QStringList>
#include "camera-presets.hpp"
#include "contract_helpers.hpp"

using namespace camera_presets;

struct FakeCamera {
  QJsonObject state;
  bool acknowledge;
  mutable QStringList sent;
  mutable int reads = 0;

  QJsonObject status() const {
    ++reads;
    return reads == 6 ? QJsonObject{} : state;
  }

  bool post(const char *path, const QJsonObject &body) const {
    const auto route = QString::fromLatin1(path);
    sent.append(body.value("command").toString(route));
    return route != "/lens" || acknowledge;
  }
};

int main() {
  const QJsonObject state{
      {"exposureCompensation", 3}, {"exposureStep", 0.5}, {"exposureTimeNs", 5000000000LL},
      {"sensitivityIso", 50}, {"whiteBalanceMode", 5}, {"awbLocked", true},
      {"aeLocked", false}, {"focusLocked", false}, {"focusDiopters", 6.25}, {"isoMax", 6400}};
  auto p = snapshot({{"cameraControls", state}, {"currentLens", "Back"}, {"zoom", 2.25}});
  check(valid(p));
  check(!p.contains("isoMax"));
  Library saved;
  const QString name = "Stage \"A\"";
  saved.presets[name] = p;
  saved.scenes["Close up"]["camera-1"] = name;
  Library loaded;
  check(loaded.load(saved.serialize()));
  check(loaded.presets.value(name) == p);
  check(loaded.lookup("Close up", "camera-1") == name);
  check(loaded.lookup("Close up", "camera-2").isEmpty());
  check(loaded.lookup("Other", "camera-1").isEmpty());
  check(!loaded.load("invalid"));
  check(!loaded.load(R"({"version":1,"presets":{"bad":{}},"scenes":{}})"));
  check(loaded.presets.value(name) == p);
  loaded.remove(name);
  check(loaded.scenes.isEmpty() && loaded.presets.isEmpty());

  QJsonObject caps{{"exposureMin", -4}, {"exposureMax", 4}, {"exposureStep", 0.25},
                   {"exposureTimeMinNs", 1000}, {"exposureTimeMaxNs", 20000000},
                   {"isoMin", 100}, {"isoMax", 1600}, {"whiteBalanceModes", QJsonArray{1}},
                   {"awbLock", false}, {"aeLock", false}, {"focusMaxDiopters", 4},
                   {"focusLock", true}};
  const auto match = commands(p, caps, Scope::Match);
  check(match.size() == 2);
  check(match[0].value("command") == "exposure");
  check(match[0].value("value") == 4);
  check(match[1].value("command") == "manualExposure");
  check(match[1].value("exposureTimeNs") == 20000000);
  check(match[1].value("sensitivityIso") == 100);
  check(commands(p, caps, Scope::Full).last().value("diopters") == 4);
  check(commands(p, {}, Scope::Match).isEmpty());

  caps["whiteBalanceModes"] = QJsonArray{1, 5};
  for (bool acknowledge : {false, true}) {
    FakeCamera camera{{{"currentLens", "Front"}, {"availableLenses", QJsonArray{"Back", "Front"}},
                       {"zoomMin", 1}, {"zoomMax", 3}, {"cameraControls", caps}}, acknowledge};
    check(camera_presets::apply(camera, p, Scope::Full, {}, [] {}) == ApplyResult::Partial);
    check(camera.reads == (acknowledge ? 6 : 1));
    check(camera.sent == QStringList({"/lens", "/zoom", "whiteBalance", "exposure",
                                      "manualExposure", "manualFocus"}));
    Generation scene;
    auto ticket = scene.advance();
    scene.advance();
    camera.sent.clear();
    check(camera_presets::apply(camera, p, Scope::Full, ticket, [] {}) == ApplyResult::Cancelled);
    check(camera.sent.isEmpty());
    if (acknowledge) {
      ticket = scene.advance();
      check(camera_presets::apply(camera, p, Scope::Full, ticket, [&] { scene.advance(); }) ==
            ApplyResult::Cancelled);
      check(camera.sent == QStringList{"/lens"});
    }
  }
  caps["awbLock"] = caps["aeLock"] = true;
  p["exposureCompensation"] = -1;
  p["exposureTimeNs"] = QJsonValue::Null;
  check(!valid(p));
  p["sensitivityIso"] = QJsonValue::Null;
  p["focusDiopters"] = QJsonValue::Null;
  p["aeLocked"] = p["focusLocked"] = true;
  saved.presets[name] = p;
  check(loaded.load(saved.serialize()));
  const auto automatic = commands(loaded.presets.value(name), caps, Scope::Match);
  check(automatic.size() == 5);
  check(automatic[0].value("mode") == 5);
  check(automatic[1].value("command") == "awbLock" && automatic[1].value("enabled").toBool());
  check(automatic[2].value("value") == -2);
  check(automatic[3].value("exposureTimeNs").isNull());
  check(automatic[3].value("sensitivityIso").isNull());
  check(automatic[4].value("command") == "aeLock" && automatic[4].value("enabled").toBool());
  const auto full = commands(p, caps, Scope::Full);
  check(full.size() == 7 && full[5].value("diopters").isNull());
  check(full[6].value("command") == "focusLock" && full[6].value("enabled").toBool());
}
