#pragma once

#include <QByteArray>
#include <optional>

// Blocking, so call it off the UI thread. Posts when there is a body. Empty on
// any failure, including no network or an error status.
std::optional<QByteArray> https_request(const char *url, const QByteArray &body = {});
