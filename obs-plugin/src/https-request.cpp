#include "https-request.hpp"

#include <QLibrary>

namespace {
size_t append(char *data, size_t size, size_t count, void *out) {
  auto *body = static_cast<QByteArray *>(out);
  if (body->size() + static_cast<qsizetype>(size * count) > 1024 * 1024) return 0;
  body->append(data, static_cast<qsizetype>(size * count));
  return size * count;
}
}  // namespace

// OBS already ships libcurl on every platform. Looking it up here avoids a new
// link dependency, and without it requests simply fail.
std::optional<QByteArray> https_request(const char *url, const QByteArray &body) {
#ifdef _WIN32
  QLibrary curl("libcurl");
#else
  QLibrary curl("curl", 4);
#endif
  const auto init = reinterpret_cast<void *(*)()>(curl.resolve("curl_easy_init"));
  const auto set = reinterpret_cast<int (*)(void *, int, ...)>(curl.resolve("curl_easy_setopt"));
  const auto perform = reinterpret_cast<int (*)(void *)>(curl.resolve("curl_easy_perform"));
  const auto cleanup = reinterpret_cast<void (*)(void *)>(curl.resolve("curl_easy_cleanup"));
  if (!init || !set || !perform || !cleanup) return std::nullopt;
  void *handle = init();
  if (!handle) return std::nullopt;
  QByteArray reply;
  // Option numbers are part of libcurl's stable ABI.
  set(handle, 10002 /* URL */, url);
  set(handle, 10018 /* USERAGENT */, "OpenStream");
  set(handle, 13 /* TIMEOUT */, 5L);
  set(handle, 99 /* NOSIGNAL */, 1L);
  set(handle, 45 /* FAILONERROR */, 1L);
  set(handle, 20011 /* WRITEFUNCTION */, &append);
  set(handle, 10001 /* WRITEDATA */, &reply);
  if (!body.isEmpty()) {
    set(handle, 60 /* POSTFIELDSIZE */, static_cast<long>(body.size()));
    set(handle, 10015 /* POSTFIELDS */, body.constData());
  }
  const int error = perform(handle);
  cleanup(handle);
  if (error != 0) return std::nullopt;
  return reply;
}
