#include "camera-overview.hpp"
#include "camera-link.hpp"
#include "camera-match.hpp"
#include "openstream-control-api.hpp"

#include <QComboBox>
#include <QHBoxLayout>
#include <QLabel>
#include <QPushButton>
#include <QSettings>
#include <QSignalBlocker>
#include <QSpinBox>
#include <QVBoxLayout>

namespace {
const QString kDot = QStringLiteral(" \u00b7 ");

QString describe(obs_source_t *source, const OpenStreamConnectionStatus &status) {
  const QString name = QString::fromUtf8(obs_source_get_name(source)).toHtmlEscaped();
  QStringList state;
  QStringList health;
  const char *color = "#8b949e";
  if (status.receiving) {
    color = "#3fb950";
    state << "Live";
    if (!status.phone.empty()) state << QString::fromStdString(status.phone).toHtmlEscaped();
    if (status.manual) state << "Manual SRT";
    else state << (status.phone_transport == "usb"       ? "USB"
                   : status.phone_transport == "hotspot" ? "Hotspot"
                                                         : "Wi-Fi");
    const auto link = openstream_camera_link(source);
    if (link.mbps) state << QString::number(*link.mbps, 'f', 1) + " Mbps";
    if (link.rtt_ms) health << QString("Round trip %1 ms").arg(*link.rtt_ms, 0, 'f', *link.rtt_ms < 10 ? 1 : 0);
    if (link.loss_percent) health << QString("Loss %1%").arg(*link.loss_percent, 0, 'f', 1);
    const auto phone = openstream_camera_safety(source);
    if (phone.percent)
      health << QString("Battery %1%").arg(*phone.percent) + (phone.charging.value_or(false) ? " charging" : "");
    if (phone.temperature) health << QString::number(*phone.temperature, 'f', 1) + QStringLiteral("\u00b0C");
    if (phone.tier == "hot" || phone.tier == "critical") {
      color = "#ff6262";
      health << "Too hot";
    }
  } else if (status.enabled) {
    color = "#d29922";
    state << (status.message.empty() ? QString("Waiting for a phone")
                                     : QString::fromStdString(status.message).toHtmlEscaped());
  } else {
    state << "Not connected";
  }
  QString text = QString("<span style=\"color:%1\">\u25cf</span> <b>%2</b><br>%3")
                     .arg(QString::fromLatin1(color), name, state.join(kDot));
  if (!health.isEmpty()) text += "<br>" + health.join(kDot);
  return text;
}
}  // namespace

CameraOverview::CameraOverview(QWidget *parent) : QWidget(parent) {
  auto *layout = new QVBoxLayout(this);
  layout->setContentsMargins(0, 0, 0, 0);
  layout->setSpacing(12);

  auto *buttons = new QHBoxLayout();
  connect_all_ = new QPushButton("Connect all", this);
  connect_all_->setObjectName("openstreamConnectAll");
  disconnect_all_ = new QPushButton("Disconnect all", this);
  disconnect_all_->setObjectName("openstreamDisconnectAll");
  buttons->addWidget(connect_all_);
  buttons->addWidget(disconnect_all_);
  layout->addLayout(buttons);
  connect(connect_all_, &QPushButton::clicked, this, [this] { set_all(true); });
  connect(disconnect_all_, &QPushButton::clicked, this, [this] { set_all(false); });

  auto *match_box = new QVBoxLayout();
  match_box->setSpacing(6);
  auto *ref_row = new QHBoxLayout();
  auto *ref_label = new QLabel("Reference", this);
  match_reference_ = new QComboBox(this);
  match_reference_->setObjectName("openstreamMatchReference");
  match_reference_->setAccessibleName("Reference camera for WB and exposure matching");
  match_reference_->setSizePolicy(QSizePolicy::Expanding, QSizePolicy::Fixed);
  ref_label->setBuddy(match_reference_);
  match_identify_ = new QPushButton("Identify", this);
  match_identify_->setObjectName("openstreamMatchIdentify");
  match_identify_->setToolTip("Flash OBS on the reference phone so you can confirm which camera it is");
  ref_row->addWidget(ref_label);
  ref_row->addWidget(match_reference_, 1);
  ref_row->addWidget(match_identify_);
  match_box->addLayout(ref_row);

  match_all_ = new QPushButton("Match WB & Exposure", this);
  match_all_->setObjectName("openstreamMatchAll");
  match_all_->setToolTip(QString::fromUtf8(camera_match::kNoColorCalibrationNotice));
  match_box->addWidget(match_all_);

  match_notice_ = new QLabel(QString::fromUtf8(camera_match::kNoColorCalibrationNotice), this);
  match_notice_->setObjectName("openstreamMatchNotice");
  match_notice_->setProperty("class", "text-muted");
  match_notice_->setWordWrap(true);
  match_box->addWidget(match_notice_);

  match_summary_ = new QLabel(this);
  match_summary_->setObjectName("openstreamMatchSummary");
  match_summary_->setTextFormat(Qt::PlainText);
  match_summary_->setWordWrap(true);
  match_summary_->hide();
  match_box->addWidget(match_summary_);
  layout->addLayout(match_box);

  connect(match_identify_, &QPushButton::clicked, this, [this] { identify_reference(); });
  connect(match_all_, &QPushButton::clicked, this, [this] { trigger_match(); });

  empty_ = new QLabel("Add an OpenStream source to a scene and it will show up here.", this);
  empty_->setWordWrap(true);
  layout->addWidget(empty_);
  rows_ = new QVBoxLayout();
  rows_->setSpacing(10);
  layout->addLayout(rows_);

  auto *budget_row = new QHBoxLayout();
  auto *budget_label = new QLabel("Shared Wi-Fi limit", this);
  budget_ = new QSpinBox(this);
  budget_->setObjectName("openstreamWifiBudget");
  budget_->setAccessibleName("Shared Wi-Fi limit");
  budget_->setRange(0, 500);
  budget_->setSuffix(" Mbps");
  budget_->setSpecialValueText("No limit");
  budget_->setToolTip("Split between all cameras on Wi-Fi or a hotspot. Cameras on USB are not limited.");
  budget_->setValue(QSettings("OpenStream", "OpenStreamOBS").value("overview/wifiBudgetMbps", 0).toInt());
  connect(budget_, &QSpinBox::editingFinished, this, [this] {
    QSettings("OpenStream", "OpenStreamOBS").setValue("overview/wifiBudgetMbps", budget_->value());
  });
  budget_label->setBuddy(budget_);
  budget_row->addWidget(budget_label, 1);
  budget_row->addWidget(budget_);
  layout->addLayout(budget_row);
  budget_note_ = new QLabel(this);
  budget_note_->setProperty("class", "text-muted");
  budget_note_->setWordWrap(true);
  layout->addWidget(budget_note_);
}

void CameraOverview::setMatchHandler(std::function<void(const QString &reference_uuid)> handler) {
  match_handler_ = std::move(handler);
}

void CameraOverview::showMatchSummary(const QString &summary) {
  if (match_summary_->text() != summary) match_summary_->setText(summary);
  match_summary_->setVisible(!summary.isEmpty());
}

void CameraOverview::set_all(bool connect) {
  obs_enum_sources(
      [](void *param, obs_source_t *source) {
        if (!openstream_is_camera_source(source)) return true;
        const bool start = *static_cast<bool *>(param);
        if (openstream_camera_connection_status(source).enabled == start) return true;
        if (start) openstream_start_camera_source(source);
        else openstream_stop_camera_source(source);
        return true;
      },
      &connect);
}

void CameraOverview::identify_reference() {
  const QString target_uuid = match_reference_->currentData().toString();
  if (target_uuid.isEmpty()) return;
  struct Find {
    QString uuid;
    bool sent = false;
  } req{target_uuid, false};
  obs_enum_sources(
      [](void *param, obs_source_t *source) {
        auto *f = static_cast<Find *>(param);
        if (!openstream_is_camera_source(source)) return true;
        const char *uuid = obs_source_get_uuid(source);
        if (uuid && QString::fromUtf8(uuid) == f->uuid) {
          f->sent = openstream_post_camera_command(source, "/identify", R"({"label":"OBS"})");
          return false;
        }
        return true;
      },
      &req);
  if (!req.sent) showMatchSummary("Could not identify the selected reference camera.");
}

void CameraOverview::trigger_match() {
  const QString ref_uuid = match_reference_->currentData().toString();
  if (ref_uuid.isEmpty()) {
    showMatchSummary("Connect at least two cameras to match white balance and exposure.");
    return;
  }
  if (match_handler_) {
    showMatchSummary("Matching white balance and exposure...");
    match_handler_(ref_uuid);
  }
}

void CameraOverview::refresh(const std::vector<obs_source_t *> &sources, bool render) {
  std::vector<OpenStreamConnectionStatus> states;
  int wireless = 0;
  int enabled = 0;
  const auto is_wireless = [](const OpenStreamConnectionStatus &state) {
    return state.receiving && !state.manual && state.phone_transport != "usb";
  };
  for (obs_source_t *source : sources) {
    states.push_back(openstream_camera_connection_status(source));
    enabled += states.back().enabled;
    wireless += is_wireless(states.back());
  }

  const int share = shared_video_kbps(budget_->value(), wireless);
  for (size_t i = 0; i < sources.size(); ++i) {
    openstream_set_bitrate_limit(sources[i], is_wireless(states[i]) ? share : 0);
    if (states[i].receiving && !states[i].manual) openstream_request_camera_status(sources[i]);
  }
  if (!render) return;

  QStringList ids;
  QStringList ref_entries;
  for (size_t i = 0; i < sources.size(); ++i) {
    const QString id = QString::fromUtf8(obs_source_get_uuid(sources[i]));
    ids << id;
    if (states[i].receiving && !states[i].manual) {
      QString label = QString::fromUtf8(obs_source_get_name(sources[i]));
      if (!states[i].phone.empty())
        label += QStringLiteral(" (%1)").arg(QString::fromStdString(states[i].phone));
      ref_entries << (id + QChar('\n') + label);
    }
  }
  if (ref_entries != shown_refs_) {
    shown_refs_ = ref_entries;
    const QString prev_uuid = match_reference_->currentData().toString();
    const QSignalBlocker block(match_reference_);
    match_reference_->clear();
    if (ref_entries.isEmpty()) {
      match_reference_->addItem("No connected cameras", QString());
    } else {
      for (const QString &entry : ref_entries) {
        const qsizetype split = entry.indexOf(QChar('\n'));
        match_reference_->addItem(entry.mid(split + 1), entry.left(split));
      }
      const int idx = match_reference_->findData(prev_uuid);
      if (idx >= 0) match_reference_->setCurrentIndex(idx);
    }
  }
  const int live_controllable = static_cast<int>(ref_entries.size());
  match_reference_->setEnabled(live_controllable > 0);
  match_identify_->setEnabled(live_controllable > 0);
  match_all_->setEnabled(live_controllable >= 2);
  const QString match_tip = live_controllable >= 2
      ? QString::fromUtf8(camera_match::kNoColorCalibrationNotice)
      : QStringLiteral("Connect at least two non-manual cameras to copy WB and exposure settings.");
  if (match_all_->toolTip() != match_tip) match_all_->setToolTip(match_tip);

  if (ids != shown_) {
    shown_ = ids;
    labels_.clear();
    while (auto *item = rows_->takeAt(0)) {
      delete item->widget();
      delete item;
    }
    for (const QString &id : ids) {
      auto *row = new QLabel(this);
      row->setTextFormat(Qt::RichText);
      row->setWordWrap(true);
      row->setMinimumWidth(40);
      rows_->addWidget(row);
      labels_.insert(id, row);
    }
  }

  for (size_t i = 0; i < sources.size(); ++i) {
    const QString text = describe(sources[i], states[i]);
    auto *row = labels_.value(ids[static_cast<qsizetype>(i)]);
    if (row->text() != text) row->setText(text);
  }

  empty_->setVisible(sources.empty());
  connect_all_->setEnabled(enabled < static_cast<int>(sources.size()));
  disconnect_all_->setEnabled(enabled > 0);
  budget_note_->setVisible(share > 0);
  if (share > 0) {
    const QString note = QString("%1 Mbps of video for each of %2 wireless camera%3")
                             .arg(share / 1000.0, 0, 'f', 1).arg(wireless).arg(wireless == 1 ? "" : "s");
    if (budget_note_->text() != note) budget_note_->setText(note);
  }
}
