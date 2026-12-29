#include "update-notice.hpp"
#include "update-version.hpp"

#include <QCheckBox>
#include <QDateTime>
#include <QFutureWatcher>
#include <QJsonDocument>
#include <QJsonObject>
#include <QLabel>
#include <QLibrary>
#include <QPromise>
#include <QSettings>
#include <QTimer>
#include <QVBoxLayout>

namespace {
constexpr int kSecondsPerDay = 86400;

QSettings settings() { return QSettings("OpenStream", "OpenStreamOBS"); }

size_t append(char *data, size_t size, size_t count, void *out) {
  auto *body = static_cast<QByteArray *>(out);
  if (body->size() + static_cast<qsizetype>(size * count) > 1024 * 1024) return 0;
  body->append(data, static_cast<qsizetype>(size * count));
  return size * count;
}

// OBS already ships libcurl on every platform. Looking it up here avoids a new
// link dependency, and without it there is simply no update notice.
QByteArray fetch_latest_release() {
#ifdef _WIN32
  QLibrary curl("libcurl");
#else
  QLibrary curl("curl", 4);
#endif
  const auto init = reinterpret_cast<void *(*)()>(curl.resolve("curl_easy_init"));
  const auto set = reinterpret_cast<int (*)(void *, int, ...)>(curl.resolve("curl_easy_setopt"));
  const auto perform = reinterpret_cast<int (*)(void *)>(curl.resolve("curl_easy_perform"));
  const auto cleanup = reinterpret_cast<void (*)(void *)>(curl.resolve("curl_easy_cleanup"));
  if (!init || !set || !perform || !cleanup) return {};
  void *handle = init();
  if (!handle) return {};
  QByteArray body;
  // Option numbers are part of libcurl's stable ABI.
  set(handle, 10002 /* URL */, "https://api.github.com/repos/YashasVM/OpenStream/releases/latest");
  set(handle, 10018 /* USERAGENT */, "OpenStream");
  set(handle, 13 /* TIMEOUT */, 5L);
  set(handle, 99 /* NOSIGNAL */, 1L);
  set(handle, 45 /* FAILONERROR */, 1L);
  set(handle, 20011 /* WRITEFUNCTION */, &append);
  set(handle, 10001 /* WRITEDATA */, &body);
  const int error = perform(handle);
  cleanup(handle);
  return error == 0 ? body : QByteArray();
}
}  // namespace

UpdateNotice::UpdateNotice(QWidget *parent) : QWidget(parent) {
  auto *layout = new QVBoxLayout(this);
  layout->setContentsMargins(0, 0, 0, 0);
  layout->setSpacing(4);
  label_ = new QLabel(this);
  label_->setObjectName("openstreamUpdate");
  label_->setTextFormat(Qt::RichText);
  label_->setOpenExternalLinks(true);
  label_->setWordWrap(true);
  layout->addWidget(label_);
  enabled_ = new QCheckBox("Check for new versions", this);
  enabled_->setToolTip("Asks GitHub once a day. Nothing about you or this computer is sent.");
  enabled_->setChecked(settings().value("updates/enabled", true).toBool());
  layout->addWidget(enabled_);
  connect(enabled_, &QCheckBox::toggled, this, [this](bool on) {
    settings().setValue("updates/enabled", on);
    show_latest();
    check();
  });

  timer_ = new QTimer(this);
  timer_->setSingleShot(true);
  timer_->setTimerType(Qt::PreciseTimer);
  connect(timer_, &QTimer::timeout, this, &UpdateNotice::check);

  reply_ = new QFutureWatcher<QByteArray>(this);
  connect(reply_, &QFutureWatcher<QByteArray>::finished, this, [this] {
    checking_ = false;
    if (!reply_->isCanceled()) {
      const QString tag = QJsonDocument::fromJson(reply_->result()).object().value("tag_name").toString();
      // Offline or refused: keep what is known and try again tomorrow.
      if (is_newer_release(tag, "0.0.0")) settings().setValue("updates/latest", tag);
    }
    show_latest();
    check();
  });
  if (enabled_->isChecked()) timer_->start(1000);
  show_latest();
}

void UpdateNotice::check() {
  timer_->stop();
  if (!enabled_->isChecked() || checking_) return;
  auto store = settings();
  const qint64 now = QDateTime::currentSecsSinceEpoch();
  const qint64 since = now - store.value("updates/lastCheck", 0).toLongLong();
  if (since >= 0 && since < kSecondsPerDay) {
    timer_->start(static_cast<int>((kSecondsPerDay - since) * 1000));
    return;
  }
  store.setValue("updates/lastCheck", now);
  checking_ = true;
  QPromise<QByteArray> reply;
  reply.start();
  reply_->setFuture(reply.future());
  worker_ = std::async(std::launch::async, [reply = std::move(reply)]() mutable {
    reply.addResult(fetch_latest_release());
    reply.finish();
  });
}

void UpdateNotice::show_latest() {
  const QString tag = settings().value("updates/latest").toString();
  const bool newer = enabled_->isChecked() && is_newer_release(tag, OPENSTREAM_VERSION);
  // is_newer_release only accepts digits and dots, so the tag is safe as HTML.
  if (newer)
    label_->setText(QString("OpenStream %1 is out. "
                            "<a href=\"https://github.com/YashasVM/OpenStream/releases/latest\">Download it</a>")
                        .arg(tag));
  label_->setVisible(newer);
}
