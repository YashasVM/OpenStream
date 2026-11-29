#include "multicam-batch.hpp"
#include "contract_helpers.hpp"

#include <QJsonDocument>
#include <QJsonObject>
#include <cmath>
#include <iostream>

using openstream_test::require;

namespace {

QJsonObject parse(const QByteArray &json) {
  return QJsonDocument::fromJson(json).object();
}

}  // namespace

int main() {
  // 1. EV step normalization & clamping across heterogeneous cameras
  {
    const QJsonObject ref = parse(R"({
      "exposureCompensation": 4,
      "exposureStep": 0.5,
      "exposureMin": -12,
      "exposureMax": 12,
      "whiteBalanceMode": 5,
      "whiteBalanceModes": [1, 2, 5, 6],
      "aeLock": true,
      "aeLocked": true,
      "awbLock": true,
      "awbLocked": true
    })");
    const QJsonObject target = parse(R"({
      "exposureCompensation": 0,
      "exposureStep": 0.25,
      "exposureMin": -6,
      "exposureMax": 6,
      "whiteBalanceMode": 1,
      "whiteBalanceModes": [1, 5, 6],
      "aeLock": true,
      "aeLocked": false,
      "awbLock": true,
      "awbLocked": false
    })");

    // ref EV = 4 * 0.5 = +2.0 EV -> target steps = 2.0 / 0.25 = 8 -> clamped to 6
    require(openstream::map_exposure_compensation_steps(ref, target) == 6);

    const auto commands = openstream::build_batch_wb_exposure_match_commands(ref, target);
    require(commands.size() == 4);
    // WB must precede awbLock so Android's setWhiteBalance() does not clear awbLock.
    const QJsonObject c0 = parse(commands[0]);
    const QJsonObject c1 = parse(commands[1]);
    const QJsonObject c2 = parse(commands[2]);
    const QJsonObject c3 = parse(commands[3]);
    require(c0.value("command").toString() == "whiteBalance");
    require(c0.value("mode").toInt() == 5);
    require(c1.value("command").toString() == "exposure");
    require(c1.value("value").toInt() == 6);
    require(c2.value("command").toString() == "aeLock");
    require(c2.value("enabled").toBool() == true);
    require(c3.value("command").toString() == "awbLock");
    require(c3.value("enabled").toBool() == true);
  }

  // 2. Capability filtering: skip unsupported WB preset and unsupported locks
  {
    const QJsonObject ref = parse(R"({
      "exposureCompensation": -2,
      "exposureStep": 0.333333,
      "whiteBalanceMode": 8,
      "aeLocked": true,
      "awbLocked": true
    })");
    const QJsonObject limited_target = parse(R"({
      "exposureMin": -12,
      "exposureMax": 12,
      "exposureStep": 0.333333,
      "whiteBalanceModes": [1, 5],
      "aeLock": false,
      "awbLock": true
    })");

    const auto commands = openstream::build_batch_wb_exposure_match_commands(ref, limited_target);
    require(commands.size() == 2);
    require(parse(commands[0]).value("command").toString() == "exposure");
    require(parse(commands[0]).value("value").toInt() == -2);
    require(parse(commands[1]).value("command").toString() == "awbLock");
    require(parse(commands[1]).value("enabled").toBool() == true);
  }

  // 3. Empty states produce no commands
  {
    require(openstream::build_batch_wb_exposure_match_commands(QJsonObject{}, QJsonObject{}).empty());
    require(openstream::build_batch_lock_ae_awb_commands(QJsonObject{}, true).empty());
  }

  // 4. Batch AE/AWB lock state aggregation & toggle
  {
    const QJsonObject cam_a = parse(R"({"aeLock":true,"aeLocked":true,"awbLock":true,"awbLocked":true})");
    const QJsonObject cam_b = parse(R"({"aeLock":true,"aeLocked":false,"awbLock":true,"awbLocked":true})");
    const QJsonObject cam_c = parse(R"({"aeLock":false,"aeLocked":false,"awbLock":false,"awbLocked":false})");
    require(!openstream::all_cameras_ae_awb_locked({}));
    require(!openstream::all_cameras_ae_awb_locked({cam_c}));
    require(openstream::all_cameras_ae_awb_locked({cam_a}));
    require(openstream::all_cameras_ae_awb_locked({cam_a, cam_c}));
    require(!openstream::all_cameras_ae_awb_locked({cam_a, cam_b}));

    const auto lock_cmds = openstream::build_batch_lock_ae_awb_commands(cam_b, true);
    require(lock_cmds.size() == 2);
    require(parse(lock_cmds[0]).value("command").toString() == "aeLock");
    require(parse(lock_cmds[0]).value("enabled").toBool() == true);
    require(parse(lock_cmds[1]).value("command").toString() == "awbLock");
    require(parse(lock_cmds[1]).value("enabled").toBool() == true);
  }

  // 5. Telemetry formatting
  {
    require(openstream::format_transport_badge("usb", true) == "USB");
    require(openstream::format_transport_badge("wifi", true) == "Wi-Fi");
    require(openstream::format_transport_badge("wifi", false) == "--");
    require(openstream::format_bitrate_metric(12.34) == "12.3 Mbps");
    require(openstream::format_bitrate_metric(NAN) == "-- Mbps");
    require(openstream::format_bitrate_metric(-1.0) == "-- Mbps");
    require(openstream::format_srt_metrics(14.6, 0.25) == QStringLiteral("RTT 15 ms · Loss 0.3%"));
    require(openstream::format_srt_metrics(8.2, 0.0) == QStringLiteral("RTT 8 ms · Loss 0.0%"));
    require(openstream::format_srt_metrics(NAN, NAN) == QStringLiteral("RTT -- ms · Loss --%"));
    require(openstream::format_battery_metrics(82, 34.5) == QStringLiteral("Battery: 82% · 34.5 °C"));
    require(openstream::format_battery_metrics(82, NAN) == QStringLiteral("Battery: 82%"));
    require(openstream::format_battery_metrics(-1, 34.5) == QStringLiteral("Battery: 34.5 °C"));
    require(openstream::format_battery_metrics(-1, NAN) == QStringLiteral("Battery: --"));
  }

  std::cout << "Multi-cam batch tests passed\n";
  return 0;
}
