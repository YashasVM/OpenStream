#include "openstream-control-api.hpp"
#include "multicam-batch.hpp"

#include <obs-frontend-api.h>

#include <QByteArray>
#include <QAbstractButton>
#include <QButtonGroup>
#include <QComboBox>
#include <QCheckBox>
#include <QSpinBox>
#include <QJsonArray>
#include <QDoubleSpinBox>
#include <QFormLayout>
#include <QFrame>
#include <QGroupBox>
#include <QHBoxLayout>
#include <QLabel>
#include <QLineEdit>
#include <QJsonDocument>
#include <QJsonObject>
#include <QPushButton>
#include <QSignalBlocker>
#include <QSizePolicy>
#include <QSlider>
#include <QScrollArea>
#include <QToolButton>
#include <QTimer>
#include <QVBoxLayout>
#include <QWidget>

#include <vector>
#include <algorithm>
#include <cmath>

namespace {
constexpr int kSourceRefreshMs = 1500;

class OpenStreamDock final : public QWidget {
 public:
  OpenStreamDock() {
    setObjectName("OpenStreamCameraControl");
    setMinimumSize(180, 120);
    setSizePolicy(QSizePolicy::Expanding, QSizePolicy::Expanding);

    auto *outer = new QVBoxLayout(this);
    outer->setContentsMargins(0, 0, 0, 0);
    auto *scroll = new QScrollArea(this);
    scroll->setObjectName("openstreamControlsScroll");
    scroll->setWidgetResizable(true);
    scroll->setMinimumSize(0, 0);
    scroll->setSizePolicy(QSizePolicy::Ignored, QSizePolicy::Ignored);
    scroll->setFrameShape(QFrame::NoFrame);
    auto *content = new QWidget(scroll);
    auto *layout = new QVBoxLayout(content);
    layout->setSizeConstraint(QLayout::SetMinAndMaxSize);
    scroll->setWidget(content);
    outer->addWidget(scroll);
    layout->setContentsMargins(6, 6, 6, 6);
    layout->setSpacing(4);
    auto *version = new QLabel(QStringLiteral("OpenStream OBS v") +
                               QStringLiteral(OPENSTREAM_VERSION), this);
    version->setObjectName("openstreamPluginVersion");
    version->setAlignment(Qt::AlignRight);
    version->setEnabled(false);

    auto *overview_group = new QGroupBox("Multi-Cam Overview", this);
    overview_group->setObjectName("openstreamMultiCamOverview");
    auto *overview_layout = new QVBoxLayout(overview_group);
    overview_layout->setContentsMargins(8, 8, 8, 8);
    overview_layout->setSpacing(5);

    auto *batch_conn_row = new QHBoxLayout();
    batch_conn_row->setSpacing(4);
    connect_all_ = new QPushButton("Connect All", overview_group);
    connect_all_->setObjectName("openstreamConnectAll");
    connect_all_->setToolTip("Connect all OpenStream camera sources");
    disconnect_all_ = new QPushButton("Disconnect All", overview_group);
    disconnect_all_->setObjectName("openstreamDisconnectAll");
    disconnect_all_->setToolTip("Disconnect all OpenStream camera sources");
    batch_conn_row->addWidget(connect_all_);
    batch_conn_row->addWidget(disconnect_all_);
    overview_layout->addLayout(batch_conn_row);

    auto *batch_pro_row = new QHBoxLayout();
    batch_pro_row->setSpacing(4);
    batch_match_wb_exp_ = new QPushButton("Match WB & Exp", overview_group);
    batch_match_wb_exp_->setObjectName("openstreamBatchMatchWbExp");
    batch_match_wb_exp_->setToolTip(
        "Copy white balance, EV exposure, and AE/AWB lock from the selected camera to all other connected cameras");
    batch_lock_ae_awb_ = new QPushButton("Lock All AE/AWB", overview_group);
    batch_lock_ae_awb_->setObjectName("openstreamBatchLockAeAwb");
    batch_lock_ae_awb_->setToolTip(
        "Lock or unlock exposure and white balance across all connected cameras");
    batch_pro_row->addWidget(batch_match_wb_exp_);
    batch_pro_row->addWidget(batch_lock_ae_awb_);
    overview_layout->addLayout(batch_pro_row);

    batch_status_ = new QLabel(overview_group);
    batch_status_->setObjectName("openstreamBatchStatus");
    batch_status_->setWordWrap(true);
    batch_status_->setVisible(false);
    overview_layout->addWidget(batch_status_);

    overview_cards_widget_ = new QWidget(overview_group);
    overview_cards_widget_->setObjectName("openstreamOverviewList");
    overview_cards_layout_ = new QVBoxLayout(overview_cards_widget_);
    overview_cards_layout_->setContentsMargins(0, 0, 0, 0);
    overview_cards_layout_->setSpacing(4);
    overview_layout->addWidget(overview_cards_widget_);
    layout->addWidget(overview_group);

    connect(connect_all_, &QPushButton::clicked, this, [this] { connectAllSources(); });
    connect(disconnect_all_, &QPushButton::clicked, this, [this] { disconnectAllSources(); });
    connect(batch_match_wb_exp_, &QPushButton::clicked, this,
            [this] { batchMatchWhiteBalanceAndExposure(); });
    connect(batch_lock_ae_awb_, &QPushButton::clicked, this,
            [this] { batchToggleAeAwbLock(); });

    auto *connection_group = new QGroupBox("Connection", this);
    auto *connection_form = new QFormLayout(connection_group);
    connection_form->setContentsMargins(8, 8, 8, 8);
    connection_form->setVerticalSpacing(4);
    connection_form->setRowWrapPolicy(QFormLayout::WrapLongRows);
    connection_form->setFieldGrowthPolicy(QFormLayout::AllNonFixedFieldsGrow);
    source_selector_ = new QComboBox(this);
    source_selector_->setSizeAdjustPolicy(QComboBox::AdjustToMinimumContentsLengthWithIcon);
    source_selector_->setMinimumContentsLength(12);
    source_selector_->setObjectName("openstreamDeviceSelector");
    source_selector_->setAccessibleName("OpenStream source");
    connection_form->addRow("Source", source_selector_);
    phone_selector_ = new QComboBox(this);
    phone_selector_->setSizeAdjustPolicy(QComboBox::AdjustToMinimumContentsLengthWithIcon);
    phone_selector_->setMinimumContentsLength(12);
    phone_selector_->setObjectName("openstreamPhoneSelector");
    phone_selector_->setAccessibleName("OpenStream phone");
    connection_form->addRow("Phone", phone_selector_);

    status_ = new QLabel("No OpenStream source", this);
    status_->setObjectName("openstreamStatus");
    status_->setWordWrap(true);
    status_->setTextInteractionFlags(Qt::TextSelectableByMouse);
    status_->setSizePolicy(QSizePolicy::Ignored, QSizePolicy::Preferred);
    status_->setMinimumWidth(100);


    name_ = new QLineEdit(this);
    name_->setObjectName("openstreamSourceName");
    name_->setAccessibleName("OpenStream source name");
    name_->setMaxLength(128);
    name_->setPlaceholderText("Name this source");
    connection_form->addRow("Source name", name_);
    connect(name_, &QLineEdit::editingFinished, this,
            [this] { renameSelectedSource(); });

    auto *connection = new QHBoxLayout();
    test_connect_ = new QPushButton("Connect", this);
    test_connect_->setObjectName("openstreamTestConnect");
    test_connect_->setToolTip("Test the connection and connect the selected phone");
    disconnect_ = new QPushButton("Disconnect", this);
    disconnect_->setObjectName("openstreamDisconnect");
    disconnect_->setToolTip("Disconnect and release the phone for another source");
    connection->addWidget(test_connect_);
    connection->addWidget(disconnect_);
    connection_form->addRow(connection);
    connection_form->addRow(status_);
    temperature_ = new QLabel("Battery temperature: unavailable", this);
    temperature_->setWordWrap(true);
    connection_form->addRow(temperature_);
    layout->addWidget(connection_group);

    auto *lens_group = new QGroupBox("Lens selection", this);
    auto *lens_layout = new QVBoxLayout(lens_group);
    lens_layout->setContentsMargins(8, 8, 8, 8);
    lens_layout->setSpacing(5);
    lens_scroll_ = new QScrollArea(this);
    lens_scroll_->setObjectName("openstreamLensOptions");
    lens_scroll_->setWidgetResizable(true);
    lens_scroll_->setFrameShape(QFrame::NoFrame);
    lens_scroll_->setHorizontalScrollBarPolicy(Qt::ScrollBarAsNeeded);
    lens_scroll_->setVerticalScrollBarPolicy(Qt::ScrollBarAlwaysOff);
    lens_scroll_->setSizePolicy(QSizePolicy::Expanding, QSizePolicy::Fixed);
    lens_scroll_->setFixedHeight(44);
    lens_buttons_widget_ = new QWidget(lens_scroll_);
    lens_buttons_layout_ = new QHBoxLayout(lens_buttons_widget_);
    lens_buttons_layout_->setContentsMargins(0, 0, 0, 0);
    lens_buttons_layout_->setSpacing(4);
    lens_scroll_->setWidget(lens_buttons_widget_);
    lens_layout->addWidget(lens_scroll_);

    // These calls only publish into the source's bounded, coalescing slots.
    // Network work and worker joins stay outside the OBS UI thread.
    connect(test_connect_, &QPushButton::clicked, this, [this] {
      obs_source_t *source = currentSource();
      if (!source) {
        showNoSource();
        return;
      }
      const bool queued = openstream_start_camera_source(source);
      status_->setText(queued ? "Connection test queued in background..."
                              : "Could not queue the connection test.");
    });
    connect(disconnect_, &QPushButton::clicked, this, [this] {
      obs_source_t *source = currentSource();
      if (!source) {
        showNoSource();
        return;
      }
      const bool queued = openstream_stop_camera_source(source);
      status_->setText(queued ? "Disconnect queued; phone release is in progress..."
                              : "Could not queue the disconnect.");
    });

    auto *zoom_row = new QHBoxLayout();
    zoom_value_ = new QLabel("1.0×", this);
    zoom_value_->setObjectName("openstreamZoomValue");
    zoom_ = new QSlider(Qt::Horizontal, this);
    zoom_->setObjectName("openstreamZoom");
    zoom_->setAccessibleName("Camera zoom");
    zoom_->setRange(10, 100);
    zoom_->setSingleStep(1);
    zoom_->setPageStep(5);
    zoom_->setTracking(true);
    zoom_send_timer_ = new QTimer(this);
    zoom_send_timer_->setInterval(75);
    zoom_row->addWidget(new QLabel("Zoom", lens_group));
    zoom_row->addWidget(zoom_, 1);
    zoom_row->addWidget(zoom_value_);
    lens_layout->addLayout(zoom_row);
    connect(zoom_, &QSlider::valueChanged, this, [this](int value) {
      zoom_value_->setText(QString::number(value / 10.0, 'f', 1) + QChar(0x00d7));
      if (!zoom_send_timer_->isActive()) zoom_send_timer_->start();
    });
    connect(zoom_send_timer_, &QTimer::timeout, this, [this] {
      sendCurrentZoom();
      if (!zoom_->isSliderDown()) zoom_send_timer_->stop();
    });
    connect(zoom_, &QSlider::sliderReleased, this, [this] {
      zoom_send_timer_->stop();
      sendCurrentZoom();
    });

    layout->addWidget(lens_group);

    auto *controls_group = new QGroupBox("Camera controls", this);
    auto *controls_layout = new QVBoxLayout(controls_group);
    controls_layout->setContentsMargins(8, 8, 8, 8);
    controls_layout->setSpacing(5);

    auto *torch_row = new QHBoxLayout();
    torch_on_ = new QPushButton("Torch on", this);
    torch_on_->setObjectName("openstreamTorchOn");
    torch_off_ = new QPushButton("Torch off", this);
    torch_off_->setObjectName("openstreamTorchOff");
    identify_ = new QPushButton("Identify", this);
    identify_->setObjectName("openstreamIdentify");
    torch_status_ = new QLabel("Torch status unavailable", this);
    torch_status_->setObjectName("openstreamTorchStatus");
    torch_row->addWidget(torch_on_);
    torch_row->addWidget(torch_off_);

    controls_layout->addLayout(torch_row);
    torch_status_->setWordWrap(true);
    controls_layout->addWidget(torch_status_);
    torch_row->addWidget(identify_);
    identify_->setToolTip("Show OBS on the selected phone to identify it");
    connect(torch_on_, &QPushButton::clicked, this, [this] {
      send("/torch", R"({"enabled":true})");
    });
    connect(torch_off_, &QPushButton::clicked, this, [this] {
      send("/torch", R"({"enabled":false})");
    });
    connect(identify_, &QPushButton::clicked, this, [this] {
      send("/identify", R"({"label":"OBS"})");
    });

    auto *pro = new QFormLayout();
    exposure_ = new QSpinBox(this);
    exposure_->setAccessibleName("Exposure compensation steps");
    pro->addRow("Exposure steps", exposure_);
    connect(exposure_, &QSpinBox::valueChanged, this, [this](int value) {
      sendPro({{"command", "exposure"}, {"value", value}});
    });
    ae_lock_ = new QCheckBox("Lock exposure", this);
    awb_lock_ = new QCheckBox("Lock white balance", this);
    focus_lock_ = new QCheckBox("Lock focus", this);
    for (auto pair : {std::make_pair(ae_lock_, "aeLock"), std::make_pair(awb_lock_, "awbLock"), std::make_pair(focus_lock_, "focusLock")}) {
      pro->addRow(pair.first);
      connect(pair.first, &QCheckBox::toggled, this, [this, command = pair.second](bool enabled) {
        sendPro({{"command", command}, {"enabled", enabled}});
      });
    }
    white_balance_ = new QComboBox(this);
    white_balance_->setAccessibleName("White balance preset");
    pro->addRow("White balance", white_balance_);
    connect(white_balance_, &QComboBox::activated, this, [this](int index) {
      sendPro({{"command", "whiteBalance"}, {"mode", white_balance_->itemData(index).toInt()}});
    });
    focus_x_ = new QDoubleSpinBox(this);
    focus_y_ = new QDoubleSpinBox(this);
    for (auto *coordinate : {focus_x_, focus_y_}) { coordinate->setRange(0, 1); coordinate->setSingleStep(.05); coordinate->setValue(.5); }
    focus_x_->setAccessibleName("Focus sensor horizontal coordinate");
    focus_y_->setAccessibleName("Focus sensor vertical coordinate");
    pro->addRow("Focus sensor X", focus_x_);
    pro->addRow("Focus sensor Y", focus_y_);
    focus_at_ = new QPushButton("Focus at point", this);
    pro->addRow(focus_at_);
    connect(focus_at_, &QPushButton::clicked, this, [this] {
      sendPro({{"command", "focus"}, {"x", focus_x_->value()}, {"y", focus_y_->value()}});
    });
    manual_focus_ = new QDoubleSpinBox(this);
    manual_focus_->setAccessibleName("Manual focus diopters");
    manual_focus_->setDecimals(2);
    pro->addRow("Focus diopters", manual_focus_);
    manual_focus_apply_ = new QPushButton("Apply manual focus", this);
    pro->addRow(manual_focus_apply_);
    connect(manual_focus_apply_, &QPushButton::clicked, this, [this] {
      sendPro({{"command", "manualFocus"}, {"diopters", manual_focus_->value()}});
    });
    shutter_ = new QDoubleSpinBox(this);
    shutter_->setAccessibleName("Manual shutter milliseconds");
    shutter_->setDecimals(3);
    iso_ = new QSpinBox(this);
    iso_->setAccessibleName("Manual ISO");
    pro->addRow("Shutter ms", shutter_);
    pro->addRow("ISO", iso_);
    manual_exposure_apply_ = new QPushButton("Apply manual exposure", this);
    pro->addRow(manual_exposure_apply_);
    connect(manual_exposure_apply_, &QPushButton::clicked, this, [this] {
      sendPro({{"command", "manualExposure"}, {"exposureTimeNs", std::round(shutter_->value() * 1000000)}, {"sensitivityIso", iso_->value()}});
    });
    auto *reset = new QPushButton("Restore automatic camera", this);
    pro->addRow(reset);
    connect(reset, &QPushButton::clicked, this, [this] { sendPro({{"command", "reset"}}); });
    controls_layout->addLayout(pro);

    layout->addWidget(controls_group);

    auto *sync_group = new QGroupBox("Multi-Cam Sync", this);
    auto *sync_form = new QFormLayout(sync_group);
    sync_form->setContentsMargins(8, 8, 8, 8);
    sync_form->setVerticalSpacing(4);
    sync_form->setRowWrapPolicy(QFormLayout::WrapLongRows);
    sync_form->setFieldGrowthPolicy(QFormLayout::AllNonFixedFieldsGrow);

    auto_align_sync_ = new QCheckBox("Auto-align multi-cam sync", this);
    auto_align_sync_->setObjectName("openstreamAutoAlignSync");
    auto_align_sync_->setToolTip(
        "Align active OpenStream cameras to a common bounded target latency.");
    auto_align_sync_->setChecked(openstream_get_multicam_auto_align());
    sync_form->addRow(auto_align_sync_);
    connect(auto_align_sync_, &QCheckBox::toggled, this, [this](bool enabled) {
      openstream_set_multicam_auto_align(enabled);
      refreshSyncState(currentSource());
    });

    sync_manual_offset_ = new QSpinBox(this);
    sync_manual_offset_->setObjectName("openstreamSyncManualOffset");
    sync_manual_offset_->setAccessibleName("Manual sync offset milliseconds");
    sync_manual_offset_->setRange(-250, 500);
    sync_manual_offset_->setSingleStep(5);
    sync_manual_offset_->setSuffix(" ms");
    sync_manual_offset_->setToolTip(
        "Fine-tune per-camera sync delay on top of multi-cam auto-alignment.");
    sync_form->addRow("Manual offset", sync_manual_offset_);
    connect(sync_manual_offset_, &QSpinBox::valueChanged, this, [this](int value) {
      obs_source_t *source = currentSource();
      if (!source) return;
      openstream_set_camera_sync_manual_offset(source, value);
      refreshSyncState(source);
    });

    sync_latency_ = new QLabel("Measured latency: waiting for stream", this);
    sync_latency_->setObjectName("openstreamSyncLatency");
    sync_latency_->setWordWrap(true);
    sync_form->addRow(sync_latency_);

    sync_offset_ = new QLabel("Applied offset: 0 ms", this);
    sync_offset_->setObjectName("openstreamSyncOffset");
    sync_offset_->setWordWrap(true);
    sync_form->addRow(sync_offset_);

    layout->addWidget(sync_group);

    auto *budget_group = new QGroupBox("Wi-Fi Bandwidth Budget", this);
    budget_group->setObjectName("openstreamWifiBudgetGroup");
    auto *budget_form = new QFormLayout(budget_group);
    budget_form->setContentsMargins(8, 8, 8, 8);
    budget_form->setVerticalSpacing(4);
    budget_form->setRowWrapPolicy(QFormLayout::WrapLongRows);
    budget_form->setFieldGrowthPolicy(QFormLayout::AllNonFixedFieldsGrow);
    wifi_budget_enabled_ = new QCheckBox("Auto-balance multi-cam Wi-Fi", this);
    wifi_budget_enabled_->setObjectName("openstreamWifiBudgetEnabled");
    wifi_budget_enabled_->setToolTip(
        "Coordinates per-camera Wi-Fi bitrate caps when 2+ wireless cameras stream simultaneously. "
        "Verified USB-tethered cameras remain exempt.");
    wifi_budget_enabled_->setChecked(openstream_wifi_budget_enabled());
    budget_form->addRow(wifi_budget_enabled_);

    wifi_budget_total_mbps_ = new QSpinBox(this);
    wifi_budget_total_mbps_->setObjectName("openstreamWifiBudgetTotalMbps");
    wifi_budget_total_mbps_->setAccessibleName("Total Wi-Fi bandwidth budget in Mbps");
    wifi_budget_total_mbps_->setRange(0, 100);
    wifi_budget_total_mbps_->setSpecialValueText("Auto (24/30/32 Mbps)");
    wifi_budget_total_mbps_->setSuffix(" Mbps");
    wifi_budget_total_mbps_->setValue(openstream_wifi_budget_total_mbps());
    wifi_budget_total_mbps_->setToolTip(
        "Total shared Wi-Fi bitrate budget. Set to Auto for 24 Mbps (2 cams), 30 Mbps (3 cams), "
        "or 32 Mbps (4+ cams). Manual values below 8 Mbps clamp to 8 Mbps.");
    budget_form->addRow("Total Wi-Fi cap", wifi_budget_total_mbps_);

    wifi_budget_summary_ = new QLabel("No active Wi-Fi cameras", this);
    wifi_budget_summary_->setObjectName("openstreamWifiBudgetSummary");
    wifi_budget_summary_->setWordWrap(true);
    wifi_budget_summary_->setTextInteractionFlags(Qt::TextSelectableByMouse);
    wifi_budget_summary_->setSizePolicy(QSizePolicy::Ignored, QSizePolicy::Preferred);
    wifi_budget_summary_->setMinimumWidth(100);
    budget_form->addRow(wifi_budget_summary_);

    connect(wifi_budget_enabled_, &QCheckBox::toggled, this, [this](bool enabled) {
      openstream_set_wifi_budget_enabled(enabled);
      refreshWifiBudget();
    });
    connect(wifi_budget_total_mbps_, &QSpinBox::valueChanged, this, [this](int value) {
      if (value > 0 && value < 8) {
        QSignalBlocker blocker(wifi_budget_total_mbps_);
        wifi_budget_total_mbps_->setValue(8);
        value = 8;
      }
      openstream_set_wifi_budget_total_mbps(value);
      refreshWifiBudget();
    });
    layout->addWidget(budget_group);

    layout->addStretch();
    layout->addWidget(version);

    connect(source_selector_, &QComboBox::currentIndexChanged, this,
            [this](int) { updateSelectedSource(true); });
    connect(phone_selector_, &QComboBox::currentIndexChanged, this,
            [this](int index) {
              obs_source_t *source = currentSource();
              if (!source || index < 0) return;
              const QByteArray id = phone_selector_->itemData(index).toString().toUtf8();
              if (openstream_select_camera_phone(source, id.constData())) {
                status_->setText("Phone selected; press Connect to bind it.");
              }
            });
    refresh_ = new QTimer(this);
    refresh_->setInterval(kSourceRefreshMs);
    connect(refresh_, &QTimer::timeout, this,
            [this] { refreshSources(); });
    refresh_->start();
    refreshSources();
  }

  ~OpenStreamDock() override { releaseSources(); }

 private:
  void showNoSource() {
    status_->setText("Add an OpenStream source in OBS first.");
  }

  void sendCurrentZoom() {
    const QByteArray body = QByteArray("{\"value\":") +
    QByteArray::number(zoom_->value() / 10.0, 'f', 1) + "}";
    send("/zoom", body.constData());
    if (!zoom_->isSliderDown()) {
      if (obs_source_t *source = currentSource()) {
        openstream_request_camera_status(source);
      }
    }
  }

  void renameSelectedSource() {
    obs_source_t *source = currentSource();
    if (!source) {
      showNoSource();
      return;
    }

    const QString name = name_->text().trimmed();
    if (name.isEmpty()) {
      name_->setText(QString::fromUtf8(obs_source_get_name(source)));
      status_->setText("Source name cannot be empty.");
      return;
    }

    const QByteArray utf8_name = name.toUtf8();
    obs_source_set_name(source, utf8_name.constData());
    openstream_set_camera_label(source, utf8_name.constData());
    const int index = source_selector_->currentIndex();
    if (index >= 0) {
      QSignalBlocker blocker(source_selector_);
      source_selector_->setItemText(index, name);
    }
    refreshMultiCamOverview();
    status_->setText("Source name saved.");
  }

  void send(const char *path, const char *body) {
    obs_source_t *source = currentSource();
    if (!source) {
      showNoSource();
      return;
    }
    const bool queued = openstream_post_camera_command(source, path, body);
    if (queued) openstream_request_camera_status(source);
    status_->setText(queued ? "Command queued in background."
                            : "Camera is not connected.");
  }

  obs_source_t *currentSource() const {
    const int index = source_selector_->currentIndex();
    if (index < 0 || index >= static_cast<int>(sources_.size())) return nullptr;
    return sources_[static_cast<size_t>(index)];
  }

  void releaseSources() {
    for (obs_source_t *source : sources_) obs_source_release(source);
    sources_.clear();
  }

  void updateSelectedSource(bool replace_name) {
    obs_source_t *source = currentSource();
    const bool available = source != nullptr;
    source_selector_->setEnabled(!sources_.empty());
    name_->setEnabled(available);
    test_connect_->setEnabled(available);
    disconnect_->setEnabled(available);
    zoom_->setEnabled(available);
    zoom_value_->setEnabled(available);
    torch_on_->setEnabled(available);
    torch_off_->setEnabled(available);
    identify_->setEnabled(available);
    lens_scroll_->setEnabled(false);

    if (!source) {
      phone_selector_->clear();
      phone_selector_->setEnabled(false);
      refreshTorchState(nullptr);
      refreshLensSelector(nullptr);
      refreshSyncState(nullptr);
      if (!name_->hasFocus()) name_->clear();
      if (sources_.size() > 1) {
        status_->setText("Select an OpenStream source.");
      } else {
        showNoSource();
      }
      return;
    }

    refreshPhones(source);
    openstream_request_camera_status(source);
    refreshLensSelector(source);
    refreshTorchState(source);
    refreshSyncState(source);

    if (replace_name || !name_->hasFocus()) {
      QSignalBlocker blocker(name_);
      name_->setText(QString::fromUtf8(obs_source_get_name(source)));
    }
    status_->setText(QString::fromUtf8(openstream_source_status(source)));
    syncOverviewSelection();
  }

  void setBatchStatus(const QString &message) {
    batch_status_->setText(message);
    batch_status_->setVisible(!message.isEmpty());
  }

  void connectAllSources() {
    if (sources_.empty()) {
      showNoSource();
      setBatchStatus("No OpenStream sources to connect.");
      return;
    }
    int queued = 0;
    for (obs_source_t *source : sources_) {
      if (openstream_start_camera_source(source)) ++queued;
    }
    setBatchStatus(QString("Connect queued for %1 of %2 camera(s).")
                       .arg(queued)
                       .arg(static_cast<int>(sources_.size())));
  }

  void disconnectAllSources() {
    if (sources_.empty()) {
      showNoSource();
      setBatchStatus("No OpenStream sources to disconnect.");
      return;
    }
    int queued = 0;
    for (obs_source_t *source : sources_) {
      if (openstream_stop_camera_source(source)) ++queued;
    }
    setBatchStatus(QString("Disconnect queued for %1 of %2 camera(s).")
                       .arg(queued)
                       .arg(static_cast<int>(sources_.size())));
  }

  void batchMatchWhiteBalanceAndExposure() {
    obs_source_t *ref = currentSource();
    if (!ref) {
      showNoSource();
      setBatchStatus("Select a connected reference camera first.");
      return;
    }
    const QJsonObject ref_state =
        QJsonDocument::fromJson(openstream_camera_pro_state(ref)).object();
    if (ref_state.isEmpty()) {
      setBatchStatus("Reference camera controls are not ready yet.");
      return;
    }

    int matched_cameras = 0;
    int target_candidates = 0;
    for (obs_source_t *target : sources_) {
      if (!target || target == ref) continue;
      OpenStreamCameraTelemetry telemetry{};
      if (!openstream_camera_telemetry(target, &telemetry) || !telemetry.has_active_phone) {
        continue;
      }
      ++target_candidates;
      const QJsonObject target_state =
          QJsonDocument::fromJson(openstream_camera_pro_state(target)).object();
      const auto commands =
          openstream::build_batch_wb_exposure_match_commands(ref_state, target_state);
      bool any_queued = false;
      for (const QByteArray &payload : commands) {
        if (openstream_post_camera_command(target, "/camera", payload.constData())) {
          any_queued = true;
        }
      }
      if (any_queued) {
        openstream_request_camera_status(target);
        ++matched_cameras;
      }
    }

    if (target_candidates == 0) {
      setBatchStatus("No other connected cameras to match.");
      return;
    }
    const char *raw_ref_name = obs_source_get_name(ref);
    const QString ref_name =
        raw_ref_name && raw_ref_name[0] ? QString::fromUtf8(raw_ref_name) : QStringLiteral("reference");
    setBatchStatus(QString("Matched WB & exposure from %1 to %2 of %3 camera(s).")
                       .arg(ref_name)
                       .arg(matched_cameras)
                       .arg(target_candidates));
  }

  void batchToggleAeAwbLock() {
    std::vector<QJsonObject> connected_states;
    std::vector<obs_source_t *> connected_sources;
    for (obs_source_t *source : sources_) {
      OpenStreamCameraTelemetry telemetry{};
      if (!openstream_camera_telemetry(source, &telemetry) || !telemetry.has_active_phone) {
        continue;
      }
      const QJsonObject state =
          QJsonDocument::fromJson(openstream_camera_pro_state(source)).object();
      if (!state.isEmpty()) {
        connected_states.push_back(state);
        connected_sources.push_back(source);
      }
    }
    if (connected_sources.empty()) {
      setBatchStatus("No connected cameras with lock support.");
      return;
    }

    const bool should_lock = !openstream::all_cameras_ae_awb_locked(connected_states);
    int updated = 0;
    for (size_t i = 0; i < connected_sources.size(); ++i) {
      const auto commands =
          openstream::build_batch_lock_ae_awb_commands(connected_states[i], should_lock);
      bool any_queued = false;
      for (const QByteArray &payload : commands) {
        if (openstream_post_camera_command(connected_sources[i], "/camera", payload.constData())) {
          any_queued = true;
        }
      }
      if (any_queued) {
        openstream_request_camera_status(connected_sources[i]);
        ++updated;
      }
    }
    setBatchStatus(QString("%1 AE/AWB on %2 camera(s).")
                       .arg(should_lock ? QStringLiteral("Locked") : QStringLiteral("Unlocked"))
                       .arg(updated));
  }

  void syncOverviewSelection() {
    const QString selected_uuid =
        source_selector_->currentIndex() >= 0 ? source_selector_->currentData().toString() : QString();
    for (const OverviewCard &card : overview_cards_) {
      if (!card.button) continue;
      QSignalBlocker block(card.button);
      card.button->setChecked(!selected_uuid.isEmpty() && card.uuid == selected_uuid);
    }
  }

  void refreshMultiCamOverview() {
    QStringList current_uuids;
    current_uuids.reserve(static_cast<int>(sources_.size()));
    for (obs_source_t *source : sources_) {
      const char *raw_uuid = obs_source_get_uuid(source);
      current_uuids.append(raw_uuid ? QString::fromUtf8(raw_uuid) : QString());
    }

    if (current_uuids != overview_uuids_) {
      overview_uuids_ = current_uuids;
      overview_cards_.clear();
      while (QLayoutItem *item = overview_cards_layout_->takeAt(0)) {
        delete item->widget();
        delete item;
      }
      if (sources_.empty()) {
        auto *empty_label =
            new QLabel("No OpenStream sources in OBS.", overview_cards_widget_);
        empty_label->setWordWrap(true);
        empty_label->setEnabled(false);
        overview_cards_layout_->addWidget(empty_label);
      } else {
        for (int i = 0; i < current_uuids.size(); ++i) {
          const QString uuid = current_uuids[i];
          auto *card = new QToolButton(overview_cards_widget_);
          card->setCheckable(true);
          card->setToolButtonStyle(Qt::ToolButtonTextOnly);
          card->setSizePolicy(QSizePolicy::Expanding, QSizePolicy::Minimum);
          card->setStyleSheet(
              "QToolButton { text-align: left; padding: 6px 8px; border: 1px solid palette(mid); border-radius: 4px; }"
              "QToolButton:checked { border: 2px solid palette(highlight); }");
          overview_cards_layout_->addWidget(card);
          overview_cards_.push_back(OverviewCard{card, uuid});
          connect(card, &QToolButton::clicked, this, [this, uuid] {
            const int idx = source_selector_->findData(uuid);
            if (idx >= 0) {
              source_selector_->setCurrentIndex(idx);
            }
          });
        }
      }
    }

    int connected_count = 0;
    std::vector<QJsonObject> connected_states;
    for (size_t i = 0; i < sources_.size() && i < overview_cards_.size(); ++i) {
      obs_source_t *source = sources_[i];
      OpenStreamCameraTelemetry telemetry{};
      const bool ok = openstream_camera_telemetry(source, &telemetry);
      const char *raw_name = obs_source_get_name(source);
      const QString source_name =
          raw_name && raw_name[0] ? QString::fromUtf8(raw_name) : QStringLiteral("OpenStream source");
      const QString phone_name = ok ? QString::fromUtf8(telemetry.phone_name) : QString();
      const QString full_state_text = ok && telemetry.slot_status[0]
                                          ? QString::fromUtf8(telemetry.slot_status)
                                          : QStringLiteral("Offline");
      const QString state_text =
          full_state_text.startsWith(QStringLiteral("Reserved"))
              ? QStringLiteral("Reserved")
              : full_state_text;
      const QString transport =
          openstream::format_transport_badge(
              ok ? QString::fromUtf8(telemetry.transport) : QString(),
              ok && telemetry.has_active_phone);
      const QString bitrate = openstream::format_bitrate_metric(
          ok ? telemetry.live_bitrate_mbps : NAN);
      const QString srt = openstream::format_srt_metrics(
          ok ? telemetry.srt_rtt_ms : NAN,
          ok ? telemetry.srt_loss_percent : NAN);
      const QString battery = openstream::format_battery_metrics(
          ok ? telemetry.battery_percent : -1,
          ok ? telemetry.battery_temperature_c : NAN);

      QString title = source_name;
      if (!phone_name.isEmpty()) {
        title += QStringLiteral(" (") + phone_name + QStringLiteral(")");
      }
      const QString status_dot =
          (ok && telemetry.connected) ? QStringLiteral("● ") : QStringLiteral("○ ");
      const QString card_text =
          status_dot + title + QStringLiteral("  [") + transport + QStringLiteral("]  ") +
          state_text + QStringLiteral("\n") +
          bitrate + QStringLiteral(" · ") + srt + QStringLiteral("\n") +
          battery;

      QToolButton *button = overview_cards_[i].button;
      button->setText(card_text);
      button->setAccessibleName(source_name + QStringLiteral(" overview"));
      button->setToolTip(
          QStringLiteral("%1 (%2)\nClick to select for detailed controls")
              .arg(source_name, full_state_text));

      if (ok && telemetry.has_active_phone) {
        ++connected_count;
        const QJsonObject pro_state =
            QJsonDocument::fromJson(openstream_camera_pro_state(source)).object();
        if (!pro_state.isEmpty()) {
          connected_states.push_back(pro_state);
        }
      }
    }

    const bool has_sources = !sources_.empty();
    connect_all_->setEnabled(has_sources);
    disconnect_all_->setEnabled(has_sources);
    batch_match_wb_exp_->setEnabled(connected_count >= 2 && currentSource() != nullptr);
    batch_lock_ae_awb_->setEnabled(!connected_states.empty());
    const bool all_locked = openstream::all_cameras_ae_awb_locked(connected_states);
    batch_lock_ae_awb_->setText(
        all_locked ? QStringLiteral("Unlock All AE/AWB") : QStringLiteral("Lock All AE/AWB"));
    syncOverviewSelection();
  }

  void refreshLensSelector(obs_source_t *source) {
    const size_t count = source ? openstream_camera_lens_count(source) : 0;
    const QString selected = source
                                 ? QString::fromUtf8(openstream_camera_current_lens(source))
                                 : QString();
    double zoom = 1.0;
    double zoom_min = 1.0;
    double zoom_max = 10.0;
    if (source) openstream_camera_zoom_state(source, &zoom, &zoom_min, &zoom_max);

    QStringList labels;
    for (size_t index = 0; index < count; ++index) {
      labels.append(QString::fromUtf8(openstream_camera_lens_label(source, index)));
    }

    if (labels != lens_labels_) {
      lens_labels_ = labels;
      while (QLayoutItem *item = lens_buttons_layout_->takeAt(0)) {
        delete item->widget();
        delete item;
      }
      delete lens_button_group_;
      lens_button_group_ = new QButtonGroup(this);
      lens_button_group_->setExclusive(true);
      for (const QString &label : lens_labels_) {
        auto *button = new QToolButton(lens_buttons_widget_);
        button->setText(label);
        button->setCheckable(true);
        button->setToolButtonStyle(Qt::ToolButtonTextOnly);
        button->setAccessibleName("Select lens " + label);
        lens_button_group_->addButton(button);
        lens_buttons_layout_->addWidget(button);
        connect(button, &QToolButton::clicked, this, [this, label] {
          QJsonObject body;
          body.insert("lens", label);
          const QByteArray json = QJsonDocument(body).toJson(QJsonDocument::Compact);
          send("/lens", json.constData());
          if (obs_source_t *source = currentSource()) {
            openstream_request_camera_status(source);
          }
        });
      }
      if (lens_labels_.isEmpty()) {
        auto *waiting = new QLabel("Waiting for connected phone", lens_buttons_widget_);
        lens_buttons_layout_->addWidget(waiting);
      }
      lens_buttons_layout_->addStretch();
    }
    {
      QSignalBlocker blocker(lens_button_group_);
      for (QAbstractButton *button : lens_button_group_->buttons()) {
        button->setChecked(button->text() == selected);
      }
    }
    lens_scroll_->setEnabled(!lens_labels_.isEmpty());

    const int min_value = std::max(1, static_cast<int>(std::lround(zoom_min * 10.0)));
    const int max_value = std::max(min_value, static_cast<int>(std::lround(zoom_max * 10.0)));
    const int step = std::clamp((max_value - min_value) / 90, 1, 10);
    QSignalBlocker zoom_blocker(zoom_);
    zoom_->setRange(min_value, max_value);
    zoom_->setSingleStep(step);
    zoom_->setPageStep(step * 5);
    if (!zoom_->isSliderDown() && !zoom_send_timer_->isActive()) {
      zoom_->setValue(std::clamp(static_cast<int>(std::lround(zoom * 10.0)),
                                 min_value,
                                 max_value));
      zoom_value_->setText(QString::number(zoom, 'f', 1) + QChar(0x00d7));
    }
  }

  void sendPro(const QJsonObject &body) {
    const auto json = QJsonDocument(body).toJson(QJsonDocument::Compact);
    send("/camera", json.constData());
  }

  void refreshProState(obs_source_t *source) {
    const auto state = QJsonDocument::fromJson(openstream_camera_pro_state(source)).object();
    const bool available = !state.isEmpty();
    {
      QSignalBlocker block(exposure_);
      exposure_->setRange(state.value("exposureMin").toInt(), state.value("exposureMax").toInt());
      exposure_->setEnabled(available && exposure_->minimum() < exposure_->maximum());
      if (!exposure_->hasFocus()) exposure_->setValue(state.value("exposureCompensation").toInt());
      exposure_->setToolTip("One step = " + QString::number(state.value("exposureStep").toDouble()) + " EV");
    }
    const char *capabilities[] = {"aeLock", "awbLock", "focusLock"};
    const char *values[] = {"aeLocked", "awbLocked", "focusLocked"};
    QCheckBox *locks[] = {ae_lock_, awb_lock_, focus_lock_};
    for (int i = 0; i < 3; ++i) {
      QSignalBlocker block(locks[i]);
      locks[i]->setEnabled(state.value(capabilities[i]).toBool());
      locks[i]->setChecked(state.value(values[i]).toBool());
    }
    {
      QSignalBlocker block(white_balance_);
      white_balance_->clear();
      const QStringList names = {"Off", "Auto", "Incandescent", "Fluorescent", "Warm fluorescent", "Daylight", "Cloudy", "Twilight", "Shade"};
      for (const auto mode : state.value("whiteBalanceModes").toArray()) {
        const int value = mode.toInt();
        white_balance_->addItem(value >= 0 && value < names.size() ? names[value] : QString::number(value), value);
      }
      white_balance_->setCurrentIndex(white_balance_->findData(state.value("whiteBalanceMode").toInt()));
      white_balance_->setEnabled(white_balance_->count() > 0);
    }
    focus_at_->setEnabled(state.value("tapFocus").toBool());
    focus_x_->setEnabled(focus_at_->isEnabled());
    focus_y_->setEnabled(focus_at_->isEnabled());
    const double max_focus = state.value("focusMaxDiopters").toDouble();
    manual_focus_->setRange(0, max_focus);
    manual_focus_->setEnabled(max_focus > 0);
    manual_focus_apply_->setEnabled(max_focus > 0);
    const double min_time = state.value("exposureTimeMinNs").toDouble() / 1000000;
    const double max_time = state.value("exposureTimeMaxNs").toDouble() / 1000000;
    shutter_->setRange(min_time, max_time);
    iso_->setRange(state.value("isoMin").toInt(), state.value("isoMax").toInt());
    shutter_->setEnabled(min_time > 0);
    iso_->setEnabled(min_time > 0);
    manual_exposure_apply_->setEnabled(min_time > 0);
  }

  void refreshTorchState(obs_source_t *source) {
    refreshProState(source);
    const double temperature = openstream_camera_temperature(source);
    const int battery_percent = openstream_camera_battery_percent(source);
    temperature_->setText(openstream::format_battery_metrics(battery_percent, temperature));
    bool available = false;
    bool enabled = false;
    if (source) openstream_camera_torch_state(source, &available, &enabled);
    const bool has_source = source != nullptr;
    torch_on_->setEnabled(has_source && available);
    torch_off_->setEnabled(has_source);
    torch_status_->setText(!has_source ? "No source"
                            : !available ? "Unavailable for this lens"
                            : enabled ? "On" : "Off");
  }

  void refreshSyncState(obs_source_t *source) {
    OpenStreamSyncState sync_state;
    openstream_camera_sync_state(source, &sync_state);
    {
      QSignalBlocker blocker(auto_align_sync_);
      auto_align_sync_->setChecked(sync_state.auto_align_enabled);
    }
    const bool has_source = source != nullptr;
    sync_manual_offset_->setEnabled(has_source);
    if (has_source && !sync_manual_offset_->hasFocus()) {
      QSignalBlocker blocker(sync_manual_offset_);
      sync_manual_offset_->setValue(static_cast<int>(std::lround(sync_state.manual_offset_ms)));
    } else if (!has_source) {
      QSignalBlocker blocker(sync_manual_offset_);
      sync_manual_offset_->setValue(0);
    }
    if (!has_source) {
      sync_latency_->setText("Measured latency: no source");
      sync_offset_->setText("Applied offset: 0 ms");
      return;
    }
    if (sync_state.active) {
      const int measured = static_cast<int>(std::lround(sync_state.measured_latency_ms));
      const int target = static_cast<int>(std::lround(sync_state.target_latency_ms));
      sync_latency_->setText(QString("Measured: %1 ms · Target: %2 ms (%3 active)")
                                 .arg(measured)
                                 .arg(target)
                                 .arg(static_cast<qulonglong>(sync_state.active_source_count)));
    } else {
      sync_latency_->setText("Measured latency: waiting for active stream");
    }
    const int applied = static_cast<int>(std::lround(sync_state.applied_offset_ms));
    const int auto_ms = static_cast<int>(std::lround(sync_state.auto_offset_ms));
    const int manual_ms = static_cast<int>(std::lround(sync_state.manual_offset_ms));
    const auto signed_ms = [](int v) {
      return (v >= 0 ? QStringLiteral("+") : QString()) + QString::number(v);
    };
    sync_offset_->setText(QString("Applied offset: %1 ms (auto %2, manual %3)")
                              .arg(signed_ms(applied))
                              .arg(signed_ms(auto_ms))
                              .arg(signed_ms(manual_ms)));
  }

  void refreshSources() {
    QString selected_uuid;
    if (source_selector_->currentIndex() >= 0) {
      selected_uuid = source_selector_->currentData().toString();
    }

    releaseSources();
    {
      QSignalBlocker blocker(source_selector_);
      source_selector_->clear();
      obs_enum_sources(
          [](void *opaque, obs_source_t *source) {
            auto *self = static_cast<OpenStreamDock *>(opaque);
            if (!openstream_is_camera_source(source)) return true;
            self->sources_.push_back(obs_source_get_ref(source));
            return true;
          },
          this);

      for (obs_source_t *source : sources_) {
        const char *raw_name = obs_source_get_name(source);
        const char *raw_uuid = obs_source_get_uuid(source);
        const QString name = raw_name && raw_name[0]
                                 ? QString::fromUtf8(raw_name)
                                 : QStringLiteral("OpenStream source");
        const QString uuid = raw_uuid ? QString::fromUtf8(raw_uuid) : QString();
        source_selector_->addItem(name, uuid);
      }

      int selected_index = source_selector_->findData(selected_uuid);
      if (selected_index < 0 && source_selector_->count() > 0) {
        selected_index = 0;
      }
      source_selector_->setCurrentIndex(selected_index);
    }
    for (obs_source_t *source : sources_) {
      openstream_request_camera_status(source);
    }
    updateSelectedSource(false);
    refreshMultiCamOverview();
    refreshWifiBudget();
  }

  void refreshWifiBudget() {
    {
      QSignalBlocker enabled_block(wifi_budget_enabled_);
      wifi_budget_enabled_->setChecked(openstream_wifi_budget_enabled());
    }
    {
      QSignalBlocker total_block(wifi_budget_total_mbps_);
      if (!wifi_budget_total_mbps_->hasFocus()) {
        wifi_budget_total_mbps_->setValue(openstream_wifi_budget_total_mbps());
      }
    }
    const QJsonObject snap =
        QJsonDocument::fromJson(openstream_wifi_budget_summary_json()).object();
    const bool enabled = snap.value("enabled").toBool(true);
    const bool active = snap.value("active").toBool(false);
    const int active_wifi = snap.value("activeWifiCount").toInt(0);
    const int active_usb = snap.value("activeUsbCount").toInt(0);
    const int total_kbps = snap.value("effectiveTotalKbps").toInt(0);
    const QJsonArray allocations = snap.value("allocations").toArray();

    QStringList lines;
    if (!enabled) {
      lines << "Wi-Fi budget disabled";
    } else if (active) {
      lines << QString("Active: %1 Wi-Fi cam(s) sharing %2 Mbps%3")
                   .arg(active_wifi)
                   .arg(total_kbps / 1000.0, 0, 'f', 1)
                   .arg(active_usb > 0 ? QString(" · %1 USB exempt").arg(active_usb) : QString());
    } else if (active_wifi == 1) {
      lines << QString("Standby: 1 Wi-Fi cam (uncapped)%1")
                   .arg(active_usb > 0 ? QString(" · %1 USB exempt").arg(active_usb) : QString());
    } else if (active_usb > 0) {
      lines << QString("Standby: %1 USB cam(s) exempt").arg(active_usb);
    } else {
      lines << "Standby: no streaming Wi-Fi cameras";
    }

    for (const QJsonValue &entry : allocations) {
      const QJsonObject item = entry.toObject();
      if (!item.value("streaming").toBool(false)) continue;
      const QString label = item.value("label").toString("Camera");
      const bool usb = item.value("usbVerified").toBool(false);
      const bool exempt = item.value("exempt").toBool(false);
      const bool congested = item.value("congested").toBool(false);
      const int alloc_kbps = item.value("allocatedKbps").toInt(0);
      if (usb) {
        lines << QString("• %1: Exempt [USB]").arg(label);
      } else if (exempt) {
        const QString reason = item.value("exemptReason").toString("Uncapped");
        lines << QString("• %1: Uncapped (%2)").arg(label, reason);
      } else {
        lines << QString("• %1: %2 Mbps%3")
                     .arg(label)
                     .arg(alloc_kbps / 1000.0, 0, 'f', 1)
                     .arg(congested ? " [Congested]" : "");
      }
    }
    wifi_budget_summary_->setText(lines.join('\n'));
  }

  void refreshPhones(obs_source_t *source) {
    if (!source) {
      phone_selector_->clear();
      phone_selector_->setEnabled(false);
      return;
    }
    const QString selected = phone_selector_->currentData().toString();
    QSignalBlocker blocker(phone_selector_);
    phone_selector_->clear();
    phone_selector_->addItem("Choose a discovered phone", QString());
    const size_t count = openstream_camera_phone_count(source);
    for (size_t index = 0; index < count; ++index) {
      const QString id = QString::fromUtf8(openstream_camera_phone_id(source, index));
      const QString label = QString::fromUtf8(openstream_camera_phone_name(source, index));
      phone_selector_->addItem(label, id);
    }
    int selected_index = phone_selector_->findData(selected);
    if (selected_index < 0) selected_index = 0;
    phone_selector_->setCurrentIndex(selected_index);
    phone_selector_->setEnabled(phone_selector_->count() > 0);
  }

  struct OverviewCard {
    QToolButton *button = nullptr;
    QString uuid;
  };

  QPushButton *connect_all_ = nullptr;
  QPushButton *disconnect_all_ = nullptr;
  QPushButton *batch_match_wb_exp_ = nullptr;
  QPushButton *batch_lock_ae_awb_ = nullptr;
  QLabel *batch_status_ = nullptr;
  QWidget *overview_cards_widget_ = nullptr;
  QVBoxLayout *overview_cards_layout_ = nullptr;
  std::vector<OverviewCard> overview_cards_;
  QStringList overview_uuids_ = {QStringLiteral("__loading__")};
  QComboBox *source_selector_ = nullptr;
  QComboBox *phone_selector_ = nullptr;
  QLabel *status_ = nullptr;
  QLabel *temperature_ = nullptr;
  QLineEdit *name_ = nullptr;
  QPushButton *test_connect_ = nullptr;
  QPushButton *disconnect_ = nullptr;
  QSlider *zoom_ = nullptr;
  QLabel *zoom_value_ = nullptr;
  QTimer *zoom_send_timer_ = nullptr;
  QScrollArea *lens_scroll_ = nullptr;
  QWidget *lens_buttons_widget_ = nullptr;
  QHBoxLayout *lens_buttons_layout_ = nullptr;
  QButtonGroup *lens_button_group_ = nullptr;
  QStringList lens_labels_ = {QStringLiteral("__loading__")};
  QSpinBox *exposure_ = nullptr;
  QCheckBox *ae_lock_ = nullptr;
  QCheckBox *awb_lock_ = nullptr;
  QCheckBox *focus_lock_ = nullptr;
  QComboBox *white_balance_ = nullptr;
  QDoubleSpinBox *focus_x_ = nullptr;
  QDoubleSpinBox *focus_y_ = nullptr;
  QPushButton *focus_at_ = nullptr;
  QDoubleSpinBox *manual_focus_ = nullptr;
  QPushButton *manual_focus_apply_ = nullptr;
  QDoubleSpinBox *shutter_ = nullptr;
  QSpinBox *iso_ = nullptr;
  QPushButton *manual_exposure_apply_ = nullptr;
  QPushButton *torch_on_ = nullptr;
  QPushButton *torch_off_ = nullptr;
  QLabel *torch_status_ = nullptr;
  QPushButton *identify_ = nullptr;
  QCheckBox *auto_align_sync_ = nullptr;
  QSpinBox *sync_manual_offset_ = nullptr;
  QLabel *sync_latency_ = nullptr;
  QLabel *sync_offset_ = nullptr;
  QCheckBox *wifi_budget_enabled_ = nullptr;
  QSpinBox *wifi_budget_total_mbps_ = nullptr;
  QLabel *wifi_budget_summary_ = nullptr;
  QTimer *refresh_ = nullptr;
  std::vector<obs_source_t *> sources_;
};

OpenStreamDock *g_dock = nullptr;
}  // namespace

void openstream_register_dock() {
  if (g_dock) return;
  g_dock = new OpenStreamDock();
  // OBS 30+ owns the dock wrapper and the widget after registration.
  if (!obs_frontend_add_dock_by_id("openstream-camera-control",
                                   "OpenStream Camera Control", g_dock)) {
    delete g_dock;
    g_dock = nullptr;
  }
}

void openstream_unregister_dock() {
  if (!g_dock) return;
  // OBS owns the QDockWidget wrapper and destroys the child widget when the
  // dock is removed. Clear our non-owning pointer before triggering teardown.
  g_dock = nullptr;
  obs_frontend_remove_dock("openstream-camera-control");
}
