#include "control-json.hpp"
#include "contract_helpers.hpp"
#include <cstdlib>
#include <iostream>

using openstream_test::require;
int main() {
  const auto beacon = parse_control_json(R"({
    "port":9000,"name":"Phone123","busy":false,
    "session":{"codec":"video/hevc","width":3840,"height":2160,"fps":30}
  })");
  require(json_int_value(beacon, "port") == 9000);
  require(json_string_value(beacon, "name") == "Phone123");
  require(json_bool_value(beacon, "busy") == false);
  const auto session = beacon.value("session").toObject();
  require(json_string_value(session, "codec") == "video/hevc");
  require(json_int_value(session, "width") == 3840 && json_int_value(session, "fps") == 30);
  require(!json_int_value(beacon, "width"));
  require(!json_int_value(parse_control_json(R"({"port":"bad","name":"Phone123"})"), "port"));
  require(json_int_value(parse_control_json(R"({"port":-1})"), "port") == -1);
  require(!json_int_value(parse_control_json(R"({"port":9000.5})"), "port"));
  require(!json_int_value(parse_control_json(R"({"port":2147483648})"), "port"));
  require(!json_int_value(parse_control_json(R"({"nested":{"port":9000}})"), "port"));
  require(!json_string_value(parse_control_json(R"({"name":null,"next":"wrong"})"), "name"));
  require(json_string_value(parse_control_json(R"({"name":"Phone \"A\" \u00d7"})"), "name") == "Phone \"A\" ×");
  require(json_bool_value(parse_control_json(R"({"busy":false})"), "busy") == false);
  require(!json_bool_value(parse_control_json(R"({"busy":"false"})"), "busy"));
  require(!json_bool_value(parse_control_json(R"({"busy":trueBAD})"), "busy"));
  require(!json_int_value(parse_control_json(R"({"port":9000} garbage)"), "port"));
  std::string padded = R"({"port":9000})";
  padded.resize(8192, ' ');
  require(json_int_value(parse_control_json(padded), "port") == 9000);
  padded.push_back(' ');
  require(parse_control_json(padded).isEmpty());
  for (const char *invalid : {R"({"name":"Phone","busy":trueBAD,"port":9100})", R"([{"port":9100}])"}) {
    const auto empty = parse_control_json(invalid);
    require(json_string_value(empty, "name").value_or("Android Phone") == "Android Phone");
    require(json_int_value(empty, "port").value_or(-1) == -1);
    require(!json_bool_value(empty, "busy").value_or(false));
    require(empty.value("session").isUndefined());
    require(parse_camera_safety(empty).enabled);
  }
  QJsonObject frame{{"frameTransformSupported", true}, {"mirror", false}};
  require(!frame_controls_supported(frame));
  for (const char *mode : {"auto", "0", "90", "180", "270"}) {
    frame["orientationLock"] = mode;
    require(frame_controls_supported(frame));
  }
  frame["orientationLock"] = 90;
  require(!frame_controls_supported(frame));
  frame["orientationLock"] = "90";
  frame["mirror"] = "true";
  require(!frame_controls_supported(frame));
  frame["mirror"] = true;
  frame["frameTransformSupported"] = false;
  require(!frame_controls_supported(frame));

  const auto hot = parse_camera_safety(parse_control_json(
      R"({"thermalTier":"hot","batteryTemperatureC":44.5,"batteryPercent":32,"charging":false,)"
      R"("autoDimmed":true,"bitrateCapBps":2500000,"capRejected":false,"safetyWarning":"Cool phone"})"));
  require(hot.tier == "hot" && hot.temperature == 44.5 && hot.percent == 32 && hot.charging == false);
  require(hot.dimmed && hot.cap_bps == 2500000 && !hot.rejected && hot.warning == "Cool phone");
  const auto bad = parse_camera_safety(parse_control_json(
      R"({"thermalTier":"unknown","batteryPercent":101,"charging":"true","bitrateCapBps":-1})"));
  require(bad.tier.empty() && !bad.percent && !bad.charging && !bad.cap_bps);
  require(parse_camera_safety(parse_control_json(R"({"batteryTemperatureC":35})")).temperature == 35);
  require(stabilization_modes({}).isEmpty());
  require(stabilization_modes({{"stabilizationModes", "ois"}}).isEmpty());
  const QJsonObject state{{"stabilizationModes", QJsonArray{"auto", "off", "eis", 1, "eis", "unknown"}}};
  require(stabilization_modes(state) == QStringList{"auto", "off", "eis"});
  require(stabilization_modes({{"stabilizationModes", QJsonArray{"ois"}}}) == QStringList{"ois"});
  std::cout << "Control JSON tests passed\n";
}
