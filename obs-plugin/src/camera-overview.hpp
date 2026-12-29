#pragma once

#include <QHash>
#include <QStringList>
#include <QWidget>
#include <obs.h>
#include <vector>

class QLabel;
class QPushButton;
class QSpinBox;
class QVBoxLayout;

// Every OpenStream camera at a glance, and the bitrate the wireless ones share.
class CameraOverview final : public QWidget {
 public:
  explicit CameraOverview(QWidget *parent);

  // Called on the dock's timer. Also hands each phone its share of the budget.
  void refresh(const std::vector<obs_source_t *> &sources, bool render);

 private:
  void set_all(bool connect);

  QPushButton *connect_all_ = nullptr;
  QPushButton *disconnect_all_ = nullptr;
  QLabel *empty_ = nullptr;
  QVBoxLayout *rows_ = nullptr;
  QStringList shown_;
  QHash<QString, QLabel *> labels_;
  QSpinBox *budget_ = nullptr;
  QLabel *budget_note_ = nullptr;
};
