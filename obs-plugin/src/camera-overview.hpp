#pragma once

#include <QHash>
#include <QStringList>
#include <QWidget>
#include <obs.h>
#include <functional>
#include <vector>

class QComboBox;
class QLabel;
class QPushButton;
class QSpinBox;
class QVBoxLayout;

// Every OpenStream camera at a glance, batch WB & exposure matching, and the
// bitrate the wireless ones share.
class CameraOverview final : public QWidget {
 public:
  explicit CameraOverview(QWidget *parent);

  // Called on the dock's timer. Also hands each phone its share of the budget.
  void refresh(const std::vector<obs_source_t *> &sources, bool render);

  // Shared batch-match handler supplied by OpenStreamDock so the All Cameras
  // button and the Camera tab's Match All button run one implementation.
  void setMatchHandler(std::function<void(const QString &reference_uuid)> handler);
  void showMatchSummary(const QString &summary);

 private:
  void set_all(bool connect);
  void identify_reference();
  void trigger_match();

  QPushButton *connect_all_ = nullptr;
  QPushButton *disconnect_all_ = nullptr;
  QComboBox *match_reference_ = nullptr;
  QPushButton *match_identify_ = nullptr;
  QPushButton *match_all_ = nullptr;
  QLabel *match_notice_ = nullptr;
  QLabel *match_summary_ = nullptr;
  QStringList shown_refs_;
  std::function<void(const QString &)> match_handler_;
  QLabel *empty_ = nullptr;
  QVBoxLayout *rows_ = nullptr;
  QStringList shown_;
  QHash<QString, QLabel *> labels_;
  QSpinBox *budget_ = nullptr;
  QLabel *budget_note_ = nullptr;
};
