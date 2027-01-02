#include "camera-match.hpp"
#include "contract_helpers.hpp"

#include <QJsonArray>
#include <QJsonObject>
#include <vector>

using namespace camera_presets;
using namespace camera_match;

struct FakeTarget {
  QJsonObject state;
  bool post_ok = true;
  QString fail_command;
  mutable std::vector<std::pair<QString, QJsonObject>> sent;

  QJsonObject status() const { return state; }

  bool post(const char *path, const QJsonObject &body) const {
    sent.emplace_back(QString::fromLatin1(path), body);
    if (!post_ok) return false;
    if (!fail_command.isEmpty() && body.value("command").toString() == fail_command) return false;
    return true;
  }
};

static QJsonObject makeManualPreset(qint64 time_ns, int iso, int wb_mode, int ev = 0,
                                    double ev_step = 0.5, bool awb_locked = false,
                                    bool ae_locked = false) {
  return QJsonObject{
      {"lens", "1x"},
      {"zoom", 1.0},
      {"exposureCompensation", ev},
      {"exposureStep", ev_step},
      {"exposureTimeNs", time_ns},
      {"sensitivityIso", iso},
      {"whiteBalanceMode", wb_mode},
      {"awbLocked", awb_locked},
      {"aeLocked", ae_locked},
      {"focusLocked", false},
      {"focusDiopters", QJsonValue::Null},
  };
}

static QJsonObject makeAutoPreset(int wb_mode = 1, int ev = -1, double ev_step = 0.5,
                                  bool awb_locked = true, bool ae_locked = true) {
  return QJsonObject{
      {"lens", "1x"},
      {"zoom", 1.0},
      {"exposureCompensation", ev},
      {"exposureStep", ev_step},
      {"exposureTimeNs", QJsonValue::Null},
      {"sensitivityIso", QJsonValue::Null},
      {"whiteBalanceMode", wb_mode},
      {"awbLocked", awb_locked},
      {"aeLocked", ae_locked},
      {"focusLocked", false},
      {"focusDiopters", QJsonValue::Null},
  };
}

int main() {
  // 1. Exact manual match within target ranges -> Applied.
  const QJsonObject manual_ref = makeManualPreset(16'000'000LL, 400, 5, 1, 0.5);
  check(valid(manual_ref));
  const QJsonObject full_caps{
      {"exposureMin", -6}, {"exposureMax", 6}, {"exposureStep", 0.5},
      {"exposureTimeMinNs", 100'000LL}, {"exposureTimeMaxNs", 33'333'333LL},
      {"isoMin", 50}, {"isoMax", 3200},
      {"whiteBalanceModes", QJsonArray{1, 2, 3, 5, 6, 8}},
      {"awbLock", true}, {"aeLock", true},
  };
  FakeTarget cam_exact{{{"cameraControls", full_caps}}};
  const auto exact_report = apply_detailed(cam_exact, manual_ref, Scope::Match, {}, [] {}, 30);
  check(exact_report.outcome == CameraOutcome::Applied);
  check(exact_report.status == ApplyResult::Complete);
  check(exact_report.clamped.isEmpty() && exact_report.skipped.isEmpty() && exact_report.failed.isEmpty());

  // 2. Clamping: ISO, shutter capped by 60 fps frame period, EV step conversion, and nearest WB preset.
  const QJsonObject high_shutter_ref = makeManualPreset(33'333'333LL, 50, 5 /*Daylight*/, 4, 0.5);
  const QJsonObject narrow_caps{
      {"exposureMin", -4}, {"exposureMax", 4}, {"exposureStep", 0.25},
      {"exposureTimeMinNs", 100'000LL}, {"exposureTimeMaxNs", 50'000'000LL},
      {"isoMin", 100}, {"isoMax", 1600},
      {"whiteBalanceModes", QJsonArray{1, 6 /*Cloudy*/, 8 /*Shade*/}},
      {"awbLock", true}, {"aeLock", true},
  };
  FakeTarget cam_clamped{{{"cameraControls", narrow_caps}}};
  const auto clamp_report = apply_detailed(cam_clamped, high_shutter_ref, Scope::Match, {}, [] {}, 60);
  check(clamp_report.outcome == CameraOutcome::Clamped);
  check(clamp_report.status == ApplyResult::Complete);
  check(clamp_report.clamped.size() == 4);  // WB, EV, shutter (60 fps), ISO
  bool saw_wb_cloudy = false, saw_manual_clamped = false, saw_ev_clamped = false;
  for (const auto &[path, body] : cam_clamped.sent) {
    check(path == "/camera");
    const QString cmd = body.value("command").toString();
    if (cmd == "whiteBalance") {
      check(body.value("mode").toInt() == 6);  // Nearest manual mode to Daylight(5) is Cloudy(6)
      saw_wb_cloudy = true;
    } else if (cmd == "exposure") {
      check(body.value("value").toInt() == 4);  // 4 * 0.5 / 0.25 = 8 -> clamped to 4
      saw_ev_clamped = true;
    } else if (cmd == "manualExposure") {
      check(body.value("exposureTimeNs").toInteger() == 1'000'000'000LL / 60);  // 16,666,666 ns
      check(body.value("sensitivityIso").toInt() == 100);  // 50 -> 100
      saw_manual_clamped = true;
    }
  }
  check(saw_wb_cloudy && saw_manual_clamped && saw_ev_clamped);
  const QString clamp_line = format_camera_line({"Cam 60fps", "u2", clamp_report});
  check(clamp_line.contains("Clamped") && clamp_line.contains("60 fps") && clamp_line.contains("ISO"));

  // 2b. Scope::Full preset recall does NOT apply the FPS shutter cap (preserves deliberate long exposure).
  const auto full_cmds = commands(high_shutter_ref, narrow_caps, Scope::Full, 60);
  bool saw_full_long_shutter = false;
  for (const auto &cmd : full_cmds) {
    if (cmd.value("command") == "manualExposure") {
      check(cmd.value("exposureTimeNs").toInteger() == 33'333'333LL);
      saw_full_long_shutter = true;
    }
  }
  check(saw_full_long_shutter);

  // 3. Skip cameras that lack manual WB/exposure controls completely.
  FakeTarget cam_empty{{{"cameraControls", QJsonObject{}}}};
  const auto skip_empty = apply_detailed(cam_empty, manual_ref, Scope::Match, {}, [] {}, 30);
  check(skip_empty.outcome == CameraOutcome::Skipped);
  check(cam_empty.sent.empty());

  // Auto-only phone (only AWB mode 1, no EV, no manual ISO/shutter, no locks) must also be skipped,
  // even when the reference camera is in auto mode.
  const QJsonObject auto_only_caps{
      {"exposureMin", 0}, {"exposureMax", 0}, {"exposureStep", 0.0},
      {"exposureTimeMinNs", 0}, {"exposureTimeMaxNs", 0},
      {"isoMin", 0}, {"isoMax", 0},
      {"whiteBalanceModes", QJsonArray{1}},
      {"awbLock", false}, {"aeLock", false},
  };
  FakeTarget cam_auto_only{{{"cameraControls", auto_only_caps}}};
  const auto auto_ref = makeAutoPreset(1, -1, 0.5, true, true);
  const auto skip_auto_only = apply_detailed(cam_auto_only, auto_ref, Scope::Match, {}, [] {}, 30);
  check(skip_auto_only.outcome == CameraOutcome::Skipped);
  check(cam_auto_only.sent.empty());

  // 4. Camera with WB + EV but no manual sensor -> applies WB/EV, skips manual ISO/shutter -> Partial.
  const QJsonObject no_manual_sensor_caps{
      {"exposureMin", -4}, {"exposureMax", 4}, {"exposureStep", 0.5},
      {"exposureTimeMinNs", 0}, {"exposureTimeMaxNs", 0},
      {"isoMin", 0}, {"isoMax", 0},
      {"whiteBalanceModes", QJsonArray{1, 5}},
      {"awbLock", false}, {"aeLock", false},
  };
  FakeTarget cam_no_manual_exp{{{"cameraControls", no_manual_sensor_caps}}};
  const auto partial_no_exp = apply_detailed(cam_no_manual_exp, manual_ref, Scope::Match, {}, [] {}, 30);
  check(partial_no_exp.outcome == CameraOutcome::Partial);
  check(!partial_no_exp.skipped.isEmpty());
  for (const auto &[_, body] : cam_no_manual_exp.sent)
    check(body.value("command").toString() != "manualExposure");

  // 5. Reference in auto mode copies auto exposure (null/null), EV, AE lock, auto WB, AWB lock.
  FakeTarget cam_auto_target{{{"cameraControls", full_caps}}};
  const auto auto_report = apply_detailed(cam_auto_target, auto_ref, Scope::Match, {}, [] {}, 30);
  check(auto_report.outcome == CameraOutcome::Applied);
  check(reference_mode_summary(auto_ref).contains("auto WB & auto exposure"));
  check(reference_mode_summary(manual_ref).isEmpty());
  bool saw_auto_exp = false, saw_ae_lock = false, saw_awb_lock = false;
  for (const auto &[_, body] : cam_auto_target.sent) {
    const QString cmd = body.value("command").toString();
    if (cmd == "manualExposure") {
      check(body.value("exposureTimeNs").isNull() && body.value("sensitivityIso").isNull());
      saw_auto_exp = true;
    } else if (cmd == "aeLock") {
      check(body.value("enabled").toBool());
      saw_ae_lock = true;
    } else if (cmd == "awbLock") {
      check(body.value("enabled").toBool());
      saw_awb_lock = true;
    }
  }
  check(saw_auto_exp && saw_ae_lock && saw_awb_lock);

  // 6. Unresponsive / failing / cancelled targets.
  FakeTarget cam_offline{{}};
  const auto fail_offline = apply_detailed(cam_offline, manual_ref, Scope::Match, {}, [] {}, 30);
  check(fail_offline.outcome == CameraOutcome::Failed);

  FakeTarget cam_reject{{{"cameraControls", full_caps}}, false};
  const auto fail_reject = apply_detailed(cam_reject, manual_ref, Scope::Match, {}, [] {}, 30);
  check(fail_reject.outcome == CameraOutcome::Failed);

  FakeTarget cam_partial_fail{{{"cameraControls", full_caps}}, true, "whiteBalance"};
  const auto partial_fail = apply_detailed(cam_partial_fail, manual_ref, Scope::Match, {}, [] {}, 30);
  check(partial_fail.outcome == CameraOutcome::Partial && partial_fail.status == ApplyResult::Partial);

  Generation gen;
  const auto stale_ticket = gen.advance();
  gen.advance();
  FakeTarget cam_cancel{{{"cameraControls", full_caps}}};
  const auto cancelled = apply_detailed(cam_cancel, manual_ref, Scope::Match, stale_ticket, [] {}, 30);
  check(cancelled.outcome == CameraOutcome::Cancelled && cam_cancel.sent.empty());

  // 7. Batch summary formatting includes per-camera outcomes, auto note, and no-colour-calibration notice.
  const std::vector<CameraReport> reports{
      {"Cam B", "u-b", exact_report},
      {"Cam C", "u-c", clamp_report},
      {"Cam D", "u-d", skip_empty},
      {"Cam E", "u-e", fail_offline},
  };
  const QString summary = format_batch_summary("Cam A", auto_ref, reports);
  check(summary.contains("Matched WB & exposure from Cam A"));
  check(summary.contains("auto WB & auto exposure"));
  check(summary.contains("Cam B: Applied"));
  check(summary.contains("Cam C: Clamped"));
  check(summary.contains("Cam D: Skipped"));
  check(summary.contains("Cam E: Failed"));
  check(summary.contains("does not calibrate colour"));
  return 0;
}
