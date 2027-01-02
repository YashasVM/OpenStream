#include "user-count.hpp"
#include "https-request.hpp"
#include "user-count-message.hpp"

#include <QCheckBox>
#include <QDateTime>
#include <QFont>
#include <QFrame>
#include <QHBoxLayout>
#include <QLabel>
#include <QPushButton>
#include <QSettings>
#include <QSignalBlocker>
#include <QVBoxLayout>

#include <chrono>

namespace {
constexpr int kRetrySeconds = 3600;
constexpr char kAddress[] = "https://openstream-count.yash0.in/v1/count";
#ifdef _WIN32
constexpr char kSystem[] = "windows";
#else
constexpr char kSystem[] = "linux";
#endif

QSettings settings() { return QSettings("OpenStream", "OpenStreamOBS"); }
}  // namespace

UserCount::UserCount(QWidget *parent) : QWidget(parent) {
  auto *layout = new QVBoxLayout(this);
  layout->setContentsMargins(0, 0, 0, 0);

  auto *card = new QFrame(this);
  card->setFrameShape(QFrame::StyledPanel);
  question_ = card;
  auto *question_layout = new QVBoxLayout(card);
  question_layout->setContentsMargins(14, 12, 14, 14);
  question_layout->setSpacing(8);
  auto *title = new QLabel("Can I count you in?", card);
  QFont font = title->font();
  font.setBold(true);
  font.setPointSizeF(font.pointSizeF() * 1.25);
  title->setFont(font);
  title->setWordWrap(true);
  question_layout->addWidget(title);
  auto *text = new QLabel(
      "OpenStream is free, and I can't see how many people use it. Say yes to add 1 to a public count on "
      "days you stream.", card);
  text->setWordWrap(true);
  question_layout->addWidget(text);
  auto *details = new QLabel(
      "Sends the plugin version and Windows or Linux. No ID, and nothing about you or your video. "
      "<a href=\"https://openstream-count.yash0.in/\">See what is sent</a>", card);
  details->setProperty("class", "text-muted");
  details->setTextFormat(Qt::RichText);
  details->setOpenExternalLinks(true);
  details->setWordWrap(true);
  question_layout->addWidget(details);
  auto *buttons = new QHBoxLayout();
  auto *no = new QPushButton("No thanks", question_);
  no->setObjectName("openstreamCountNo");
  auto *yes = new QPushButton("Count me in", question_);
  yes->setObjectName("openstreamCountYes");
  buttons->setSpacing(8);
  buttons->addWidget(no);
  buttons->addWidget(yes);
  question_layout->addLayout(buttons);
  layout->addWidget(question_);
  connect(no, &QPushButton::clicked, this, [this] { answer(false); });
  connect(yes, &QPushButton::clicked, this, [this] { answer(true); });

  enabled_ = new QCheckBox("Count me as a user", this);
  enabled_->setToolTip(
      "Adds 1 to a public count on days you stream. Sends the plugin version, Windows or Linux, and whether "
      "it is your first stream of the day, week, month, or ever. No ID.\nhttps://openstream-count.yash0.in/");
  enabled_->setChecked(settings().value("count/enabled", false).toBool());
  layout->addWidget(enabled_);
  connect(enabled_, &QCheckBox::toggled, this, [this](bool on) { answer(on); });
  last_ = QDate::fromString(settings().value("count/lastDay").toString(), Qt::ISODate);
  show_state();
}

void UserCount::answer(bool yes) {
  settings().setValue("count/enabled", yes);
  show_state();
}

void UserCount::show_state() {
  const auto store = settings();
  // Ask once, and only after OpenStream has been useful.
  const bool ask = was_live_ && !store.contains("count/enabled");
  const QSignalBlocker blocker(enabled_);
  enabled_->setChecked(store.value("count/enabled", false).toBool());
  question_->setVisible(ask);
  enabled_->setVisible(!ask);
}

void UserCount::camera_live() {
  if (!was_live_) {
    was_live_ = true;
    show_state();
  }
  const auto now = QDateTime::currentDateTimeUtc();
  if (reply_.valid()) {
    if (reply_.wait_for(std::chrono::seconds(0)) != std::future_status::ready) return;
    if (reply_.get()) {
      last_ = sent_;
      settings().setValue("count/lastDay", last_.toString(Qt::ISODate));
    } else retry_at_ = now.toSecsSinceEpoch() + kRetrySeconds;
  }
  if (!enabled_->isChecked() || now.toSecsSinceEpoch() < retry_at_) return;
  const auto message = user_count_message(last_, now.date(), OPENSTREAM_VERSION, kSystem);
  if (message.isEmpty()) return;
  sent_ = now.date();
  reply_ = std::async(std::launch::async, [message] { return https_request(kAddress, message).has_value(); });
}
