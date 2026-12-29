#pragma once

#include <QWidget>
#include <future>

class QCheckBox;
class QLabel;
class QTimer;
template <typename T> class QFutureWatcher;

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
  QTimer *timer_ = nullptr;
  QFutureWatcher<QByteArray> *reply_ = nullptr;
  bool checking_ = false;
  // The network worker must finish before OBS can unload the plugin.
  std::future<void> worker_;
};
