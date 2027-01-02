#include "update-notice.hpp"
#include "https-request.hpp"
#include "update-version.hpp"

#include <QCheckBox>
#include <QDateTime>
#include <QFutureWatcher>
#include <QJsonDocument>
#include <QJsonObject>
#include <QLabel>
#include <QPromise>
#include <QSettings>
#include <QTimer>
#include <QVBoxLayout>

namespace {
constexpr int kSecondsPerDay = 86400;

QSettings settings() { return QSettings("OpenStream", "OpenStreamOBS"); }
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
    reply.addResult(https_request("https://api.github.com/repos/YashasVM/OpenStream/releases/latest").value_or(QByteArray()));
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
