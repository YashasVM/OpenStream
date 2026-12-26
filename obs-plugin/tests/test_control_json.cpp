#include "control-json.hpp"
#include "contract_helpers.hpp"
#include <cstdlib>
#include <iostream>

using openstream_test::require;
int main() {
  require(json_int_value(R"({"port":9000,"name":"Phone123"})", "port") == 9000);
  require(!json_int_value(R"({"port":"bad","name":"Phone123"})", "port"));
  require(json_int_value(R"({"port":-1})", "port") == -1);
  require(!json_int_value(R"({"port":9000.5})", "port"));
  require(!json_int_value(R"({"port":2147483648})", "port"));
  require(!json_int_value(R"({"nested":{"port":9000}})", "port"));
  require(!json_string_value(R"({"name":null,"next":"wrong"})", "name"));
  require(json_string_value(R"({"name":"Phone \"A\" \u00d7"})", "name") == "Phone \"A\" ×");
  require(json_bool_value(R"({"busy":false})", "busy") == false);
  require(!json_bool_value(R"({"busy":"false"})", "busy"));
  require(!json_bool_value(R"({"busy":trueBAD})", "busy"));
  require(!json_int_value(R"({"port":9000} garbage)", "port"));
  require(!json_int_value(std::string(8193, ' '), "port"));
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

  require(stabilization_modes({}).isEmpty());
  require(stabilization_modes({{"stabilizationModes", "ois"}}).isEmpty());
  const QJsonObject state{{"stabilizationModes", QJsonArray{"auto", "off", "eis", 1, "eis", "unknown"}}};
  require(stabilization_modes(state) == QStringList{"auto", "off", "eis"});
  require(stabilization_modes({{"stabilizationModes", QJsonArray{"ois"}}}) == QStringList{"ois"});
  std::cout << "Control JSON tests passed\n";
}
