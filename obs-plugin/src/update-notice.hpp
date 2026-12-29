#pragma once

#include <QWidget>
#include <future>

class QCheckBox;
class QLabel;

// Asks GitHub for the newest release at most once a day, off the UI thread.
// Sends nothing about the user or this computer, and can be turned off.
class UpdateNotice final : public QWidget {
 public:
  explicit UpdateNotice(QWidget *parent);

 private:
  void check();
  void show_latest();

  QCheckBox *enabled_ = nullptr;
  QLabel *label_ = nullptr;
  std::future<QByteArray> reply_;
};
