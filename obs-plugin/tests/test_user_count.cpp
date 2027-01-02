// Runs the real dock widget against a stand-in network.
#include "https-request.hpp"
#include "user-count-message.hpp"
#include "user-count.hpp"

#include <QApplication>
#include <QCheckBox>
#include <QDateTime>
#include <QPushButton>
#include <QSettings>
#include <QTemporaryDir>
#include <QThread>
#include <atomic>

#include "contract_helpers.hpp"

using openstream_test::require;

namespace {
std::atomic<int> requests{0};
std::atomic<bool> online{true};
QByteArray sent;

void stream(UserCount &view) {
  for (int i = 0; i < 20; ++i) {
    view.camera_live();
    QThread::msleep(5);
  }
}

QByteArray first(const char *last, const char *today) {
  const auto message = user_count_message(QDate::fromString(last, Qt::ISODate), QDate::fromString(today, Qt::ISODate), "1.7.0", "linux");
  return QJsonDocument(QJsonDocument::fromJson(message).object().value("first").toArray()).toJson(QJsonDocument::Compact);
}
}  // namespace

std::optional<QByteArray> https_request(const char *, const QByteArray &body) {
  sent = body;
  ++requests;
  return online ? std::optional<QByteArray>(QByteArray()) : std::nullopt;
}

int main(int argc, char **argv) {
  QApplication app(argc, argv);
  QTemporaryDir home;
  QSettings::setPath(QSettings::NativeFormat, QSettings::UserScope, home.path());
  QSettings store("OpenStream", "OpenStreamOBS");

  require(first("", "2027-01-06") == R"(["day","week","month","ever"])", "first stream ever");
  require(user_count_message(QDate(2027, 1, 6), QDate(2027, 1, 6), "1.7.0", "linux").isEmpty(), "once a day");
  require(first("2027-01-04", "2027-01-10") == R"(["day"])", "Monday to Sunday is one week");
  require(first("2027-01-10", "2027-01-11") == R"(["day","week"])", "a new week starts on Monday");
  require(first("2026-12-31", "2027-01-01") == R"(["day","month"])", "a new month inside one week");
  require(first("2026-01-06", "2027-01-06") == R"(["day","week","month"])", "the same month a year later");

  {
    UserCount view(nullptr);
    auto *yes = view.findChild<QPushButton *>("openstreamCountYes");
    auto *toggle = view.findChild<QCheckBox *>();
    require(yes->parentWidget()->isHidden() && !toggle->isHidden(), "no question before the first stream");
    stream(view);
    require(!yes->parentWidget()->isHidden() && toggle->isHidden(), "asks after a camera was live");
    require(requests == 0, "nothing is sent before an answer");
    view.findChild<QPushButton *>("openstreamCountNo")->click();
    stream(view);
    require(yes->parentWidget()->isHidden() && !toggle->isHidden() && !toggle->isChecked(), "No is remembered");
    require(requests == 0, "nothing is sent after No");
  }
  {
    UserCount view(nullptr);
    stream(view);
    require(view.findChild<QPushButton *>("openstreamCountYes")->parentWidget()->isHidden(), "never asks twice");
    online = false;
    view.findChild<QCheckBox *>()->click();
    stream(view);
    require(requests == 1, "waits before trying again when offline");
    store.sync();
    require(!store.contains("count/lastDay"), "a failed message does not count");
  }
  {
    store.remove("count/enabled");
    store.sync();
    online = true;
    UserCount view(nullptr);
    stream(view);
    view.findChild<QPushButton *>("openstreamCountYes")->click();
    stream(view);
    require(requests == 2, "sent once after Count me");
    const auto keys = QJsonDocument::fromJson(sent).object().keys();
    require(keys == QStringList({"app", "first", "os", "version"}), "only the documented fields are sent");
    view.findChild<QCheckBox *>()->click();
    store.sync();
    store.setValue("count/lastDay", "2020-01-01");
    store.sync();
    stream(view);
    require(requests == 2, "switching it off stops it");
  }
  return 0;
}
