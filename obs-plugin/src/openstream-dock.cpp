#include "obs-automation.hpp"
#include "openstream-control-api.hpp"
#include "camera-match.hpp"
#include "camera-sync.hpp"
#include "control-json.hpp"
#include "iso-timeline.hpp"
#include "camera-overview.hpp"
#include "scene-presets.hpp"
#include "update-notice.hpp"

#include <QDateTime>
#include <QFileInfo>
#include <QSaveFile>
#include <QUrl>
#include <atomic>
#include <future>

#include <obs-frontend-api.h>
#include <obs-module.h>
#include <QFile>
#include <QFileInfo>
#include <QFutureWatcher>
#include <QSaveFile>
#include <util/bmem.h>

#include <QAbstractButton>
#include <QButtonGroup>
#include <QByteArray>
#include <QCheckBox>
#include <QComboBox>
#include <QDir>
#include <QDockWidget>
#include <QDoubleSpinBox>
#include <QFileDialog>
#include <QFont>
#include <QFormLayout>
#include <QFrame>
#include <QGridLayout>
#include <QHBoxLayout>
#include <QImage>
#include <QJsonArray>
#include <QJsonDocument>
#include <QJsonObject>
#include <QLabel>
#include <QLineEdit>
#include <QMetaObject>
#include <QPixmap>
#include <QPointer>
#include <QPushButton>
#include <QRadioButton>
#include <QScrollArea>
#include <QSettings>
#include <QSignalBlocker>
#include <QSizePolicy>
#include <QSlider>
#include <QSpinBox>
#include <QStandardPaths>
#include <QStyle>
#include <QStringList>
#include <QTabWidget>
#include <QThread>
#include <QTimer>
#include <QToolButton>
#include <QVBoxLayout>
#include <QWidget>
#include <QVariant>

#include <algorithm>
#include <cmath>
#include <cstring>
#include <optional>
#include <set>
#include <vector>

namespace {
constexpr int kSourceRefreshMs = 1500;
constexpr int kFeedbackHoldMs = 4000;

// The last reference may belong to a muxer thread. Publish the result through
// a future so finalization never touches a widget or requires a running event loop.
struct TimelineExport final : openstream::iso::IsoTimeline {
  QString path;
  std::promise<QString> result;

  ~TimelineExport() {
    const auto warning = failed_finalizations
        ? QStringLiteral("Warning: %1 ISO file(s) failed to finalize and were excluded. ")
              .arg(failed_finalizations)
        : QString{};
    // A storage cap can remove early segments before the session ends.
    std::erase_if(clips, [](const auto &clip) {
      return !QFileInfo(QString::fromStdString(clip.path)).isFile();
    });
    for (auto &clip : clips) {
      const QFileInfo file(QString::fromStdString(clip.path));
      clip.path = QUrl::fromLocalFile(file.absoluteFilePath()).toEncoded().toStdString();
    }
    if (clips.empty()) {
      result.set_value(warning + "No ISO media available for FCPXML export.");
      return;
    }
    const auto xml = openstream::iso::make_fcpxml(format, std::move(clips), cuts);
    QSaveFile file(path);
    const auto size = static_cast<qint64>(xml.size());
    if (file.open(QIODevice::WriteOnly) && file.write(xml.data(), size) == size && file.commit())
      result.set_value(warning + "Timeline: " + QDir::toNativeSeparators(path));
    else
      result.set_value(warning + "FCPXML export failed: " + file.errorString());
  }
};

bool collectSceneCameras(obs_scene_t *, obs_sceneitem_t *item, void *data) {
  if (!obs_sceneitem_visible(item)) return true;
  auto *source = obs_sceneitem_get_source(item);
  if (openstream_is_camera_source(source)) {
    static_cast<QStringList *>(data)->append(QString::fromUtf8(obs_source_get_name(source)));
  } else if (auto *nested = obs_sceneitem_is_group(item)
                                ? obs_sceneitem_group_get_scene(item)
                                : obs_scene_from_source(source)) {
    obs_scene_enum_items(nested, collectSceneCameras, data);
  }
  return true;
}

openstream::iso::SceneCut currentSceneCut() {
  openstream::iso::SceneCut cut{};
  if (auto *source = obs_frontend_get_current_scene()) {
    cut.scene = obs_source_get_name(source);
    QStringList cameras;
    if (auto *scene = obs_scene_from_source(source))
      obs_scene_enum_items(scene, collectSceneCameras, &cameras);
    cameras.removeDuplicates();
    cut.cameras = cameras.join(", ").toStdString();
    obs_source_release(source);
  }
  return cut;
}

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
    {"auto", "Auto", "Use USB when the phone is plugged in, otherwise Wi-Fi or a hotspot"},
    {"usb", "USB", "Only connect over a USB data cable (turn on USB tethering on the phone)"},
    {"wifi", "Wi-Fi", "Only connect over Wi-Fi or a hotspot"},
};

class OpenStreamDock final : public QWidget {
 public:
  OpenStreamDock() {
    setObjectName("OpenStreamCameraControl");
    setMinimumSize(180, 120);
    setSizePolicy(QSizePolicy::Expanding, QSizePolicy::Expanding);

    auto *outer = new QVBoxLayout(this);
    outer->setContentsMargins(0, 0, 0, 0);
    tabs_ = new QTabWidget(this);
    tabs_->setObjectName("openstreamDockTabs");
    tabs_->setDocumentMode(true);
    outer->addWidget(tabs_);

    // Tab 1: Camera Control
    auto *scroll = new QScrollArea(tabs_);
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
    tabs_->addTab(scroll, "Camera");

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

    alignment_ = new QWidget(content);
    auto *sync_layout = new QVBoxLayout(alignment_);
    sync_layout->setContentsMargins(0, 0, 0, 0);
    auto *sync_controls = new QHBoxLayout();
    auto_sync_ = new QCheckBox("Auto Sync", alignment_);
    auto_sync_->setToolTip("Delay this camera to match the slowest active camera (up to 500 ms).");
    manual_sync_ = new QSpinBox(alignment_);
    manual_sync_->setRange(-openstream::kMaxSyncMs, openstream::kMaxSyncMs);
    manual_sync_->setKeyboardTracking(false);
    manual_sync_->setToolTip("Adjust this camera's audio and video together. Total delay is limited to 0–500 ms.");
    sync_controls->addWidget(auto_sync_);
    sync_controls->addStretch();
    auto *offset_label = new QLabel("Manual Offset (ms)", alignment_);
    offset_label->setBuddy(manual_sync_);
    sync_controls->addWidget(offset_label);
    sync_controls->addWidget(manual_sync_);
    sync_layout->addLayout(sync_controls);
    timing_ = new QLabel(alignment_);
    makeSecondary(timing_);
    sync_layout->addWidget(timing_);
    layout->addWidget(alignment_);
    const auto save_sync = [this] {
      if (auto *source = currentSource())
        openstream_set_camera_alignment(source, auto_sync_->isChecked(), manual_sync_->value());
    };
    connect(auto_sync_, &QCheckBox::toggled, this, save_sync);
    connect(manual_sync_, &QSpinBox::valueChanged, this, save_sync);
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
    camera_layout->addWidget(buildPresets(camera_page_));
    camera_layout->addWidget(controls_group);
    layout->addWidget(camera_page_);

    buildSettings(content, layout);
    layout->addWidget(new UpdateNotice(content));

    layout->addStretch();

    // Tab 2: Recording (Live Preview + Source Selector + Zero-CPU ISO Recording)
    auto *rec_scroll = new QScrollArea(tabs_);
    rec_scroll->setObjectName("openstreamRecordingScroll");
    rec_scroll->setWidgetResizable(true);
    rec_scroll->setMinimumSize(0, 0);
    rec_scroll->setSizePolicy(QSizePolicy::Ignored, QSizePolicy::Ignored);
    rec_scroll->setFrameShape(QFrame::NoFrame);
    auto *rec_content = new QWidget(rec_scroll);
    auto *rec_layout = new QVBoxLayout(rec_content);
    rec_layout->setSizeConstraint(QLayout::SetMinAndMaxSize);
    rec_layout->setContentsMargins(10, 12, 10, 12);
    rec_layout->setSpacing(12);
    rec_scroll->setWidget(rec_content);
    buildIsoRecordingPanel(rec_content, rec_layout);
    rec_layout->addStretch();
    tabs_->addTab(rec_scroll, "Recording");

    // Tab 3: every camera at once
    auto *all_scroll = new QScrollArea(tabs_);
    all_scroll->setObjectName("openstreamOverviewScroll");
    all_scroll->setWidgetResizable(true);
    all_scroll->setMinimumSize(0, 0);
    all_scroll->setSizePolicy(QSizePolicy::Ignored, QSizePolicy::Ignored);
    all_scroll->setFrameShape(QFrame::NoFrame);
    auto *all_content = new QWidget(all_scroll);
    auto *all_layout = new QVBoxLayout(all_content);
    all_layout->setContentsMargins(10, 12, 10, 12);
    overview_ = new CameraOverview(all_content);
    overview_->setMatchHandler([this](const QString &uuid) { captureSettings({}, true, uuid); });
    all_layout->addWidget(overview_);
    all_layout->addStretch();
    all_scroll->setWidget(all_content);
    tabs_->addTab(all_scroll, "All cameras");

    preview_timer_ = new QTimer(this);
    preview_timer_->setInterval(200);  // ~5 FPS lightweight preview only while Recording tab is open
    connect(preview_timer_, &QTimer::timeout, this, [this] { refreshIsoPreview(); });
    connect(tabs_, &QTabWidget::currentChanged, this, [this] { updatePreviewTimer(); });

    obs_frontend_add_event_callback(&OpenStreamDock::onObsFrontendEvent, this);
    frontend_callback_registered_ = true;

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

  void runAction(automation::Action action) {
    if (exiting_) return;
    using automation::Action;
    if (action == Action::ToggleIso || action == Action::StartIso || action == Action::StopIso) {
      refreshSources();
      if (action == Action::StopIso || (action == Action::ToggleIso && anySourceIsoRecording()))
        stopAllIsoRecordings(false);
      else
        startSelectedIsoRecordings(false);
    } else if (auto *source = currentSource()) {
      openstream_camera_action(source, action);
    }
  }

  void runRequest(automation::Action action, const QJsonObject &args) {
    if (exiting_) return;
    using automation::Action;
    const QString preset = args.value("preset").toString().trimmed();
    const QString uuid = args.value("sourceUuid").toString();
    const QString scene = args.value("scene").toString();
    if (action == Action::SavePreset) {
      captureSettings(preset, false, uuid);
    } else if (action == Action::MatchCameras) {
      captureSettings({}, true, uuid);
    } else if (action == Action::DeletePreset && library_.presets.contains(preset)) {
      auto next = library_;
      next.remove(preset);
      persist(next, {}, "Preset and its scene links deleted.");
    } else if (action == Action::LinkScenePreset && library_.presets.contains(preset)) {
      auto next = library_;
      next.scenes[scene][uuid] = preset;
      const auto live = liveScenesByUuid();
      for (auto it = live.cbegin(); it != live.cend(); ++it)
        if (it.value() == scene) next.track_scene(it.key(), scene);
      persist(next, preset, "Preset linked to scene.");
    } else if (action == Action::UnlinkScenePreset && !library_.lookup(scene, uuid).isEmpty()) {
      auto next = library_;
      next.scenes[scene].remove(uuid);
      if (next.scenes[scene].isEmpty()) next.scenes.remove(scene);
      scene_presets::shared_preset_store().coordinator().clear_pending_for(uuid);
      persist(next, {}, "Scene link removed.");
    }
  }

  void watchDockVisibility() {
    auto *dock = qobject_cast<QDockWidget *>(parentWidget());
    if (!dock) return;
    // Qt may keep a tabified dock widget visible while another dock covers it.
    connect(dock, &QDockWidget::visibilityChanged, this, [this](bool exposed) {
      if (dock_exposed_ == exposed) return;
      dock_exposed_ = exposed;
      updateDockVisibility();
    });
  }

  ~OpenStreamDock() override { handleFrontendExit(); }

 private:
  void handleFrontendExit() {
    exiting_ = true;
    scene_presets::shared_preset_store().coordinator().begin_exit();
    if (refresh_) refresh_->stop();
    if (preview_timer_) preview_timer_->stop();
    if (zoom_send_timer_) zoom_send_timer_->stop();
    if (feedback_timer_) feedback_timer_->stop();
    if (frontend_callback_registered_) {
      frontend_callback_registered_ = false;
      obs_frontend_remove_event_callback(&OpenStreamDock::onObsFrontendEvent, this);
    }
    openstream_stop_all_iso_recordings();
    scene_presets::shared_preset_store().reset();
    releaseSources();
  }

  void showEvent(QShowEvent *event) override {
    QWidget::showEvent(event);
    widget_shown_ = true;
    updateDockVisibility();
  }

  void hideEvent(QHideEvent *event) override {
    widget_shown_ = false;
    updatePreviewTimer();
    QWidget::hideEvent(event);
  }

  bool dockVisible() const { return !exiting_ && widget_shown_ && dock_exposed_; }

  void updateDockVisibility() {
    if (dockVisible()) refreshSources();
    updatePreviewTimer();
  }

  void updatePreviewTimer() {
    if (dockVisible() && tabs_->currentIndex() == 1) {
      preview_timer_->start();
      refreshIsoPreview();
    } else {
      preview_timer_->stop();
    }
  }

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
    safety_ = new QLabel(parent);
    safety_->setTextFormat(Qt::PlainText);
    safety_->setWordWrap(true);
    safety_->hide();
    text->addWidget(safety_);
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

  camera_presets::Library library_;
  QString preset_path_;
  QComboBox *preset_names_ = nullptr;
  QLabel *scene_link_ = nullptr;

  static QString currentScene() {
    auto *scene = obs_frontend_get_current_scene();
    if (!scene) return {};
    const auto name = QString::fromUtf8(obs_source_get_name(scene));
    obs_source_release(scene);
    return name;
  }

  static QString currentSceneUuid() {
    auto *scene = obs_frontend_get_current_scene();
    if (!scene) return {};
    const auto uuid = QString::fromUtf8(obs_source_get_uuid(scene));
    obs_source_release(scene);
    return uuid;
  }

  static QMap<QString, QString> liveScenesByUuid() {
    QMap<QString, QString> scenes;
    obs_frontend_source_list list = {};
    obs_frontend_get_scenes(&list);
    for (size_t i = 0; i < list.sources.num; ++i) {
      obs_source_t *s = list.sources.array[i];
      if (!s) continue;
      const char *uuid = obs_source_get_uuid(s);
      const char *name = obs_source_get_name(s);
      if (uuid && uuid[0] && name && name[0])
        scenes.insert(QString::fromUtf8(uuid), QString::fromUtf8(name));
    }
    obs_frontend_source_list_free(&list);
    return scenes;
  }

  static QString currentSceneCollection() {
    char *raw = obs_frontend_get_current_scene_collection();
    if (!raw) return {};
    const QString name = QString::fromUtf8(raw);
    bfree(raw);
    return name;
  }

  void updateSceneLink() {
    const auto scene = currentScene();
    const auto name = library_.lookup(scene, displayed_source_uuid_);
    const bool waiting = !name.isEmpty() &&
        scene_presets::shared_preset_store().coordinator().has_pending(displayed_source_uuid_, scene);
    const auto linked_scenes = library_.scenes_for_source(displayed_source_uuid_);
    const int other_count = static_cast<int>(linked_scenes.size()) - (name.isEmpty() ? 0 : 1);
    QString text;
    if (scene.isEmpty()) {
      text = QStringLiteral("No active scene");
    } else {
      text = QString("%1: %2").arg(scene, name.isEmpty() ? "No preset linked" : name);
      if (waiting) text += QStringLiteral(" (waiting for camera)");
      if (other_count > 0)
        text += QStringLiteral(" (+%1 other scene%2)").arg(other_count).arg(other_count == 1 ? "" : "s");
    }
    if (scene_link_->text() != text) scene_link_->setText(text);
    QString tip;
    if (!linked_scenes.isEmpty()) {
      QStringList lines;
      for (const QString &s : linked_scenes)
        lines << QStringLiteral("%1: %2").arg(s, library_.lookup(s, displayed_source_uuid_));
      tip = lines.join(QChar('\n'));
    }
    if (scene_link_->toolTip() != tip) scene_link_->setToolTip(tip);
  }

  camera_presets::Generation scene_generation_;
  QMap<QString, camera_presets::Generation> save_generations_;

  bool queuePreset(obs_source_t *source, const QJsonObject &settings, camera_presets::Scope scope,
                   camera_presets::Generation::Ticket ticket = {}) {
    auto future = openstream_apply_preset(source, settings, scope, ticket);
    if (!future) return false;
    auto *watcher = new QFutureWatcher<camera_presets::ApplyResult>(this);
    connect(watcher, &QFutureWatcher<camera_presets::ApplyResult>::finished, this, [this, watcher, ticket] {
      watcher->deleteLater();
      if (!ticket.current() || !watcher->future().resultCount()) return;
      const auto result = watcher->result();
      if (result == camera_presets::ApplyResult::Partial)
        flash("Only some camera settings could be applied.");
      else if (result == camera_presets::ApplyResult::Failed)
        flash("Could not apply camera settings.");
    });
    watcher->setFuture(*future);
    return true;
  }

  void recallScene(camera_presets::Generation::Ticket scene_ticket) {
    if (exiting_ || !scene_ticket.current()) return;
    const auto scene = currentScene();
    const auto links = library_.scenes.value(scene);
    const auto actions = scene_presets::shared_preset_store().coordinator().plan_scene_recall(
        scene, links, library_.presets, scene_ticket, [](const QString &uuid) {
          auto *source = obs_get_source_by_uuid(uuid.toUtf8().constData());
          if (!source) return false;
          const auto status = openstream_camera_connection_status(source);
          const bool ready = openstream_is_camera_source(source) && status.receiving && !status.manual;
          obs_source_release(source);
          return ready;
        });
    updateSceneLink();
    for (const auto &action : actions) {
      auto *source = obs_get_source_by_uuid(action.source_uuid.toUtf8().constData());
      if (!source) continue;
      const auto ticket = action.ticket;
      if (openstream_is_camera_source(source) && openstream_camera_connection_status(source).receiving)
        queuePreset(source, library_.presets.value(action.preset_name), camera_presets::Scope::Full, ticket);
      obs_source_release(source);
    }
  }

  void flushPendingSceneRecalls() {
    if (exiting_) return;
    const auto scene = currentScene();
    if (scene.isEmpty()) return;
    auto &coordinator = scene_presets::shared_preset_store().coordinator();
    bool recalled = false;
    for (obs_source_t *source : sources_) {
      const auto status = openstream_camera_connection_status(source);
      if (!status.receiving || status.manual) continue;
      const QString uuid = QString::fromUtf8(obs_source_get_uuid(source));
      if (const auto pending = coordinator.consume_pending_online(uuid, scene, library_)) {
        queuePreset(source, library_.presets.value(pending->preset_name),
                    camera_presets::Scope::Full, pending->ticket);
        recalled = true;
      }
    }
    if (recalled) updateSceneLink();
  }

  void reconcileScenes() {
    if (exiting_) return;
    auto next = library_;
    if (scene_presets::shared_preset_store().coordinator().reconcile_scenes(
            currentSceneCollection(), liveScenesByUuid(), next)) {
      persist(std::move(next), {}, {});
    } else {
      updateSceneLink();
    }
  }

  void persist(camera_presets::Library next, const QString &name, const QString &message) {
    QSaveFile file(preset_path_);
    const auto bytes = next.serialize();
    if (preset_path_.isEmpty() || !QDir().mkpath(QFileInfo(preset_path_).absolutePath()) ||
        !file.open(QIODevice::WriteOnly) || file.write(bytes) != bytes.size() || !file.commit()) {
      if (!message.isEmpty()) flash("Could not save the camera preset file.");
      return;
    }
    for (auto it = library_.presets.cbegin(); it != library_.presets.cend(); ++it)
      if (!next.presets.contains(it.key())) save_generations_.remove(it.key());
    library_ = std::move(next);
    scene_presets::shared_preset_store().publish(library_);
    const QString prev_text = name.isEmpty() ? preset_names_->currentText() : name;
    preset_names_->clear();
    preset_names_->addItems(library_.presets.keys());
    if (!prev_text.isEmpty() && library_.presets.contains(prev_text))
      preset_names_->setCurrentText(prev_text);
    updateSceneLink();
    if (!message.isEmpty()) flash(message);
  }

  obs_source_t *findSourceByUuid(const QString &uuid) const {
    if (uuid.isEmpty()) return currentSource();
    for (obs_source_t *source : sources_) {
      const char *raw = obs_source_get_uuid(source);
      if (raw && QString::fromUtf8(raw) == uuid) return source;
    }
    return nullptr;
  }

  void captureSettings(const QString &name, bool match, const QString &reference_uuid = {}) {
    auto *source = findSourceByUuid(reference_uuid);
    if (!source) return showNoSource();
    if (!match && name.isEmpty()) return flash("Enter a preset name first.");
    const QString uuid = QString::fromUtf8(obs_source_get_uuid(source));
    const QString ref_name = QString::fromUtf8(obs_source_get_name(source));
    const auto generation = match ? camera_presets::Generation::Ticket{} : save_generations_[name].advance();
    auto *watcher = new QFutureWatcher<QJsonObject>(this);
    connect(watcher, &QFutureWatcher<QJsonObject>::finished, this, [this, watcher, uuid, ref_name, name, match, generation] {
      watcher->deleteLater();
      if (!generation.current()) return;
      if (watcher->future().resultCount() == 0 || !camera_presets::valid(watcher->result())) {
        if (match && overview_) overview_->showMatchSummary("Could not read settings from " + ref_name + ".");
        return flash("Could not read camera settings.");
      }
      const auto settings = watcher->result();
      if (!match) {
        auto next = library_;
        next.presets.insert(name, settings);
        return persist(next, name, "Camera preset saved.");
      }
      struct BatchState {
        QString ref_name;
        QJsonObject ref_preset;
        std::vector<camera_match::CameraReport> reports;
        int pending = 0;
      };
      auto batch = std::make_shared<BatchState>();
      batch->ref_name = ref_name;
      batch->ref_preset = settings;
      int connected = 0, queued = 0;
      for (auto *target : sources_) {
        const QString target_uuid = QString::fromUtf8(obs_source_get_uuid(target));
        if (QString::fromUtf8(obs_source_get_uuid(target)) == uuid) continue;
        const QString target_name = QString::fromUtf8(obs_source_get_name(target));
        const auto status = openstream_camera_connection_status(target);
        if (!status.receiving || status.manual) {
          batch->reports.push_back(camera_match::make_skipped_report(
              target_name, target_uuid,
              status.manual ? QStringLiteral("manual SRT source") : QStringLiteral("not connected")));
          continue;
        }
        ++connected;
        const auto ticket =
            scene_presets::shared_preset_store().coordinator().record_manual_change(target_uuid);
        auto future = openstream_apply_preset_detailed(target, settings, camera_presets::Scope::Match, ticket);
        if (!future) {
          camera_match::CameraReport failed{target_name, target_uuid, {}};
          failed.report.outcome = camera_presets::CameraOutcome::Failed;
          failed.report.reason = QStringLiteral("control queue full");
          batch->reports.push_back(std::move(failed));
          continue;
        }
        ++queued;
        const size_t slot = batch->reports.size();
        batch->reports.push_back({target_name, target_uuid, {}});
        ++batch->pending;
        auto *apply_watcher = new QFutureWatcher<camera_presets::ApplyReport>(this);
        connect(apply_watcher, &QFutureWatcher<camera_presets::ApplyReport>::finished, this,
                [this, apply_watcher, batch, slot] {
                  apply_watcher->deleteLater();
                  if (apply_watcher->future().resultCount() > 0) {
                    batch->reports[slot].report = apply_watcher->result();
                  } else {
                    batch->reports[slot].report.outcome = camera_presets::CameraOutcome::Failed;
                    batch->reports[slot].report.reason = QStringLiteral("camera did not respond");
                  }
                  if (--batch->pending == 0) {
                    const QString summary = camera_match::format_batch_summary(
                        batch->ref_name, batch->ref_preset, batch->reports);
                    if (overview_) overview_->showMatchSummary(summary);
                    flash(summary.section(QChar('\n'), 0, 0));
                  }
                });
        apply_watcher->setFuture(*future);
      }
      if (batch->pending == 0) {
        const QString summary = camera_match::format_batch_summary(
            batch->ref_name, batch->ref_preset, batch->reports);
        if (overview_) overview_->showMatchSummary(summary);
      }
      flash(connected ? QString("Match WB & Exposure queued for %1 of %2 cameras.").arg(queued).arg(connected)
                      : "No other connected cameras.");
    });
    watcher->setFuture(openstream_capture_preset(source));
  }

  Section *buildPresets(QWidget *parent) {
    auto *section = new Section("Camera presets", parent);
    auto *grid = new QGridLayout(section->body());
    grid->setContentsMargins(4, 0, 0, 0);
    preset_names_ = new QComboBox(section);
    preset_names_->setEditable(true);
    preset_names_->setInsertPolicy(QComboBox::NoInsert);
    preset_names_->setSizeAdjustPolicy(QComboBox::AdjustToMinimumContentsLengthWithIcon);
    preset_names_->lineEdit()->setPlaceholderText("Preset name");
    preset_names_->setAccessibleName("Camera preset name");
    grid->addWidget(preset_names_, 0, 0, 1, 2);
    auto *save = new QPushButton("Save", section);
    save->setToolTip("Save current settings, replacing any preset with this name");
    auto *apply = new QPushButton("Apply", section);
    auto *remove = new QPushButton("Delete", section);
    auto *match = new QPushButton("Match All", section);
    match->setToolTip(QString::fromUtf8(camera_match::kNoColorCalibrationNotice));
    grid->addWidget(save, 1, 0);
    grid->addWidget(apply, 1, 1);
    grid->addWidget(remove, 2, 0);
    grid->addWidget(match, 2, 1);
    scene_link_ = new QLabel(section);
    scene_link_->setWordWrap(true);
    scene_link_->setTextFormat(Qt::PlainText);
    grid->addWidget(scene_link_, 3, 0, 1, 2);
    auto *link = new QPushButton("Link scene", section);
    link->setToolTip("Apply this preset to this camera when the current program scene goes live. "
                     "Manual changes made afterwards stay in effect until you switch scenes.");
    auto *unlink = new QPushButton("Unlink", section);
    grid->addWidget(link, 4, 0);
    grid->addWidget(unlink, 4, 1);

    if (char *path = obs_module_config_path("camera-presets.json")) {
      preset_path_ = QString::fromUtf8(path);
      bfree(path);
      QFile file(preset_path_);
      if (file.exists() && (!file.open(QIODevice::ReadOnly) || !library_.load(file.readAll()))) {
        preset_path_.clear();  // Preserve an unreadable or newer config.
        scene_link_->setToolTip("Could not load camera-presets.json");
        blog(LOG_WARNING, "[OpenStream] Cannot load camera-presets.json");
      }
    }
    scene_presets::shared_preset_store().publish(library_);
    reconcileScenes();
    preset_names_->addItems(library_.presets.keys());
    auto name = [this] { return preset_names_->currentText().trimmed(); };
    connect(save, &QPushButton::clicked, this, [this, name] { captureSettings(name(), false); });
    connect(match, &QPushButton::clicked, this, [this] { captureSettings({}, true); });
    connect(apply, &QPushButton::clicked, this, [this, name] {
      if (!library_.presets.contains(name())) return flash("Select a saved preset first.");
      const auto ticket =
          scene_presets::shared_preset_store().coordinator().record_manual_change(displayed_source_uuid_);
      flash(queuePreset(currentSource(), library_.presets.value(name()), camera_presets::Scope::Full, ticket)
                ? "Camera preset queued." : "Could not queue camera preset.");
    });
    connect(remove, &QPushButton::clicked, this, [this, name] {
      if (!library_.presets.contains(name())) return flash("Select a saved preset first.");
      auto next = library_;
      next.remove(name());
      persist(next, {}, "Preset and its scene links deleted.");
    });
    connect(link, &QPushButton::clicked, this, [this, name] {
      const auto scene = currentScene();
      if (scene.isEmpty() || displayed_source_uuid_.isEmpty()) return flash("Select a scene and camera.");
      if (!library_.presets.contains(name())) return flash("Select a saved preset first.");
      auto next = library_;
      next.scenes[scene][displayed_source_uuid_] = name();
      next.track_scene(currentSceneUuid(), scene);
      persist(next, name(), "Preset linked to current scene.");
    });
    connect(unlink, &QPushButton::clicked, this, [this, name] {
      const auto scene = currentScene();
      if (library_.lookup(scene, displayed_source_uuid_).isEmpty()) return flash("No preset linked.");
      auto next = library_;
      next.scenes[scene].remove(displayed_source_uuid_);
      if (next.scenes[scene].isEmpty()) next.scenes.remove(scene);
      scene_presets::shared_preset_store().coordinator().clear_pending_for(displayed_source_uuid_);
      persist(next, name(), "Scene link removed.");
    });
    return section;
  }

  Section *buildProControls(QWidget *parent) {
    auto *controls_group = new Section("Pro controls", parent);
    auto *form = new QFormLayout(controls_group->body());
    form->setContentsMargins(4, 0, 0, 0);
    form->setVerticalSpacing(6);
    form->setRowWrapPolicy(QFormLayout::WrapLongRows);
    form->setFieldGrowthPolicy(QFormLayout::AllNonFixedFieldsGrow);

    orientation_lock_ = new QComboBox(controls_group);
    orientation_lock_->setAccessibleName("Camera orientation lock");
    orientation_lock_->addItem("Auto", "auto");
    for (int angle : {0, 90, 180, 270}) {
      orientation_lock_->addItem(QString::number(angle) + QChar(0x00b0), QString::number(angle));
    }
    mirror_ = new QCheckBox("Mirror horizontally", controls_group);
    form->addRow("Orientation", orientation_lock_);
    form->addRow(mirror_);
    connect(orientation_lock_, &QComboBox::activated, this, [this](int index) {
      sendPro({{"command", "orientationLock"},
               {"orientationLock", orientation_lock_->itemData(index).toString()}});
    });
    connect(mirror_, &QCheckBox::clicked, this, [this](bool checked) {
      sendPro({{"command", "mirror"}, {"mirror", checked}});
    });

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

    stabilization_ = new QComboBox(controls_group->body());
    stabilization_->setAccessibleName("Stabilization");
    form->addRow("Stabilization", stabilization_);
    connect(stabilization_, &QComboBox::activated, this, [this](int index) {
      sendPro({{"command", "stabilization"}, {"mode", stabilization_->itemData(index).toString()}});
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

  void buildIsoRecordingPanel(QWidget *parent, QVBoxLayout *layout) {
    iso_panel_ = new QFrame(parent);
    iso_panel_->setObjectName("openstreamIsoPanel");
    iso_panel_->setFrameShape(QFrame::NoFrame);
    auto *panel_layout = new QVBoxLayout(iso_panel_);
    panel_layout->setContentsMargins(0, 0, 0, 0);
    panel_layout->setSpacing(10);

    // Live Preview box for the selected camera source (even off-scene cameras)
    auto *preview_frame = new QFrame(iso_panel_);
    preview_frame->setObjectName("openstreamIsoPreviewFrame");
    preview_frame->setFrameShape(QFrame::StyledPanel);
    auto *preview_box = new QVBoxLayout(preview_frame);
    preview_box->setContentsMargins(6, 6, 6, 6);
    preview_box->setSpacing(4);

    iso_preview_label_ = new QLabel("Select a camera below to preview", preview_frame);
    iso_preview_label_->setObjectName("openstreamIsoPreview");
    iso_preview_label_->setAlignment(Qt::AlignCenter);
    iso_preview_label_->setMinimumHeight(140);
    iso_preview_label_->setSizePolicy(QSizePolicy::Expanding, QSizePolicy::Fixed);
    iso_preview_label_->setStyleSheet(
        QStringLiteral("QLabel { background-color: #111318; color: #8b949e; border-radius: 4px; }"));
    preview_box->addWidget(iso_preview_label_);

    iso_preview_caption_ = new QLabel("No camera selected", preview_frame);
    iso_preview_caption_->setObjectName("openstreamIsoPreviewCaption");
    iso_preview_caption_->setTextFormat(Qt::PlainText);
    makeSecondary(iso_preview_caption_);
    preview_box->addWidget(iso_preview_caption_);
    panel_layout->addWidget(preview_frame);

    // Checkable source selector (choose which sources to record + click to preview)
    auto *sources_header = new QHBoxLayout();
    auto *sources_title = new QLabel("Sources to record", iso_panel_);
    makeBold(sources_title);
    sources_header->addWidget(sources_title, 1);
    auto *select_all_btn = new QToolButton(iso_panel_);
    select_all_btn->setText("All");
    select_all_btn->setToolTip("Select all OpenStream cameras for recording");
    auto *select_none_btn = new QToolButton(iso_panel_);
    select_none_btn->setText("None");
    select_none_btn->setToolTip("Unselect all OpenStream cameras");
    sources_header->addWidget(select_all_btn);
    sources_header->addWidget(select_none_btn);
    panel_layout->addLayout(sources_header);

    iso_sources_box_ = new QWidget(iso_panel_);
    iso_sources_box_->setObjectName("openstreamIsoSourceList");
    iso_sources_layout_ = new QVBoxLayout(iso_sources_box_);
    iso_sources_layout_->setContentsMargins(0, 0, 0, 0);
    iso_sources_layout_->setSpacing(4);
    panel_layout->addWidget(iso_sources_box_);

    iso_empty_label_ = new QLabel(
        "Add an OpenStream Camera source in OBS (in any scene) to preview and record it here.",
        iso_panel_);
    iso_empty_label_->setWordWrap(true);
    makeSecondary(iso_empty_label_);
    panel_layout->addWidget(iso_empty_label_);

    iso_status_label_ = new QLabel("Zero-CPU stream-copy (records off-scene cams too)", iso_panel_);
    iso_status_label_->setObjectName("openstreamIsoStatus");
    iso_status_label_->setTextFormat(Qt::PlainText);
    makeSecondary(iso_status_label_);
    panel_layout->addWidget(iso_status_label_);

    auto *btn_row = new QHBoxLayout();
    btn_row->setSpacing(6);
    iso_record_all_btn_ = new QPushButton(QStringLiteral("\u25cf Record Selected"), iso_panel_);
    iso_record_all_btn_->setObjectName("openstreamIsoRecordAll");
    iso_record_all_btn_->setMinimumHeight(34);
    makeBold(iso_record_all_btn_);
    iso_record_all_btn_->setToolTip(
        "Record all checked OpenStream cameras to separate compact files without re-encoding, "
        "even cameras not in the active OBS scene");
    iso_record_one_btn_ = new QPushButton("Record Previewed", iso_panel_);
    iso_record_one_btn_->setObjectName("openstreamIsoRecordOne");
    iso_record_one_btn_->setMinimumHeight(34);
    iso_record_one_btn_->setToolTip("Start or stop ISO recording for only the previewed camera");
    btn_row->addWidget(iso_record_all_btn_, 1);
    btn_row->addWidget(iso_record_one_btn_, 1);
    panel_layout->addLayout(btn_row);

    iso_sync_obs_ = new QCheckBox("Sync with OBS Start/Stop Recording", iso_panel_);
    iso_sync_obs_->setObjectName("openstreamIsoSyncObs");
    iso_sync_obs_->setToolTip(
        "Automatically start and stop ISO recording for all checked OpenStream cameras "
        "whenever you start or stop recording in OBS");
    panel_layout->addWidget(iso_sync_obs_);
    iso_export_ = new QCheckBox("Export FCPXML timeline", iso_panel_);
    iso_export_->setToolTip("Save aligned camera lanes and program scene markers on stop");
    panel_layout->addWidget(iso_export_);
    iso_export_status_ = new QLabel(iso_panel_);
    iso_export_status_->setTextFormat(Qt::PlainText);
    iso_export_status_->setTextInteractionFlags(Qt::TextSelectableByMouse);
    iso_export_status_->setWordWrap(true);
    iso_export_status_->hide();
    panel_layout->addWidget(iso_export_status_);

    auto *iso_settings_section = new Section("ISO settings", iso_panel_);
    auto *form = new QFormLayout(iso_settings_section->body());
    form->setContentsMargins(4, 0, 0, 0);
    form->setVerticalSpacing(6);
    form->setRowWrapPolicy(QFormLayout::WrapLongRows);
    form->setFieldGrowthPolicy(QFormLayout::AllNonFixedFieldsGrow);

    auto *dir_row = new QHBoxLayout();
    dir_row->setSpacing(4);
    iso_dir_edit_ = new QLineEdit(iso_settings_section);
    iso_dir_edit_->setObjectName("openstreamIsoOutputDir");
    iso_dir_edit_->setPlaceholderText("Folder for per-camera ISO files");
    auto *browse_btn = new QPushButton("Browse", iso_settings_section);
    browse_btn->setToolTip("Choose where to save per-camera ISO recordings");
    dir_row->addWidget(iso_dir_edit_, 1);
    dir_row->addWidget(browse_btn);
    form->addRow("Save folder", dir_row);

    iso_container_combo_ = new QComboBox(iso_settings_section);
    iso_container_combo_->setObjectName("openstreamIsoContainer");
    iso_container_combo_->addItem("MKV (Crash-safe, compact)", "mkv");
    iso_container_combo_->addItem("MP4 (Fragmented)", "mp4");
    form->addRow("Format", iso_container_combo_);

    iso_storage_cap_combo_ = new QComboBox(iso_settings_section);
    iso_storage_cap_combo_->setObjectName("openstreamIsoStorageCap");
    iso_storage_cap_combo_->setToolTip(
        "Automatically deletes the oldest OpenStream ISO files when this folder exceeds the cap");
    iso_storage_cap_combo_->addItem("Unlimited", 0);
    iso_storage_cap_combo_->addItem("5 GB max", 5);
    iso_storage_cap_combo_->addItem("10 GB max", 10);
    iso_storage_cap_combo_->addItem("25 GB max", 25);
    iso_storage_cap_combo_->addItem("50 GB max", 50);
    iso_storage_cap_combo_->addItem("100 GB max", 100);
    form->addRow("Storage cap", iso_storage_cap_combo_);

    iso_segment_combo_ = new QComboBox(iso_settings_section);
    iso_segment_combo_->setObjectName("openstreamIsoSegment");
    iso_segment_combo_->setToolTip("Split long ISO recordings into compact chunks");
    iso_segment_combo_->addItem("Single file", 0);
    iso_segment_combo_->addItem("Every 15 min", 15);
    iso_segment_combo_->addItem("Every 30 min", 30);
    iso_segment_combo_->addItem("Every 60 min", 60);
    form->addRow("Split", iso_segment_combo_);

    iso_skip_hidden_decode_ = new QCheckBox("Save CPU on off-scene cams", iso_settings_section);
    iso_skip_hidden_decode_->setObjectName("openstreamIsoSkipHiddenDecode");
    iso_skip_hidden_decode_->setToolTip(
        "Skip video decoding for cameras not currently visible in OBS while still "
        "recording their full stream to disk");
    form->addRow(iso_skip_hidden_decode_);

    iso_include_audio_ = new QCheckBox("Include camera audio", iso_settings_section);
    iso_include_audio_->setObjectName("openstreamIsoIncludeAudio");
    form->addRow(iso_include_audio_);

    panel_layout->addWidget(iso_settings_section);
    layout->addWidget(iso_panel_);

    loadIsoSettings();

    connect(select_all_btn, &QToolButton::clicked, this, [this] {
      iso_unchecked_uuids_.clear();
      refreshIsoStatus();
    });
    connect(select_none_btn, &QToolButton::clicked, this, [this] {
      for (obs_source_t *source : sources_) {
        const char *uuid = obs_source_get_uuid(source);
        if (uuid && uuid[0]) iso_unchecked_uuids_.insert(QString::fromUtf8(uuid));
      }
      refreshIsoStatus();
    });

    connect(browse_btn, &QPushButton::clicked, this, [this] {
      const QString start_dir = iso_dir_edit_->text().trimmed().isEmpty()
                                    ? defaultIsoOutputDir()
                                    : iso_dir_edit_->text().trimmed();
      const QString chosen = QFileDialog::getExistingDirectory(
          this, "Choose OpenStream ISO Recording Folder", start_dir);
      if (!chosen.isEmpty()) {
        iso_dir_edit_->setText(QDir::toNativeSeparators(chosen));
        saveIsoSettings();
      }
    });
    connect(iso_dir_edit_, &QLineEdit::editingFinished, this, [this] { saveIsoSettings(); });
    connect(iso_export_, &QCheckBox::toggled, this, [this] { saveIsoSettings(); });
    connect(iso_sync_obs_, &QCheckBox::toggled, this, [this] { saveIsoSettings(); });
    connect(iso_container_combo_, &QComboBox::currentIndexChanged, this,
            [this] { saveIsoSettings(); });
    connect(iso_storage_cap_combo_, &QComboBox::currentIndexChanged, this,
            [this] { saveIsoSettings(); });
    connect(iso_segment_combo_, &QComboBox::currentIndexChanged, this,
            [this] { saveIsoSettings(); });
    connect(iso_skip_hidden_decode_, &QCheckBox::toggled, this, [this] { saveIsoSettings(); });
    connect(iso_include_audio_, &QCheckBox::toggled, this, [this] { saveIsoSettings(); });

    connect(iso_record_all_btn_, &QPushButton::clicked, this, [this] {
      if (anySourceIsoRecording()) {
        stopAllIsoRecordings(false);
      } else {
        startSelectedIsoRecordings(false);
      }
    });
    connect(iso_record_one_btn_, &QPushButton::clicked, this, [this] {
      obs_source_t *source = previewedIsoSource();
      if (!source) {
        showNoSource();
        return;
      }
      const auto st = openstream_iso_recording_status(source);
      if (st.recording) {
        openstream_stop_iso_recording(source);
        flash("Stopped ISO recording for this camera.");
      } else {
        const auto cfg = currentIsoConfig();
        if (openstream_start_iso_recording(source, cfg)) {
          flash("ISO recording started (zero-CPU remux).");
        } else {
          flash("Could not start ISO recording. Check the output folder.");
        }
      }
      refreshIsoStatus();
    });
  }

  static std::set<obs_source_t *> activeSources(obs_source_t *scene) {
    std::set<obs_source_t *> sources;
    if (scene) {
      // OBS walks visible children recursively, including groups and nested scenes.
      obs_source_enum_active_tree(scene, [](obs_source_t *, obs_source_t *child, void *data) {
        static_cast<std::set<obs_source_t *> *>(data)->insert(child);
      }, &sources);
      obs_source_release(scene);
    }
    return sources;
  }

  void refreshTally() {
    const auto program = activeSources(obs_frontend_get_current_scene());
    const auto preview = activeSources(obs_frontend_preview_program_mode_active()
                                           ? obs_frontend_get_current_preview_scene() : nullptr);
    for (auto *source : sources_) {
      openstream_set_tally(source, scene_tally(program.count(source), preview.count(source)));
    }
  }

  static void onObsFrontendEvent(enum obs_frontend_event event, void *data) {
    auto *self = static_cast<OpenStreamDock *>(data);
    if (!self) return;
    if (event == OBS_FRONTEND_EVENT_SCENE_CHANGED) {
      // Invalidate worker jobs immediately, even for scenes without links.
      const auto ticket = self->scene_generation_.advance();
      QMetaObject::invokeMethod(self, [self, ticket] {
        self->refreshTally();
        self->recallScene(ticket);
      }, Qt::QueuedConnection);

      const auto at = openstream::iso::SessionClock::now();
      if (!self->capturing_cuts_.load()) return;
      auto cut = currentSceneCut();
      QMetaObject::invokeMethod(self, [self, at, cut = std::move(cut)]() mutable {
        if (!self->timeline_ || at < self->timeline_->origin || cut.scene.empty()) return;
        cut.offset_us = self->timeline_->elapsed(at);
        self->timeline_->cuts.push_back(std::move(cut));
      });
    } else if (event == OBS_FRONTEND_EVENT_PREVIEW_SCENE_CHANGED ||
               event == OBS_FRONTEND_EVENT_STUDIO_MODE_ENABLED ||
               event == OBS_FRONTEND_EVENT_STUDIO_MODE_DISABLED) {
      QMetaObject::invokeMethod(self, [self] { self->refreshTally(); }, Qt::QueuedConnection);
    } else if (event == OBS_FRONTEND_EVENT_RECORDING_STARTED) {
      QMetaObject::invokeMethod(
          self,
          [self] {
            if (self->iso_sync_obs_ && self->iso_sync_obs_->isChecked()) {
              self->startSelectedIsoRecordings(true);
            }
          },
          Qt::QueuedConnection);
    } else if (event == OBS_FRONTEND_EVENT_RECORDING_STOPPED) {
      QMetaObject::invokeMethod(
          self,
          [self] {
            if (self->iso_sync_obs_ && self->iso_sync_obs_->isChecked()) {
              self->stopAllIsoRecordings(true);
            }
          },
          Qt::QueuedConnection);
    } else if (event == OBS_FRONTEND_EVENT_SCENE_LIST_CHANGED) {
      QMetaObject::invokeMethod(self, [self] {
        if (!self->exiting_) self->reconcileScenes();
      }, Qt::QueuedConnection);
    } else if (event == OBS_FRONTEND_EVENT_SCENE_COLLECTION_CHANGING) {
      scene_presets::shared_preset_store().coordinator().suspend_reconcile();
    } else if (event == OBS_FRONTEND_EVENT_SCENE_COLLECTION_CLEANUP) {
      scene_presets::shared_preset_store().coordinator().suspend_reconcile();
      if (QThread::currentThread() == self->thread()) self->releaseSources();
      else QMetaObject::invokeMethod(self, [self] { self->releaseSources(); }, Qt::BlockingQueuedConnection);
    } else if (event == OBS_FRONTEND_EVENT_SCENE_COLLECTION_CHANGED) {
      QMetaObject::invokeMethod(self, [self] {
        if (self->exiting_) return;
        scene_presets::shared_preset_store().coordinator().resume_reconcile();
        self->reconcileScenes();
        self->refreshSources();
      }, Qt::QueuedConnection);
    } else if (event == OBS_FRONTEND_EVENT_EXIT) {
      scene_presets::shared_preset_store().coordinator().begin_exit();
      if (QThread::currentThread() == self->thread()) self->handleFrontendExit();
      else openstream_stop_all_iso_recordings();
    }
  }

  obs_source_t *previewedIsoSource() const {
    if (sources_.empty()) return nullptr;
    if (!iso_preview_uuid_.isEmpty()) {
      for (obs_source_t *source : sources_) {
        const char *uuid = obs_source_get_uuid(source);
        if (uuid && QString::fromUtf8(uuid) == iso_preview_uuid_) {
          return source;
        }
      }
    }
    return currentSource() ? currentSource() : sources_.front();
  }

  bool isSourceSelectedForIso(obs_source_t *source) const {
    if (!source) return false;
    const char *uuid = obs_source_get_uuid(source);
    const QString key = uuid ? QString::fromUtf8(uuid) : QString();
    return key.isEmpty() || iso_unchecked_uuids_.count(key) == 0;
  }

  void startSelectedIsoRecordings(bool from_obs_sync) {
    if (sources_.empty()) {
      if (!from_obs_sync) showNoSource();
      return;
    }
    saveIsoSettings();
    const auto cfg = currentIsoConfig();
    int selected_count = 0;
    for (obs_source_t *source : sources_) {
      if (isSourceSelectedForIso(source)) ++selected_count;
    }
    int started = 0;
    if (selected_count == static_cast<int>(sources_.size())) {
      started = openstream_start_all_iso_recordings(cfg);
    } else {
      for (obs_source_t *source : sources_) {
        if (!isSourceSelectedForIso(source)) continue;
        if (openstream_iso_recording_status(source).recording ||
            openstream_start_iso_recording(source, cfg)) ++started;
      }
    }
    if (started > 0) {
      flash(QStringLiteral("ISO recording armed on %1 camera(s) (0% CPU remux).").arg(started));
    } else if (!from_obs_sync) {
      flash(selected_count == 0 ? "Select at least one camera source to record."
                                : "Could not start ISO recording. Check the output folder.");
    }
    refreshIsoStatus();
  }

  void setIsoPreviewPlaceholder(const QString &text) {
    if (!iso_preview_showing_pixmap_ && iso_preview_label_->text() == text) return;
    iso_preview_showing_pixmap_ = false;
    iso_preview_label_->setText(text);
  }

  void refreshIsoPreview() {
    if (!dockVisible() || tabs_->currentIndex() != 1) return;
    obs_source_t *source = previewedIsoSource();
    if (!source) {
      setIsoPreviewPlaceholder(QStringLiteral("Add an OpenStream camera source to preview"));
      iso_preview_caption_->setText("No camera selected");
      return;
    }
    const QString name = QString::fromUtf8(obs_source_get_name(source));
    const auto conn = openstream_camera_connection_status(source);
    const auto iso_st = openstream_iso_recording_status(source);

    QString caption = name;
    if (iso_st.recording) {
      caption += QStringLiteral(" \u00b7 REC (%1)").arg(formatCompactBytes(iso_st.bytes_written));
    } else if (conn.receiving) {
      caption += QStringLiteral(" \u00b7 Live");
    } else {
      caption += QStringLiteral(" \u00b7 Offline");
    }
    iso_preview_caption_->setText(caption);

    if (!conn.receiving) {
      setIsoPreviewPlaceholder(name + "\n(Not connected)");
      iso_preview_generation_ = 0;
      return;
    }

    int w = 0;
    int h = 0;
    const uint64_t prev_gen = iso_preview_generation_;
    if (openstream_camera_preview_frame(source, &w, &h, &iso_preview_rgba_,
                                        &iso_preview_generation_) &&
        w > 0 && h > 0 &&
        iso_preview_rgba_.size() >= static_cast<size_t>(w) * static_cast<size_t>(h) * 4) {
      if (iso_preview_generation_ != prev_gen || !iso_preview_showing_pixmap_) {
        QImage img(iso_preview_rgba_.data(), w, h, w * 4, QImage::Format_RGBA8888);
        const QSize target = iso_preview_label_->size().boundedTo(QSize(320, 180));
        QPixmap pix = QPixmap::fromImage(img).scaled(
            target.width() > 16 ? target : QSize(240, 135),
            Qt::KeepAspectRatio, Qt::SmoothTransformation);
        iso_preview_label_->setPixmap(pix);
        iso_preview_showing_pixmap_ = true;
      }
    } else {
      setIsoPreviewPlaceholder(QStringLiteral("Waiting for video frame..."));
    }
  }

  QString defaultIsoOutputDir() const {
    if (char *obs_rec_path = obs_frontend_get_current_record_output_path()) {
      const QString base = QString::fromUtf8(obs_rec_path).trimmed();
      bfree(obs_rec_path);
      if (!base.isEmpty()) {
        return QDir::toNativeSeparators(QDir(base).filePath("OpenStream-ISO"));
      }
    }
    const QString movies =
        QStandardPaths::writableLocation(QStandardPaths::MoviesLocation);
    const QString fallback = movies.isEmpty() ? QDir::homePath() : movies;
    return QDir::toNativeSeparators(QDir(fallback).filePath("OpenStream-ISO"));
  }

  void loadIsoSettings() {
    QSettings settings("OpenStream", "OpenStreamOBS");
    const QString saved_dir = settings.value("iso/outputDir").toString().trimmed();
    iso_dir_edit_->setText(saved_dir.isEmpty() ? defaultIsoOutputDir() : saved_dir);
    iso_export_->setChecked(settings.value("iso/exportFcpxml", true).toBool());
    iso_sync_obs_->setChecked(settings.value("iso/syncWithObs", false).toBool());
    iso_skip_hidden_decode_->setChecked(settings.value("iso/skipHiddenDecode", true).toBool());
    iso_include_audio_->setChecked(settings.value("iso/includeAudio", true).toBool());

    const QString container = settings.value("iso/container", "mkv").toString();
    const int container_idx = iso_container_combo_->findData(container);
    if (container_idx >= 0) iso_container_combo_->setCurrentIndex(container_idx);

    const int storage_gb = settings.value("iso/maxStorageGb", 0).toInt();
    const int storage_idx = iso_storage_cap_combo_->findData(storage_gb);
    if (storage_idx >= 0) iso_storage_cap_combo_->setCurrentIndex(storage_idx);

    const int segment_min = settings.value("iso/segmentMinutes", 0).toInt();
    const int segment_idx = iso_segment_combo_->findData(segment_min);
    if (segment_idx >= 0) iso_segment_combo_->setCurrentIndex(segment_idx);
  }

  void saveIsoSettings() const {
    if (!iso_dir_edit_) return;
    QSettings settings("OpenStream", "OpenStreamOBS");
    settings.setValue("iso/outputDir", iso_dir_edit_->text().trimmed());
    settings.setValue("iso/exportFcpxml", iso_export_->isChecked());
    settings.setValue("iso/syncWithObs", iso_sync_obs_->isChecked());
    settings.setValue("iso/skipHiddenDecode", iso_skip_hidden_decode_->isChecked());
    settings.setValue("iso/includeAudio", iso_include_audio_->isChecked());
    settings.setValue("iso/container", iso_container_combo_->currentData().toString());
    settings.setValue("iso/maxStorageGb", iso_storage_cap_combo_->currentData().toInt());
    settings.setValue("iso/segmentMinutes", iso_segment_combo_->currentData().toInt());
  }

  OpenStreamIsoRecordConfig currentIsoConfig() {
    OpenStreamIsoRecordConfig cfg;
    QString dir = iso_dir_edit_ ? iso_dir_edit_->text().trimmed() : QString();
    if (dir.isEmpty()) dir = defaultIsoOutputDir();
    if (iso_export_->isChecked() && !timeline_) {
      timeline_ = std::make_shared<TimelineExport>();
      obs_video_info video{};
      if (obs_get_video_info(&video) && video.fps_num && video.fps_den) {
        timeline_->format = {static_cast<int>(video.output_width), static_cast<int>(video.output_height),
                             static_cast<int>(video.fps_num), static_cast<int>(video.fps_den)};
      }
      const auto stamp = QDateTime::currentDateTime().toString("yyyy-MM-dd_HH-mm-ss-zzz");
      timeline_->path = QDir(dir).absoluteFilePath("OpenStream_ISO_" + stamp + ".fcpxml");
      export_result_ = timeline_->result.get_future();
      export_status_.clear();
      if (dockVisible()) iso_export_status_->hide();
      auto initial = currentSceneCut();
      if (!initial.scene.empty()) timeline_->cuts.push_back(std::move(initial));
      capturing_cuts_.store(true);
    }
    cfg.timeline = timeline_;
    // Cameras added mid-session should land alongside the timeline.
    if (timeline_) dir = QFileInfo(timeline_->path).absolutePath();
    cfg.output_dir = dir.toUtf8().constData();
    cfg.container =
        iso_container_combo_ ? iso_container_combo_->currentData().toString().toStdString() : "mkv";
    cfg.max_storage_gb =
        iso_storage_cap_combo_ ? iso_storage_cap_combo_->currentData().toInt() : 0;
    cfg.segment_minutes =
        iso_segment_combo_ ? iso_segment_combo_->currentData().toInt() : 0;
    cfg.include_audio = iso_include_audio_ ? iso_include_audio_->isChecked() : true;
    cfg.skip_hidden_decode =
        iso_skip_hidden_decode_ ? iso_skip_hidden_decode_->isChecked() : true;
    return cfg;
  }

  bool anySourceIsoRecording() const {
    for (obs_source_t *source : sources_) {
      if (openstream_iso_recording_status(source).recording) {
        return true;
      }
    }
    return false;
  }

  void stopAllIsoRecordings(bool from_obs_sync) {
    const int stopped = openstream_stop_all_iso_recordings();
    if (stopped > 0 && !from_obs_sync) {
      flash(QStringLiteral("Saved ISO recordings for %1 camera(s).").arg(stopped));
    }
    refreshIsoStatus();
  }

  static QString formatCompactBytes(uint64_t bytes) {
    if (bytes >= 1024ULL * 1024ULL * 1024ULL) {
      return QString::number(static_cast<double>(bytes) / (1024.0 * 1024.0 * 1024.0), 'f', 2) +
             " GB";
    }
    return QString::number(static_cast<double>(bytes) / (1024.0 * 1024.0), 'f', 1) + " MB";
  }

  static QString formatDurationMs(uint64_t ms) {
    const uint64_t total_sec = ms / 1000ULL;
    const uint64_t hours = total_sec / 3600ULL;
    const uint64_t mins = (total_sec % 3600ULL) / 60ULL;
    const uint64_t secs = total_sec % 60ULL;
    if (hours > 0) {
      return QStringLiteral("%1:%2:%3")
          .arg(hours, 2, 10, QChar('0'))
          .arg(mins, 2, 10, QChar('0'))
          .arg(secs, 2, 10, QChar('0'));
    }
    return QStringLiteral("%1:%2")
        .arg(mins, 2, 10, QChar('0'))
        .arg(secs, 2, 10, QChar('0'));
  }

  void refreshIsoStatus() {
    if (!iso_panel_) return;
    if (timeline_ && !anySourceIsoRecording()) {
      capturing_cuts_.store(false);
      timeline_.reset();
      export_status_ = "Finalizing FCPXML timeline...";
    }
    if (export_result_.valid() &&
        export_result_.wait_for(std::chrono::seconds(0)) == std::future_status::ready) {
      export_status_ = export_result_.get();
    }
    if (!dockVisible()) return;
    if (iso_export_status_->text() != export_status_) {
      iso_export_status_->setText(export_status_);
    }
    if (iso_export_status_->isHidden() != export_status_.isEmpty()) {
      iso_export_status_->setVisible(!export_status_.isEmpty());
    }
    iso_empty_label_->setVisible(sources_.empty());
    iso_sources_box_->setVisible(!sources_.empty());

    // Keep preview target valid.
    obs_source_t *preview_src = previewedIsoSource();
    if (preview_src) {
      const char *puuid = obs_source_get_uuid(preview_src);
      if (puuid && puuid[0]) iso_preview_uuid_ = QString::fromUtf8(puuid);
    } else {
      iso_preview_uuid_.clear();
    }

    // Rebuild rows only when the source list changes; update labels in place.
    QStringList uuids;
    for (obs_source_t *source : sources_) {
      const char *raw_uuid = obs_source_get_uuid(source);
      uuids << (raw_uuid ? QString::fromUtf8(raw_uuid) : QString());
    }
    if (uuids != iso_row_uuids_) {
      iso_row_uuids_ = uuids;
      iso_rows_.clear();
      while (QLayoutItem *item = iso_sources_layout_->takeAt(0)) {
        if (QWidget *w = item->widget()) {
          w->hide();
          w->deleteLater();
        }
        delete item;
      }
      for (const QString &uuid : uuids) {
        auto *row = new QFrame(iso_sources_box_);
        row->setFrameShape(QFrame::StyledPanel);
        auto *hbox = new QHBoxLayout(row);
        hbox->setContentsMargins(6, 4, 6, 4);
        hbox->setSpacing(6);
        auto *cb = new QCheckBox(row);
        connect(cb, &QCheckBox::toggled, this, [this, uuid](bool on) {
          if (on) iso_unchecked_uuids_.erase(uuid);
          else iso_unchecked_uuids_.insert(uuid);
          refreshIsoStatus();
        });
        hbox->addWidget(cb);
        auto *preview_btn = new QToolButton(row);
        preview_btn->setCheckable(true);
        preview_btn->setToolButtonStyle(Qt::ToolButtonTextOnly);
        preview_btn->setSizePolicy(QSizePolicy::Expanding, QSizePolicy::Fixed);
        connect(preview_btn, &QToolButton::clicked, this, [this, uuid] {
          iso_preview_uuid_ = uuid;
          iso_preview_generation_ = 0;
          refreshIsoStatus();
          refreshIsoPreview();
        });
        hbox->addWidget(preview_btn, 1);
        auto *badge = new QLabel(row);
        makeSecondary(badge);
        hbox->addWidget(badge);
        iso_sources_layout_->addWidget(row);
        iso_rows_.push_back({cb, preview_btn, badge});
      }
    }

    int selected_count = 0;
    int recording_count = 0;
    int waiting_count = 0;
    uint64_t total_bytes = 0;
    uint64_t max_duration_ms = 0;
    QString first_error;
    for (size_t i = 0; i < sources_.size(); ++i) {
      obs_source_t *source = sources_[i];
      const char *raw_name = obs_source_get_name(source);
      const QString name =
          raw_name && raw_name[0] ? QString::fromUtf8(raw_name) : QStringLiteral("OpenStream Camera");
      const bool checked = isSourceSelectedForIso(source);
      if (checked) ++selected_count;
      const auto conn = openstream_camera_connection_status(source);
      const auto st = openstream_iso_recording_status(source);
      if (st.recording) {
        ++recording_count;
        if (st.waiting_for_keyframe) ++waiting_count;
        total_bytes += st.bytes_written;
        if (st.duration_ms > max_duration_ms) max_duration_ms = st.duration_ms;
      }
      if (first_error.isEmpty() && !st.last_error.empty()) {
        first_error = QString::fromStdString(st.last_error);
      }
      const QString badge = st.recording
                                ? QStringLiteral("REC \u00b7 %1").arg(formatCompactBytes(st.bytes_written))
                                : conn.receiving ? QStringLiteral("Live")
                                                 : QStringLiteral("Offline");
      auto &row = iso_rows_[i];
      {
        QSignalBlocker block(row.check);
        row.check->setChecked(checked);
      }
      row.check->setToolTip("Include " + name + " when clicking Record Selected");
      if (row.preview_btn->text() != name) row.preview_btn->setText(name);
      row.preview_btn->setChecked(source == preview_src);
      row.preview_btn->setToolTip("Preview " + name);
      row.badge->setText(badge);
    }

    const bool any_rec = recording_count > 0;
    iso_export_->setEnabled(!any_rec);
    iso_record_all_btn_->setEnabled(!sources_.empty() && (any_rec || selected_count > 0));
    const QString record_all_text =
        any_rec ? QStringLiteral("\u25a0 Stop All ISO")
                : QStringLiteral("\u25cf Record Selected (%1)").arg(selected_count);
    if (iso_record_all_btn_->text() != record_all_text) iso_record_all_btn_->setText(record_all_text);
    if (iso_record_all_styled_ != any_rec) {
      iso_record_all_styled_ = any_rec;
      iso_record_all_btn_->setStyleSheet(
          any_rec ? QStringLiteral(
                        "QPushButton { background-color: #d73a49; color: #ffffff; font-weight: bold; }")
                  : QString());
    }

    const bool preview_rec =
        preview_src && openstream_iso_recording_status(preview_src).recording;
    iso_record_one_btn_->setEnabled(preview_src != nullptr);
    const QString record_one_text = preview_rec ? "Stop Previewed" : "Record Previewed";
    if (iso_record_one_btn_->text() != record_one_text) iso_record_one_btn_->setText(record_one_text);

    if (any_rec) {
      QString text = QStringLiteral("REC \u00b7 %1/%2 cam(s) \u00b7 %3 \u00b7 %4")
                         .arg(recording_count)
                         .arg(sources_.size())
                         .arg(formatDurationMs(max_duration_ms))
                         .arg(formatCompactBytes(total_bytes));
      if (!first_error.isEmpty()) {
        text += QStringLiteral(" \u00b7 error: ") + first_error;
      } else if (waiting_count > 0 && total_bytes == 0) {
        text += QStringLiteral(" \u00b7 waiting for keyframe");
      }
      iso_status_label_->setText(text);
    } else if (!first_error.isEmpty()) {
      iso_status_label_->setText("ISO error: " + first_error);
    } else {
      iso_status_label_->setText(
          QStringLiteral("Ready (%1/%2 selected) \u00b7 Zero-CPU stream-copy")
              .arg(selected_count)
              .arg(sources_.size()));
    }
    if (tabs_ && tabs_->currentIndex() == 1) {
      refreshIsoPreview();
    }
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
      if (std::strcmp(path, "/identify") != 0)
        scene_presets::shared_preset_store().coordinator().record_manual_change(displayed_source_uuid_);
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

  void showSafety(const CameraSafety &state) {
    QStringList parts;
    if (!state.tier.empty()) parts << QString::fromStdString(state.tier).toUpper();
    if (state.temperature) parts << QString::number(*state.temperature, 'f', 1) + QChar(0x00b0) + "C";
    if (state.percent) parts << QString::number(*state.percent) + "%";
    if (state.charging) parts << (*state.charging ? "Charging" : "On battery");
    if (!state.enabled) parts << "Automation off";
    if (state.dimmed) parts << "Dimmed";
    if (state.cap_bps) parts << QString("Limit %1 kbps").arg(*state.cap_bps / 1000);
    if (state.rejected) parts << "Bitrate change failed";
    if (!state.warning.empty()) parts << QString::fromStdString(state.warning);
    else if (state.tier == "hot" || state.tier == "critical") parts << "Cool the phone now";
    const QString color = state.tier == "critical" || state.rejected ? "#ff6262" :
                          state.tier == "hot" ? "#ff9147" :
                          state.tier == "warm" ? "#eeb843" :
                          state.tier == "nominal" ? "#46c97d" : "#aab3bd";
    if (safety_color_ != color) {
      safety_color_ = color;
      safety_->setStyleSheet(QString("color: %1; font-weight: bold;").arg(color));
    }
    safety_->setText(parts.join(QStringLiteral(" \u00b7 ")));
    safety_->setVisible(!parts.isEmpty());
  }

  void updateSelectedSource(bool replace_name) {
    obs_source_t *source = currentSource();
    const QString source_uuid = source ? QString::fromUtf8(obs_source_get_uuid(source)) : QString();
    if (source_uuid != displayed_source_uuid_) {
      displayed_source_uuid_ = source_uuid;
      last_manual_state_ = {};
      updateSceneLink();
      pending_phone_.clear();
      zoom_send_timer_->stop();
      feedback_->hide();
      replace_name = true;
    }
    source_picker_->setVisible(sources_.size() > 1);
    settings_->setVisible(source != nullptr);
    alignment_->setVisible(source != nullptr);
    if (source) {
      const auto sync = openstream_camera_alignment(source);
      QSignalBlocker block_auto(auto_sync_);
      QSignalBlocker block_manual(manual_sync_);
      auto_sync_->setChecked(sync.automatic);
      if ((replace_name || !manual_sync_->hasFocus()) && manual_sync_->value() != sync.manual_ms) {
        manual_sync_->setValue(sync.manual_ms);
      }
      timing_->setText(sync.latency_ms > 0
          ? QStringLiteral("%1 latency %2 ms · Sync delay %3 ms")
                .arg(sync.measured ? "Measured" : "Estimated")
                .arg(qRound(sync.latency_ms)).arg(qRound(sync.delay_ms))
          : QStringLiteral("Waiting for media"));
    }
    if (!source) safety_->hide();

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
      const QString source_name = QString::fromUtf8(obs_source_get_name(source));
      if (name_->text() != source_name) {
        QSignalBlocker blocker(name_);
        name_->setText(source_name);
      }
    }
    const auto status = openstream_camera_connection_status(source);
    if (!status.receiving || status.manual) safety_->hide();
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
      detail << (status.message.starts_with("Live") ? QString::fromStdString(status.message)
                                                    : QStringLiteral("Live"));
      if (!status.phone.empty()) detail << QString::fromStdString(status.phone);
      if (!status.phone_transport.empty()) {
        detail << (status.phone_transport == "usb"       ? QStringLiteral("USB")
                   : status.phone_transport == "hotspot" ? QStringLiteral("Hotspot")
                                                         : QStringLiteral("Wi-Fi"));
      } else if (status.manual) {
        detail << QStringLiteral("Manual SRT");
      }
      if (!status.manual) showSafety(openstream_camera_safety(source));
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
                   "It appears here within a few seconds.<br><br>No shared Wi-Fi? Join the "
                   "phone's hotspot, or let the phone join this computer's.";
    } else if (!matching_phone && transport == QStringLiteral("usb")) {
      hint = "No phone is on USB yet. Turn on <b>USB tethering</b>, or switch to Auto.";
    } else if (!matching_phone && transport == QStringLiteral("wifi")) {
      hint = "No phone is reachable over Wi-Fi. Join the same Wi-Fi or hotspot, or switch to Auto.";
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
    QString route = usb ? QStringLiteral("USB")
                    : phone.value("hotspot").toBool() ? QStringLiteral("Hotspot")
                                                      : QStringLiteral("Wi-Fi");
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

  QJsonObject last_manual_state_;

  void refreshProState(obs_source_t *source) {
    const auto state = openstream_camera_pro_state(source);
    pro_body_->setEnabled(!state.isEmpty());
    const bool can_transform = frame_controls_supported(state);
    orientation_lock_->setEnabled(can_transform);
    mirror_->setEnabled(can_transform);
    // activated/clicked only fire for user input, so polling never echoes a command.
    orientation_lock_->setCurrentIndex(
        can_transform ? orientation_lock_->findData(state.value("orientationLock").toString()) : -1);
    mirror_->setChecked(can_transform && state.value("mirror").toBool());
    {
      QSignalBlocker block(exposure_);
      const int exp_min = state.value("exposureMin").toInt();
      const int exp_max = state.value("exposureMax").toInt();
      if (exposure_->minimum() != exp_min || exposure_->maximum() != exp_max) {
        exposure_->setRange(exp_min, exp_max);
      }
      exposure_->setEnabled(exposure_->minimum() < exposure_->maximum());
      const int exp_val = state.value("exposureCompensation").toInt();
      if (!exposure_->hasFocus() && exposure_->value() != exp_val) {
        exposure_->setValue(exp_val);
      }
      exposure_->setToolTip("One step = " +
                            QString::number(state.value("exposureStep").toDouble()) + " EV");
    }
    const auto modes = stabilization_modes(state);
    if (modes != stabilization_modes_) {
      stabilization_modes_ = modes;
      stabilization_->clear();
      for (const auto &mode : modes)
        stabilization_->addItem(mode.toUpper(), mode);
    }
    stabilization_->setEnabled(!modes.isEmpty());
    stabilization_->setCurrentIndex(modes.indexOf(state.value("stabilizationMode").toString()));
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
      if (white_balance_group_->checkedId() != selected) {
        white_balance_group_->setExclusive(false);
        for (auto *button : white_balance_group_->buttons()) {
          button->setChecked(white_balance_group_->id(button) == selected);
        }
        white_balance_group_->setExclusive(true);
      }
    }
    focus_at_->setEnabled(state.value("tapFocus").toBool());
    focus_x_->setEnabled(focus_at_->isEnabled());
    focus_y_->setEnabled(focus_at_->isEnabled());
    const double max_focus = state.value("focusMaxDiopters").toDouble();
    if (manual_focus_->minimum() != 0.0 || manual_focus_->maximum() != max_focus) {
      manual_focus_->setRange(0, max_focus);
    }
    manual_focus_->setEnabled(max_focus > 0);
    manual_focus_apply_->setEnabled(max_focus > 0);
    const double min_time = state.value("exposureTimeMinNs").toDouble() / 1000000;
    const double max_time = state.value("exposureTimeMaxNs").toDouble() / 1000000;
    if (shutter_->minimum() != min_time || shutter_->maximum() != max_time) {
      shutter_->setRange(min_time, max_time);
    }
    const int iso_min = state.value("isoMin").toInt();
    const int iso_max = state.value("isoMax").toInt();
    if (iso_->minimum() != iso_min || iso_->maximum() != iso_max) {
      iso_->setRange(iso_min, iso_max);
    }
    // Refresh recalled values once, preserving edits between typing and Set.
    auto refreshManual = [&](const char *key, auto *widget, double scale) {
      const auto value = state.value(key);
      if (widget->hasFocus() || last_manual_state_.value(key) == value) return;
      if (value.isDouble()) widget->setValue(value.toDouble() / scale);
      last_manual_state_.insert(key, value);
    };
    refreshManual("exposureTimeNs", shutter_, 1000000);
    refreshManual("sensitivityIso", iso_, 1);
    refreshManual("focusDiopters", manual_focus_, 1);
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
    if (exiting_) return;
    const auto *selected = currentSource();
    const QString selected_uuid = selected ? QString::fromUtf8(obs_source_get_uuid(selected)) : QString();

    releaseSources();
    obs_enum_sources(
        [](void *opaque, obs_source_t *source) {
          auto *self = static_cast<OpenStreamDock *>(opaque);
          if (!openstream_is_camera_source(source)) return true;
          if (obs_source_t *ref = obs_source_get_ref(source)) self->sources_.push_back(ref);
          return true;
        },
        this);

    // Also reconcile visibility edits and newly added sources on the existing timer.
    refreshTally();
    flushPendingSceneRecalls();
    source_index_ = sources_.empty() ? -1 : 0;
    if (!selected_uuid.isEmpty()) {
      for (size_t i = 0; i < sources_.size(); ++i) {
        if (QString::fromUtf8(obs_source_get_uuid(sources_[i])) == selected_uuid) {
          source_index_ = static_cast<int>(i);
          break;
        }
      }
    }
    const bool visible = dockVisible();
    if (visible) refreshSourceWidgets();
    overview_->refresh(sources_, visible);
    refreshIsoStatus();
  }

  void refreshSourceWidgets() {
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
      int index = 0;
      for (const QString &entry : entries) {
        const qsizetype split = entry.indexOf('\n');
        const QString name = entry.mid(split + 1);
        QString label = name;
        label.replace('&', "&&");
        auto *choice = new QRadioButton(label, source_picker_);
        choice->setProperty("cameraLabel", label);
        choice->setMinimumWidth(1);
        choice->setToolTip(name.toHtmlEscaped());
        source_group_->addButton(choice, index);
        source_options_->addWidget(choice);
        ++index;
      }
    }
    if (auto *choice = source_group_->button(source_index_)) choice->setChecked(true);
    for (int i = 0; i < static_cast<int>(sources_.size()); ++i) {
      auto *choice = source_group_->button(i);
      if (!choice) continue;
      const auto sync = openstream_camera_alignment(sources_[i]);
      QString label = choice->property("cameraLabel").toString();
      if (sync.latency_ms > 0) {
        label += QStringLiteral("  %1%2 ms + %3 ms")
                     .arg(sync.measured ? "" : "~")
                     .arg(qRound(sync.latency_ms)).arg(qRound(sync.delay_ms));
      }
      if (choice->text() != label) choice->setText(label);
    }
    updateSelectedSource(false);
    refreshExternalAudioSources();
  }

  struct AudioEntry {
    QString uuid;
    QString name;
    bool isMic = false;
    bool operator==(const AudioEntry &) const = default;
  };

  void refreshExternalAudioSources() {
    if (!mic_source_combo_) return;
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
    if (entries != audio_entries_ || mic_source_combo_->count() == 0) {
      audio_entries_ = std::move(entries);
      constexpr int uuid_role = Qt::UserRole + 1;
      const QString prev_uuid = mic_source_combo_->currentData(uuid_role).toString();
      const QSignalBlocker blocker(mic_source_combo_);
      mic_source_combo_->clear();
      if (audio_entries_.empty()) {
        mic_source_combo_->addItem("No external mic", QString());
      } else {
        for (const auto &entry : audio_entries_) {
          const QString label = entry.isMic ? entry.name : (entry.name + " (audio)");
          mic_source_combo_->addItem(label, entry.name);
          mic_source_combo_->setItemData(mic_source_combo_->count() - 1, entry.uuid, uuid_role);
        }
        const int idx = mic_source_combo_->findData(prev_uuid, uuid_role);
        if (idx >= 0) mic_source_combo_->setCurrentIndex(idx);
      }
    }
    if (obs_source_t *source = currentSource(); source && sync_status_) {
      const OpenStreamConnectionStatus conn = openstream_camera_connection_status(source);
      auto hideSyncStatus = [this] {
        if (!sync_status_->text().isEmpty()) sync_status_->clear();
        sync_status_->hide();
      };
      if (!conn.receiving) {
        if (sync_mic_btn_) sync_mic_btn_->setEnabled(false);
        hideSyncStatus();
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
          hideSyncStatus();
        }
      } else {
        if (sync_mic_btn_) sync_mic_btn_->setEnabled(true);
        hideSyncStatus();
      }
    }
  }

  // Header
  QLabel *status_dot_ = nullptr;
  QLabel *status_title_ = nullptr;
  QLabel *status_detail_ = nullptr;
  QLabel *safety_ = nullptr;
  QString safety_color_;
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
  QWidget *alignment_ = nullptr;
  QCheckBox *auto_sync_ = nullptr;
  QSpinBox *manual_sync_ = nullptr;
  QLabel *timing_ = nullptr;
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
  QComboBox *orientation_lock_ = nullptr;
  QCheckBox *mirror_ = nullptr;
  QCheckBox *focus_lock_ = nullptr;
  QComboBox *stabilization_ = nullptr;
  QStringList stabilization_modes_;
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

  CameraOverview *overview_ = nullptr;

  // Tabs & Multi-Cam ISO Recording
  QTabWidget *tabs_ = nullptr;
  QTimer *preview_timer_ = nullptr;
  QFrame *iso_panel_ = nullptr;
  QLabel *iso_preview_label_ = nullptr;
  QLabel *iso_preview_caption_ = nullptr;
  QWidget *iso_sources_box_ = nullptr;
  QVBoxLayout *iso_sources_layout_ = nullptr;
  QLabel *iso_empty_label_ = nullptr;
  QLabel *iso_status_label_ = nullptr;
  struct IsoSourceRow {
    QCheckBox *check = nullptr;
    QToolButton *preview_btn = nullptr;
    QLabel *badge = nullptr;
  };
  QPushButton *iso_record_all_btn_ = nullptr;
  QPushButton *iso_record_one_btn_ = nullptr;
  std::optional<bool> iso_record_all_styled_;
  std::atomic<bool> capturing_cuts_{false};
  std::shared_ptr<TimelineExport> timeline_;
  std::future<QString> export_result_;
  QString export_status_;
  QCheckBox *iso_export_ = nullptr;
  QLabel *iso_export_status_ = nullptr;
  QCheckBox *iso_sync_obs_ = nullptr;
  QLineEdit *iso_dir_edit_ = nullptr;
  QComboBox *iso_container_combo_ = nullptr;
  QComboBox *iso_storage_cap_combo_ = nullptr;
  QComboBox *iso_segment_combo_ = nullptr;
  QCheckBox *iso_skip_hidden_decode_ = nullptr;
  QCheckBox *iso_include_audio_ = nullptr;
  QString iso_preview_uuid_;
  QStringList iso_row_uuids_;
  std::vector<IsoSourceRow> iso_rows_;
  std::set<QString> iso_unchecked_uuids_;
  std::vector<uint8_t> iso_preview_rgba_;
  uint64_t iso_preview_generation_ = 0;
  bool iso_preview_showing_pixmap_ = false;

  // Settings
  QWidget *settings_ = nullptr;
  QLineEdit *name_ = nullptr;

  QTimer *refresh_ = nullptr;
  bool widget_shown_ = false;
  bool dock_exposed_ = true;
  bool frontend_callback_registered_ = false;
  bool exiting_ = false;
  QStringList source_entries_;
  std::vector<AudioEntry> audio_entries_;
  std::vector<obs_source_t *> sources_;
};

QPointer<OpenStreamDock> g_dock;
}  // namespace

void openstream_dock_action(automation::Action action) {
  if (g_dock) g_dock->runAction(action);
}

void openstream_dock_request(automation::Action action, const QJsonObject &args) {
  if (g_dock) g_dock->runRequest(action, args);
}

void openstream_register_dock() {
  if (g_dock) return;
  g_dock = new OpenStreamDock();
  // OBS 30+ owns the dock wrapper and the widget after registration.
  if (!obs_frontend_add_dock_by_id("openstream-camera-control",
                                   "OpenStream Camera Control", g_dock)) {
    delete g_dock.data();
    g_dock = nullptr;
  } else {
    g_dock->watchDockVisibility();
    openstream_register_automation();
  }
}

void openstream_unregister_dock() {
  openstream_unregister_automation();
  if (!g_dock) return;
  // OBS owns the QDockWidget wrapper and destroys the child widget when the
  // dock is removed. Clear our non-owning pointer before triggering teardown.
  g_dock = nullptr;
  obs_frontend_remove_dock("openstream-camera-control");
}
