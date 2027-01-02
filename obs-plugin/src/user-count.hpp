#pragma once

#include <QDate>
#include <QWidget>
#include <future>

class QCheckBox;

// Adds 1 to a public count on days a camera streams, if the user agreed. Sends
// no ID: this computer remembers when it was last counted. See usage-counter/.
class UserCount final : public QWidget {
 public:
  explicit UserCount(QWidget *parent);

  // Called on the dock's timer while any camera is live.
  void camera_live();

 private:
  void answer(bool yes);
  void show_state();

  QWidget *question_ = nullptr;
  QCheckBox *enabled_ = nullptr;
  bool was_live_ = false;
  qint64 retry_at_ = 0;
  QDate last_;
  QDate sent_;
  std::future<bool> reply_;
};
