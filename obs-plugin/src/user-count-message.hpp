#pragma once

#include <QByteArray>
#include <QDate>
#include <QJsonArray>
#include <QJsonDocument>
#include <QJsonObject>

// The whole message. Empty when this computer was already counted today.
inline QByteArray user_count_message(const QDate &last, const QDate &today, const QString &version, const QString &os) {
  if (last == today) return {};
  const auto monday = [](const QDate &day) { return day.addDays(1 - day.dayOfWeek()); };
  QJsonArray first{"day"};
  if (!last.isValid() || monday(last) != monday(today)) first.append("week");
  if (!last.isValid() || last.year() != today.year() || last.month() != today.month()) first.append("month");
  if (!last.isValid()) first.append("ever");
  return QJsonDocument(QJsonObject{{"app", "obs"}, {"version", version}, {"os", os}, {"first", first}})
      .toJson(QJsonDocument::Compact);
}
