#include "camera-overview.hpp"
#include "camera-link.hpp"
#include "openstream-control-api.hpp"

#include <QHBoxLayout>
#include <QLabel>
#include <QPushButton>
#include <QSettings>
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
                   : status.phone_transport == "usb_adb" ? "USB (ADB)"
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

void CameraOverview::refresh(const std::vector<obs_source_t *> &sources, bool render) {
  std::vector<OpenStreamConnectionStatus> states;
  int wireless = 0;
  int enabled = 0;
  const auto is_wireless = [](const OpenStreamConnectionStatus &state) {
    return state.receiving && !state.manual && state.phone_transport != "usb" &&
           state.phone_transport != "usb_adb";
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
  for (auto *source : sources) ids << QString::fromUtf8(obs_source_get_uuid(source));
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
  if (share > 0)
    budget_note_->setText(QString("%1 Mbps of video for each of %2 wireless camera%3")
                              .arg(share / 1000.0, 0, 'f', 1).arg(wireless).arg(wireless == 1 ? "" : "s"));
}
