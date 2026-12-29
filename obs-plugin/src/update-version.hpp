#pragma once

#include <QString>
#include <QVersionNumber>

// Only plain releases such as v1.7.0 are offered.
inline bool is_newer_release(const QString &tag, const QString &installed) {
  if (!tag.startsWith('v')) return false;
  qsizetype suffix = 0;
  const QString number = tag.mid(1);
  const auto latest = QVersionNumber::fromString(number, &suffix);
  return latest.segmentCount() == 3 && suffix == number.size() &&
         latest > QVersionNumber::fromString(installed);
}
