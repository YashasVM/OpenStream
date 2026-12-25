#include "openstream-control-api.hpp"

#include <obs-frontend-api.h>

#include <QAbstractButton>
#include <QButtonGroup>
#include <QByteArray>
#include <QCheckBox>
#include <QComboBox>
#include <QDoubleSpinBox>
#include <QFont>
#include <QFormLayout>
#include <QFrame>
#include <QGridLayout>
#include <QHBoxLayout>
#include <QJsonArray>
#include <QJsonDocument>
#include <QJsonObject>
#include <QLabel>
#include <QLineEdit>
#include <QPushButton>
#include <QRadioButton>
#include <QScrollArea>
#include <QSignalBlocker>
#include <QSizePolicy>
#include <QSlider>
#include <QSpinBox>
#include <QStyle>
#include <QStringList>
#include <QTimer>
#include <QToolButton>
#include <QVBoxLayout>
#include <QWidget>

#include <algorithm>
#include <cmath>
#include <vector>

namespace {
constexpr int kSourceRefreshMs = 1500;
constexpr int kFeedbackHoldMs = 4000;

void makeSecondary(QLabel *label) {
  // OBS 30+ themes style these classes; the font tweak keeps other themes tidy.
  label->setProperty("class", "text-muted");
  QFont font = label->font();
  if (font.pointSizeF() > 0) font.setPointSizeF(std::max(7.0, font.pointSizeF() - 1.0));
  label->setFont(font);
  label->setWordWrap(true);
}

void makeBold(QWidget *widget) {
  QFont font = widget->font();
  font.setBold(true);
  widget->setFont(font);
}

// A titled, collapsible block. Collapsed by default so rarely used controls
// stay out of the way until asked for.
class Section final : public QWidget {
 public:
  Section(const QString &title, QWidget *parent) : QWidget(parent) {
    auto *layout = new QVBoxLayout(this);
    layout->setContentsMargins(0, 0, 0, 0);
    layout->setSpacing(8);
    toggle_ = new QToolButton(this);
    toggle_->setText(title);
    toggle_->setCheckable(true);
    toggle_->setToolButtonStyle(Qt::ToolButtonTextBesideIcon);
    toggle_->setIconSize(QSize(10, 10));
    toggle_->setIcon(toggle_->style()->standardIcon(QStyle::SP_ArrowRight));
    toggle_->setStyleSheet(QStringLiteral("QToolButton { padding: 7px 8px; }"));
    makeBold(toggle_);
    QFont toggle_font = toggle_->font();
    if (toggle_font.pointSizeF() > 0) {
      toggle_font.setPointSizeF(std::max(8.0, toggle_font.pointSizeF() - 1.0));
      toggle_->setFont(toggle_font);
    }
    toggle_->setMinimumWidth(toggle_->fontMetrics().horizontalAdvance(title) + 30);
    body_ = new QWidget(this);
    body_->setVisible(false);
    layout->addWidget(toggle_, 0, Qt::AlignLeft);
    layout->addWidget(body_);
    connect(toggle_, &QToolButton::toggled, this, [this](bool open) {
      toggle_->setIcon(toggle_->style()->standardIcon(
          open ? QStyle::SP_ArrowDown : QStyle::SP_ArrowRight));
      body_->setVisible(open);
    });
  }

  QWidget *body() const { return body_; }

 private:
  QToolButton *toggle_ = nullptr;
  QWidget *body_ = nullptr;
};

struct TransportChoice {
  const char *value;
  const char *label;
  const char *tooltip;
};

constexpr TransportChoice kTransports[] = {
    {"auto", "Auto", "Use USB when the phone is plugged in, otherwise Wi-Fi"},
    {"usb", "USB", "Only connect over a USB data cable (turn on USB tethering on the phone)"},
    {"wifi", "Wi-Fi", "Only connect over Wi-Fi"},
};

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
    layout->setContentsMargins(10, 12, 10, 12);
    layout->setSpacing(14);
    scroll->setWidget(content);
    outer->addWidget(scroll);

    buildHeader(content, layout);
    buildSourcePicker(content, layout);
    transport_panel_ = new QWidget(content);
    auto *transport_layout = new QVBoxLayout(transport_panel_);
    transport_layout->setContentsMargins(0, 0, 0, 0);
    transport_layout->setSpacing(6);
    auto *transport_label = new QLabel("Connect over", transport_panel_);
    makeSecondary(transport_label);
    transport_layout->addWidget(transport_label);
    transport_layout->addWidget(buildTransportRow(transport_panel_));
    layout->addWidget(transport_panel_);
    buildEmptyPage(content, layout);
    buildConnectPage(content, layout);
    buildConnectingPage(content, layout);
    disconnect_ = new QPushButton("Disconnect", content);
    disconnect_->setObjectName("openstreamDisconnect");
    disconnect_->setToolTip("Stop the stream and release the phone");
    connect(disconnect_, &QPushButton::clicked, this, [this] { stopConnection(); });
    layout->addWidget(disconnect_);

    // Live camera page: the everyday controls up front, pro controls folded.
    camera_page_ = new QWidget(content);
    auto *camera_layout = new QVBoxLayout(camera_page_);
    camera_layout->setContentsMargins(0, 0, 0, 0);
    camera_layout->setSpacing(14);
    QWidget *lens_group = buildLensGroup(camera_page_);
    Section *controls_group = buildProControls(camera_page_);
    camera_layout->addWidget(lens_group);
    camera_layout->addWidget(controls_group);
    layout->addWidget(camera_page_);

    buildSettings(content, layout);

    layout->addStretch();

    feedback_timer_ = new QTimer(this);
    feedback_timer_->setSingleShot(true);
    feedback_timer_->setInterval(kFeedbackHoldMs);
    connect(feedback_timer_, &QTimer::timeout, this, [this] { feedback_->hide(); });

    refresh_ = new QTimer(this);
    refresh_->setInterval(kSourceRefreshMs);
    connect(refresh_, &QTimer::timeout, this, [this] { refreshSources(); });
    refresh_->start();
    refreshSources();
  }

  ~OpenStreamDock() override { releaseSources(); }

 private:
  // ---------------------------------------------------------------- layout

  void buildHeader(QWidget *parent, QVBoxLayout *layout) {
    auto *header = new QHBoxLayout();
    header->setSpacing(8);
    status_dot_ = new QLabel(parent);
    status_dot_->setFixedSize(10, 10);
    auto *text = new QVBoxLayout();
    text->setSpacing(3);
    status_title_ = new QLabel(parent);
    status_title_->setTextFormat(Qt::PlainText);
    status_title_->setObjectName("openstreamStatus");
    status_title_->setSizePolicy(QSizePolicy::Ignored, QSizePolicy::Preferred);
    status_title_->setWordWrap(true);
    makeBold(status_title_);
    status_detail_ = new QLabel(parent);
    status_detail_->setTextFormat(Qt::PlainText);
    status_detail_->setObjectName("openstreamStatusDetail");
    status_detail_->setSizePolicy(QSizePolicy::Ignored, QSizePolicy::Preferred);
    status_detail_->setTextInteractionFlags(Qt::TextSelectableByMouse);
    makeSecondary(status_detail_);
    text->addWidget(status_title_);
    text->addWidget(status_detail_);
    header->addWidget(status_dot_, 0, Qt::AlignVCenter);
    header->addLayout(text, 1);
    layout->addLayout(header);

    feedback_ = new QLabel(parent);
    feedback_->setTextFormat(Qt::PlainText);
    feedback_->setObjectName("openstreamFeedback");
    makeSecondary(feedback_);
    feedback_->hide();
    layout->addWidget(feedback_);
  }

  void buildSourcePicker(QWidget *parent, QVBoxLayout *layout) {
    source_picker_ = new QWidget(parent);
    source_picker_->setObjectName("openstreamDeviceSelector");
    auto *picker_layout = new QVBoxLayout(source_picker_);
    picker_layout->setContentsMargins(0, 0, 0, 0);
    picker_layout->setSpacing(6);
    auto *title = new QLabel("OBS source", source_picker_);
    makeSecondary(title);
    picker_layout->addWidget(title);
    source_options_ = new QVBoxLayout();
    source_options_->setSpacing(4);
    picker_layout->addLayout(source_options_);
    source_group_ = new QButtonGroup(source_picker_);
    connect(source_group_, &QButtonGroup::idClicked, this, [this](int index) {
      source_index_ = index;
      updateSelectedSource(true);
    });
    layout->addWidget(source_picker_);
  }

  void buildEmptyPage(QWidget *parent, QVBoxLayout *layout) {
    empty_page_ = new QLabel(
        "Add an <b>OpenStream</b> source to a scene (Sources &rsaquo; + &rsaquo; OpenStream) "
        "and it will show up here.",
        parent);
    empty_page_->setWordWrap(true);
    empty_page_->setTextFormat(Qt::RichText);
    layout->addWidget(empty_page_);
  }

  QWidget *buildTransportRow(QWidget *parent) {
    auto *row = new QWidget(parent);
    auto *box = new QHBoxLayout(row);
    box->setContentsMargins(0, 0, 0, 0);
    box->setSpacing(5);
    auto *group = new QButtonGroup(row);
    group->setExclusive(true);
    for (const TransportChoice &choice : kTransports) {
      auto *button = new QToolButton(row);
      button->setText(choice.label);
      button->setToolTip(choice.tooltip);
      button->setAccessibleName(QStringLiteral("Connect over ") + choice.label);
      button->setCheckable(true);
      button->setToolButtonStyle(Qt::ToolButtonTextOnly);
      button->setSizePolicy(QSizePolicy::Expanding, QSizePolicy::Fixed);
      button->setMinimumWidth(button->fontMetrics().horizontalAdvance(button->text()) + 8);
      button->setMinimumHeight(30);
      button->setProperty("transport", QString::fromLatin1(choice.value));
      group->addButton(button);
      box->addWidget(button, 1);
      connect(button, &QToolButton::clicked, this,
              [this, value = QByteArray(choice.value)] { setTransport(value); });
    }
    transport_group_ = group;
    return row;
  }

  void buildConnectPage(QWidget *parent, QVBoxLayout *layout) {
    connect_page_ = new QWidget(parent);
    auto *body = new QVBoxLayout(connect_page_);
    body->setContentsMargins(0, 0, 0, 0);
    manual_connect_ = new QPushButton("Connect", connect_page_);
    manual_connect_->setToolTip("Start the manual SRT listener");
    connect(manual_connect_, &QPushButton::clicked, this, [this] {
      if (auto *source = currentSource()) startConnection(source);
    });
    body->addWidget(manual_connect_);

    discovery_controls_ = new QWidget(connect_page_);
    body->addWidget(discovery_controls_);
    auto *page = new QVBoxLayout(discovery_controls_);
    page->setContentsMargins(0, 0, 0, 0);
    page->setSpacing(6);

    phones_box_ = new QWidget(discovery_controls_);
    phones_box_->setObjectName("openstreamPhoneList");
    phones_layout_ = new QVBoxLayout(phones_box_);
    phones_layout_->setContentsMargins(0, 0, 0, 0);
    phones_layout_->setSpacing(8);
    page->addWidget(phones_box_);

    phones_hint_ = new QLabel(discovery_controls_);
    phones_hint_->setTextFormat(Qt::RichText);
    makeSecondary(phones_hint_);
    page->addWidget(phones_hint_);
    layout->addWidget(connect_page_);
  }

  void buildConnectingPage(QWidget *parent, QVBoxLayout *layout) {
    connecting_page_ = new QWidget(parent);
    auto *page = new QVBoxLayout(connecting_page_);
    page->setContentsMargins(0, 0, 0, 0);
    page->setSpacing(6);
    connecting_text_ = new QLabel(connecting_page_);
    connecting_text_->setTextFormat(Qt::PlainText);
    connecting_text_->setWordWrap(true);
    connecting_hint_ = new QLabel(connecting_page_);
    makeSecondary(connecting_hint_);
    auto *cancel = new QPushButton("Cancel", connecting_page_);
    cancel->setObjectName("openstreamCancelConnect");
    cancel->setToolTip("Stop trying to connect and release the phone");
    connect(cancel, &QPushButton::clicked, this, [this] { stopConnection(); });
    page->addWidget(connecting_text_);
    page->addWidget(connecting_hint_);
    page->addWidget(cancel);
    layout->addWidget(connecting_page_);
  }

  QWidget *buildLensGroup(QWidget *parent) {
    auto *lens_group = new QWidget(parent);
    auto *grid = new QGridLayout(lens_group);
    grid->setContentsMargins(0, 0, 0, 0);
    grid->setHorizontalSpacing(8);
    grid->setVerticalSpacing(10);
    grid->setColumnStretch(1, 1);

    lens_buttons_widget_ = new QWidget(lens_group);
    lens_buttons_widget_->setObjectName("openstreamLensOptions");
    lens_buttons_layout_ = new QHBoxLayout(lens_buttons_widget_);
    lens_buttons_layout_->setContentsMargins(0, 0, 0, 0);
    lens_buttons_layout_->setSpacing(4);
    auto *lens_label = new QLabel("Lens", lens_group);
    makeSecondary(lens_label);
    grid->addWidget(lens_label, 0, 0, 1, 2);
    grid->addWidget(lens_buttons_widget_, 1, 0, 1, 2);

    auto *zoom_row = new QHBoxLayout();
    zoom_row->setSpacing(6);
    zoom_ = new QSlider(Qt::Horizontal, lens_group);
    zoom_->setObjectName("openstreamZoom");
    zoom_->setAccessibleName("Camera zoom");
    zoom_->setRange(10, 100);
    zoom_->setSingleStep(1);
    zoom_->setPageStep(5);
    zoom_->setTracking(true);
    zoom_value_ = new QLabel("1.0x", lens_group);
    zoom_value_->setObjectName("openstreamZoomValue");
    zoom_value_->setMinimumWidth(zoom_value_->fontMetrics().horizontalAdvance("10.0x"));
    zoom_value_->setAlignment(Qt::AlignRight | Qt::AlignVCenter);
    zoom_row->addWidget(zoom_, 1);
    zoom_row->addWidget(zoom_value_);
    grid->addWidget(new QLabel("Zoom", lens_group), 2, 0);
    grid->addLayout(zoom_row, 2, 1);

    zoom_send_timer_ = new QTimer(this);
    zoom_send_timer_->setInterval(75);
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

    auto *actions = new QHBoxLayout();
    actions->setSpacing(8);
    torch_ = new QPushButton("Torch", lens_group);
    torch_->setObjectName("openstreamTorch");
    torch_->setCheckable(true);
    identify_ = new QPushButton("Identify", lens_group);
    identify_->setObjectName("openstreamIdentify");
    identify_->setToolTip("Flash OBS on the phone's screen so you know which one this is");
    for (auto *button : {torch_, identify_}) {
      button->setMinimumSize(button->fontMetrics().horizontalAdvance(button->text()) + 8, 30);
    }
    actions->addWidget(torch_, 1);
    actions->addWidget(identify_, 1);
    grid->addLayout(actions, 3, 0, 1, 2);

    // These calls only publish into the source's bounded, coalescing slots.
    // Network work and worker joins stay outside the OBS UI thread.
    connect(torch_, &QPushButton::clicked, this, [this](bool checked) {
      send("/torch", checked ? R"({"enabled":true})" : R"({"enabled":false})");
    });
    connect(identify_, &QPushButton::clicked, this, [this] {
      send("/identify", R"({"label":"OBS"})");
    });

    // Feature #1: 1-Click Optical-Acoustic External Mic Auto-Sync
    auto *sync_row = new QHBoxLayout();
    sync_row->setSpacing(6);
    mic_source_combo_ = new QComboBox(lens_group);
    mic_source_combo_->setObjectName("openstreamSyncAudioSource");
    mic_source_combo_->setSizePolicy(QSizePolicy::Expanding, QSizePolicy::Fixed);
    mic_source_combo_->setToolTip("Select your external OBS microphone to auto-sync with OpenStream");
    sync_mic_btn_ = new QPushButton("Sync Mic", lens_group);
    sync_mic_btn_->setObjectName("openstreamSyncMic");
    sync_mic_btn_->setToolTip("Flash + chirp the phone to measure exact delay and set OBS Audio Sync Offset");
    sync_mic_btn_->setMinimumHeight(30);
    sync_row->addWidget(mic_source_combo_, 1);
    sync_row->addWidget(sync_mic_btn_);
    grid->addLayout(sync_row, 4, 0, 1, 2);

    sync_status_ = new QLabel(lens_group);
    sync_status_->setObjectName("openstreamSyncStatus");
    makeSecondary(sync_status_);
    sync_status_->hide();
    grid->addWidget(sync_status_, 5, 0, 1, 2);

    connect(sync_mic_btn_, &QPushButton::clicked, this, [this] {
      obs_source_t *source = currentSource();
      if (!source) {
        showNoSource();
        return;
      }
      const QString mic_name = mic_source_combo_->currentData().toString();
      if (mic_name.isEmpty()) {
        flash("No external audio source found in OBS.");
        return;
      }
      const OpenStreamConnectionStatus conn = openstream_camera_connection_status(source);
      if (!conn.receiving) {
        flash("Connect a phone before calibrating mic sync.");
        return;
      }
      const QByteArray utf8 = mic_name.toUtf8();
      if (openstream_calibrate_external_mic_sync(source, utf8.constData())) {
        sync_mic_btn_->setEnabled(false);
        sync_status_->setText("Calibrating external mic sync...");
        sync_status_->show();
      } else {
        flash("Sync calibration already running or audio source unavailable.");
      }
    });
    return lens_group;
  }

  Section *buildProControls(QWidget *parent) {
    auto *controls_group = new Section("Pro controls", parent);
    auto *form = new QFormLayout(controls_group->body());
    form->setContentsMargins(4, 0, 0, 0);
    form->setVerticalSpacing(6);
    form->setRowWrapPolicy(QFormLayout::WrapLongRows);
    form->setFieldGrowthPolicy(QFormLayout::AllNonFixedFieldsGrow);

    exposure_ = new QSpinBox(controls_group);
    exposure_->setAccessibleName("Exposure compensation steps");
    ae_lock_ = new QCheckBox("Lock", controls_group);
    ae_lock_->setToolTip("Lock auto exposure");
    auto *exposure_compensation = new QHBoxLayout();
    exposure_compensation->addWidget(exposure_, 1);
    exposure_compensation->addWidget(ae_lock_);
    form->addRow("Exposure", exposure_compensation);
    connect(exposure_, &QSpinBox::valueChanged, this, [this](int value) {
      sendPro({{"command", "exposure"}, {"value", value}});
    });

    auto *white_balance = new QWidget(controls_group->body());
    white_balance_options_ = new QVBoxLayout(white_balance);
    white_balance_options_->setContentsMargins(0, 0, 0, 0);
    white_balance_options_->setSpacing(4);
    white_balance_group_ = new QButtonGroup(white_balance);
    awb_lock_ = new QCheckBox("Lock WB", controls_group);
    awb_lock_->setAccessibleName("Lock white balance");
    awb_lock_->setToolTip("Lock auto white balance");
    form->addRow("White balance", white_balance);
    form->addRow(awb_lock_);
    connect(white_balance_group_, &QButtonGroup::idClicked, this, [this](int mode) {
      sendPro({{"command", "whiteBalance"}, {"mode", mode}});
    });

    manual_focus_ = new QDoubleSpinBox(controls_group);
    manual_focus_->setAccessibleName("Manual focus diopters");
    manual_focus_->setDecimals(2);
    manual_focus_->setSuffix(" D");
    manual_focus_apply_ = new QPushButton("Set", controls_group);
    manual_focus_apply_->setToolTip("Apply manual focus distance");
    focus_lock_ = new QCheckBox("Lock focus", controls_group);
    focus_lock_->setToolTip("Lock auto focus");
    form->addRow("Focus distance", manual_focus_);
    form->addRow(manual_focus_apply_);
    form->addRow(focus_lock_);
    connect(manual_focus_apply_, &QPushButton::clicked, this, [this] {
      sendPro({{"command", "manualFocus"}, {"diopters", manual_focus_->value()}});
    });

    focus_x_ = new QDoubleSpinBox(controls_group);
    focus_y_ = new QDoubleSpinBox(controls_group);
    for (auto *coordinate : {focus_x_, focus_y_}) {
      coordinate->setRange(0, 1);
      coordinate->setSingleStep(.05);
      coordinate->setValue(.5);
    }
    focus_x_->setAccessibleName("Focus sensor horizontal coordinate");
    focus_y_->setAccessibleName("Focus sensor vertical coordinate");
    focus_at_ = new QPushButton("Focus", controls_group);
    focus_at_->setToolTip("Focus on this point (0-1 across the sensor)");
    form->addRow("Focus point X", focus_x_);
    form->addRow("Focus point Y", focus_y_);
    form->addRow(focus_at_);
    connect(focus_at_, &QPushButton::clicked, this, [this] {
      sendPro({{"command", "focus"}, {"x", focus_x_->value()}, {"y", focus_y_->value()}});
    });

    shutter_ = new QDoubleSpinBox(controls_group);
    shutter_->setAccessibleName("Manual shutter milliseconds");
    shutter_->setDecimals(3);
    shutter_->setSuffix(" ms");
    iso_ = new QSpinBox(controls_group);
    iso_->setAccessibleName("Manual ISO");
    manual_exposure_apply_ = new QPushButton("Set", controls_group);
    manual_exposure_apply_->setToolTip("Apply manual shutter and ISO");
    form->addRow("Shutter", shutter_);
    form->addRow("ISO", iso_);
    form->addRow(manual_exposure_apply_);
    connect(manual_exposure_apply_, &QPushButton::clicked, this, [this] {
      sendPro({{"command", "manualExposure"},
               {"exposureTimeNs", std::round(shutter_->value() * 1000000)},
               {"sensitivityIso", iso_->value()}});
    });

    auto *reset = new QPushButton("Reset to auto", controls_group);
    reset->setToolTip("Restore automatic camera settings");
    form->addRow(reset);
    connect(reset, &QPushButton::clicked, this, [this] { sendPro({{"command", "reset"}}); });

    for (auto pair : {std::make_pair(ae_lock_, "aeLock"), std::make_pair(awb_lock_, "awbLock"),
                      std::make_pair(focus_lock_, "focusLock")}) {
      connect(pair.first, &QCheckBox::toggled, this,
              [this, command = pair.second](bool enabled) {
                sendPro({{"command", command}, {"enabled", enabled}});
              });
    }
    pro_body_ = controls_group->body();
    return controls_group;
  }

  void buildSettings(QWidget *parent, QVBoxLayout *layout) {
    settings_ = new QWidget(parent);
    auto *form = new QVBoxLayout(settings_);
    form->setContentsMargins(0, 0, 0, 0);
    form->setSpacing(6);
    auto *label = new QLabel("Source name", settings_);
    makeSecondary(label);
    form->addWidget(label);

    name_ = new QLineEdit(settings_);
    name_->setObjectName("openstreamSourceName");
    name_->setAccessibleName("OpenStream source name");
    name_->setMaxLength(128);
    name_->setPlaceholderText("Name shown on your phone");
    label->setBuddy(name_);
    form->addWidget(name_);
    connect(name_, &QLineEdit::editingFinished, this, [this] { renameSelectedSource(); });

    auto *advanced = new QPushButton("Properties", settings_);
    advanced->setToolTip("Open this source's OBS properties (ports, latency, manual pairing)");
    connect(advanced, &QPushButton::clicked, this, [this] {
      if (obs_source_t *source = currentSource()) obs_frontend_open_source_properties(source);
    });
    form->addWidget(advanced);

    auto *version = new QLabel(QStringLiteral("OpenStream OBS v") +
                                   QStringLiteral(OPENSTREAM_VERSION),
                               settings_);
    version->setObjectName("openstreamPluginVersion");
    version->setAlignment(Qt::AlignRight);
    makeSecondary(version);
    form->addWidget(version);
    layout->addWidget(settings_);
  }

  // --------------------------------------------------------------- actions

  void flash(const QString &message) {
    feedback_->setText(message);
    feedback_->show();
    feedback_timer_->start();
  }

  void showNoSource() { flash("Add an OpenStream source in OBS first."); }

  void connectPhone(const QString &id, const QString &name) {
    obs_source_t *source = currentSource();
    if (!source) {
      showNoSource();
      return;
    }
    const QByteArray utf8_id = id.toUtf8();
    if (!openstream_select_camera_phone(source, utf8_id.constData())) {
      flash(name + " is no longer available. Refreshing...");
      updateSelectedSource(false);
      return;
    }
    startConnection(source, name);
  }

  void startConnection(obs_source_t *source, const QString &phone = {}) {
    if (!openstream_start_camera_source(source)) {
      flash("Could not start the connection.");
      return;
    }
    pending_phone_ = phone;
    feedback_->hide();
    updateSelectedSource(false);
  }

  void stopConnection() {
    obs_source_t *source = currentSource();
    if (!source) {
      showNoSource();
      return;
    }
    const bool queued = openstream_stop_camera_source(source);
    if (queued) {
      pending_phone_.clear();
      feedback_->hide();
      updateSelectedSource(false);
    } else {
      flash("Could not queue the disconnect.");
    }
  }

  void setTransport(const QByteArray &value) {
    obs_source_t *source = currentSource();
    if (!source) {
      showNoSource();
      return;
    }
    if (!openstream_set_camera_transport(source, value.constData())) {
      flash("Could not change the connection type.");
    }
    updateSelectedSource(false);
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
      flash("Source name cannot be empty.");
      return;
    }
    if (name == QString::fromUtf8(obs_source_get_name(source))) return;

    const QByteArray utf8_name = name.toUtf8();
    obs_source_set_name(source, utf8_name.constData());
    openstream_set_camera_label(source, utf8_name.constData());
    refreshSources();
    flash("Source renamed.");
  }

  // Successful sends stay silent: the controls themselves show the result.
  void send(const char *path, const char *body) {
    obs_source_t *source = currentSource();
    if (!source) {
      showNoSource();
      return;
    }
    const bool queued = openstream_post_camera_command(source, path, body);
    if (queued) {
      openstream_request_camera_status(source);
    } else {
      flash("Camera is not connected.");
    }
  }

  void sendPro(const QJsonObject &body) {
    const auto json = QJsonDocument(body).toJson(QJsonDocument::Compact);
    send("/camera", json.constData());
  }

  // ---------------------------------------------------------------- state

  obs_source_t *currentSource() const {
    const int index = source_index_;
    if (index < 0 || index >= static_cast<int>(sources_.size())) return nullptr;
    return sources_[static_cast<size_t>(index)];
  }

  void releaseSources() {
    for (obs_source_t *source : sources_) obs_source_release(source);
    sources_.clear();
  }

  void setDot(const char *color, const QString &tooltip) {
    if (dot_color_ != color) {
      dot_color_ = color;
      status_dot_->setStyleSheet(
          QStringLiteral("background-color:%1;border-radius:5px;").arg(QString::fromLatin1(color)));
    }
    status_dot_->setToolTip(tooltip);
  }

  void showPage(QWidget *page) {
    for (QWidget *candidate : {static_cast<QWidget *>(empty_page_), connect_page_,
                               connecting_page_, camera_page_}) {
      candidate->setVisible(candidate == page);
    }
  }

  void syncTransportButtons(const QString &transport) {
    for (QAbstractButton *button : transport_group_->buttons()) {
      if (button->property("transport").toString() == transport) {
        button->setChecked(true);
        break;
      }
    }
  }

  void updateSelectedSource(bool replace_name) {
    obs_source_t *source = currentSource();
    const QString source_uuid = source ? QString::fromUtf8(obs_source_get_uuid(source)) : QString();
    if (source_uuid != displayed_source_uuid_) {
      displayed_source_uuid_ = source_uuid;
      pending_phone_.clear();
      zoom_send_timer_->stop();
      feedback_->hide();
      replace_name = true;
    }
    source_picker_->setVisible(sources_.size() > 1);
    settings_->setVisible(source != nullptr);

    if (!source) {
      disconnect_->hide();
      transport_panel_->hide();
      setDot("#6e7681", "No source");
      status_title_->setText(sources_.empty() ? "OpenStream" : "Select a source");
      status_detail_->setText(sources_.empty() ? "No OpenStream source yet"
                                               : "Choose which source to control");
      showPage(empty_page_);
      if (!name_->hasFocus()) name_->clear();
      return;
    }

    if (replace_name || !name_->hasFocus()) {
      QSignalBlocker blocker(name_);
      name_->setText(QString::fromUtf8(obs_source_get_name(source)));
    }
    const auto status = openstream_camera_connection_status(source);
    const QString transport = QString::fromStdString(status.transport);
    syncTransportButtons(transport);
    transport_panel_->setVisible(!status.manual);
    manual_connect_->setVisible(status.manual);
    discovery_controls_->setVisible(!status.manual);
    status_title_->setText(QString::fromUtf8(obs_source_get_name(source)));

    if (status.receiving) {
      pending_phone_.clear();
      setDot("#3fb950", "Receiving video");
      QStringList detail;
      detail << QStringLiteral("Live");
      if (!status.phone.empty()) detail << QString::fromStdString(status.phone);
      if (!status.phone_transport.empty()) {
        detail << (status.phone_transport == "usb" ? QStringLiteral("USB")
                                                   : QStringLiteral("Wi-Fi"));
      } else if (status.manual) {
        detail << QStringLiteral("Manual SRT");
      }
      const double temperature = openstream_camera_temperature(source);
      if (std::isfinite(temperature)) {
        detail << QString::number(temperature, 'f', 0) + QChar(0x00b0) + "C";
      }
      status_detail_->setText(detail.join(QStringLiteral(" \u00b7 ")));
      disconnect_->show();
      showPage(status.manual ? nullptr : camera_page_);
      if (!status.manual) {
        openstream_request_camera_status(source);
        refreshLensSelector(source);
        refreshTorchState(source);
        refreshProState(source);
      }
      return;
    }

    zoom_send_timer_->stop();
    disconnect_->hide();
    if (status.enabled) {
      setDot("#d29922", QString::fromStdString(status.message));
      const QString phone = !status.phone.empty() ? QString::fromStdString(status.phone)
                                                   : pending_phone_;
      if (phone.isEmpty() && !status.manual) {
        // Enabled but no phone chosen yet: keep the picker on screen so one
        // click still connects, and let the user stop waiting.
        status_detail_->setText(QStringLiteral("Waiting for a phone"));
        disconnect_->show();
        showPage(connect_page_);
        refreshPhoneList(source, transport);
        return;
      }
      const bool reconnecting = status.message == "Reconnecting";
      status_detail_->setText(status.manual ? "Manual SRT" : reconnecting ? "Reconnecting" : "Connecting");
      connecting_text_->setText(status.manual ? QStringLiteral("Waiting for an SRT stream")
                               : reconnecting ? QStringLiteral("Reconnecting to %1…").arg(phone)
                                              : QStringLiteral("Connecting to %1…").arg(phone));
      connecting_hint_->setText(
          status.manual ? "Start the stream from OpenStream on your phone."
          : transport == QStringLiteral("usb")
              ? "Keep the cable plugged in and USB tethering turned on."
              : "Keep OpenStream open on the phone.");
      showPage(connecting_page_);
      return;
    }

    pending_phone_.clear();
    setDot("#8b949e", "Not connected");
    status_detail_->setText("Not connected");
    showPage(connect_page_);
    if (!status.manual) refreshPhoneList(source, transport);
  }

  void refreshPhoneList(obs_source_t *source, const QString &transport) {
    // Rebuild only on change so hover and focus survive the refresh tick.
    const QByteArray snapshot = openstream_camera_phones_json(source);
    const QJsonArray phones = QJsonDocument::fromJson(snapshot).array();
    bool matching_phone = false;
    for (const QJsonValue &value : phones) {
      matching_phone |= value.toObject().value("match").toBool();
    }

    if (snapshot != phone_snapshot_ || transport != phone_list_transport_) {
      phone_snapshot_ = snapshot;
      phone_list_transport_ = transport;
      while (QLayoutItem *item = phones_layout_->takeAt(0)) {
        // Deferred: a row's own Connect button may be mid-signal.
        if (QWidget *widget = item->widget()) {
          widget->hide();
          widget->deleteLater();
        }
        delete item;
      }
      for (const QJsonValue &value : phones) {
        addPhoneRow(value.toObject(), transport);
      }
    }
    phones_box_->setVisible(!phones.isEmpty());

    QString hint;
    if (phones.isEmpty()) {
      hint = transport == QStringLiteral("usb")
                 ? "<b>Looking for USB phones...</b><br>Plug the phone in with a data cable, "
                   "turn on <b>USB tethering</b> in Android Settings, then open OpenStream."
                 : "<b>Looking for phones...</b><br>Open the OpenStream app on your phone. "
                   "It appears here within a few seconds.";
    } else if (!matching_phone && transport == QStringLiteral("usb")) {
      hint = "No phone is on USB yet. Turn on <b>USB tethering</b>, or switch to Auto.";
    } else if (!matching_phone && transport == QStringLiteral("wifi")) {
      hint = "No phone is reachable over Wi-Fi. Join the same network, or switch to Auto.";
    }
    phones_hint_->setText(hint);
    phones_hint_->setVisible(!hint.isEmpty());
  }

  void addPhoneRow(const QJsonObject &phone, const QString &transport) {
    const QString id = phone.value("id").toString();
    const QString name = phone.value("name").toString();
    const bool usb = phone.value("usb").toBool();
    const bool busy = phone.value("busy").toBool();
    const bool match = phone.value("match").toBool();

    auto *row = new QFrame(phones_box_);
    row->setFrameShape(QFrame::StyledPanel);
    auto *box = new QHBoxLayout(row);
    box->setContentsMargins(10, 8, 10, 8);
    box->setSpacing(10);
    auto *text = new QVBoxLayout();
    text->setSpacing(3);
    auto *title = new QLabel(name, row);
    title->setTextFormat(Qt::PlainText);
    title->setWordWrap(true);
    title->setToolTip(name.toHtmlEscaped());
    title->setSizePolicy(QSizePolicy::Ignored, QSizePolicy::Preferred);
    title->setMinimumWidth(40);
    makeBold(title);
    QString route = usb ? QStringLiteral("USB") : QStringLiteral("Wi-Fi");
    if (usb && phone.value("wifi").toBool()) route += QStringLiteral(" + Wi-Fi");
    if (busy) route += QStringLiteral(" \u00b7 In use by another source");
    auto *subtitle = new QLabel(route, row);
    subtitle->setSizePolicy(QSizePolicy::Ignored, QSizePolicy::Preferred);
    makeSecondary(subtitle);
    text->addWidget(title);
    text->addWidget(subtitle);

    auto *connect_button = new QPushButton("Connect", row);
    connect_button->setMinimumHeight(30);
    connect_button->setAccessibleName("Connect " + name);
    connect_button->setEnabled(match && !busy);
    connect_button->setToolTip(
        busy     ? QStringLiteral("Disconnect it from the other source first")
        : !match ? (transport == QStringLiteral("usb")
                        ? QStringLiteral("Not on USB. Turn on USB tethering or switch to Auto.")
                        : QStringLiteral("Not on Wi-Fi. Switch to Auto or USB."))
                 : QString("Connect " + name + " to this source"));
    connect(connect_button, &QPushButton::clicked, this,
            [this, id, name] { connectPhone(id, name); });
    box->addLayout(text, 1);
    box->addWidget(connect_button, 0, Qt::AlignVCenter);
    phones_layout_->addWidget(row);
  }

  void refreshLensSelector(obs_source_t *source) {
    const size_t count = source ? openstream_camera_lens_count(source) : 0;
    const QString selected =
        source ? QString::fromUtf8(openstream_camera_current_lens(source)) : QString();
    double zoom = 1.0;
    double zoom_min = 1.0;
    double zoom_max = 10.0;
    if (source) openstream_camera_zoom_state(source, &zoom, &zoom_min, &zoom_max);

    QStringList labels;
    for (size_t index = 0; index < count; ++index) {
      labels.append(QString::fromUtf8(openstream_camera_lens_label(source, index)));
    }

    if (!lens_button_group_ || labels != lens_labels_) {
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
        button->setMinimumWidth(36);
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
        auto *waiting = new QLabel("Loading lenses...", lens_buttons_widget_);
        makeSecondary(waiting);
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

    const int min_value = std::max(1, static_cast<int>(std::lround(zoom_min * 10.0)));
    const int max_value = std::max(min_value, static_cast<int>(std::lround(zoom_max * 10.0)));
    const int step = std::clamp((max_value - min_value) / 90, 1, 10);
    QSignalBlocker zoom_blocker(zoom_);
    zoom_->setRange(min_value, max_value);
    zoom_->setSingleStep(step);
    zoom_->setPageStep(step * 5);
    if (!zoom_->isSliderDown() && !zoom_send_timer_->isActive()) {
      zoom_->setValue(
          std::clamp(static_cast<int>(std::lround(zoom * 10.0)), min_value, max_value));
      zoom_value_->setText(QString::number(zoom, 'f', 1) + QChar(0x00d7));
    }
  }

  void refreshProState(obs_source_t *source) {
    const auto state = QJsonDocument::fromJson(openstream_camera_pro_state(source)).object();
    pro_body_->setEnabled(!state.isEmpty());
    {
      QSignalBlocker block(exposure_);
      exposure_->setRange(state.value("exposureMin").toInt(), state.value("exposureMax").toInt());
      exposure_->setEnabled(exposure_->minimum() < exposure_->maximum());
      if (!exposure_->hasFocus()) {
        exposure_->setValue(state.value("exposureCompensation").toInt());
      }
      exposure_->setToolTip("One step = " +
                            QString::number(state.value("exposureStep").toDouble()) + " EV");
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
      // Keep the existing buttons and keyboard focus while capabilities are unchanged.
      QList<int> modes;
      for (const auto mode : state.value("whiteBalanceModes").toArray()) modes << mode.toInt();
      if (modes != white_balance_modes_) {
        white_balance_modes_ = modes;
        while (auto *item = white_balance_options_->takeAt(0)) {
          delete item->widget();
          delete item;
        }
        const QStringList names = {"Off",      "Auto",   "Incandescent", "Fluorescent",
                                   "Warm white", "Daylight", "Cloudy",
                                   "Twilight", "Shade"};
        for (const int value : modes) {
          auto *choice = new QRadioButton(
              value >= 0 && value < names.size() ? names[value] : QString::number(value));
          if (value == 4) choice->setToolTip("Warm fluorescent");
          white_balance_group_->addButton(choice, value);
          white_balance_options_->addWidget(choice);
        }
      }
      const int selected = state.value("whiteBalanceMode").toInt(-1);
      white_balance_group_->setExclusive(false);
      for (auto *button : white_balance_group_->buttons()) {
        button->setChecked(white_balance_group_->id(button) == selected);
      }
      white_balance_group_->setExclusive(true);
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
    bool available = false;
    bool enabled = false;
    if (source) openstream_camera_torch_state(source, &available, &enabled);
    QSignalBlocker blocker(torch_);
    torch_->setChecked(enabled);
    torch_->setEnabled(available || enabled);
    torch_->setToolTip(!available ? "This lens has no torch"
                       : enabled  ? "Turn the torch off"
                                  : "Turn the torch on");
  }

  void refreshSources() {
    const QString selected_uuid = displayed_source_uuid_;

    releaseSources();
    obs_enum_sources(
        [](void *opaque, obs_source_t *source) {
          auto *self = static_cast<OpenStreamDock *>(opaque);
          if (!openstream_is_camera_source(source)) return true;
          self->sources_.push_back(obs_source_get_ref(source));
          return true;
        },
        this);

    QStringList entries;
    for (obs_source_t *source : sources_) {
      const char *raw_name = obs_source_get_name(source);
      const char *raw_uuid = obs_source_get_uuid(source);
      entries << (raw_uuid ? QString::fromUtf8(raw_uuid) : QString()) + '\n' +
                     (raw_name && raw_name[0] ? QString::fromUtf8(raw_name)
                                              : QStringLiteral("OpenStream source"));
    }

    // Keep source choices stable across refreshes so keyboard focus survives.
    if (entries != source_entries_) {
      source_entries_ = entries;
      while (auto *item = source_options_->takeAt(0)) {
        delete item->widget();
        delete item;
      }
      source_index_ = entries.isEmpty() ? -1 : 0;
      int index = 0;
      for (const QString &entry : entries) {
        const qsizetype split = entry.indexOf('\n');
        const QString name = entry.mid(split + 1);
        QString label = name;
        label.replace('&', "&&");
        auto *choice = new QRadioButton(label, source_picker_);
        choice->setMinimumWidth(1);
        choice->setToolTip(name.toHtmlEscaped());
        source_group_->addButton(choice, index);
        source_options_->addWidget(choice);
        if (entry.left(split) == selected_uuid) source_index_ = index;
        ++index;
      }
      if (auto *choice = source_group_->button(source_index_)) choice->setChecked(true);
    }
    updateSelectedSource(false);
    refreshExternalAudioSources();
  }

  void refreshExternalAudioSources() {
    if (!mic_source_combo_) return;
    struct AudioEntry {
      QString uuid;
      QString name;
      bool isMic = false;
    };
    std::vector<AudioEntry> entries;
    obs_enum_sources(
        [](void *param, obs_source_t *src) {
          if (!src || openstream_is_camera_source(src)) return true;
          const uint32_t flags = obs_source_get_output_flags(src);
          if ((flags & OBS_SOURCE_AUDIO) == 0) return true;
          const char *name = obs_source_get_name(src);
          const char *id = obs_source_get_unversioned_id(src);
          const char *uuid = obs_source_get_uuid(src);
          if (name && name[0] != '\0') {
            const QString id_str = id ? QString::fromUtf8(id) : QString();
            const bool is_mic = id_str.contains("input", Qt::CaseInsensitive) ||
                                id_str.contains("mic", Qt::CaseInsensitive) ||
                                id_str.contains("alsa", Qt::CaseInsensitive);
            static_cast<std::vector<AudioEntry> *>(param)->push_back(
                AudioEntry{uuid ? QString::fromUtf8(uuid) : QString::fromUtf8(name),
                           QString::fromUtf8(name),
                           is_mic});
          }
          return true;
        },
        &entries);
    std::sort(entries.begin(), entries.end(), [](const AudioEntry &a, const AudioEntry &b) {
      if (a.isMic != b.isMic) return a.isMic > b.isMic;
      return a.name.compare(b.name, Qt::CaseInsensitive) < 0;
    });
    const QString prev_uuid = mic_source_combo_->currentData(Qt::UserRole + 1).toString();
    QSignalBlocker blocker(mic_source_combo_);
    mic_source_combo_->clear();
    if (entries.empty()) {
      mic_source_combo_->addItem("No external mic", QString());
    } else {
      for (const auto &entry : entries) {
        const QString label = entry.isMic ? entry.name : (entry.name + " (audio)");
        mic_source_combo_->addItem(label, entry.name);
        mic_source_combo_->setItemData(mic_source_combo_->count() - 1, entry.uuid, Qt::UserRole + 1);
      }
      int idx = -1;
      if (!prev_uuid.isEmpty()) {
        for (int i = 0; i < mic_source_combo_->count(); ++i) {
          if (mic_source_combo_->itemData(i, Qt::UserRole + 1).toString() == prev_uuid) {
            idx = i;
            break;
          }
        }
      }
      if (idx >= 0) mic_source_combo_->setCurrentIndex(idx);
    }
    if (obs_source_t *source = currentSource(); source && sync_status_) {
      const OpenStreamConnectionStatus conn = openstream_camera_connection_status(source);
      if (!conn.receiving) {
        if (sync_mic_btn_) sync_mic_btn_->setEnabled(false);
        sync_status_->clear();
        sync_status_->hide();
        return;
      }
      const QJsonDocument doc = QJsonDocument::fromJson(
          QByteArray(openstream_camera_sync_status(source)));
      if (doc.isObject()) {
        const QJsonObject obj = doc.object();
        const QString msg = obj.value("message").toString();
        const double lat_ms = obj.value("measuredLatencyMs").toDouble();
        const bool calibrating = obj.value("active").toBool() || msg.startsWith("Calibrating");
        if (sync_mic_btn_) sync_mic_btn_->setEnabled(!calibrating);
        if (!msg.isEmpty() && msg != "Idle") {
          sync_status_->setText(msg);
          sync_status_->show();
        } else if (lat_ms > 0.0) {
          sync_status_->setText(
              QStringLiteral("Live glass-to-OBS delay: %1 ms").arg(qRound(lat_ms)));
          sync_status_->show();
        } else {
          sync_status_->clear();
          sync_status_->hide();
        }
      } else {
        if (sync_mic_btn_) sync_mic_btn_->setEnabled(true);
        sync_status_->clear();
        sync_status_->hide();
      }
    }
  }

  // Header
  QLabel *status_dot_ = nullptr;
  QLabel *status_title_ = nullptr;
  QLabel *status_detail_ = nullptr;
  QPushButton *disconnect_ = nullptr;
  QWidget *source_picker_ = nullptr;
  QVBoxLayout *source_options_ = nullptr;
  QButtonGroup *source_group_ = nullptr;
  int source_index_ = -1;
  QLabel *feedback_ = nullptr;
  QTimer *feedback_timer_ = nullptr;
  QString dot_color_;

  // Pages
  QLabel *empty_page_ = nullptr;
  QWidget *connect_page_ = nullptr;
  QWidget *connecting_page_ = nullptr;
  QWidget *camera_page_ = nullptr;

  // Connect page
  QWidget *transport_panel_ = nullptr;
  QButtonGroup *transport_group_ = nullptr;
  QWidget *phones_box_ = nullptr;
  QVBoxLayout *phones_layout_ = nullptr;
  QLabel *phones_hint_ = nullptr;
  QByteArray phone_snapshot_;
  QString phone_list_transport_;
  QLabel *connecting_text_ = nullptr;
  QLabel *connecting_hint_ = nullptr;
  QString pending_phone_;
  QString displayed_source_uuid_;
  QWidget *discovery_controls_ = nullptr;
  QPushButton *manual_connect_ = nullptr;

  // Camera page
  QSlider *zoom_ = nullptr;
  QLabel *zoom_value_ = nullptr;
  QTimer *zoom_send_timer_ = nullptr;
  QWidget *lens_buttons_widget_ = nullptr;
  QHBoxLayout *lens_buttons_layout_ = nullptr;
  QButtonGroup *lens_button_group_ = nullptr;
  QStringList lens_labels_ = {QStringLiteral("__loading__")};
  QPushButton *torch_ = nullptr;
  QPushButton *identify_ = nullptr;
  QComboBox *mic_source_combo_ = nullptr;
  QPushButton *sync_mic_btn_ = nullptr;
  QLabel *sync_status_ = nullptr;

  // Pro controls
  QWidget *pro_body_ = nullptr;
  QSpinBox *exposure_ = nullptr;
  QCheckBox *ae_lock_ = nullptr;
  QCheckBox *awb_lock_ = nullptr;
  QCheckBox *focus_lock_ = nullptr;
  QVBoxLayout *white_balance_options_ = nullptr;
  QButtonGroup *white_balance_group_ = nullptr;
  QList<int> white_balance_modes_;
  QDoubleSpinBox *focus_x_ = nullptr;
  QDoubleSpinBox *focus_y_ = nullptr;
  QPushButton *focus_at_ = nullptr;
  QDoubleSpinBox *manual_focus_ = nullptr;
  QPushButton *manual_focus_apply_ = nullptr;
  QDoubleSpinBox *shutter_ = nullptr;
  QSpinBox *iso_ = nullptr;
  QPushButton *manual_exposure_apply_ = nullptr;

  // Settings
  QWidget *settings_ = nullptr;
  QLineEdit *name_ = nullptr;

  QTimer *refresh_ = nullptr;
  QStringList source_entries_;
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
