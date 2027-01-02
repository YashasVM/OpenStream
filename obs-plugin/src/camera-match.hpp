#pragma once

#include "camera-presets.hpp"
#include <QString>
#include <QStringList>
#include <vector>

namespace camera_match {

inline constexpr const char *kNoColorCalibrationNotice =
    "Copies white balance and exposure settings from the reference camera; "
    "does not calibrate colour across different lenses or sensors.";

inline QString reference_mode_summary(const QJsonObject &reference_preset) {
  const bool auto_exp = reference_preset.value("exposureTimeNs").isNull();
  const int wb_mode = reference_preset.value("whiteBalanceMode").toInt(-1);
  const bool auto_wb = (wb_mode == 1);
  if (auto_exp && auto_wb)
    return QStringLiteral("reference in auto WB & auto exposure (copied auto modes, EV & locks)");
  if (auto_exp)
    return QStringLiteral("reference in auto exposure (copied auto exposure, EV & AE lock)");
  if (auto_wb)
    return QStringLiteral("reference in auto WB (copied auto WB & AWB lock)");
  return {};
}

struct CameraReport {
  QString name;
  QString uuid;
  camera_presets::ApplyReport report;
};

inline QString format_camera_line(const CameraReport &entry) {
  using camera_presets::CameraOutcome;
  const auto &r = entry.report;
  QString detail;
  switch (r.outcome) {
    case CameraOutcome::Applied:
      return QStringLiteral("%1: Applied").arg(entry.name);
    case CameraOutcome::Clamped:
      return QStringLiteral("%1: Clamped (%2)").arg(entry.name, r.clamped.join(QStringLiteral(", ")));
    case CameraOutcome::Partial: {
      QStringList parts;
      if (!r.clamped.isEmpty())
        parts << QStringLiteral("clamped: %1").arg(r.clamped.join(QStringLiteral(", ")));
      if (!r.skipped.isEmpty())
        parts << QStringLiteral("skipped: %1").arg(r.skipped.join(QStringLiteral(", ")));
      if (!r.failed.isEmpty())
        parts << QStringLiteral("failed: %1").arg(r.failed.join(QStringLiteral(", ")));
      return QStringLiteral("%1: Partial (%2)").arg(entry.name, parts.join(QStringLiteral("; ")));
    }
    case CameraOutcome::Skipped:
      detail = r.reason.isEmpty() ? QStringLiteral("no manual controls") : r.reason;
      return QStringLiteral("%1: Skipped (%2)").arg(entry.name, detail);
    case CameraOutcome::Failed:
      detail = r.reason.isEmpty() ? QStringLiteral("failed") : r.reason;
      return QStringLiteral("%1: Failed (%2)").arg(entry.name, detail);
    case CameraOutcome::Cancelled:
      return QStringLiteral("%1: Cancelled").arg(entry.name);
  }
  return entry.name;
}

inline QString format_batch_summary(const QString &reference_name,
                                    const QJsonObject &reference_preset,
                                    const std::vector<CameraReport> &entries) {
  if (entries.empty())
    return QStringLiteral("No other connected cameras to match from %1.").arg(reference_name);

  QString header = QStringLiteral("Matched WB & exposure from %1").arg(reference_name);
  const QString auto_note = reference_mode_summary(reference_preset);
  if (!auto_note.isEmpty()) header += QStringLiteral(" (%1)").arg(auto_note);

  QStringList lines{header};
  for (const auto &entry : entries) lines << format_camera_line(entry);
  lines << QString::fromUtf8(kNoColorCalibrationNotice);
  return lines.join(QChar('\n'));
}

inline CameraReport make_skipped_report(const QString &name, const QString &uuid, const QString &reason) {
  CameraReport entry;
  entry.name = name;
  entry.uuid = uuid;
  entry.report.status = camera_presets::ApplyResult::Failed;
  entry.report.outcome = camera_presets::CameraOutcome::Skipped;
  entry.report.reason = reason;
  return entry;
}

}  // namespace camera_match
