#ifdef _WIN32
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <winsock2.h>
#include <ws2tcpip.h>
#include <iphlpapi.h>
#else
#include <arpa/inet.h>
#include <fcntl.h>
#include <ifaddrs.h>
#include <net/if.h>
#include <netinet/in.h>
#include <poll.h>
#include <sys/select.h>
#include <sys/socket.h>
#include <unistd.h>
#endif

#include <obs-module.h>
#include <QCryptographicHash>

#include "async-control-client.hpp"
#include "openstream-control-api.hpp"
#include "media-clock.hpp"
#include "control-json.hpp"
#include "network-routing.hpp"
#include "wifi-bandwidth-budget.hpp"
#include <QJsonArray>
#include "socket-send.hpp"
#include <util/platform.h>

#include <chrono>
#include <atomic>
#include <condition_variable>
#include <cctype>
#include <cerrno>
#include <charconv>
#include <cstdint>
#include <inttypes.h>
#include <cstdlib>
#include <cstring>
#include <map>
#include <memory>
#include <mutex>
#include <optional>
#include <random>
#include <sstream>
#include <string>
#include <thread>
#include <type_traits>
#include <vector>
#include <algorithm>

extern "C" {
#include <libavcodec/avcodec.h>
#include <libavformat/avformat.h>
#include <libavutil/error.h>
#include <libavutil/hwcontext.h>
#include <libavutil/imgutils.h>
#include <libavutil/opt.h>
#include <libavutil/pixdesc.h>
#include <libavutil/pixfmt.h>
#include <libavutil/samplefmt.h>
#include <libswscale/swscale.h>
}

OBS_DECLARE_MODULE()

namespace {
// Single deleter for all FFmpeg/libswscale handles (unique_ptr needs a type;
// the correct free function is selected by pointee type at compile time).
struct AvDeleter {
  template <typename T>
  void operator()(T *ptr) const {
    if constexpr (std::is_same_v<T, AVPacket>) {
      av_packet_free(&ptr);
    } else if constexpr (std::is_same_v<T, AVFrame>) {
      av_frame_free(&ptr);
    } else if constexpr (std::is_same_v<T, AVCodecContext>) {
      avcodec_free_context(&ptr);
    } else if constexpr (std::is_same_v<T, AVFormatContext>) {
      avformat_close_input(&ptr);
    } else if constexpr (std::is_same_v<T, SwsContext>) {
      sws_freeContext(ptr);
    }
  }
};

using PacketPtr = std::unique_ptr<AVPacket, AvDeleter>;
using FramePtr = std::unique_ptr<AVFrame, AvDeleter>;
using CodecContextPtr = std::unique_ptr<AVCodecContext, AvDeleter>;
using FormatContextPtr = std::unique_ptr<AVFormatContext, AvDeleter>;
using SwsContextPtr = std::unique_ptr<SwsContext, AvDeleter>;

constexpr int kDiscoveryPort = 51615;
constexpr int kDefaultListenerPort = 9100;
constexpr int kDefaultBitrateMbps = 12;
constexpr int kMinBitrateMbps = 8;
constexpr int kMaxBitrateMbps = 50;
constexpr uint64_t kMaximumMediaBacklogNs = 250'000'000;
constexpr int64_t kSrtIoTimeoutUs = 4'500'000;
constexpr int64_t kSrtConnectTimeoutMs = 2'000;
constexpr auto kControlConnectTimeout = std::chrono::milliseconds(1000);
constexpr auto kReconnectReservationWindow = std::chrono::seconds(45);
constexpr uint64_t kReconnectRecoveryVideoFrames = 30;
// Keep the historical source IDs below for scene compatibility, but expose the
// installed release as V1 in the OBS UI and logs.
constexpr const char *kOpenStreamSourceName = "OpenStream Camera";
constexpr const char *kDiscoveryMulticastAddress = "239.255.43.99";
constexpr const char *kPhoneDiscoveryPrefix = "SHIN_PHONE/1 ";
// Legacy 1.x phones used the OpenStream namespace. Keep this adapter at the
// discovery boundary; the engine continues to use one PhoneDevice model.
constexpr const char *kLegacyPhoneDiscoveryPrefix = "OPENSTREAM_PHONE/1 ";

#ifdef _WIN32
using SocketHandle = SOCKET;
constexpr SocketHandle kInvalidSocket = INVALID_SOCKET;
bool g_winsock_started = false;
void close_socket(SocketHandle socket) {
  closesocket(socket);
}
#else
using SocketHandle = int;
constexpr SocketHandle kInvalidSocket = -1;
void close_socket(SocketHandle socket) {
  close(socket);
}
#endif

bool connect_socket_with_timeout(SocketHandle socket,
                                 const sockaddr *address,
                                 int address_length,
                                 std::chrono::milliseconds timeout) {
#ifdef _WIN32
  u_long nonblocking = 1;
  if (ioctlsocket(socket, FIONBIO, &nonblocking) != 0) {
    return false;
  }
  const auto restore_blocking = [&]() {
    u_long blocking = 0;
    return ioctlsocket(socket, FIONBIO, &blocking) == 0;
  };
  const int connect_result = ::connect(socket, address, address_length);
  if (connect_result == 0) {
    return restore_blocking();
  }
  const int connect_error = WSAGetLastError();
  if (connect_error != WSAEWOULDBLOCK &&
      connect_error != WSAEINPROGRESS &&
      connect_error != WSAEALREADY) {
    restore_blocking();
    return false;
  }
#else
  const int original_flags = fcntl(socket, F_GETFL, 0);
  if (original_flags < 0 ||
      fcntl(socket, F_SETFL, original_flags | O_NONBLOCK) != 0) {
    return false;
  }
  const auto restore_blocking = [&]() {
    return fcntl(socket, F_SETFL, original_flags) == 0;
  };
  const int connect_result =
      ::connect(socket, address, static_cast<socklen_t>(address_length));
  if (connect_result == 0) {
    return restore_blocking();
  }
  if (errno != EINPROGRESS && errno != EALREADY && errno != EWOULDBLOCK) {
    restore_blocking();
    return false;
  }
#endif

  const int64_t timeout_ms = std::max<int64_t>(1, timeout.count());
#ifdef _WIN32
  // Winsock select() takes ignored nfds and works for any SOCKET value.
  timeval wait = {};
  wait.tv_sec = static_cast<long>(timeout_ms / 1000);
  wait.tv_usec = static_cast<long>((timeout_ms % 1000) * 1000);

  fd_set write_fds;
  fd_set error_fds;
  FD_ZERO(&write_fds);
  FD_ZERO(&error_fds);
  FD_SET(socket, &write_fds);
  FD_SET(socket, &error_fds);
  const int selected = select(0, nullptr, &write_fds, &error_fds, &wait);
#else
  // Control-channel hardening: poll() instead of select() so control sockets
  // with fd >= FD_SETSIZE (1024) cannot overflow fd_set. Timeout stays bounded
  // by kControlConnectTimeout (AGENTS.md: no network work may block the UI).
  pollfd poll_fd = {};
  poll_fd.fd = socket;
  poll_fd.events = POLLOUT;
  const int selected =
      poll(&poll_fd, 1, static_cast<int>(timeout_ms > INT32_MAX ? INT32_MAX : timeout_ms));
#endif

  int socket_error = 0;
#ifdef _WIN32
  int error_length = sizeof(socket_error);
  const bool completion_ok =
      selected > 0 &&
      getsockopt(socket,
                 SOL_SOCKET,
                 SO_ERROR,
                 reinterpret_cast<char *>(&socket_error),
                 &error_length) == 0 &&
      socket_error == 0;
#else
  socklen_t error_length = sizeof(socket_error);
  const bool completion_ok =
      selected > 0 &&
      getsockopt(socket, SOL_SOCKET, SO_ERROR, &socket_error, &error_length) == 0 &&
      socket_error == 0;
#endif
  const bool restored = restore_blocking();
  return completion_ok && restored;
}

std::string json_escape(const std::string &value) {
  std::string escaped;
  escaped.reserve(value.size());
  for (const char ch : value) {
    switch (ch) {
      case '\\':
        escaped += "\\\\";
        break;
      case '"':
        escaped += "\\\"";
        break;
      case '\n':
        escaped += "\\n";
        break;
      case '\r':
        escaped += "\\r";
        break;
      case '\t':
        escaped += "\\t";
        break;
      default:
        escaped += ch;
        break;
    }
  }
  return escaped;
}

std::string url_query_escape(const std::string &value) {
  static constexpr char kHex[] = "0123456789ABCDEF";
  std::string escaped;
  for (const unsigned char ch : value) {
    if ((ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z') ||
        (ch >= '0' && ch <= '9') || ch == '-' || ch == '_' || ch == '.' ||
        ch == '~') {
      escaped += static_cast<char>(ch);
    } else {
      escaped += '%';
      escaped += kHex[(ch >> 4) & 0x0f];
      escaped += kHex[ch & 0x0f];
    }
  }
  return escaped;
}

std::string make_instance_id(const void *source) {
  std::ostringstream stream;
  stream << "shin-" << source << "-" << os_gettime_ns();
  return stream.str();
}

struct OpenStreamSource;
void openstream_stop_worker(OpenStreamSource *ctx);
void openstream_start_worker(OpenStreamSource *ctx);
std::mutex g_slot_registry_mutex;
// UAF mitigation: g_source_contexts stores shared ownership. Lookups copy
// the shared_ptr under g_slot_registry_mutex so concurrent
// openstream_destroy() cannot free the object mid-use in
// openstream_post/start/stop_camera_source and dock send paths.

std::string pairing_url_for_slot(const std::string &host,
                                 int listener_port,
                                 int latency_ms,
                                 int bitrate_mbps,
                                 const std::string &slot_id,
                                 const std::string &slot_label,
                                 const std::string &source_instance_id) {
  std::ostringstream url;
  url << "shin://connect"
      << "?slotId=" << url_query_escape(slot_id)
      << "&slotLabel=" << url_query_escape(slot_label)
      << "&sourceInstanceId=" << url_query_escape(source_instance_id)
      << "&host=" << url_query_escape(host)
      << "&port=" << listener_port
      << "&latency=" << latency_ms
      << "&bitrateMbps=" << bitrate_mbps
      << "&name=" << url_query_escape(slot_label);
  return url.str();
}

// One adapter-enumeration loop for local_ipv4_addresses() and
// discovery_broadcast_addresses(). The platform boilerplate
// (GetAdaptersAddresses buffer retry / getifaddrs lifetime) lives here;
// callers differ only in their per-address tail. Callback receives the IPv4
// address, the Win32 OnLinkPrefixLength (0 on POSIX), the POSIX broadcast
// address (nullptr on Win32), and the POSIX ifa_flags (0 on Win32).
template <typename Fn>
void enum_ipv4_adapters(Fn &&callback) {
#ifdef _WIN32
  ULONG buffer_size = 15 * 1024;
  std::vector<uint8_t> buffer(buffer_size);
  IP_ADAPTER_ADDRESSES *adapters =
      reinterpret_cast<IP_ADAPTER_ADDRESSES *>(buffer.data());
  ULONG result = GetAdaptersAddresses(AF_INET,
                                      GAA_FLAG_SKIP_ANYCAST | GAA_FLAG_SKIP_MULTICAST |
                                          GAA_FLAG_SKIP_DNS_SERVER,
                                      nullptr,
                                      adapters,
                                      &buffer_size);
  if (result == ERROR_BUFFER_OVERFLOW) {
    buffer.assign(buffer_size, 0);
    adapters = reinterpret_cast<IP_ADAPTER_ADDRESSES *>(buffer.data());
    result = GetAdaptersAddresses(AF_INET,
                                  GAA_FLAG_SKIP_ANYCAST | GAA_FLAG_SKIP_MULTICAST |
                                      GAA_FLAG_SKIP_DNS_SERVER,
                                  nullptr,
                                  adapters,
                                  &buffer_size);
  }
  if (result != NO_ERROR) {
    return;
  }
  for (auto *adapter = adapters; adapter != nullptr; adapter = adapter->Next) {
    if (adapter->OperStatus != IfOperStatusUp) {
      continue;
    }
    for (auto *unicast = adapter->FirstUnicastAddress; unicast != nullptr;
         unicast = unicast->Next) {
      auto *addr = reinterpret_cast<sockaddr_in *>(unicast->Address.lpSockaddr);
      if (!addr) {
        continue;
      }
      callback(*addr, static_cast<unsigned>(unicast->OnLinkPrefixLength),
               nullptr, 0u);
    }
  }
#else
  ifaddrs *interfaces = nullptr;
  if (getifaddrs(&interfaces) != 0) {
    return;
  }
  for (ifaddrs *iface = interfaces; iface != nullptr; iface = iface->ifa_next) {
    if (!iface->ifa_addr || iface->ifa_addr->sa_family != AF_INET) {
      continue;
    }
    const auto *broadaddr = iface->ifa_broadaddr
                                ? reinterpret_cast<sockaddr_in *>(iface->ifa_broadaddr)
                                : nullptr;
    callback(*reinterpret_cast<sockaddr_in *>(iface->ifa_addr), 0u, broadaddr,
             static_cast<unsigned>(iface->ifa_flags));
  }
  freeifaddrs(interfaces);
#endif
}

std::vector<std::string> local_ipv4_addresses() {
  std::vector<std::string> addresses;
  enum_ipv4_adapters([&](const sockaddr_in &addr, unsigned, const sockaddr_in *,
                         unsigned flags) {
#ifdef _WIN32
    (void)flags;
    char host[INET_ADDRSTRLEN] = {};
    if (inet_ntop(AF_INET, &addr.sin_addr, host, sizeof(host)) &&
        std::strncmp(host, "127.", 4) != 0) {
      addresses.emplace_back(host);
    }
#else
    if ((flags & IFF_LOOPBACK) != 0) {
      return;
    }
    char host[INET_ADDRSTRLEN] = {};
    if (inet_ntop(AF_INET, &addr.sin_addr, host, sizeof(host))) {
      addresses.emplace_back(host);
    }
#endif
  });
  if (addresses.empty()) {
    addresses.emplace_back("0.0.0.0");
  }
  return addresses;
}

std::vector<std::string> discovery_broadcast_addresses() {
  std::vector<std::string> addresses;
  enum_ipv4_adapters([&](const sockaddr_in &addr, unsigned prefix,
                         const sockaddr_in *broadaddr, unsigned flags) {
#ifdef _WIN32
    (void)broadaddr;
    (void)flags;
    if (prefix > 32) {
      return;
    }
    const uint32_t ip = ntohl(addr.sin_addr.s_addr);
    if ((ip >> 24u) == 127u) {
      return;
    }
    const uint32_t mask =
        prefix == 0 ? 0u : (0xffffffffu << (32u - prefix));
    const uint32_t broadcast = (ip & mask) | ~mask;
    in_addr broadcast_addr = {};
    broadcast_addr.s_addr = htonl(broadcast);
    char host[INET_ADDRSTRLEN] = {};
    if (inet_ntop(AF_INET, &broadcast_addr, host, sizeof(host))) {
      addresses.emplace_back(host);
    }
#else
    (void)addr;
    (void)prefix;
    if ((flags & IFF_LOOPBACK) != 0 || (flags & IFF_BROADCAST) == 0 ||
        !broadaddr) {
      return;
    }
    char host[INET_ADDRSTRLEN] = {};
    if (inet_ntop(AF_INET, &broadaddr->sin_addr, host, sizeof(host))) {
      addresses.emplace_back(host);
    }
#endif
  });
  addresses.emplace_back("255.255.255.255");
  std::sort(addresses.begin(), addresses.end());
  addresses.erase(std::unique(addresses.begin(), addresses.end()), addresses.end());
  return addresses;
}

std::vector<openstream::LocalAdapter> local_ipv4_adapters() {
  std::vector<openstream::LocalAdapter> adapters;
#ifdef _WIN32
  ULONG buffer_size = 15 * 1024;
  std::vector<uint8_t> buffer(buffer_size);
  IP_ADAPTER_ADDRESSES *list =
      reinterpret_cast<IP_ADAPTER_ADDRESSES *>(buffer.data());
  ULONG result = GetAdaptersAddresses(AF_INET,
                                      GAA_FLAG_SKIP_ANYCAST | GAA_FLAG_SKIP_MULTICAST |
                                          GAA_FLAG_SKIP_DNS_SERVER,
                                      nullptr,
                                      list,
                                      &buffer_size);
  if (result == ERROR_BUFFER_OVERFLOW) {
    buffer.assign(buffer_size, 0);
    list = reinterpret_cast<IP_ADAPTER_ADDRESSES *>(buffer.data());
    result = GetAdaptersAddresses(AF_INET,
                                  GAA_FLAG_SKIP_ANYCAST | GAA_FLAG_SKIP_MULTICAST |
                                      GAA_FLAG_SKIP_DNS_SERVER,
                                  nullptr,
                                  list,
                                  &buffer_size);
  }
  if (result != NO_ERROR) return adapters;
  for (auto *adapter = list; adapter != nullptr; adapter = adapter->Next) {
    if (adapter->OperStatus != IfOperStatusUp) continue;
    bool usb_hint = false;
    if (adapter->Description) {
      std::wstring desc(adapter->Description);
      for (auto &ch : desc) ch = static_cast<wchar_t>(towlower(ch));
      usb_hint = desc.find(L"rndis") != std::wstring::npos ||
                 desc.find(L"usb") != std::wstring::npos ||
                 desc.find(L"ncm") != std::wstring::npos;
    }
    for (auto *unicast = adapter->FirstUnicastAddress; unicast != nullptr;
         unicast = unicast->Next) {
      auto *addr = reinterpret_cast<sockaddr_in *>(unicast->Address.lpSockaddr);
      if (!addr) continue;
      char host[INET_ADDRSTRLEN] = {};
      if (inet_ntop(AF_INET, &addr->sin_addr, host, sizeof(host)) &&
          std::strncmp(host, "127.", 4) != 0) {
        adapters.push_back(openstream::LocalAdapter{
            host,
            static_cast<unsigned>(unicast->OnLinkPrefixLength),
            static_cast<unsigned>(adapter->IfIndex),
            usb_hint,
        });
      }
    }
  }
#else
  ifaddrs *interfaces = nullptr;
  if (getifaddrs(&interfaces) != 0) return adapters;
  for (ifaddrs *iface = interfaces; iface != nullptr; iface = iface->ifa_next) {
    if (!iface->ifa_addr || iface->ifa_addr->sa_family != AF_INET) continue;
    if ((iface->ifa_flags & IFF_LOOPBACK) != 0 || (iface->ifa_flags & IFF_UP) == 0) continue;
    char host[INET_ADDRSTRLEN] = {};
    const auto *addr = reinterpret_cast<sockaddr_in *>(iface->ifa_addr);
    if (!inet_ntop(AF_INET, &addr->sin_addr, host, sizeof(host))) continue;
    unsigned prefix = 0;
    if (iface->ifa_netmask && iface->ifa_netmask->sa_family == AF_INET) {
      uint32_t mask = ntohl(reinterpret_cast<sockaddr_in *>(iface->ifa_netmask)->sin_addr.s_addr);
      while ((mask & 0x80000000u) != 0u) {
        ++prefix;
        mask <<= 1u;
      }
    }
    const std::string name = iface->ifa_name ? iface->ifa_name : "";
    const bool usb_hint = name.rfind("usb", 0) == 0 || name.rfind("rndis", 0) == 0 ||
                          name.rfind("enx", 0) == 0 || name.rfind("ncm", 0) == 0;
    const unsigned ifindex = iface->ifa_name ? if_nametoindex(iface->ifa_name) : 0u;
    adapters.push_back(openstream::LocalAdapter{host, prefix, ifindex, usb_hint});
  }
  freeifaddrs(interfaces);
#endif
  return adapters;
}

std::string first_pairing_host() {
  for (const std::string &address : local_ipv4_addresses()) {
    if (address != "0.0.0.0") {
      return address;
    }
  }
  return "<OBS-PC-IP>";
}

struct PhoneDevice {
  std::string name;
  std::string instance_id;
  std::string host;
  std::string transport = "wifi";
  std::string fallback_host;
  std::chrono::steady_clock::time_point fallback_last_seen{};
  int port = 9100;
  int control_port = 9101;
  int latency_ms = 120;
  int width = 1920;
  int height = 1080;
  int fps = 30;
  int bitrate_mbps = kDefaultBitrateMbps;
  std::string session_codec;
  std::string session_dynamic_range;
  std::string session_srt_passphrase;
  int session_srt_pbkeylen = 32;
  bool session_srt_encrypted = false;
  bool busy = false;
  std::string reserved_by;
  std::string reservation_token;
  std::chrono::steady_clock::time_point last_seen = std::chrono::steady_clock::now();
};

constexpr auto kUsbRouteHold = std::chrono::seconds(3);
constexpr auto kFallbackRouteTtl = std::chrono::seconds(5);

bool is_usb_phone(const PhoneDevice &phone) {
  return phone.transport == "usb";
}

bool has_fresh_fallback_host(const PhoneDevice &phone,
                             std::chrono::steady_clock::time_point now) {
  return !phone.fallback_host.empty() && phone.fallback_host != phone.host &&
         phone.fallback_last_seen != std::chrono::steady_clock::time_point{} &&
         now >= phone.fallback_last_seen &&
         (now - phone.fallback_last_seen) < kFallbackRouteTtl;
}

bool apply_fallback_route(PhoneDevice &phone,
                          std::chrono::steady_clock::time_point now) {
  if (!is_usb_phone(phone) || !has_fresh_fallback_host(phone, now)) {
    return false;
  }
  phone.host = phone.fallback_host;
  phone.transport = "wifi";
  return true;
}

bool should_accept_phone_beacon(const PhoneDevice *existing,
                                const PhoneDevice &incoming,
                                std::chrono::steady_clock::time_point now) {
  if (existing != nullptr && is_usb_phone(*existing) && !is_usb_phone(incoming) &&
      now >= existing->last_seen && (now - existing->last_seen) < kUsbRouteHold) {
    return false;
  }
  return true;
}

bool merge_discovered_phone(PhoneDevice *existing,
                            PhoneDevice &incoming,
                            std::chrono::steady_clock::time_point now) {
  if (!should_accept_phone_beacon(existing, incoming, now)) {
    // Keep USB as primary while retaining the fresh Wi-Fi host for failover
    // if USB control or SRT is blocked/unreachable.
    existing->fallback_host = incoming.host;
    existing->fallback_last_seen = incoming.last_seen;
    return false;
  }
  if (existing != nullptr && is_usb_phone(incoming)) {
    if (!is_usb_phone(*existing) && existing->host != incoming.host) {
      incoming.fallback_host = existing->host;
      incoming.fallback_last_seen = existing->last_seen;
    } else if (has_fresh_fallback_host(*existing, now)) {
      incoming.fallback_host = existing->fallback_host;
      incoming.fallback_last_seen = existing->fallback_last_seen;
    }
  }
  return true;
}

#ifndef _WIN32
struct JoinedMulticastInterface {
  int ifindex = 0;
  in_addr address{};
};

void sync_discovery_multicast_interfaces(SocketHandle socket,
                                         std::vector<JoinedMulticastInterface> &joined) {
  std::vector<JoinedMulticastInterface> active;
  ifaddrs *interfaces = nullptr;
  if (getifaddrs(&interfaces) == 0) {
    for (ifaddrs *iface = interfaces; iface != nullptr; iface = iface->ifa_next) {
      if (!iface->ifa_addr || iface->ifa_addr->sa_family != AF_INET) continue;
      if ((iface->ifa_flags & IFF_LOOPBACK) != 0 || (iface->ifa_flags & IFF_UP) == 0) continue;
      const unsigned int ifindex = iface->ifa_name ? if_nametoindex(iface->ifa_name) : 0u;
      if (ifindex == 0u) continue;
      const in_addr addr = reinterpret_cast<sockaddr_in *>(iface->ifa_addr)->sin_addr;
      const bool seen = std::any_of(active.begin(), active.end(), [&](const auto &item) {
        return item.ifindex == static_cast<int>(ifindex);
      });
      if (!seen) {
        active.push_back(JoinedMulticastInterface{static_cast<int>(ifindex), addr});
      }
    }
    freeifaddrs(interfaces);
  }

  // Drop memberships for vanished adapters first so Linux never accumulates
  // stale mc_list entries and hits ENOBUFS after repeated tether reconnects.
  for (auto it = joined.begin(); it != joined.end();) {
    const bool still_active = std::any_of(active.begin(), active.end(), [&](const auto &item) {
      return item.ifindex == it->ifindex;
    });
    if (!still_active) {
      ip_mreqn drop_req = {};
      drop_req.imr_multiaddr.s_addr = inet_addr(kDiscoveryMulticastAddress);
      drop_req.imr_address = it->address;
      drop_req.imr_ifindex = it->ifindex;
      setsockopt(socket, IPPROTO_IP, IP_DROP_MEMBERSHIP, &drop_req, sizeof(drop_req));
      it = joined.erase(it);
    } else {
      ++it;
    }
  }

  for (const auto &iface : active) {
    const bool already_joined = std::any_of(joined.begin(), joined.end(), [&](const auto &item) {
      return item.ifindex == iface.ifindex;
    });
    if (already_joined) continue;
    ip_mreqn add_req = {};
    add_req.imr_multiaddr.s_addr = inet_addr(kDiscoveryMulticastAddress);
    add_req.imr_address = iface.address;
    add_req.imr_ifindex = iface.ifindex;
    if (setsockopt(socket, IPPROTO_IP, IP_ADD_MEMBERSHIP, &add_req, sizeof(add_req)) == 0 ||
        errno == EADDRINUSE) {
      joined.push_back(iface);
    }
  }
}
#else
void sync_discovery_multicast_interfaces(SocketHandle socket,
                                         std::vector<std::string> &joined) {
  std::vector<std::string> active;
  for (const std::string &address : local_ipv4_addresses()) {
    if (address == "0.0.0.0") continue;
    if (std::find(active.begin(), active.end(), address) == active.end()) {
      active.push_back(address);
    }
  }
  for (auto it = joined.begin(); it != joined.end();) {
    if (std::find(active.begin(), active.end(), *it) == active.end()) {
      in_addr iface_addr = {};
      if (inet_pton(AF_INET, it->c_str(), &iface_addr) == 1) {
        ip_mreq drop_req = {};
        drop_req.imr_multiaddr.s_addr = inet_addr(kDiscoveryMulticastAddress);
        drop_req.imr_interface = iface_addr;
        setsockopt(socket, IPPROTO_IP, IP_DROP_MEMBERSHIP,
                   reinterpret_cast<const char *>(&drop_req), sizeof(drop_req));
      }
      it = joined.erase(it);
    } else {
      ++it;
    }
  }
  for (const std::string &address : active) {
    if (std::find(joined.begin(), joined.end(), address) != joined.end()) continue;
    in_addr iface_addr = {};
    if (inet_pton(AF_INET, address.c_str(), &iface_addr) != 1) continue;
    ip_mreq add_req = {};
    add_req.imr_multiaddr.s_addr = inet_addr(kDiscoveryMulticastAddress);
    add_req.imr_interface = iface_addr;
    if (setsockopt(socket, IPPROTO_IP, IP_ADD_MEMBERSHIP,
                   reinterpret_cast<const char *>(&add_req), sizeof(add_req)) == 0 ||
        WSAGetLastError() == WSAEADDRINUSE) {
      joined.push_back(address);
    }
  }
}
#endif

class PhoneDiscoveryReceiver {
 public:
  static constexpr const char *kAutoPhoneId = "auto";

  // Process-wide refcounted singleton (AGENTS.md rule 8: one camera failure
  // must not interrupt another). Previously each OpenStreamSource owned a
  // PhoneDiscoveryReceiver that bound the discovery UDP port; the second source failed to
  // bind and its devices()/select() stayed empty, breaking multi-camera.
  // Now all sources share one Core: first start() binds, last stop() joins.
  // Per-source filtering is preserved via select(source_instance_id).
  // SO_REUSEADDR (+SO_REUSEPORT where available) is set defensively so a
  // stale socket does not block rebinding after a crash.
  void start() {
    // First acquirer binds; join any stale worker outside the lock before
    // launching so we never assign over a joinable std::thread (terminate).
    Core &core = shared_core();
    std::thread stale;
    bool need_launch = false;
    {
      std::lock_guard<std::mutex> lock(core.mutex);
      if (++core.refcount == 1) {
        if (core.worker.joinable()) {
          stale = std::move(core.worker);
        }
        core.running = true;
        need_launch = true;
      }
    }
    if (stale.joinable()) stale.join();
    if (need_launch) {
      std::lock_guard<std::mutex> lock(core.mutex);
      if (!core.worker.joinable() && core.running.load()) {
        core.worker = std::thread(&PhoneDiscoveryReceiver::run_shared, &core);
      }
    }
  }

  void stop() {
    Core &core = shared_core();
    std::thread to_join;
    {
      std::lock_guard<std::mutex> lock(core.mutex);
      if (core.refcount == 0) {
        return;
      }
      if (--core.refcount == 0) {
        core.running = false;
        if (core.worker.joinable()) {
          to_join = std::move(core.worker);
        }
      }
    }
    // Join outside the mutex: the worker locks it briefly for prune/insert.
    if (to_join.joinable()) {
      to_join.join();
    }
  }

  std::vector<PhoneDevice> devices() {
    Core &core = shared_core();
    std::lock_guard<std::mutex> lock(core.mutex);
    pruneExpiredLocked(core);
    std::vector<PhoneDevice> snapshot;
    snapshot.reserve(core.devices_.size());
    for (const auto &entry : core.devices_) {
      snapshot.push_back(entry.second);
    }
    std::sort(snapshot.begin(), snapshot.end(), [](const PhoneDevice &lhs, const PhoneDevice &rhs) {
      if (lhs.busy != rhs.busy) {
        return !lhs.busy;
      }
      if (lhs.name != rhs.name) {
        return lhs.name < rhs.name;
      }
      return lhs.instance_id < rhs.instance_id;
    });
    return snapshot;
  }

  std::optional<PhoneDevice> select(const std::string &selected_id,
                                    const std::string &source_instance_id,
                                    const std::string &deprioritized_id = "") {
    Core &core = shared_core();
    std::lock_guard<std::mutex> lock(core.mutex);
    pruneExpiredLocked(core);
    if (selected_id.empty() || selected_id == kAutoPhoneId) {
      std::optional<PhoneDevice> deprioritized;
      for (const auto &entry : core.devices_) {
        // Automatic mode is phone initiated: an OBS source may only adopt a
        // phone that explicitly advertised this source as its reservation.
        // This prevents a default source from randomly grabbing a nearby
        // available phone.
        if (entry.second.reserved_by != source_instance_id) {
          continue;
        }
        if (!deprioritized_id.empty() && entry.second.instance_id == deprioritized_id) {
          deprioritized = entry.second;
          continue;
        }
        return entry.second;
      }
      return deprioritized;
    }

    const auto found = core.devices_.find(selected_id);
    if (found == core.devices_.end() ||
        (found->second.busy && found->second.reserved_by != source_instance_id)) {
      return std::nullopt;
    }
    return found->second;
  }

 private:
  static constexpr auto kDeviceTtl = std::chrono::seconds(5);
  // Bounded registry per AGENTS.md 3/16: capacity + overflow policy declared.
  static constexpr size_t kMaxDevices = 64;

  struct Core {
    std::atomic<bool> running{false};
    std::thread worker;
    std::mutex mutex;
    int refcount = 0;
    std::map<std::string, PhoneDevice> devices_;
  };

  static Core &shared_core() {
    static Core core;
    return core;
  }

  static void pruneExpiredLocked(Core &core) {
    const auto cutoff = std::chrono::steady_clock::now() - kDeviceTtl;
    for (auto it = core.devices_.begin(); it != core.devices_.end();) {
      if (it->second.last_seen < cutoff) {
        it = core.devices_.erase(it);
      } else {
        ++it;
      }
    }
  }

  static void run_shared(Core *core) {
    SocketHandle socket = ::socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP);
    if (socket == kInvalidSocket) {
      blog(LOG_WARNING, "[OpenStream] Could not create phone discovery socket");
      std::lock_guard<std::mutex> lock(core->mutex);
      core->running = false;
      return;
    }

    int reuse = 1;
    setsockopt(socket, SOL_SOCKET, SO_REUSEADDR, reinterpret_cast<const char *>(&reuse), sizeof(reuse));
#ifdef SO_REUSEPORT
    setsockopt(socket, SOL_SOCKET, SO_REUSEPORT, reinterpret_cast<const char *>(&reuse), sizeof(reuse));
#endif
#ifdef _WIN32
    DWORD timeout = 500;
    setsockopt(socket, SOL_SOCKET, SO_RCVTIMEO, reinterpret_cast<const char *>(&timeout), sizeof(timeout));
#else
    timeval timeout = {};
    timeout.tv_usec = 500 * 1000;
    setsockopt(socket, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout));
#endif

    sockaddr_in local = {};
    local.sin_family = AF_INET;
    local.sin_port = htons(kDiscoveryPort);
    local.sin_addr.s_addr = INADDR_ANY;
    if (bind(socket, reinterpret_cast<sockaddr *>(&local), sizeof(local)) != 0) {
      blog(LOG_WARNING, "[OpenStream] Could not bind phone discovery UDP port");
      close_socket(socket);
      std::lock_guard<std::mutex> lock(core->mutex);
      core->running = false;
      return;
    }
    ip_mreq multicast_request = {};
    multicast_request.imr_multiaddr.s_addr = inet_addr(kDiscoveryMulticastAddress);
    multicast_request.imr_interface.s_addr = INADDR_ANY;
    setsockopt(socket,
               IPPROTO_IP,
               IP_ADD_MEMBERSHIP,
               reinterpret_cast<const char *>(&multicast_request),
               sizeof(multicast_request));
#ifdef _WIN32
    std::vector<std::string> joined_interfaces;
#else
    std::vector<JoinedMulticastInterface> joined_interfaces;
#endif
    sync_discovery_multicast_interfaces(socket, joined_interfaces);
    auto last_interface_refresh = std::chrono::steady_clock::now();

    while (core->running.load()) {
      const auto loop_now = std::chrono::steady_clock::now();
      if (loop_now - last_interface_refresh >= std::chrono::seconds(3)) {
        sync_discovery_multicast_interfaces(socket, joined_interfaces);
        last_interface_refresh = loop_now;
      }
      char buffer[4096] = {};
      sockaddr_in source = {};
#ifdef _WIN32
      int source_len = sizeof(source);
#else
      socklen_t source_len = sizeof(source);
#endif
      const int received =
          recvfrom(socket,
                   buffer,
                   static_cast<int>(sizeof(buffer) - 1),
                   0,
                   reinterpret_cast<sockaddr *>(&source),
                   &source_len);
      if (received <= 0) {
        std::lock_guard<std::mutex> lock(core->mutex);
        pruneExpiredLocked(*core);
        continue;
      }
      std::string payload(buffer, buffer + received);
      const bool current_protocol = payload.rfind(kPhoneDiscoveryPrefix, 0) == 0;
      const bool legacy_protocol = payload.rfind(kLegacyPhoneDiscoveryPrefix, 0) == 0;
      if (!current_protocol && !legacy_protocol) {
        continue;
      }
      const char *prefix = current_protocol ? kPhoneDiscoveryPrefix : kLegacyPhoneDiscoveryPrefix;
      const std::string json = payload.substr(std::strlen(prefix));
      const std::string type = json_string_value(json, "type").value_or("");
      if (type != "dev.shin.phone" && type != "dev.openstream.phone") {
        continue;
      }
      char packet_host[INET_ADDRSTRLEN] = {};
      inet_ntop(AF_INET, &source.sin_addr, packet_host, sizeof(packet_host));
      PhoneDevice device;
      device.name = json_string_value(json, "name").value_or("Android Phone");
      if (device.name.size() > 128) {
        device.name.resize(128);
      }
      device.instance_id = json_string_value(json, "instanceId").value_or("");
      if (device.instance_id.size() > 256) {
        continue;
      }
      device.host = packet_host;
      const std::string advertised_transport = json_string_value(json, "transport").value_or("wifi");
      device.transport = advertised_transport == "usb" ? "usb" : "wifi";
      device.port = json_int_value(json, "listenerPort").value_or(-1);
      device.control_port = json_int_value(json, "controlPort").value_or(-1);
      if (device.port < 1 || device.port > 65535 ||
          device.control_port < 1 || device.control_port > 65535) {
        continue;
      }
      if (device.instance_id.empty()) {
        device.instance_id = device.host + ":" + std::to_string(device.port);
      }
      device.latency_ms = std::clamp(json_int_value(json, "latencyMs").value_or(120), 80, 200);
      device.width = std::clamp(json_int_value(json, "width").value_or(1920), 16, 8192);
      device.height = std::clamp(json_int_value(json, "height").value_or(1080), 16, 8192);
      device.fps = std::clamp(json_int_value(json, "fps").value_or(30), 1, 240);
      device.bitrate_mbps = std::clamp(
          json_int_value(json, "bitrateMbps").value_or(kDefaultBitrateMbps),
          kMinBitrateMbps,
          kMaxBitrateMbps);
      device.busy = json_bool_value(json, "busy").value_or(false);
      device.reserved_by = json_string_value(json, "reservedBy").value_or("");
      device.last_seen = std::chrono::steady_clock::now();
      bool stored = false;
      {
        std::lock_guard<std::mutex> lock(core->mutex);
        pruneExpiredLocked(*core);
        const auto existing = core->devices_.find(device.instance_id);
        PhoneDevice *existing_ptr =
            existing != core->devices_.end() ? &existing->second : nullptr;
        if (merge_discovered_phone(existing_ptr, device, device.last_seen)) {
          // Overflow policy: evict eldest (oldest last_seen) with a warning,
          // never grow unbounded.
          if (core->devices_.size() >= kMaxDevices &&
              existing == core->devices_.end()) {
            auto eldest = core->devices_.begin();
            for (auto it = core->devices_.begin(); it != core->devices_.end(); ++it) {
              if (it->second.last_seen < eldest->second.last_seen) eldest = it;
            }
            blog(LOG_WARNING, "[OpenStream] Discovery cap (%zu) reached; evicting %s",
                 kMaxDevices, eldest->first.c_str());
            core->devices_.erase(eldest);
          }
          core->devices_[device.instance_id] = device;
          stored = true;
        }
      }
      if (stored) {
        blog(LOG_INFO,
             "[OpenStream] Discovered phone %s%s at %s:%d%s",
             device.name.c_str(),
             is_usb_phone(device) ? " [USB]" : "",
             device.host.c_str(),
             device.port,
             device.busy ? " (busy)" : "");
      }
    }

    close_socket(socket);
  }
};

// Capability version is independent of the legacy discovery envelope version.
std::string receiver_capabilities_json() {
  const bool hevc = avcodec_find_decoder(AV_CODEC_ID_HEVC) != nullptr;
  return std::string("{\"version\":1,\"codecs\":[\"video/avc\"") +
      (hevc ? ",\"video/hevc\"" : "") +
      "],\"maxWidth\":3840,\"maxHeight\":2160,\"maxFps\":30,\"dynamicRanges\":[\"sdr\"" +
      (hevc ? ",\"hlg10\"" : "") +
      "],\"srtEncryption\":true,\"srtKeyLengths\":[16,24,32]}";
}

bool accept_receiver_session(const std::string &response,
                             PhoneDevice &phone,
                             bool require_encryption = false,
                             bool *missing_encryption_out = nullptr) {
  if (missing_encryption_out) *missing_encryption_out = false;
  phone.session_srt_passphrase.clear();
  phone.session_srt_pbkeylen = 32;
  phone.session_srt_encrypted = false;
  const auto value = control_json_value(response, "session");
  if (value.isUndefined()) {
    phone.session_codec.clear();
    phone.session_dynamic_range.clear();
    if (require_encryption) {
      if (missing_encryption_out) *missing_encryption_out = true;
      return false;
    }
    return true; // Legacy phones remain SDR compatible.
  }
  if (!value.isObject()) return false;
  const std::string session = QJsonDocument(value.toObject()).toJson(QJsonDocument::Compact).toStdString();
  const auto codec = json_string_value(session, "codec");
  const auto range = json_string_value(session, "dynamicRange");
  const auto width = json_int_value(session, "width");
  const auto height = json_int_value(session, "height");
  const auto fps = json_int_value(session, "fps");
  if (!codec || !range || !width || !height || !fps ||
      *width <= 0 || *width > 3840 || *height <= 0 || *height > 2160 ||
      *fps <= 0 || *fps > 60 ||
      ((*width > 1920 || *height > 1080 || *range != "sdr") && *fps > 30) ||
      (*codec != "video/avc" && *codec != "video/hevc") ||
      (*codec == "video/hevc" && !avcodec_find_decoder(AV_CODEC_ID_HEVC)) ||
      (*range != "sdr" && (*range != "hlg10" || *codec != "video/hevc"))) return false;
  const auto srt_passphrase = json_string_value(session, "srtPassphrase");
  if (srt_passphrase.has_value()) {
    const int pbkeylen = json_int_value(session, "srtPbkeylen").value_or(32);
    if (!openstream::is_valid_srt_passphrase(*srt_passphrase) ||
        !openstream::is_valid_srt_pbkeylen(pbkeylen)) {
      return false;
    }
    phone.session_srt_passphrase = *srt_passphrase;
    phone.session_srt_pbkeylen = pbkeylen;
    phone.session_srt_encrypted = true;
  } else if (require_encryption) {
    if (missing_encryption_out) *missing_encryption_out = true;
    return false;
  }
  phone.session_codec = *codec;
  phone.session_dynamic_range = *range;
  phone.width = *width;
  phone.height = *height;
  phone.fps = *fps;
  return true;
}

class DiscoveryAdvertiser {
 public:
  void start(int listener_port,
             int latency_ms,
             int bitrate_mbps,
             std::string source_name,
             std::string instance_id,
             std::string slot_id,
             std::string slot_label,
             std::string pairing_url,
             std::atomic<bool> *busy) {
    stop();
    listener_port_ = listener_port;
    latency_ms_ = latency_ms;
    bitrate_mbps_ = bitrate_mbps;
    source_name_ = std::move(source_name);
    instance_id_ = std::move(instance_id);
    slot_id_ = std::move(slot_id);
    slot_label_ = std::move(slot_label);
    pairing_url_ = std::move(pairing_url);
    busy_ = busy;
    stop_requested_ = false;
    worker_ = std::thread(&DiscoveryAdvertiser::run, this);
  }

  void stop() {
    stop_requested_ = true;
    if (worker_.joinable()) {
      worker_.join();
    }
  }

  void set_source_name(std::string name) {
    std::lock_guard<std::mutex> lock(mutex_);
    source_name_ = std::move(name);
  }

 private:
  std::string beacon_payload() const {
    std::lock_guard<std::mutex> lock(mutex_);
    const std::string host = first_pairing_host();
    std::ostringstream payload;
    payload << "SHIN/1 {"
            << "\"type\":\"dev.shin.listener\","
            << "\"version\":1,"
            << "\"receiverCapabilities\":" << receiver_capabilities_json() << ","
            << "\"name\":\"" << json_escape(source_name_) << "\","
            << "\"instanceId\":\"" << json_escape(instance_id_) << "\","
            << "\"slotId\":\"" << json_escape(slot_id_) << "\","
            << "\"slotLabel\":\"" << json_escape(slot_label_) << "\","
            << "\"host\":\"" << json_escape(host) << "\","
            << "\"listenerPort\":" << listener_port_ << ","
            << "\"latencyMs\":" << latency_ms_ << ","
            << "\"bitrateMbps\":" << bitrate_mbps_ << ","
            << "\"pairingUrl\":\"" << json_escape(pairing_url_) << "\","
            << "\"busy\":" << ((busy_ && busy_->load()) ? "true" : "false")
            << "}";
    return payload.str();
  }

  void run() {
    SocketHandle socket = ::socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP);
    if (socket == kInvalidSocket) {
      blog(LOG_WARNING, "[OpenStream] Could not create discovery UDP socket");
      return;
    }

    int broadcast = 1;
    setsockopt(socket,
               SOL_SOCKET,
               SO_BROADCAST,
               reinterpret_cast<const char *>(&broadcast),
               sizeof(broadcast));
    int ttl = 1;
    setsockopt(socket,
               IPPROTO_IP,
               IP_MULTICAST_TTL,
               reinterpret_cast<const char *>(&ttl),
               sizeof(ttl));

    sockaddr_in destination = {};
    destination.sin_family = AF_INET;
    destination.sin_port = htons(kDiscoveryPort);
    sockaddr_in multicast_destination = destination;
    multicast_destination.sin_addr.s_addr = inet_addr(kDiscoveryMulticastAddress);

    while (!stop_requested_.load()) {
      const std::string payload = beacon_payload();
      // Re-enumerate adapters each tick so hot-plugged USB tethering interfaces
      // immediately receive OBS discovery broadcasts and multicast packets.
      for (const std::string &address : discovery_broadcast_addresses()) {
        destination.sin_addr.s_addr = inet_addr(address.c_str());
        // Datagram sends never raise SIGPIPE, but keep the same suppression
        // flags so a future stream-socket reuse cannot reintroduce the crash.
        sendto(socket,
               payload.c_str(),
               static_cast<int>(payload.size()),
               openstream_socket_send_flags(),
               reinterpret_cast<sockaddr *>(&destination),
               sizeof(destination));
      }
      bool sent_multicast = false;
      for (const std::string &local_address : local_ipv4_addresses()) {
        if (local_address == "0.0.0.0") continue;
        in_addr iface_addr = {};
        if (inet_pton(AF_INET, local_address.c_str(), &iface_addr) != 1) continue;
        if (setsockopt(socket,
                       IPPROTO_IP,
                       IP_MULTICAST_IF,
                       reinterpret_cast<const char *>(&iface_addr),
                       sizeof(iface_addr)) == 0) {
          sendto(socket,
                 payload.c_str(),
                 static_cast<int>(payload.size()),
                 openstream_socket_send_flags(),
                 reinterpret_cast<sockaddr *>(&multicast_destination),
                 sizeof(multicast_destination));
          sent_multicast = true;
        }
      }
      if (!sent_multicast) {
        sendto(socket,
               payload.c_str(),
               static_cast<int>(payload.size()),
               openstream_socket_send_flags(),
               reinterpret_cast<sockaddr *>(&multicast_destination),
               sizeof(multicast_destination));
      }
      std::this_thread::sleep_for(std::chrono::seconds(1));
    }

    close_socket(socket);
  }

  std::atomic<bool> stop_requested_ = false;
  mutable std::mutex mutex_;
  std::thread worker_;
  int listener_port_ = 9100;
  int latency_ms_ = 120;
  int bitrate_mbps_ = kDefaultBitrateMbps;
  std::string source_name_ = kOpenStreamSourceName;
  std::string instance_id_;
  std::string slot_id_;
  std::string slot_label_ = "Phone Camera";
  std::string pairing_url_;
  std::atomic<bool> *busy_ = nullptr;
};

struct OpenStreamSource {
  obs_source_t *source = nullptr;
  std::string srt_url;
  std::string device_name;
  std::string phone_target_hint;
  std::string pairing_hint;
  std::string pairing_url;
  std::string instance_id;
  std::string slot_id;
  std::string slot_label = "Phone Camera";
  std::string slot_status = "Waiting for phone";
  std::string selected_phone_id = PhoneDiscoveryReceiver::kAutoPhoneId;
  int listener_port = 0;
  int latency_ms = 120;
  int bitrate_mbps = kDefaultBitrateMbps;
  std::string srt_passphrase;
  int srt_pbkeylen = 32;
  bool require_srt_encryption = false;
  bool listener_enabled = true;
  bool enabled = false;
  std::atomic<bool> listener_running = false;
  std::atomic<bool> phone_connected = false;
  std::atomic<bool> slot_busy = false;
  std::atomic<bool> stop_requested = false;
  DiscoveryAdvertiser discovery;
  PhoneDiscoveryReceiver phone_discovery;
  std::thread worker;
  std::mutex settings_mutex;
  // Serializes openstream_start_worker/stop_worker (worker assign/join and
  // active_* snapshot). Recursive so start() can call stop() for restarts
  // without deadlocking. The lifecycle worker is the sole asynchronous caller;
  // this mutex also protects teardown against an in-flight lifecycle request.
  std::recursive_mutex start_stop_mutex;
  // Lifecycle requests use a single coalescing slot (capacity 1,
  // overwrite-oldest). This keeps OBS callbacks non-blocking without creating
  // unbounded detached threads.
  std::mutex lifecycle_mutex;
  std::condition_variable lifecycle_wake;
  std::optional<bool> lifecycle_request;
  bool lifecycle_shutdown = false;
  std::thread lifecycle_worker;
  std::atomic<bool> destroying = false;
  std::string active_srt_url;
  int active_listener_port = 0;
  int active_latency_ms = 0;
  int active_bitrate_mbps = 0;
  std::string active_srt_passphrase;
  int active_srt_pbkeylen = 32;
  bool active_require_srt_encryption = false;
  std::string active_device_name;
  std::string active_slot_id;
  std::string active_slot_label;
  std::string active_selected_phone_id = PhoneDiscoveryReceiver::kAutoPhoneId;
  std::optional<PhoneDevice> active_phone;
  std::vector<std::string> available_camera_lenses;
  std::string current_camera_lens;
  double camera_zoom = 1.0;
  double camera_zoom_min = 1.0;
  double camera_zoom_max = 10.0;
  double battery_temperature = NAN;
  int battery_percent = -1;
  double live_bitrate_mbps = NAN;
  double srt_rtt_ms = NAN;
  double srt_loss_percent = NAN;
  std::string camera_pro_state = "{}";
  bool camera_torch_available = false;
  bool camera_torch_enabled = false;
  bool camera_status_fetch_pending = false;
  bool has_sync_telemetry = false;
  double telemetry_srt_latency_ms = 0.0;
  double telemetry_srt_rtt_ms = 0.0;
  double telemetry_send_buffer_ms = 0.0;
  double telemetry_capture_pipeline_ms = 0.0;
  int sync_manual_offset_ms = 0;
  bool stream_abr_enabled = true;
  bool stream_congested = false;
  double stream_packet_loss_ratio = 0.0;
  double stream_rtt_ms = 0.0;
  double stream_send_buffer_ms = 0.0;
  int stream_min_bitrate_kbps = 0;
  int stream_max_bitrate_kbps = 0;
  std::optional<bool> stream_usb_verified;
  std::string reservation_token;
  std::string reservation_token_phone_id;
  std::string reservation_token_host;
  bool reservation_rebind_pending = false;
  std::chrono::steady_clock::time_point reservation_token_expires_at{};
  uint64_t frames_output = 0;
  uint64_t stale_video_frames = 0;
  uint64_t stale_audio_frames = 0;
  double last_cam_zoom = 1.0;
  std::shared_ptr<AsyncControlClient> camera_controls =
      std::make_shared<AsyncControlClient>();
};

// Context registry with UAF mitigation (see comment at forward declaration).
// The map holds shared ownership so a lookup can keep the source alive across
// the lock boundary.
std::map<obs_source_t *, std::shared_ptr<OpenStreamSource>> g_source_contexts;
openstream::WifiBandwidthBudgetCoordinator g_wifi_budget;

void reconcile_wifi_bandwidth_budget();

// Locked lookup returning shared ownership. Callers hold the returned
// shared_ptr for the duration of start/stop/post work, then re-validate
// (null-check) before dereferencing. Never store the raw pointer beyond the
// call.
std::shared_ptr<OpenStreamSource> lookup_source_context(obs_source_t *source) {
  if (!source) return nullptr;
  std::lock_guard<std::mutex> lock(g_slot_registry_mutex);
  const auto found = g_source_contexts.find(source);
  if (found == g_source_contexts.end() || !found->second) return nullptr;
  return found->second;
}

// Lookup by private data for properties-button callbacks (which receive void*
// data, not obs_source_t*). Returns shared ownership to keep the source alive
// if the callback offloads work to a background thread.
std::shared_ptr<OpenStreamSource> lookup_source_context_by_raw(OpenStreamSource *raw) {
  if (!raw) return nullptr;
  std::lock_guard<std::mutex> lock(g_slot_registry_mutex);
  for (const auto &entry : g_source_contexts) {
    if (entry.second.get() == raw) return entry.second;
  }
  return nullptr;
}

bool queue_lifecycle_request(const std::shared_ptr<OpenStreamSource> &ctx,
                             bool should_start) {
  if (!ctx || ctx->destroying.load()) return false;
  {
    std::lock_guard<std::mutex> lock(ctx->lifecycle_mutex);
    if (ctx->lifecycle_shutdown || ctx->destroying.load()) return false;
    ctx->lifecycle_request = should_start;
  }
  ctx->lifecycle_wake.notify_one();
  return true;
}

void persist_connection_enabled(const std::shared_ptr<OpenStreamSource> &ctx,
                                bool enabled) {
  if (!ctx) return;
  {
    std::lock_guard<std::mutex> lock(ctx->settings_mutex);
    ctx->enabled = enabled;
    ctx->listener_enabled = enabled;
  }
  if (!ctx->source) return;
  obs_data_t *settings = obs_source_get_settings(ctx->source);
  if (!settings) return;
  obs_data_set_bool(settings, "enabled", enabled);
  obs_data_set_bool(settings, "listener_enabled", enabled);
  obs_source_update(ctx->source, settings);
  obs_data_release(settings);
}

void run_lifecycle_worker(OpenStreamSource *ctx) {
  for (;;) {
    std::optional<bool> request;
    {
      std::unique_lock<std::mutex> lock(ctx->lifecycle_mutex);
      ctx->lifecycle_wake.wait(lock, [ctx] {
        return ctx->lifecycle_shutdown || ctx->lifecycle_request.has_value();
      });
      if (ctx->lifecycle_shutdown) return;
      request = ctx->lifecycle_request;
      ctx->lifecycle_request.reset();
    }
    if (ctx->destroying.load()) continue;
    if (*request) {
      openstream_start_worker(ctx);
    } else {
      openstream_stop_worker(ctx);
    }
  }
}

bool send_control_request(const std::string &host, int port,
                          const std::string &method, const std::string &path,
                          const std::string &body,
                          std::string *response_body_out = nullptr);
bool send_control_command(const std::string &host, int port,
                          const std::string &path, const std::string &body,
                          std::string *response_body_out = nullptr);
std::optional<PhoneDevice> control_phone(OpenStreamSource *ctx);

bool queue_control_command(OpenStreamSource *ctx, const std::string &path,
                           const std::string &body) {
  if (!ctx || path.empty() || path.front() != '/' || body.size() > 8192) return false;
  const auto phone = control_phone(ctx);
  if (!phone.has_value()) return false;
  const auto client = ctx->camera_controls;
  const std::string host = phone->host;
  const int port = phone->control_port;
  const bool queued = client->post([host, port, path, body] {
    if (!send_control_command(host, port, path, body)) {
      blog(LOG_WARNING, "[OpenStream] Camera command %s failed", path.c_str());
    }
  });
  if (!queued) {
    blog(LOG_WARNING,
         "[OpenStream] Camera command %s dropped: control queue is full or stopping",
         path.c_str());
  }
  return queued;
}

void set_slot_status(OpenStreamSource *ctx, std::string status) {
  std::lock_guard<std::mutex> lock(ctx->settings_mutex);
  ctx->slot_status = std::move(status);
}

bool send_control_request(const std::string &host, int port,
                          const std::string &method, const std::string &path,
                          const std::string &body,
                          std::string *response_body_out) {
  if (port < 1 || port > 65535 || body.size() > 8192 || path.empty() || path.front() != '/') {
    return false;
  }
  SocketHandle sock = ::socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
  if (sock == kInvalidSocket) return false;

#ifdef _WIN32
  DWORD timeout = 1000;
  setsockopt(sock, SOL_SOCKET, SO_RCVTIMEO, reinterpret_cast<const char *>(&timeout), sizeof(timeout));
  setsockopt(sock, SOL_SOCKET, SO_SNDTIMEO, reinterpret_cast<const char *>(&timeout), sizeof(timeout));
#else
  timeval timeout = {};
  timeout.tv_sec = 1;
  setsockopt(sock, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout));
  setsockopt(sock, SOL_SOCKET, SO_SNDTIMEO, &timeout, sizeof(timeout));
#endif

  sockaddr_in addr = {};
  addr.sin_family = AF_INET;
  addr.sin_port = htons(static_cast<uint16_t>(port));
  if (inet_pton(AF_INET, host.c_str(), &addr.sin_addr) != 1) {
    close_socket(sock);
    return false;
  }

  // Multi-USB hardening: when the peer is on a directly-attached local subnet
  // (such as one of multiple tethered Android USB RNDIS/NCM adapters), bind
  // the outgoing control socket to that adapter's IPv4 address (and pin
  // IP_UNICAST_IF on Windows) so control traffic cannot leak across adapters.
  if (const auto local_adapter =
          openstream::select_local_adapter_for_peer(host, local_ipv4_adapters());
      local_adapter.has_value()) {
#ifdef _WIN32
    if (local_adapter->ifindex != 0) {
      const DWORD net_ifindex = htonl(static_cast<u_long>(local_adapter->ifindex));
      setsockopt(sock, IPPROTO_IP, IP_UNICAST_IF,
                 reinterpret_cast<const char *>(&net_ifindex), sizeof(net_ifindex));
    }
#endif
    sockaddr_in local_bind = {};
    local_bind.sin_family = AF_INET;
    local_bind.sin_port = 0;
    if (inet_pton(AF_INET, local_adapter->address.c_str(), &local_bind.sin_addr) == 1) {
      ::bind(sock, reinterpret_cast<sockaddr *>(&local_bind), sizeof(local_bind));
    }
  }

  if (!connect_socket_with_timeout(sock,
                                   reinterpret_cast<sockaddr *>(&addr),
                                   static_cast<int>(sizeof(addr)),
                                   kControlConnectTimeout)) {
    close_socket(sock);
    return false;
  }

  std::ostringstream request;
  request << method << " " << path << " HTTP/1.1\r\n"
          << "Host: " << host << ":" << port << "\r\n";
  if (!body.empty() || method != "GET") {
    request << "Content-Type: application/json\r\n"
            << "Content-Length: " << body.size() << "\r\n";
  }
  request << "Connection: close\r\n"
          << "\r\n"
          << body;
  const std::string req = request.str();
  // SIGPIPE hardening (AGENTS.md rule 8): a disconnected phone must fail this
  // command with EPIPE, never terminate OBS. MSG_NOSIGNAL suppresses SIGPIPE
  // per send() on Linux; SO_NOSIGPIPE covers platforms without it.
  openstream_suppress_send_sigpipe(sock);
  const int send_flags = openstream_socket_send_flags();
  size_t sent_total = 0;
  while (sent_total < req.size()) {
    const int sent = send(sock,
                          req.data() + sent_total,
                          static_cast<int>(req.size() - sent_total),
                          send_flags);
    if (sent <= 0) {
      close_socket(sock);
      return false;
    }
    sent_total += static_cast<size_t>(sent);
  }

  constexpr size_t kMaxResponseBytes = 8192;
  std::string response;
  response.reserve(1024);
  char response_chunk[512];
  const auto response_deadline = std::chrono::steady_clock::now() + std::chrono::seconds(4);
  while (response.size() < kMaxResponseBytes) {
    if (std::chrono::steady_clock::now() >= response_deadline) break;
    const size_t remaining_capacity = kMaxResponseBytes - response.size();
    const size_t receive_capacity =
        remaining_capacity < sizeof(response_chunk) ? remaining_capacity : sizeof(response_chunk);
    const int received = recv(sock,
                              response_chunk,
                              static_cast<int>(receive_capacity),
                              0);
    if (received <= 0) {
      break;
    }
    response.append(response_chunk, static_cast<size_t>(received));
  }
  close_socket(sock);

  const size_t header_end = response.find("\r\n\r\n");
  if (header_end == std::string::npos ||
      (response.rfind("HTTP/1.1 200 ", 0) != 0 && response.rfind("HTTP/1.0 200 ", 0) != 0)) {
    return false;
  }

  // Control-channel hardening: HTTP header names are case-insensitive
  // (RFC 9110). Phones may send "content-length", "Content-length", etc.
  size_t length_header = std::string::npos;
  {
    static constexpr char kNeedle[] = "content-length:";
    constexpr size_t kNeedleLen = sizeof(kNeedle) - 1;
    for (size_t i = 0; i + kNeedleLen <= header_end; ++i) {
      bool match = true;
      for (size_t j = 0; j < kNeedleLen; ++j) {
        if (std::tolower(static_cast<unsigned char>(response[i + j])) != kNeedle[j]) {
          match = false;
          break;
        }
      }
      if (match) {
        length_header = i;
        break;
      }
    }
  }
  if (length_header == std::string::npos || length_header > header_end) {
    return false;
  }
  const size_t length_start = response.find_first_of("0123456789", length_header + 15);
  if (length_start == std::string::npos || length_start > header_end) {
    return false;
  }
  const size_t length_end = response.find_first_not_of("0123456789", length_start);
  size_t content_length = 0;
  const char *length_begin_ptr = response.data() + length_start;
  const char *length_end_ptr = response.data() +
      (length_end == std::string::npos ? response.size() : length_end);
  const auto parsed_length = std::from_chars(length_begin_ptr, length_end_ptr, content_length);
  if (parsed_length.ec != std::errc{} || parsed_length.ptr != length_end_ptr ||
      content_length > kMaxResponseBytes) {
    return false;
  }
  const size_t body_start = header_end + 4;
  if (body_start > response.size() || response.size() - body_start < content_length) {
    return false;
  }
  const std::string response_body = response.substr(body_start, content_length);
  if (method != "GET" && !json_bool_value(response_body, "ok").value_or(false)) {
    return false;
  }
  if (response_body_out != nullptr) {
    *response_body_out = response_body;
  }
  return true;
}

bool send_control_command(const std::string &host, int port,
                          const std::string &path, const std::string &body,
                          std::string *response_body_out) {
  return send_control_request(host, port, "POST", path, body, response_body_out);
}

void set_active_phone(OpenStreamSource *ctx, std::optional<PhoneDevice> phone) {
  std::lock_guard<std::mutex> lock(ctx->settings_mutex);
  const bool changed = ctx->active_phone.has_value() != phone.has_value() ||
                       (ctx->active_phone.has_value() && phone.has_value() &&
                        (ctx->active_phone->host != phone->host ||
                         ctx->active_phone->control_port != phone->control_port));
  if (changed) {
    ctx->available_camera_lenses.clear();
    ctx->current_camera_lens.clear();
    ctx->camera_pro_state = "{}";
    ctx->camera_torch_available = false;
    ctx->camera_torch_enabled = false;
    ctx->has_sync_telemetry = false;
    ctx->telemetry_srt_latency_ms = 0.0;
    ctx->telemetry_srt_rtt_ms = 0.0;
    ctx->telemetry_send_buffer_ms = 0.0;
    ctx->telemetry_capture_pipeline_ms = 0.0;
    ctx->battery_temperature = NAN;
    ctx->battery_percent = -1;
    ctx->srt_rtt_ms = NAN;
    ctx->srt_loss_percent = NAN;
    if (!phone.has_value()) {
      ctx->live_bitrate_mbps = NAN;
    }
    ctx->stream_abr_enabled = true;
    ctx->stream_congested = false;
    ctx->stream_packet_loss_ratio = 0.0;
    ctx->stream_rtt_ms = 0.0;
    ctx->stream_send_buffer_ms = 0.0;
    ctx->stream_min_bitrate_kbps = 0;
    ctx->stream_max_bitrate_kbps = 0;
    ctx->stream_usb_verified.reset();
  }
  if (ctx->active_phone.has_value()) {
    openstream::secure_wipe_string(ctx->active_phone->session_srt_passphrase);
  }
  ctx->slot_busy = phone.has_value();
  ctx->active_phone = std::move(phone);
}

std::optional<PhoneDevice> control_phone(OpenStreamSource *ctx) {
  {
    std::lock_guard<std::mutex> lock(ctx->settings_mutex);
    if (ctx->active_phone.has_value()) {
      return ctx->active_phone;
    }
    if (!ctx->selected_phone_id.empty() &&
        ctx->selected_phone_id != PhoneDiscoveryReceiver::kAutoPhoneId) {
      return ctx->phone_discovery.select(ctx->selected_phone_id, ctx->instance_id);
    }
  }
  return std::nullopt;
}

bool queue_camera_status_request(const std::shared_ptr<OpenStreamSource> &ctx) {
  if (!ctx) return false;
  std::optional<PhoneDevice> phone;
  {
    std::lock_guard<std::mutex> lock(ctx->settings_mutex);
    phone = ctx->active_phone;
  }
  if (!phone.has_value()) {
    std::lock_guard<std::mutex> lock(ctx->settings_mutex);
    ctx->available_camera_lenses.clear();
    ctx->current_camera_lens.clear();
    ctx->camera_pro_state = "{}";
    ctx->camera_torch_available = false;
    ctx->camera_torch_enabled = false;
    ctx->battery_temperature = NAN;
    ctx->battery_percent = -1;
    ctx->srt_rtt_ms = NAN;
    ctx->srt_loss_percent = NAN;
    return false;
  }
  const auto client = ctx->camera_controls;
  const std::string host = phone->host;
  const int port = phone->control_port;
  {
    std::lock_guard<std::mutex> lock(ctx->settings_mutex);
    if (ctx->camera_status_fetch_pending) return true;
    ctx->camera_status_fetch_pending = true;
  }
  const bool queued = client->post([ctx, host, port] {
    std::string response;
    const bool received = send_control_request(host, port, "GET", "/status", "", &response);
    const QJsonValue lenses_value = control_json_value(response, "availableLenses");
    std::vector<std::string> labels;
    if (lenses_value.isArray()) {
      const QJsonArray lenses = lenses_value.toArray();
      labels.reserve(std::min(static_cast<size_t>(lenses.size()), size_t{16}));
      for (const QJsonValue &lens : lenses) {
        if (!lens.isString()) continue;
        const std::string label = lens.toString().toUtf8().toStdString();
        if (!label.empty() && label.size() <= 64 &&
            std::find(labels.begin(), labels.end(), label) == labels.end()) {
          labels.push_back(label);
          if (labels.size() == 16) break;
        }
      }
    }
    const std::string current = json_string_value(response, "currentLens").value_or("");
    const auto zoom_value = control_json_value(response, "zoom");
    const auto zoom_min_value = control_json_value(response, "zoomMin");
    const auto zoom_max_value = control_json_value(response, "zoomMax");
    const double zoom = zoom_value.isDouble() ? zoom_value.toDouble() : 1.0;
    const double zoom_min = zoom_min_value.isDouble() ? zoom_min_value.toDouble() : 1.0;
    const double zoom_max = zoom_max_value.isDouble() ? zoom_max_value.toDouble() : 10.0;
    const auto torch_available_value = control_json_value(response, "torchAvailable");
    const auto torch_enabled_value = control_json_value(response, "torchEnabled");
    {
      std::lock_guard<std::mutex> lock(ctx->settings_mutex);
      ctx->camera_status_fetch_pending = false;
      // Discard a late response if the selected reservation changed while the
      // HTTP request was in flight; status is scoped to the active phone.
      if (!ctx->active_phone.has_value() || ctx->active_phone->host != host ||
          ctx->active_phone->control_port != port) return;
      ctx->available_camera_lenses = received ? std::move(labels) : std::vector<std::string>{};
      ctx->current_camera_lens = received ? current : std::string{};
      const auto pro = control_json_value(response, "cameraControls");
      ctx->camera_pro_state = received && pro.isObject()
          ? QJsonDocument(pro.toObject()).toJson(QJsonDocument::Compact).toStdString() : "{}";
      const auto temperature = control_json_value(response, "batteryTemperatureC");
      ctx->battery_temperature = received && temperature.isDouble() ? temperature.toDouble() : NAN;
      const auto battery_pct = json_int_value(response, "batteryPercent");
      ctx->battery_percent =
          received && battery_pct.has_value() && *battery_pct >= 0 && *battery_pct <= 100
              ? *battery_pct
              : -1;
      const auto rtt_value = control_json_value(response, "srtRttMs");
      ctx->srt_rtt_ms =
          received && rtt_value.isDouble() && std::isfinite(rtt_value.toDouble()) &&
                  rtt_value.toDouble() >= 0.0
              ? rtt_value.toDouble()
              : NAN;
      const auto loss_value = control_json_value(response, "srtLossPercent");
      ctx->srt_loss_percent =
          received && loss_value.isDouble() && std::isfinite(loss_value.toDouble()) &&
                  loss_value.toDouble() >= 0.0 && loss_value.toDouble() <= 100.0
              ? loss_value.toDouble()
              : NAN;
      const auto sync_telemetry = control_json_value(response, "syncTelemetry");
      if (received && sync_telemetry.isObject()) {
        const QJsonObject obj = sync_telemetry.toObject();
        const auto read_nonneg = [&](const char *key, double fallback) -> double {
          const QJsonValue v = obj.value(QString::fromLatin1(key));
          if (!v.isDouble()) return fallback;
          const double d = v.toDouble();
          return (std::isfinite(d) && d >= 0.0) ? std::min(d, 2000.0) : fallback;
        };
        ctx->has_sync_telemetry = true;
        ctx->telemetry_srt_latency_ms = read_nonneg("srtLatencyMs", static_cast<double>(ctx->latency_ms));
        ctx->telemetry_srt_rtt_ms = read_nonneg("srtRttMs", 0.0);
        ctx->telemetry_send_buffer_ms = read_nonneg("sendBufferMs", 0.0);
        ctx->telemetry_capture_pipeline_ms = read_nonneg("capturePipelineMs", 0.0);
      } else if (!received) {
        ctx->has_sync_telemetry = false;
        ctx->telemetry_srt_latency_ms = 0.0;
        ctx->telemetry_srt_rtt_ms = 0.0;
        ctx->telemetry_send_buffer_ms = 0.0;
        ctx->telemetry_capture_pipeline_ms = 0.0;
      }
      if (received && torch_available_value.isBool()) {
        ctx->camera_torch_available = torch_available_value.toBool();
      } else if (!received) {
        ctx->camera_pro_state = "{}";
        ctx->camera_torch_available = false;
        ctx->camera_torch_enabled = false;
      }
      if (received && torch_enabled_value.isBool()) {
        ctx->camera_torch_enabled = torch_enabled_value.toBool();
      }
      if (received && std::isfinite(zoom) && std::isfinite(zoom_min) &&
          std::isfinite(zoom_max) && zoom_min > 0.0 && zoom_max >= zoom_min &&
          zoom_max <= 100.0) {
        ctx->camera_zoom_min = zoom_min;
        ctx->camera_zoom_max = zoom_max;
        ctx->camera_zoom = std::clamp(zoom, zoom_min, zoom_max);
      }
      const auto health_value = control_json_value(response, "streamHealth");
      if (received && health_value.isObject()) {
        const QJsonObject health = health_value.toObject();
        if (health.value("adaptiveEnabled").isBool()) {
          ctx->stream_abr_enabled = health.value("adaptiveEnabled").toBool();
        }
        if (health.value("congested").isBool()) {
          ctx->stream_congested = health.value("congested").toBool();
        }
        if (health.value("lossRatio").isDouble()) {
          const double loss = health.value("lossRatio").toDouble();
          if (std::isfinite(loss) && loss >= 0.0) ctx->stream_packet_loss_ratio = loss;
        }
        if (health.value("rttMs").isDouble()) {
          const double rtt = health.value("rttMs").toDouble();
          if (std::isfinite(rtt) && rtt >= 0.0) ctx->stream_rtt_ms = rtt;
        }
        if (health.value("sendBufferMs").isDouble()) {
          const double buf = health.value("sendBufferMs").toDouble();
          if (std::isfinite(buf) && buf >= 0.0) ctx->stream_send_buffer_ms = buf;
        }
        if (health.value("minBitrateBps").isDouble()) {
          const double min_bps = health.value("minBitrateBps").toDouble();
          if (std::isfinite(min_bps) && min_bps >= 250000.0) {
            ctx->stream_min_bitrate_kbps = static_cast<int>(min_bps / 1000.0);
          }
        }
        if (health.value("maxBitrateBps").isDouble()) {
          const double max_bps = health.value("maxBitrateBps").toDouble();
          if (std::isfinite(max_bps) && max_bps >= 250000.0) {
            ctx->stream_max_bitrate_kbps = static_cast<int>(max_bps / 1000.0);
          }
        }
        if (health.value("usbVerified").isBool()) {
          ctx->stream_usb_verified = health.value("usbVerified").toBool();
        }
      }
    }
    if (received) {
      reconcile_wifi_bandwidth_budget();
    } else {
      blog(LOG_WARNING, "[OpenStream] Could not fetch camera lens status from active phone");
    }
  });
  if (!queued) {
    std::lock_guard<std::mutex> lock(ctx->settings_mutex);
    ctx->camera_status_fetch_pending = false;
  }
  return queued;
}

std::string phone_label(const PhoneDevice &phone) {
  std::ostringstream label;
  label << phone.name;
  if (is_usb_phone(phone)) {
    label << " [USB]";
  }
  label << "  "
        << phone.width << "x" << phone.height << "@" << phone.fps;
  if (phone.busy) {
    label << "  Busy";
  } else {
    label << "  Available";
  }
  return label.str();
}

std::string generate_reservation_token() {
  static constexpr char kHex[] = "0123456789abcdef";
  std::random_device rd;
  std::string token;
  token.reserve(32);
  for (int i = 0; i < 4; ++i) {
    const uint32_t value = rd();
    for (int shift = 28; shift >= 0; shift -= 4) {
      token.push_back(kHex[(value >> shift) & 0x0fu]);
    }
  }
  return token;
}

std::string ensure_reservation_token_locked(OpenStreamSource *ctx,
                                            const std::string &phone_id) {
  if (ctx->reservation_token.empty() || ctx->reservation_token_phone_id != phone_id) {
    ctx->reservation_token = generate_reservation_token();
    ctx->reservation_token_phone_id = phone_id;
    ctx->reservation_token_host.clear();
  }
  return ctx->reservation_token;
}

std::string compute_rebind_proof(const std::string &active_token,
                                 const std::string &target_host,
                                 const std::string &next_token) {
  const std::string material = active_token + "|" + target_host + "|" + next_token;
  return QCryptographicHash::hash(QByteArray::fromStdString(material),
                                  QCryptographicHash::Sha256)
      .toHex()
      .toStdString();
}

std::string compute_rebind_ack(const std::string &active_token,
                               const std::string &target_host,
                               const std::string &next_token) {
  const std::string material = active_token + "|ack|" + target_host + "|" + next_token;
  return QCryptographicHash::hash(QByteArray::fromStdString(material),
                                  QCryptographicHash::Sha256)
      .toHex()
      .toStdString();
}

void queue_release_phone(OpenStreamSource *ctx, const PhoneDevice &phone);

bool reserve_phone(OpenStreamSource *ctx, PhoneDevice &phone) {
  std::string candidate_token;
  std::string rebind_proof;
  std::string expected_rebind_ack;
  std::ostringstream body;
  const auto now = std::chrono::steady_clock::now();
  {
    std::lock_guard<std::mutex> lock(ctx->settings_mutex);
    if (!ctx->phone_connected.load() &&
        ctx->reservation_token_expires_at != std::chrono::steady_clock::time_point{} &&
        now >= ctx->reservation_token_expires_at) {
      ctx->reservation_token.clear();
      ctx->reservation_token_phone_id.clear();
      ctx->reservation_token_host.clear();
      ctx->reservation_rebind_pending = false;
      ctx->reservation_token_expires_at = std::chrono::steady_clock::time_point{};
    }
    const bool has_bound_token_for_phone =
        !ctx->reservation_token.empty() &&
        ctx->reservation_token_phone_id == phone.instance_id &&
        !ctx->reservation_token_host.empty();
    if (has_bound_token_for_phone &&
        ctx->reservation_token_host == phone.host &&
        !ctx->reservation_rebind_pending) {
      candidate_token = ctx->reservation_token;
    } else if (has_bound_token_for_phone) {
      // Never send the active reservation token to an unverified new IP; prove
      // ownership with a SHA-256 digest bound to the target IP and require the
      // phone to authenticate its reply with rebindAck before rotating state.
      // Mark rebind pending so if a reply is lost and OBS returns to the prior
      // route, it still proves ownership instead of sending an unauthenticated reserve.
      ctx->reservation_rebind_pending = true;
      candidate_token = generate_reservation_token();
      rebind_proof = compute_rebind_proof(ctx->reservation_token, phone.host, candidate_token);
      expected_rebind_ack = compute_rebind_ack(ctx->reservation_token, phone.host, candidate_token);
    } else {
      candidate_token = generate_reservation_token();
    }
    body << "{\"sourceInstanceId\":\"" << json_escape(ctx->instance_id) << "\","
         << "\"reservationToken\":\"" << json_escape(candidate_token) << "\",";
    if (!rebind_proof.empty()) {
      body << "\"rebindProof\":\"" << json_escape(rebind_proof) << "\",";
    }
    body << "\"slotId\":\"" << json_escape(ctx->slot_id) << "\","
         << "\"slotLabel\":\"" << json_escape(ctx->slot_label) << "\","
         << "\"bitrateMbps\":" << ctx->bitrate_mbps
         << ",\"receiverCapabilities\":" << receiver_capabilities_json() << "}";
  }
  std::string response_body;
  if (!send_control_command(phone.host, phone.control_port, "/reserve", body.str(), &response_body)) {
    return false;
  }
  if (!expected_rebind_ack.empty()) {
    const auto actual_ack = json_string_value(response_body, "rebindAck");
    if (!actual_ack.has_value() || *actual_ack != expected_rebind_ack) {
      return false;
    }
  }
  phone.reservation_token = candidate_token;
  bool require_encryption = false;
  {
    std::lock_guard<std::mutex> lock(ctx->settings_mutex);
    require_encryption = ctx->require_srt_encryption;
  }
  bool missing_encryption = false;
  if (!accept_receiver_session(response_body, phone, require_encryption, &missing_encryption)) {
    if (missing_encryption) {
      blog(LOG_WARNING,
           "[OpenStream] Rejected phone %s: peer does not support required SRT encryption",
           phone.name.c_str());
      set_slot_status(ctx, "Peer does not support SRT encryption");
    }
    queue_release_phone(ctx, phone);
    phone.reservation_token.clear();
    return false;
  }
  {
    std::lock_guard<std::mutex> lock(ctx->settings_mutex);
    ctx->reservation_token = candidate_token;
    ctx->reservation_token_phone_id = phone.instance_id;
    ctx->reservation_token_host = phone.host;
    ctx->reservation_rebind_pending = false;
    ctx->reservation_token_expires_at = std::chrono::steady_clock::now() + kReconnectReservationWindow;
  }
  return true;
}

void queue_release_phone(OpenStreamSource *ctx, const PhoneDevice &phone) {
  if (phone.reservation_token.empty()) return;
  const auto client = ctx->camera_controls;
  const std::string host = phone.host;
  const int port = phone.control_port;
  const std::string source_instance_id = ctx->instance_id;
  const std::string reservation_token = phone.reservation_token;
  const bool queued = client->post_urgent(
      [host, port, source_instance_id, reservation_token] {
        const std::string body =
            "{\"sourceInstanceId\":\"" + json_escape(source_instance_id) +
            "\",\"reservationToken\":\"" + json_escape(reservation_token) + "\"}";
        if (send_control_command(host, port, "/release", body)) {
          return true;
        }
        blog(LOG_WARNING, "[OpenStream] Camera reservation release failed; retrying");
        return false;
      });
  if (!queued) {
    blog(LOG_WARNING,
         "[OpenStream] Camera reservation release could not be queued: control executor stopped");
  }
}

std::string av_error(int error) {
  char buffer[AV_ERROR_MAX_STRING_SIZE] = {};
  av_strerror(error, buffer, sizeof(buffer));
  return buffer;
}

video_colorspace obs_colorspace_for_frame(const AVFrame *frame) {
  switch (frame->colorspace) {
    case AVCOL_SPC_BT709:
      return VIDEO_CS_709;
    case AVCOL_SPC_BT470BG:
    case AVCOL_SPC_SMPTE170M:
    case AVCOL_SPC_FCC:
      return VIDEO_CS_601;
    case AVCOL_SPC_BT2020_NCL:
    case AVCOL_SPC_BT2020_CL:
      if (frame->color_trc == AVCOL_TRC_SMPTE2084) {
        return VIDEO_CS_2100_PQ;
      }
      if (frame->color_trc == AVCOL_TRC_ARIB_STD_B67) {
        return VIDEO_CS_2100_HLG;
      }
      return VIDEO_CS_709;
    default:
      return frame->height >= 720 ? VIDEO_CS_709 : VIDEO_CS_601;
  }
}

video_range_type obs_range_for_frame(const AVFrame *frame, AVPixelFormat format) {
  return frame->color_range == AVCOL_RANGE_JPEG || format == AV_PIX_FMT_YUVJ420P
             ? VIDEO_RANGE_FULL
             : VIDEO_RANGE_PARTIAL;
}

video_trc obs_trc_for_frame(const AVFrame *frame) {
  switch (frame->color_trc) {
    case AVCOL_TRC_SMPTE2084:
      return VIDEO_TRC_PQ;
    case AVCOL_TRC_ARIB_STD_B67:
      return VIDEO_TRC_HLG;
    case AVCOL_TRC_IEC61966_2_1:
      return VIDEO_TRC_SRGB;
    default:
      return VIDEO_TRC_DEFAULT;
  }
}

int ffmpeg_interrupt_callback(void *opaque) {
  auto *ctx = static_cast<OpenStreamSource *>(opaque);
  return ctx->stop_requested.load() ? 1 : 0;
}

const char *openstream_get_name(void *) {
  return kOpenStreamSourceName;
}

void reconcile_wifi_bandwidth_budget() {
  std::vector<std::shared_ptr<OpenStreamSource>> sources;
  {
    std::lock_guard<std::mutex> lock(g_slot_registry_mutex);
    sources.reserve(g_source_contexts.size());
    for (const auto &entry : g_source_contexts) {
      if (entry.second && !entry.second->destroying.load()) {
        sources.push_back(entry.second);
      }
    }
  }

  std::vector<openstream::WifiBudgetCameraInput> inputs;
  inputs.reserve(sources.size());
  std::map<std::string, std::shared_ptr<OpenStreamSource>> by_id;
  for (const auto &ctx : sources) {
    openstream::WifiBudgetCameraInput input;
    {
      std::lock_guard<std::mutex> lock(ctx->settings_mutex);
      input.source_id = ctx->instance_id;
      input.label = ctx->slot_label.empty() ? ctx->device_name : ctx->slot_label;
      if (input.label.empty()) input.label = "OpenStream Camera";
      const bool connected = ctx->phone_connected.load() && ctx->active_phone.has_value();
      input.streaming = connected;
      if (connected) {
        const bool advertised_usb = is_usb_phone(*ctx->active_phone);
        // Trust Android's verified USB evidence when reported; fall back to
        // USB transport advertisement for older Android builds.
        input.usb_verified = ctx->stream_usb_verified.has_value()
                                 ? *ctx->stream_usb_verified
                                 : advertised_usb;
      }
      input.abr_enabled = ctx->stream_abr_enabled;
      const int configured_kbps = ctx->bitrate_mbps * 1000;
      input.requested_kbps = configured_kbps;
      input.max_kbps =
          ctx->stream_max_bitrate_kbps > 0 ? ctx->stream_max_bitrate_kbps : configured_kbps;
      input.min_kbps = ctx->stream_min_bitrate_kbps > 0
                           ? ctx->stream_min_bitrate_kbps
                           : std::max(openstream::WifiBandwidthBudgetCoordinator::kHardFloorKbps,
                                      input.max_kbps / 4);
      input.congested = ctx->stream_congested;
      input.packet_loss_ratio = ctx->stream_packet_loss_ratio;
      input.rtt_ms = ctx->stream_rtt_ms;
      input.send_buffer_ms = ctx->stream_send_buffer_ms;
    }
    by_id[input.source_id] = ctx;
    inputs.push_back(std::move(input));
  }

  const auto updates = g_wifi_budget.recompute(inputs);
  for (const auto &update : updates) {
    const auto found = by_id.find(update.source_id);
    if (found == by_id.end() || !found->second) continue;
    const std::string body = update.cap_bps.has_value()
                                 ? ("{\"capBps\":" + std::to_string(*update.cap_bps) + "}")
                                 : std::string("{\"clear\":true}");
    queue_control_command(found->second.get(), "/bitrate", body);
  }
}

void openstream_stop_worker(OpenStreamSource *ctx) {
  if (!ctx) return;
  // Serialize start/stop (AGENTS.md: no UI network work, no torn worker
  // assign/join). Recursive mutex: start() calls stop() for restarts.
  std::lock_guard<std::recursive_mutex> lock(ctx->start_stop_mutex);
  ctx->stop_requested = true;
  ctx->listener_running = false;
  ctx->phone_connected = false;
  ctx->discovery.stop();
  if (ctx->worker.joinable()) {
    ctx->worker.join();
  }
  std::optional<PhoneDevice> reserved_phone;
  {
    std::lock_guard<std::mutex> lock(ctx->settings_mutex);
    reserved_phone = ctx->active_phone;
  }
  if (reserved_phone.has_value()) {
    queue_release_phone(ctx, *reserved_phone);
  }
  {
    std::lock_guard<std::mutex> settings_lock(ctx->settings_mutex);
    ctx->reservation_token.clear();
    ctx->reservation_token_phone_id.clear();
    ctx->reservation_token_host.clear();
    ctx->reservation_rebind_pending = false;
    ctx->reservation_token_expires_at = std::chrono::steady_clock::time_point{};
  }
  set_active_phone(ctx, std::nullopt);
  MultiCamSyncCoordinator::shared().mark_source_inactive(ctx->instance_id);
  set_slot_status(ctx, "Offline");
  reconcile_wifi_bandwidth_budget();
}

bool open_video_decoder(AVFormatContext *format_ctx,
                        int *video_stream_index,
                        CodecContextPtr *decoder_ctx) {
  const int stream_result = avformat_find_stream_info(format_ctx, nullptr);
  if (stream_result < 0) {
    blog(LOG_WARNING,
         "[OpenStream] Could not read stream info: %s",
         av_error(stream_result).c_str());
    return false;
  }

  const int best_stream = av_find_best_stream(
      format_ctx, AVMEDIA_TYPE_VIDEO, -1, -1, nullptr, 0);
  if (best_stream < 0) {
    blog(LOG_WARNING,
         "[OpenStream] No video stream found in SRT input: %s",
         av_error(best_stream).c_str());
    return false;
  }

  AVStream *stream = format_ctx->streams[best_stream];
  const AVCodec *decoder = avcodec_find_decoder(stream->codecpar->codec_id);
  if (!decoder) {
    blog(LOG_WARNING,
         "[OpenStream] No FFmpeg decoder found for codec id %d",
         stream->codecpar->codec_id);
    return false;
  }

  // Hardware decode probe with explicit software fallback (AGENTS.md rules
  // 9/18: never enable a software codec silently; HW must have an explicit
  // fallback and warning). Full zero-copy AVHWFramesContext wiring is still
  // TODO; today we probe device availability so the fallback is explicit and
  // logged instead of silent. This never re-encodes ISO video (rule 2).
  {
    const char *codec_name = avcodec_get_name(stream->codecpar->codec_id);
    blog(LOG_INFO, "[OpenStream] Probing hardware decode for codec %s",
         codec_name ? codec_name : "unknown");
    bool hw_device_available = false;
#ifdef _WIN32
    for (const char *hw_name : {"d3d11va", "qsv"}) {
      const AVHWDeviceType hw_type = av_hwdevice_find_type_by_name(hw_name);
      if (hw_type == AV_HWDEVICE_TYPE_NONE) continue;
      AVBufferRef *probe = nullptr;
      if (av_hwdevice_ctx_create(&probe, hw_type, nullptr, nullptr, 0) == 0) {
        av_buffer_unref(&probe);
        hw_device_available = true;
        blog(LOG_INFO, "[OpenStream] HW decode device %s available", hw_name);
        break;
      }
    }
#else
    for (const char *hw_name : {"vaapi", "qsv", "videotoolbox", "drm"}) {
      const AVHWDeviceType hw_type = av_hwdevice_find_type_by_name(hw_name);
      if (hw_type == AV_HWDEVICE_TYPE_NONE) continue;
      AVBufferRef *probe = nullptr;
      if (av_hwdevice_ctx_create(&probe, hw_type, nullptr, nullptr, 0) == 0) {
        av_buffer_unref(&probe);
        hw_device_available = true;
        blog(LOG_INFO, "[OpenStream] HW decode device %s available", hw_name);
        break;
      }
    }
#endif
    if (!hw_device_available) {
      blog(LOG_WARNING,
           "[OpenStream] No hardware decode device available; using explicit "
           "software decode fallback (codec=%s)",
           codec_name ? codec_name : "unknown");
    } else {
      // TODO(hw-frames): attach AVHWFramesContext/get_format to decoder_ctx
      // for zero-copy output; until then fall back explicitly with warning.
      blog(LOG_WARNING,
           "[OpenStream] Hardware device present but zero-copy HW frame path "
           "not wired yet; using explicit software decode fallback (codec=%s)",
           codec_name ? codec_name : "unknown");
    }
  }

  CodecContextPtr codec_ctx(avcodec_alloc_context3(decoder));
  if (!codec_ctx) {
    blog(LOG_WARNING, "[OpenStream] Could not allocate decoder context");
    return false;
  }

  int result = avcodec_parameters_to_context(codec_ctx.get(), stream->codecpar);
  if (result < 0) {
    blog(LOG_WARNING,
         "[OpenStream] Could not copy decoder parameters: %s",
         av_error(result).c_str());
    return false;
  }

  codec_ctx->flags |= AV_CODEC_FLAG_LOW_DELAY;
  result = avcodec_open2(codec_ctx.get(), decoder, nullptr);
  if (result < 0) {
    blog(LOG_WARNING,
         "[OpenStream] Could not open decoder: %s",
         av_error(result).c_str());
    return false;
  }

  *video_stream_index = best_stream;
  *decoder_ctx = std::move(codec_ctx);
  return true;
}

bool open_audio_decoder(AVFormatContext *format_ctx,
                        int *audio_stream_index,
                        CodecContextPtr *decoder_ctx) {
  const int best_stream = av_find_best_stream(
      format_ctx, AVMEDIA_TYPE_AUDIO, -1, -1, nullptr, 0);
  if (best_stream < 0) {
    blog(LOG_INFO, "[OpenStream] No audio stream found (video-only mode)");
    *audio_stream_index = -1;
    return false;
  }

  AVStream *stream = format_ctx->streams[best_stream];
  const AVCodec *decoder = avcodec_find_decoder(stream->codecpar->codec_id);
  if (!decoder) {
    blog(LOG_WARNING,
         "[OpenStream] No audio decoder found for codec id %d",
         stream->codecpar->codec_id);
    *audio_stream_index = -1;
    return false;
  }

  CodecContextPtr codec_ctx(avcodec_alloc_context3(decoder));
  if (!codec_ctx) {
    *audio_stream_index = -1;
    return false;
  }

  int result = avcodec_parameters_to_context(codec_ctx.get(), stream->codecpar);
  if (result < 0) {
    *audio_stream_index = -1;
    return false;
  }

  result = avcodec_open2(codec_ctx.get(), decoder, nullptr);
  if (result < 0) {
    blog(LOG_WARNING,
         "[OpenStream] Could not open audio decoder: %s",
         av_error(result).c_str());
    *audio_stream_index = -1;
    return false;
  }

  *audio_stream_index = best_stream;
  *decoder_ctx = std::move(codec_ctx);
  blog(LOG_INFO,
       "[OpenStream] Opened audio decoder: %s, %d Hz, %d channels",
       avcodec_get_name(stream->codecpar->codec_id),
       stream->codecpar->sample_rate,
       stream->codecpar->ch_layout.nb_channels);
  return true;
}

std::optional<int64_t> source_timestamp_ns(const AVFrame *frame,
                                           const AVStream *stream) {
  if (!frame || !stream) return std::nullopt;
  const int64_t timestamp = frame->best_effort_timestamp != AV_NOPTS_VALUE
                                ? frame->best_effort_timestamp
                                : frame->pts;
  if (timestamp == AV_NOPTS_VALUE) return std::nullopt;
  return av_rescale_q(timestamp, stream->time_base, AVRational{1, 1'000'000'000});
}

bool stream_timestamp_is_stale(uint64_t timestamp_ns) {
  const uint64_t now_ns = os_gettime_ns();
  return timestamp_ns < now_ns && now_ns - timestamp_ns > kMaximumMediaBacklogNs;
}

bool output_decoded_frame(OpenStreamSource *ctx,
                          AVCodecContext *decoder_ctx,
                          AVFrame *decoded_frame,
                          uint64_t timestamp_ns,
                          SwsContextPtr *sws_ctx,
                          std::vector<uint8_t> *bgra_buffer) {
  if (decoded_frame->width <= 0 || decoded_frame->height <= 0) {
    return false;
  }

  const int width = decoded_frame->width;
  const int height = decoded_frame->height;
  const AVPixelFormat source_format =
      static_cast<AVPixelFormat>(decoded_frame->format);

  {
    std::lock_guard<std::mutex> lock(ctx->settings_mutex);
    if (ctx->active_phone && !ctx->active_phone->session_codec.empty()) {
      const auto &phone = *ctx->active_phone;
      const bool high_mode = phone.width > 1920 || phone.height > 1080 ||
                             phone.session_dynamic_range != "sdr";
      if (high_mode && (width != phone.width || height != phone.height ||
          decoder_ctx->codec_id != (phone.session_codec == "video/hevc" ? AV_CODEC_ID_HEVC : AV_CODEC_ID_H264) ||
          (phone.session_dynamic_range == "hlg10" && decoded_frame->color_trc != AVCOL_TRC_ARIB_STD_B67))) {
        blog(LOG_WARNING, "[OpenStream] Frame differs from negotiated USB high mode");
        return false;
      }
    }
  }

  const bool can_output_i420 =
      (source_format == AV_PIX_FMT_YUV420P || source_format == AV_PIX_FMT_YUVJ420P) &&
      decoded_frame->data[0] && decoded_frame->data[1] && decoded_frame->data[2] &&
      decoded_frame->linesize[0] > 0 && decoded_frame->linesize[1] > 0 &&
      decoded_frame->linesize[2] > 0;
  const bool can_output_nv12 =
      source_format == AV_PIX_FMT_NV12 && decoded_frame->data[0] && decoded_frame->data[1] &&
      decoded_frame->linesize[0] > 0 && decoded_frame->linesize[1] > 0;
  const bool can_output_i010 = source_format == AV_PIX_FMT_YUV420P10LE &&
      decoded_frame->data[0] && decoded_frame->data[1] && decoded_frame->data[2] &&
      decoded_frame->linesize[0] > 0 && decoded_frame->linesize[1] > 0 &&
      decoded_frame->linesize[2] > 0;
  const bool can_output_p010 = source_format == AV_PIX_FMT_P010LE &&
      decoded_frame->data[0] && decoded_frame->data[1] &&
      decoded_frame->linesize[0] > 0 && decoded_frame->linesize[1] > 0;
  const bool hdr = decoded_frame->color_trc == AVCOL_TRC_ARIB_STD_B67 ||
                   decoded_frame->color_trc == AVCOL_TRC_SMPTE2084;
  // HDR must reach OBS at ten bits with BT.2020 metadata, never via BGRA8.
  if (hdr && ((!can_output_i010 && !can_output_p010) ||
              decoded_frame->color_primaries != AVCOL_PRI_BT2020 ||
              (decoded_frame->colorspace != AVCOL_SPC_BT2020_NCL &&
               decoded_frame->colorspace != AVCOL_SPC_BT2020_CL))) return false;
  if (can_output_i420 || can_output_nv12 || can_output_i010 || can_output_p010) {
    struct obs_source_frame2 yuv_frame = {};
    yuv_frame.format = can_output_i010 ? VIDEO_FORMAT_I010 :
                       can_output_p010 ? VIDEO_FORMAT_P010 :
                       can_output_i420 ? VIDEO_FORMAT_I420 : VIDEO_FORMAT_NV12;
    yuv_frame.width = static_cast<uint32_t>(width);
    yuv_frame.height = static_cast<uint32_t>(height);
    yuv_frame.timestamp = timestamp_ns;
    yuv_frame.range = obs_range_for_frame(decoded_frame, source_format);
    yuv_frame.trc = static_cast<uint8_t>(obs_trc_for_frame(decoded_frame));
    yuv_frame.flip = false;
    yuv_frame.data[0] = decoded_frame->data[0];
    yuv_frame.data[1] = decoded_frame->data[1];
    yuv_frame.linesize[0] = static_cast<uint32_t>(decoded_frame->linesize[0]);
    yuv_frame.linesize[1] = static_cast<uint32_t>(decoded_frame->linesize[1]);
    if (can_output_i420 || can_output_i010) {
      yuv_frame.data[2] = decoded_frame->data[2];
      yuv_frame.linesize[2] = static_cast<uint32_t>(decoded_frame->linesize[2]);
    }

    const video_colorspace colorspace = obs_colorspace_for_frame(decoded_frame);
    if (!video_format_get_parameters_for_format(colorspace,
                                                yuv_frame.range,
                                                yuv_frame.format,
                                                yuv_frame.color_matrix,
                                                yuv_frame.color_range_min,
                                                yuv_frame.color_range_max)) {
      blog(LOG_WARNING, "[OpenStream] Could not calculate OBS YUV color parameters");
      return false;
    }

    obs_source_output_video2(ctx->source, &yuv_frame);
    const uint64_t frames_output = ++ctx->frames_output;
    if (frames_output == 1 || frames_output % 300 == 0) {
      const char *format_name = av_get_pix_fmt_name(source_format);
      blog(LOG_INFO,
           "[OpenStream] Output %" PRIu64 " decoded YUV frame(s) to OBS (%dx%d, source format=%s)",
           frames_output,
           width,
           height,
           format_name ? format_name : "unknown");
    }
    return true;
  }

  // sws_getCachedContext frees an incompatible old context, including on failure.
  // Transfer ownership before calling it so the smart pointer cannot free it again.
  SwsContext *current_sws = sws_ctx->release();
  SwsContext *scaled = sws_getCachedContext(
      current_sws,
      width,
      height,
      source_format,
      width,
      height,
      AV_PIX_FMT_BGRA,
      SWS_FAST_BILINEAR,
      nullptr,
      nullptr,
      nullptr);
  sws_ctx->reset(scaled);
  if (!scaled) {
    blog(LOG_WARNING, "[OpenStream] Could not create BGRA converter");
    return false;
  }

  const int linesize = width * 4;
  const size_t buffer_size = static_cast<size_t>(linesize) * height;
  if (bgra_buffer->size() != buffer_size) {
    bgra_buffer->assign(buffer_size, 0);
  }

  uint8_t *dst_data[4] = {bgra_buffer->data(), nullptr, nullptr, nullptr};
  int dst_linesize[4] = {linesize, 0, 0, 0};
  const int scaled_rows = sws_scale(scaled,
                                   decoded_frame->data,
                                   decoded_frame->linesize,
                                   0,
                                   height,
                                   dst_data,
                                   dst_linesize);
  if (scaled_rows != height) {
    blog(LOG_WARNING, "[OpenStream] Incomplete frame conversion");
    return false;
  }

  struct obs_source_frame obs_frame = {};
  obs_frame.format = VIDEO_FORMAT_BGRA;
  obs_frame.width = static_cast<uint32_t>(width);
  obs_frame.height = static_cast<uint32_t>(height);
  obs_frame.timestamp = timestamp_ns;
  obs_frame.data[0] = bgra_buffer->data();
  obs_frame.linesize[0] = static_cast<uint32_t>(linesize);
  obs_frame.flip = false;
  obs_frame.full_range = false;

  if (decoder_ctx->color_range == AVCOL_RANGE_JPEG) {
    obs_frame.full_range = true;
  }

  obs_source_output_video(ctx->source, &obs_frame);
  const uint64_t frames_output = ++ctx->frames_output;
  if (frames_output == 1 || frames_output % 300 == 0) {
    const char *format_name = av_get_pix_fmt_name(source_format);
    blog(LOG_INFO,
         "[OpenStream] Output %" PRIu64 " decoded BGRA frame(s) to OBS (%dx%d, source format=%s)",
         frames_output,
         width,
         height,
         format_name ? format_name : "unknown");
  }
  return true;
}

audio_format obs_audio_format_for_sample_format(AVSampleFormat sample_format) {
  switch (sample_format) {
    case AV_SAMPLE_FMT_U8:
      return AUDIO_FORMAT_U8BIT;
    case AV_SAMPLE_FMT_S16:
      return AUDIO_FORMAT_16BIT;
    case AV_SAMPLE_FMT_S32:
      return AUDIO_FORMAT_32BIT;
    case AV_SAMPLE_FMT_FLT:
      return AUDIO_FORMAT_FLOAT;
    case AV_SAMPLE_FMT_U8P:
      return AUDIO_FORMAT_U8BIT_PLANAR;
    case AV_SAMPLE_FMT_S16P:
      return AUDIO_FORMAT_16BIT_PLANAR;
    case AV_SAMPLE_FMT_S32P:
      return AUDIO_FORMAT_32BIT_PLANAR;
    case AV_SAMPLE_FMT_FLTP:
      return AUDIO_FORMAT_FLOAT_PLANAR;
    default:
      return AUDIO_FORMAT_UNKNOWN;
  }
}

speaker_layout obs_speaker_layout_for_channels(int channels) {
  switch (channels) {
    case 1:
      return SPEAKERS_MONO;
    case 2:
      return SPEAKERS_STEREO;
    default:
      return SPEAKERS_UNKNOWN;
  }
}

uint64_t decode_packets(OpenStreamSource *ctx,
                        AVFormatContext *format_ctx,
                        int video_stream_index,
                        AVCodecContext *video_decoder_ctx,
                        int audio_stream_index,
                        AVCodecContext *audio_decoder_ctx) {
  PacketPtr packet(av_packet_alloc());
  FramePtr frame(av_frame_alloc());
  FramePtr audio_frame(av_frame_alloc());
  if (!packet || !frame || !audio_frame) {
    blog(LOG_WARNING, "[OpenStream] Could not allocate decode packet/frame");
    return 0;
  }

  SwsContextPtr sws_ctx(nullptr);
  std::vector<uint8_t> bgra_buffer;
  AVStream *video_stream = format_ctx->streams[video_stream_index];
  AVStream *audio_stream = audio_stream_index >= 0
                               ? format_ctx->streams[audio_stream_index]
                               : nullptr;
  // One clock preserves the shared MPEG-TS A/V epoch. Gap observations are
  // tracked per stream inside MediaClock so interleaved audio/video frames do
  // not look like timestamp rewinds.
  MediaClock media_clock;
  uint64_t video_frames_output = 0;
  uint64_t audio_frames_output = 0;
  uint64_t consecutive_stale_video = 0;
  constexpr uint64_t kStaleVideoReanchorThreshold = 10;
  uint64_t bitrate_window_bytes = 0;
  auto bitrate_window_start = std::chrono::steady_clock::now();
  constexpr uint64_t kSyncPublishIntervalNs = 250'000'000ULL;
  uint64_t last_sync_publish_ns = 0;
  double smoothed_decode_ms = 0.0;
  bool has_decode_sample = false;

  struct SyncActiveGuard {
    std::string source_id;
    ~SyncActiveGuard() {
      if (!source_id.empty()) {
        MultiCamSyncCoordinator::shared().mark_source_inactive(source_id);
      }
    }
  } sync_active_guard{ctx->instance_id};

  const auto refresh_sync_alignment = [&](uint64_t obs_now_ns,
                                          double decode_sample_ms,
                                          bool force_publish) {
    if (decode_sample_ms >= 0.0 && std::isfinite(decode_sample_ms)) {
      const double clamped_decode = std::min(decode_sample_ms, 500.0);
      smoothed_decode_ms = has_decode_sample
                               ? (smoothed_decode_ms * 0.75 + clamped_decode * 0.25)
                               : clamped_decode;
      has_decode_sample = true;
    }
    if (!force_publish && last_sync_publish_ns != 0 &&
        obs_now_ns >= last_sync_publish_ns &&
        obs_now_ns - last_sync_publish_ns < kSyncPublishIntervalNs) {
      return;
    }
    last_sync_publish_ns = obs_now_ns;

    MultiCamSyncCoordinator::SourceLatencyInput input;
    {
      std::lock_guard<std::mutex> lock(ctx->settings_mutex);
      input.label = ctx->slot_label;
      input.active = true;
      const bool usb = ctx->active_phone.has_value() && is_usb_phone(*ctx->active_phone);
      input.transport = ctx->active_phone.has_value() ? (usb ? "usb" : "wifi") : "manual";
      const int fps = (ctx->active_phone.has_value() && ctx->active_phone->fps > 0)
                          ? ctx->active_phone->fps
                          : 30;
      const double default_srt_ms =
          static_cast<double>(ctx->active_phone.has_value() ? ctx->active_phone->latency_ms
                                                            : ctx->latency_ms);
      if (ctx->has_sync_telemetry) {
        input.srt_latency_ms =
            ctx->telemetry_srt_latency_ms > 0.0 ? ctx->telemetry_srt_latency_ms : default_srt_ms;
        input.srt_rtt_ms = ctx->telemetry_srt_rtt_ms;
        input.pipeline_latency_ms =
            ctx->telemetry_capture_pipeline_ms + ctx->telemetry_send_buffer_ms;
      } else {
        input.srt_latency_ms = default_srt_ms;
        input.srt_rtt_ms = usb ? 2.0 : 12.0;
        input.pipeline_latency_ms = 1000.0 / static_cast<double>(fps);
      }
      input.decode_offset_ms = smoothed_decode_ms;
    }
    MultiCamSyncCoordinator::shared().update_source(ctx->instance_id, input);
    const auto snapshot = MultiCamSyncCoordinator::shared().snapshot_for(ctx->instance_id);
    media_clock.set_target_sync_offset_ns(snapshot.applied_offset_ns());
  };

  // Seed initial sync offset before the first decoded frame so the first
  // mapped timestamp starts aligned with any already-active cameras.
  refresh_sync_alignment(os_gettime_ns(), 0.0, true);

  const auto drain_video = [&]() -> int {
    while (!ctx->stop_requested.load()) {
      const uint64_t decode_start_ns = os_gettime_ns();
      const int result = avcodec_receive_frame(video_decoder_ctx, frame.get());
      if (result == AVERROR(EAGAIN) || result == AVERROR_EOF) {
        return 0;
      }
      if (result < 0) {
        blog(LOG_WARNING,
             "[OpenStream] Could not decode frame: %s",
             av_error(result).c_str());
        return result;
      }
      const uint64_t obs_now_ns = os_gettime_ns();
      const double decode_ms =
          obs_now_ns >= decode_start_ns
              ? static_cast<double>(obs_now_ns - decode_start_ns) / 1'000'000.0
              : 0.0;
      refresh_sync_alignment(obs_now_ns, decode_ms, video_frames_output == 0);

      uint64_t out_timestamp_ns =
          MediaClock::apply_offset(obs_now_ns, media_clock.current_sync_offset_ns())
              .value_or(obs_now_ns);
      const auto src_ts = source_timestamp_ns(frame.get(), video_stream);
      if (src_ts.has_value()) {
        bool discontinuity = false;
        const auto mapped = media_clock.map(
            *src_ts, obs_now_ns, &discontinuity, MediaClock::Stream::Video);
        if (discontinuity) {
          blog(LOG_WARNING,
               "[OpenStream] Video clock discontinuity detected on %s (gaps=%" PRIu64 ")",
               ctx->slot_label.c_str(),
               media_clock.gap_count());
        }
        if (mapped.has_value()) {
          if (media_clock.is_mapped_stale(*mapped, obs_now_ns, kMaximumMediaBacklogNs)) {
            ++ctx->stale_video_frames;
            ++consecutive_stale_video;
            if (consecutive_stale_video >= kStaleVideoReanchorThreshold) {
              out_timestamp_ns =
                  media_clock.reanchor(*src_ts, obs_now_ns, MediaClock::Stream::Video);
              consecutive_stale_video = 0;
              blog(LOG_WARNING,
                   "[OpenStream] Re-anchored video clock on %s after %" PRIu64
                   " stale frames",
                   ctx->slot_label.c_str(),
                   kStaleVideoReanchorThreshold);
            } else {
              av_frame_unref(frame.get());
              continue;
            }
          } else {
            consecutive_stale_video = 0;
            out_timestamp_ns = *mapped;
          }
        }
      }

      if (output_decoded_frame(ctx,
                               video_decoder_ctx,
                               frame.get(),
                               out_timestamp_ns,
                               &sws_ctx,
                               &bgra_buffer)) {
        ++video_frames_output;
        if (video_frames_output == 1) {
          set_slot_status(ctx, "Live");
        }
      }
      av_frame_unref(frame.get());
    }
    return AVERROR_EXIT;
  };

  const auto drain_audio = [&]() -> int {
    while (!ctx->stop_requested.load()) {
      const int result = avcodec_receive_frame(audio_decoder_ctx, audio_frame.get());
      if (result == AVERROR(EAGAIN) || result == AVERROR_EOF) {
        return 0;
      }
      if (result < 0) {
        return result;
      }

      const AVSampleFormat sample_format =
          static_cast<AVSampleFormat>(audio_frame->format);
      const audio_format obs_format = obs_audio_format_for_sample_format(sample_format);
      const int sample_rate =
          audio_frame->sample_rate > 0 ? audio_frame->sample_rate : audio_decoder_ctx->sample_rate;
      const int channels =
          audio_frame->ch_layout.nb_channels > 0
              ? audio_frame->ch_layout.nb_channels
              : audio_decoder_ctx->ch_layout.nb_channels;
      const speaker_layout speakers = obs_speaker_layout_for_channels(channels);
      if (obs_format == AUDIO_FORMAT_UNKNOWN || speakers == SPEAKERS_UNKNOWN ||
          sample_rate <= 0 || audio_frame->nb_samples <= 0) {
        av_frame_unref(audio_frame.get());
        return AVERROR(EINVAL);
      }

      const uint64_t obs_now_ns = os_gettime_ns();
      uint64_t audio_timestamp_ns =
          MediaClock::apply_offset(obs_now_ns, media_clock.current_sync_offset_ns())
              .value_or(obs_now_ns);
      const auto src_ts = source_timestamp_ns(audio_frame.get(), audio_stream);
      if (src_ts.has_value()) {
        bool discontinuity = false;
        const auto mapped = media_clock.map(
            *src_ts, obs_now_ns, &discontinuity, MediaClock::Stream::Audio);
        if (discontinuity) {
          blog(LOG_WARNING,
               "[OpenStream] Audio clock discontinuity detected on %s (gaps=%" PRIu64 ")",
               ctx->slot_label.c_str(),
               media_clock.gap_count());
        }
        if (mapped.has_value()) {
          if (media_clock.is_mapped_stale(*mapped, obs_now_ns, kMaximumMediaBacklogNs)) {
            ++ctx->stale_audio_frames;
            av_frame_unref(audio_frame.get());
            continue;
          }
          audio_timestamp_ns = *mapped;
        }
      }

      struct obs_source_audio obs_audio = {};
      obs_audio.samples_per_sec = sample_rate;
      obs_audio.frames = static_cast<uint32_t>(audio_frame->nb_samples);
      obs_audio.timestamp = audio_timestamp_ns;
      obs_audio.format = obs_format;
      obs_audio.speakers = speakers;
      for (int i = 0; i < MAX_AV_PLANES && audio_frame->data[i]; i++) {
        obs_audio.data[i] = audio_frame->data[i];
      }

      obs_source_output_audio(ctx->source, &obs_audio);
      ++audio_frames_output;
      if (audio_frames_output == 1 || audio_frames_output % 1000 == 0) {
        blog(LOG_INFO,
             "[OpenStream] Output %" PRIu64 " decoded audio frame(s) (%d Hz, %d ch)",
             audio_frames_output,
             sample_rate,
             channels);
      }
      av_frame_unref(audio_frame.get());
    }
    return AVERROR_EXIT;
  };

  while (!ctx->stop_requested.load()) {
    const int read_result = av_read_frame(format_ctx, packet.get());
    if (read_result == AVERROR_EXIT && ctx->stop_requested.load()) {
      break;
    }
    if (read_result == AVERROR(EAGAIN)) {
      std::this_thread::sleep_for(std::chrono::milliseconds(2));
      continue;
    }
    if (read_result < 0) {
      blog(LOG_INFO,
           "[OpenStream] SRT input ended or disconnected: %s",
           av_error(read_result).c_str());
      break;
    }

    if (packet->size > 0) {
      bitrate_window_bytes += static_cast<uint64_t>(packet->size);
      const auto now = std::chrono::steady_clock::now();
      const auto elapsed_ms =
          std::chrono::duration_cast<std::chrono::milliseconds>(now - bitrate_window_start).count();
      if (elapsed_ms >= 1000) {
        const double mbps =
            (static_cast<double>(bitrate_window_bytes) * 8.0) /
            (static_cast<double>(elapsed_ms) * 1000.0);
        {
          std::lock_guard<std::mutex> lock(ctx->settings_mutex);
          ctx->live_bitrate_mbps = mbps;
        }
        bitrate_window_bytes = 0;
        bitrate_window_start = now;
      }
    }

    if (packet->stream_index == video_stream_index) {
      int result = avcodec_send_packet(video_decoder_ctx, packet.get());
      if (result == AVERROR(EAGAIN)) {
        const int drain_result = drain_video();
        if (drain_result >= 0) {
          result = avcodec_send_packet(video_decoder_ctx, packet.get());
        } else {
          result = drain_result;
        }
      }
      av_packet_unref(packet.get());
      if (result < 0) {
        blog(LOG_WARNING,
             "[OpenStream] Could not send packet to decoder: %s",
             av_error(result).c_str());
        continue;
      }
      drain_video();
    } else if (audio_decoder_ctx && packet->stream_index == audio_stream_index) {
      int result = avcodec_send_packet(audio_decoder_ctx, packet.get());
      if (result == AVERROR(EAGAIN)) {
        const int drain_result = drain_audio();
        if (drain_result >= 0) {
          result = avcodec_send_packet(audio_decoder_ctx, packet.get());
        } else {
          result = drain_result;
        }
      }
      av_packet_unref(packet.get());
      if (result < 0) {
        continue;
      }
      drain_audio();
    } else {
      av_packet_unref(packet.get());
    }
  }
  {
    std::lock_guard<std::mutex> lock(ctx->settings_mutex);
    ctx->live_bitrate_mbps = NAN;
  }
  return video_frames_output;
}

void openstream_worker(OpenStreamSource *ctx, std::string base_srt_url, std::string selected_phone_id) {
  avformat_network_init();

  const bool auto_phone_selection =
      selected_phone_id.empty() || selected_phone_id == PhoneDiscoveryReceiver::kAutoPhoneId;
  std::string reconnect_phone_id;
  std::string expired_reconnect_phone_id;
  std::string fallback_for_phone_id;
  auto reconnect_deadline = std::chrono::steady_clock::time_point{};
  bool reconnect_hold_exhausted = false;
  const auto hold_phone_for_reconnect = [&](const std::optional<PhoneDevice> &phone) {
    if (!auto_phone_selection || !phone.has_value() || reconnect_hold_exhausted) {
      return;
    }
    if (!reconnect_phone_id.empty()) {
      return;
    }
    reconnect_phone_id = phone->instance_id;
    reconnect_deadline = std::chrono::steady_clock::now() + kReconnectReservationWindow;
  };
  const auto reset_reconnect_episode = [&]() {
    reconnect_phone_id.clear();
    expired_reconnect_phone_id.clear();
    fallback_for_phone_id.clear();
    reconnect_deadline = std::chrono::steady_clock::time_point{};
    reconnect_hold_exhausted = false;
  };

  while (!ctx->stop_requested.load()) {
    std::string srt_url = base_srt_url;
    std::optional<PhoneDevice> reserved_phone;
    if (srt_url == "shin:auto") {
      std::optional<PhoneDevice> phone;
      bool reservation_acquired = false;
      set_slot_status(ctx, "Waiting");
      while (!ctx->stop_requested.load()) {
        std::string effective_phone_id = selected_phone_id;
        if (auto_phone_selection && !reconnect_phone_id.empty()) {
          if (std::chrono::steady_clock::now() < reconnect_deadline) {
            effective_phone_id = reconnect_phone_id;
          } else {
            blog(LOG_INFO,
                 "[OpenStream] Reconnect hold expired; allowing %s to choose another phone",
                 ctx->slot_label.c_str());
            expired_reconnect_phone_id = reconnect_phone_id;
            reconnect_phone_id.clear();
            reconnect_hold_exhausted = true;
          }
        }
        const std::string deprioritized_phone_id =
            auto_phone_selection && reconnect_hold_exhausted
                ? expired_reconnect_phone_id
                : std::string{};
        phone = ctx->phone_discovery.select(
            effective_phone_id, ctx->instance_id, deprioritized_phone_id);
        const auto attempt_now = std::chrono::steady_clock::now();
        if (phone.has_value() && fallback_for_phone_id == phone->instance_id) {
          apply_fallback_route(*phone, attempt_now);
          fallback_for_phone_id.clear();
        }
        if (phone.has_value() && reserve_phone(ctx, *phone)) {
          reservation_acquired = true;
          break;
        }
        if (phone.has_value() && is_usb_phone(*phone)) {
          fallback_for_phone_id = phone->instance_id;
        }
        if (auto_phone_selection && !reconnect_phone_id.empty()) {
          blog(LOG_INFO, "[OpenStream] Waiting for previously connected Android phone");
        } else if (auto_phone_selection) {
          blog(LOG_INFO, "[OpenStream] Waiting for available Android phone");
        } else {
          blog(LOG_INFO, "[OpenStream] Waiting for selected Android phone");
        }
        std::this_thread::sleep_for(std::chrono::milliseconds(1000));
      }
      if (!reservation_acquired || !phone.has_value()) {
        break;
      }
      if (ctx->stop_requested.load()) {
        queue_release_phone(ctx, *phone);
        break;
      }
      reserved_phone = phone;
      set_active_phone(ctx, phone);
      srt_url = "srt://" + phone->host + ":" + std::to_string(phone->port) +
                "?mode=caller&latency=" + std::to_string(phone->latency_ms);
      // Distinguish control-OK vs media-blocked: reserve can succeed on TCP
      // 9101 while SRT 9100 is firewalled/isolated. Surface the media target
      // so "Reserved" is diagnosable instead of stuck.
      set_slot_status(ctx, "Reserved — waiting for SRT media to " + phone->host + ":" +
                               std::to_string(phone->port));
      const std::string redacted_connect_url = openstream::redact_srt_url(srt_url);
      blog(LOG_INFO,
           "[OpenStream] Connecting source to phone %s at %s%s (control OK; waiting for media)",
           phone->name.c_str(),
           redacted_connect_url.c_str(),
           phone->session_srt_encrypted ? " [SRT encrypted]" : "");
    } else {
      set_active_phone(ctx, std::nullopt);
      set_slot_status(ctx, "Waiting for manual phone connection");
    }

    // FFmpeg ownership contract: avformat_open_input() takes ownership of
    // *ps. On failure it may already have freed *ps and set it to nullptr, so
    // the caller must NOT call avformat_free_context() on the same pointer
    // (double-free). Use the null-safe avformat_close_input(&ptr) guard which
    // no-ops on nullptr and nulls out on success. raw_format_ctx starts as
    // nullptr so every exit path is defined even if alloc fails.
    AVFormatContext *raw_format_ctx = nullptr;
    raw_format_ctx = avformat_alloc_context();
    if (!raw_format_ctx) {
      blog(LOG_WARNING, "[OpenStream] Could not allocate FFmpeg format context");
      break;
    }
    raw_format_ctx->interrupt_callback.callback = ffmpeg_interrupt_callback;
    raw_format_ctx->interrupt_callback.opaque = ctx;

    std::string active_passphrase;
    int active_pbkeylen = 32;
    if (reserved_phone.has_value() && reserved_phone->session_srt_encrypted &&
        openstream::is_valid_srt_passphrase(reserved_phone->session_srt_passphrase)) {
      active_passphrase = reserved_phone->session_srt_passphrase;
      active_pbkeylen = reserved_phone->session_srt_pbkeylen;
    } else if (!reserved_phone.has_value()) {
      std::lock_guard<std::mutex> lock(ctx->settings_mutex);
      if (openstream::is_valid_srt_passphrase(ctx->srt_passphrase)) {
        active_passphrase = ctx->srt_passphrase;
        active_pbkeylen = openstream::is_valid_srt_pbkeylen(ctx->srt_pbkeylen) ? ctx->srt_pbkeylen : 32;
      }
    }

    AVDictionary *options = nullptr;
    av_dict_set(&options, "fflags", "nobuffer", 0);
    av_dict_set(&options, "flags", "low_delay", 0);
    av_dict_set(&options, "probesize", "262144", 0);
    av_dict_set(&options, "analyzeduration", "250000", 0);
    av_dict_set_int(&options, "timeout", kSrtIoTimeoutUs, 0);
    av_dict_set_int(&options, "connect_timeout", kSrtConnectTimeoutMs, 0);
    if (!active_passphrase.empty()) {
      av_dict_set(&options, "passphrase", active_passphrase.c_str(), 0);
      av_dict_set_int(&options, "pbkeylen", active_pbkeylen, 0);
    }

    const bool was_encrypted = !active_passphrase.empty();
    const std::string redacted_url = openstream::redact_srt_url(srt_url);
    blog(LOG_INFO,
         "[OpenStream] Opening Android stream at %s%s",
         redacted_url.c_str(),
         was_encrypted ? " (SRT encrypted)" : "");
    const AVInputFormat *mpegts_input = av_find_input_format("mpegts");
    int result =
        avformat_open_input(&raw_format_ctx, srt_url.c_str(), mpegts_input, &options);
    av_dict_free(&options);
    openstream::secure_wipe_string(active_passphrase);
    if (result < 0) {
      if (!ctx->stop_requested.load()) {
        blog(LOG_WARNING,
             was_encrypted
                 ? "[OpenStream] Could not open encrypted SRT input (check passphrase/key length if manual): %s"
                 : "[OpenStream] Could not open SRT input: %s",
             av_error(result).c_str());
        avformat_close_input(&raw_format_ctx);
        if (reserved_phone.has_value()) {
          if (is_usb_phone(*reserved_phone)) {
            fallback_for_phone_id = reserved_phone->instance_id;
          }
          hold_phone_for_reconnect(reserved_phone);
          set_slot_status(ctx, "Reconnecting");
          set_active_phone(ctx, reserved_phone);
        } else {
          set_active_phone(ctx, std::nullopt);
        }
        std::this_thread::sleep_for(std::chrono::milliseconds(500));
        continue;
      }
      avformat_close_input(&raw_format_ctx);
      break;
    }

    FormatContextPtr format_ctx(raw_format_ctx);
    raw_format_ctx = nullptr;
    ctx->phone_connected = true;
    set_slot_status(ctx, "Receiving video");
    reconcile_wifi_bandwidth_budget();
    ctx->stale_video_frames = 0;
    ctx->stale_audio_frames = 0;

    int video_stream_index = -1;
    CodecContextPtr video_decoder_ctx;
    if (!open_video_decoder(format_ctx.get(), &video_stream_index, &video_decoder_ctx)) {
      ctx->phone_connected = false;
      reconcile_wifi_bandwidth_budget();
      {
        std::lock_guard<std::mutex> lock(ctx->settings_mutex);
        ctx->reservation_token_expires_at =
            std::chrono::steady_clock::now() + kReconnectReservationWindow;
      }
      if (reserved_phone.has_value()) {
        hold_phone_for_reconnect(reserved_phone);
        set_slot_status(ctx, "Reconnecting");
        set_active_phone(ctx, reserved_phone);
      } else {
        set_active_phone(ctx, std::nullopt);
      }
      if (!ctx->stop_requested.load()) {
        std::this_thread::sleep_for(std::chrono::milliseconds(500));
        continue;
      }
      break;
    }

    int audio_stream_index = -1;
    CodecContextPtr audio_decoder_ctx;
    open_audio_decoder(format_ctx.get(), &audio_stream_index, &audio_decoder_ctx);

    const AVCodecParameters *codecpar =
        format_ctx->streams[video_stream_index]->codecpar;
    blog(LOG_INFO,
         "[OpenStream] Receiving %dx%d video stream codec=%s%s",
         codecpar->width,
         codecpar->height,
         avcodec_get_name(codecpar->codec_id),
         audio_stream_index >= 0 ? " + audio" : "");

    const uint64_t reconnect_attempt_video_frames =
        decode_packets(ctx, format_ctx.get(), video_stream_index, video_decoder_ctx.get(),
                       audio_stream_index, audio_decoder_ctx.get());
    ctx->phone_connected = false;
    reconcile_wifi_bandwidth_budget();
    {
      std::lock_guard<std::mutex> lock(ctx->settings_mutex);
      ctx->reservation_token_expires_at =
          std::chrono::steady_clock::now() + kReconnectReservationWindow;
    }
    if (reconnect_attempt_video_frames >= kReconnectRecoveryVideoFrames) {
      reset_reconnect_episode();
    }
    if (!ctx->stop_requested.load()) {
      hold_phone_for_reconnect(reserved_phone);
      set_slot_status(ctx, "Reconnecting");
      blog(LOG_INFO, "[OpenStream] Holding %s for reconnect",
           ctx->slot_label.c_str());
      std::this_thread::sleep_for(std::chrono::milliseconds(500));
      continue;
    }
    if (reserved_phone.has_value()) {
      queue_release_phone(ctx, *reserved_phone);
    }
    set_active_phone(ctx, std::nullopt);
  }
  ctx->listener_running = false;
  ctx->phone_connected = false;
  set_slot_status(ctx, "Offline");
  // Release-before-clear: the phone must see /release while we still hold its
  // token. queue_release_phone is bounded/non-blocking (urgent capacity 4,
  // drop-newest), so worker exit never stalls on an unreachable phone.
  // Destroy order guarantees the executor is still running here:
  // openstream_destroy joins this worker via openstream_stop_worker before
  // camera_controls->stop(), so the release is queued, not lost.
  std::optional<PhoneDevice> final_phone_to_release;
  {
    std::lock_guard<std::mutex> lock(ctx->settings_mutex);
    final_phone_to_release = ctx->active_phone;
  }
  if (final_phone_to_release.has_value()) {
    queue_release_phone(ctx, *final_phone_to_release);
  }
  set_active_phone(ctx, std::nullopt);
  blog(LOG_INFO, "[OpenStream] Listener worker exited");
}

void openstream_start_worker(OpenStreamSource *ctx) {
  if (!ctx || ctx->destroying.load()) return;
  // Serialize against concurrent stop()/start() from dock, properties, and
  // update paths. Holds start_stop_mutex across the active_* snapshot and the
  // worker assign/join so two starters cannot double-launch or tear down a
  // freshly launched thread. Recursive: calls openstream_stop_worker() below.
  std::lock_guard<std::recursive_mutex> guard(ctx->start_stop_mutex);
  if (ctx->destroying.load()) return;
  std::string srt_url;
  int listener_port = kDefaultListenerPort;
  int latency_ms = 120;
  int bitrate_mbps = kDefaultBitrateMbps;
  std::string srt_passphrase;
  int srt_pbkeylen = 32;
  bool require_srt_encryption = false;
  std::string source_name;
  std::string instance_id;
  std::string slot_id;
  std::string slot_label;
  std::string pairing_url;
  std::string selected_phone_id;
  {
    std::lock_guard<std::mutex> lock(ctx->settings_mutex);
    srt_url = ctx->srt_url;
    listener_port = ctx->listener_port;
    latency_ms = ctx->latency_ms;
    bitrate_mbps = ctx->bitrate_mbps;
    srt_passphrase = ctx->srt_passphrase;
    srt_pbkeylen = ctx->srt_pbkeylen;
    require_srt_encryption = ctx->require_srt_encryption;
    source_name = ctx->device_name.empty() ? kOpenStreamSourceName : ctx->device_name;
    instance_id = ctx->instance_id;
    slot_id = ctx->slot_id;
    slot_label = ctx->slot_label;
    pairing_url = ctx->pairing_url;
    selected_phone_id = ctx->selected_phone_id.empty()
                            ? PhoneDiscoveryReceiver::kAutoPhoneId
                            : ctx->selected_phone_id;
  }

  // active_* snapshot is guarded by start_stop_mutex (held above).
  const bool same_active_config =
      ctx->active_srt_url == srt_url &&
      ctx->active_listener_port == listener_port &&
      ctx->active_latency_ms == latency_ms &&
      ctx->active_bitrate_mbps == bitrate_mbps &&
      ctx->active_srt_passphrase == srt_passphrase &&
      ctx->active_srt_pbkeylen == srt_pbkeylen &&
      ctx->active_require_srt_encryption == require_srt_encryption &&
      ctx->active_device_name == source_name &&
      ctx->active_slot_id == slot_id &&
      ctx->active_slot_label == slot_label &&
      ctx->active_selected_phone_id == selected_phone_id;
  if (same_active_config && ctx->listener_running.load() && ctx->worker.joinable() &&
      !ctx->stop_requested.load()) {
    return;
  }

  openstream_stop_worker(ctx);

  ctx->active_srt_url = srt_url;
  ctx->active_listener_port = listener_port;
  ctx->active_latency_ms = latency_ms;
  ctx->active_bitrate_mbps = bitrate_mbps;
  ctx->active_srt_passphrase = srt_passphrase;
  ctx->active_srt_pbkeylen = srt_pbkeylen;
  ctx->active_require_srt_encryption = require_srt_encryption;
  ctx->active_device_name = source_name;
  ctx->active_slot_id = slot_id;
  ctx->active_slot_label = slot_label;
  ctx->active_selected_phone_id = selected_phone_id;
  ctx->active_phone.reset();
  ctx->stop_requested = false;
  ctx->listener_running = true;
  ctx->phone_connected = false;
  if (srt_url == "shin:auto") {
    ctx->discovery.start(listener_port,
                       latency_ms,
                       bitrate_mbps,
                       source_name,
                       instance_id,
                       slot_id,
                       slot_label,
                       pairing_url,
                         &ctx->slot_busy);
  }
  ctx->worker = std::thread(openstream_worker, ctx, srt_url, selected_phone_id);
}

void openstream_update(void *data, obs_data_t *settings) {
  auto *ctx = static_cast<OpenStreamSource *>(data);
  bool should_start = false;
  {
    std::lock_guard<std::mutex> lock(ctx->settings_mutex);
    // Older saved scenes only have listener_enabled. An explicit enabled
    // value takes precedence, including enabled=false.
    ctx->enabled = obs_data_has_user_value(settings, "enabled")
                       ? obs_data_get_bool(settings, "enabled")
                       : obs_data_get_bool(settings, "listener_enabled");
    ctx->listener_enabled = ctx->enabled;
    obs_data_set_bool(settings, "enabled", ctx->enabled);
    obs_data_set_bool(settings, "listener_enabled", ctx->enabled);
    ctx->device_name = obs_data_get_string(settings, "device_name");
    int requested_port = static_cast<int>(obs_data_get_int(settings, "listener_port"));
    if (requested_port <= 0) {
      requested_port = kDefaultListenerPort;
      obs_data_set_int(settings, "listener_port", requested_port);
    }
    ctx->listener_port = requested_port;
    ctx->latency_ms = std::clamp(
        static_cast<int>(obs_data_get_int(settings, "latency_ms")), 80, 200);
    ctx->bitrate_mbps = std::clamp(
        static_cast<int>(obs_data_get_int(settings, "bitrate_mbps")),
        kMinBitrateMbps,
        kMaxBitrateMbps);
    const char *raw_passphrase = obs_data_get_string(settings, "srt_passphrase");
    std::string candidate_passphrase = raw_passphrase ? raw_passphrase : "";
    if (!candidate_passphrase.empty() && !openstream::is_valid_srt_passphrase(candidate_passphrase)) {
      blog(LOG_WARNING,
           "[OpenStream] Ignoring invalid manual SRT passphrase (must be 10-79 bytes)");
      candidate_passphrase.clear();
    }
    ctx->srt_passphrase = std::move(candidate_passphrase);
    const int raw_pbkeylen = static_cast<int>(obs_data_get_int(settings, "srt_pbkeylen"));
    ctx->srt_pbkeylen = openstream::is_valid_srt_pbkeylen(raw_pbkeylen) ? raw_pbkeylen : 32;
    ctx->require_srt_encryption = obs_data_get_bool(settings, "require_srt_encryption");
    ctx->sync_manual_offset_ms = std::clamp(
        static_cast<int>(obs_data_get_int(settings, "sync_manual_offset_ms")),
        static_cast<int>(MultiCamSyncCoordinator::kMinManualOffsetMs),
        static_cast<int>(MultiCamSyncCoordinator::kMaxManualOffsetMs));
    obs_data_set_int(settings, "sync_manual_offset_ms", ctx->sync_manual_offset_ms);
    if (obs_data_has_user_value(settings, "sync_auto_align")) {
      MultiCamSyncCoordinator::shared().set_auto_align_enabled(
          obs_data_get_bool(settings, "sync_auto_align"));
    }
    MultiCamSyncCoordinator::shared().set_source_manual_offset_ms(
        ctx->instance_id, static_cast<double>(ctx->sync_manual_offset_ms));
    {
      const auto snap = MultiCamSyncCoordinator::shared().snapshot_for(ctx->instance_id);
      std::ostringstream sync_text;
      if (snap.active) {
        sync_text << "Measured: " << static_cast<int>(std::llround(snap.measured_latency_ms))
                  << " ms | Target: " << static_cast<int>(std::llround(snap.target_latency_ms))
                  << " ms | Applied offset: "
                  << (snap.applied_offset_ms >= 0.0 ? "+" : "")
                  << static_cast<int>(std::llround(snap.applied_offset_ms)) << " ms";
      } else {
        sync_text << "Waiting for active stream (manual offset "
                  << (ctx->sync_manual_offset_ms >= 0 ? "+" : "")
                  << ctx->sync_manual_offset_ms << " ms)";
      }
      obs_data_set_string(settings, "sync_status", sync_text.str().c_str());
    }
    const char *slot_id = obs_data_get_string(settings, "slot_id");
    if (slot_id && slot_id[0] != '\0') {
      ctx->slot_id = slot_id;
    }
    const char *slot_label = obs_data_get_string(settings, "slot_label");
    if (slot_label && slot_label[0] != '\0') {
      ctx->slot_label = slot_label;
    }
    if (ctx->slot_id.empty()) {
      ctx->slot_id = ctx->instance_id;
      obs_data_set_string(settings, "slot_id", ctx->slot_id.c_str());
    }
    obs_data_set_string(settings, "source_instance_id", ctx->instance_id.c_str());
    if (ctx->slot_label.empty()) {
      ctx->slot_label = "Phone Camera";
      obs_data_set_string(settings, "slot_label", ctx->slot_label.c_str());
    }
    const char *selected_phone = obs_data_get_string(settings, "selected_phone_id");
    ctx->selected_phone_id =
        (selected_phone && selected_phone[0] != '\0') ? selected_phone : PhoneDiscoveryReceiver::kAutoPhoneId;
    // Legacy phone manual-connect is an SRT caller. It needs an actual OBS
    // listener; automatic pairing instead calls the phone's SRT listener.
    ctx->srt_url = obs_data_get_bool(settings, "manual_receive")
        ? "srt://0.0.0.0:" + std::to_string(ctx->listener_port) +
              "?mode=listener&latency=" + std::to_string(ctx->latency_ms)
        : "shin:auto";
    obs_data_set_string(settings, "srt_url", ctx->srt_url.c_str());
    ctx->pairing_url = pairing_url_for_slot(first_pairing_host(),
                                            ctx->listener_port,
                                            ctx->latency_ms,
                                            ctx->bitrate_mbps,
                                            ctx->slot_id,
                                            ctx->slot_label,
                                            ctx->instance_id);
    ctx->pairing_hint = "Open OpenStream on your phone, choose " + ctx->slot_label +
                        ", and connect over Wi-Fi or USB tethering. Pairing URL is in Advanced.";
    const std::vector<PhoneDevice> phones = ctx->phone_discovery.devices();
    ctx->phone_target_hint = "Waiting for a phone to choose " + ctx->slot_label;
    if (ctx->selected_phone_id == PhoneDiscoveryReceiver::kAutoPhoneId) {
      int available = 0;
      for (const PhoneDevice &phone : phones) {
        if (!phone.busy || phone.reserved_by == ctx->instance_id) {
          ++available;
        }
      }
      if (!phones.empty()) {
        ctx->phone_target_hint = ctx->slot_label + ": " + std::to_string(available) + " available / " +
                                 std::to_string(phones.size()) + " discovered";
      }
    } else {
      for (const PhoneDevice &phone : phones) {
        if (phone.instance_id == ctx->selected_phone_id) {
          ctx->phone_target_hint = phone_label(phone);
          break;
        }
      }
    }
    obs_data_set_string(settings, "slot_status", ctx->slot_status.c_str());
    obs_data_set_string(settings, "phone_target_hint", ctx->phone_target_hint.c_str());
    obs_data_set_string(settings, "pairing_hint", ctx->pairing_hint.c_str());
    obs_data_set_string(settings, "pairing_url", ctx->pairing_url.c_str());
    should_start = ctx->enabled;
  }
  if (obs_data_get_bool(settings, "manual_receive")) {
    int self_port = 0;
    std::string self_id;
    {
      std::lock_guard<std::mutex> lock(ctx->settings_mutex);
      self_port = ctx->listener_port;
      self_id = ctx->instance_id;
    }
    std::vector<std::shared_ptr<OpenStreamSource>> others;
    {
      std::lock_guard<std::mutex> reg_lock(g_slot_registry_mutex);
      for (const auto &entry : g_source_contexts) {
        if (entry.second && entry.second.get() != ctx) {
          others.push_back(entry.second);
        }
      }
    }
    std::vector<std::pair<std::string, int>> other_manual;
    for (const auto &other : others) {
      std::lock_guard<std::mutex> lock(other->settings_mutex);
      if (other->srt_url.rfind("srt://0.0.0.0:", 0) == 0) {
        other_manual.emplace_back(other->instance_id, other->listener_port);
      }
    }
    if (openstream::has_manual_port_collision(self_port, self_id, other_manual)) {
      blog(LOG_WARNING,
           "[OpenStream] Manual receive port %d collides with another OpenStream source; choose a distinct port per manual camera",
           self_port);
      set_slot_status(ctx, "Port " + std::to_string(self_port) + " already used by another manual source");
    }
  }
  if (should_start) {
    queue_lifecycle_request(lookup_source_context_by_raw(ctx), true);
  } else {
    queue_lifecycle_request(lookup_source_context_by_raw(ctx), false);
  }
  reconcile_wifi_bandwidth_budget();
}

void *openstream_create(obs_data_t *settings, obs_source_t *source) {
  auto shared = std::make_shared<OpenStreamSource>();
  OpenStreamSource *ctx = shared.get();
  ctx->source = source;
  const char *saved_source_instance_id = obs_data_get_string(settings, "source_instance_id");
  ctx->instance_id =
      (saved_source_instance_id && saved_source_instance_id[0] != '\0')
          ? saved_source_instance_id
          : make_instance_id(source);
  const char *saved_slot_id = obs_data_get_string(settings, "slot_id");
  const char *saved_slot_label = obs_data_get_string(settings, "slot_label");
  ctx->slot_id = (saved_slot_id && saved_slot_id[0] != '\0') ? saved_slot_id : ctx->instance_id;
  {
    std::lock_guard<std::mutex> lock(g_slot_registry_mutex);
    ctx->slot_label =
        (saved_slot_label && saved_slot_label[0] != '\0') ? saved_slot_label : "Phone Camera";
    g_source_contexts[source] = shared;
  }
  ctx->lifecycle_worker = std::thread(run_lifecycle_worker, ctx);
  obs_data_set_string(settings, "source_instance_id", ctx->instance_id.c_str());
  obs_data_set_string(settings, "slot_id", ctx->slot_id.c_str());
  obs_data_set_string(settings, "slot_label", ctx->slot_label.c_str());
  ctx->phone_discovery.start();
  openstream_update(ctx, settings);
  return ctx;
}

void openstream_destroy(void *data) {
  auto *raw = static_cast<OpenStreamSource *>(data);
  // Hold shared ownership across teardown so concurrent dock/properties paths
  // that already copied their shared_ptr cannot UAF. Erase first so late
  // lookups miss instead of resurrecting a dying source.
  std::shared_ptr<OpenStreamSource> owned;
  {
    std::lock_guard<std::mutex> lock(g_slot_registry_mutex);
    for (auto it = g_source_contexts.begin(); it != g_source_contexts.end(); ++it) {
      if (it->second.get() == raw) {
        owned = it->second;
        g_source_contexts.erase(it);
        break;
      }
    }
  }
  if (!owned) {
    return;
  }
  OpenStreamSource *ctx = owned.get();
  ctx->destroying = true;
  {
    std::lock_guard<std::mutex> lock(ctx->lifecycle_mutex);
    ctx->lifecycle_shutdown = true;
    ctx->lifecycle_request.reset();
  }
  ctx->lifecycle_wake.notify_one();
  if (ctx->lifecycle_worker.joinable()) ctx->lifecycle_worker.join();
  openstream_stop_worker(ctx);
  g_wifi_budget.forget_source(ctx->instance_id);
  reconcile_wifi_bandwidth_budget();
  MultiCamSyncCoordinator::shared().unregister_source(ctx->instance_id);
  ctx->phone_discovery.stop();
  ctx->camera_controls->stop();
  // owned releases here; object is deleted once concurrent lookups release.
}

void openstream_defaults(obs_data_t *settings) {
  obs_data_set_default_bool(settings, "enabled", false);
  // Retain the old key for saved scenes and third party callers. Connection
  // actions update the canonical enabled key below.
  obs_data_set_default_bool(settings, "listener_enabled", false);
  obs_data_set_default_string(settings, "device_name", "Phone Camera");
  obs_data_set_default_string(settings, "slot_id", "");
  obs_data_set_default_string(settings, "source_instance_id", "");
  obs_data_set_default_string(settings, "slot_label", "");
  obs_data_set_default_string(settings, "slot_status", "Waiting for phone");
  obs_data_set_default_string(settings, "srt_url", "shin:auto");
  obs_data_set_default_string(settings, "selected_phone_id", PhoneDiscoveryReceiver::kAutoPhoneId);
  obs_data_set_default_string(settings, "phone_target_hint", "Open OpenStream on your phone to pair");
  obs_data_set_default_string(settings, "pairing_hint", "Open OpenStream on your phone and choose this OBS computer over Wi-Fi or USB tethering.");
  obs_data_set_default_string(settings, "pairing_url", "shin://connect");
  obs_data_set_default_bool(settings, "show_advanced", false);
  obs_data_set_default_bool(settings, "manual_receive", false);
  obs_data_set_default_bool(settings, "require_srt_encryption", false);
  obs_data_set_default_string(settings, "srt_passphrase", "");
  obs_data_set_default_int(settings, "srt_pbkeylen", 32);
  obs_data_set_default_int(settings, "listener_port", kDefaultListenerPort);
  obs_data_set_default_int(settings, "latency_ms", 120);
  obs_data_set_default_int(settings, "bitrate_mbps", kDefaultBitrateMbps);
  obs_data_set_default_double(settings, "cam_zoom", 1.0);
  obs_data_set_default_bool(settings, "sync_auto_align", true);
  obs_data_set_default_int(settings, "sync_manual_offset_ms", 0);
  obs_data_set_default_string(settings, "sync_status", "Waiting for active stream");
}

obs_properties_t *openstream_properties(void *data) {
  obs_properties_t *props = obs_properties_create();
  auto *ctx = static_cast<OpenStreamSource *>(data);
  std::string slot_status_snapshot;
  std::string selected_phone_id_snapshot;
  if (ctx) {
    std::lock_guard<std::mutex> lock(ctx->settings_mutex);
    slot_status_snapshot = ctx->slot_status;
    selected_phone_id_snapshot = ctx->selected_phone_id;
  }

  obs_properties_t *slot_group = obs_properties_create();
  obs_property_t *slot_summary = obs_properties_add_text(
      slot_group,
      "phone_target_hint",
      "Connection",
      OBS_TEXT_INFO);
  obs_property_text_set_info_word_wrap(slot_summary, true);
  obs_property_set_long_description(
      slot_summary,
      "Shows whether this OBS source has an available phone or is waiting for one.");

  obs_property_t *slot_label =
      obs_properties_add_text(slot_group, "slot_label", "Camera name", OBS_TEXT_DEFAULT);
  obs_property_set_long_description(
      slot_label,
      "The name of this camera shown on your phone.");

  obs_property_t *camera_label =
      obs_properties_add_text(slot_group, "device_name", "Connection label", OBS_TEXT_DEFAULT);
  obs_property_set_long_description(
      camera_label,
      "A friendly label for this source in discovery messages and phone identify overlays.");

  obs_property_t *slot_status = obs_properties_add_text(
      slot_group,
      "slot_status",
      "Stream state",
      OBS_TEXT_INFO);
  obs_property_text_set_info_word_wrap(slot_status, true);
  if (ctx) {
    if (slot_status_snapshot == "Reconnecting" ||
        slot_status_snapshot == "Offline" ||
        slot_status_snapshot == "Waiting for phone") {
      obs_property_text_set_info_type(slot_status, OBS_TEXT_INFO_WARNING);
    }
  }

  obs_property_t *pairing_hint = obs_properties_add_text(
      slot_group,
      "pairing_hint",
      "Phone setup",
      OBS_TEXT_INFO);
  obs_property_text_set_info_word_wrap(pairing_hint, true);

  obs_property_t *phone_list = obs_properties_add_list(
      slot_group, "selected_phone_id", "Discovered phones", OBS_COMBO_TYPE_LIST, OBS_COMBO_FORMAT_STRING);
  obs_property_set_long_description(
      phone_list,
      "Choose a specific Android phone, or let any available phone connect from the app.");
  obs_property_list_add_string(phone_list, "Pair from the phone app", PhoneDiscoveryReceiver::kAutoPhoneId);
  if (ctx) {
    bool selected_listed = selected_phone_id_snapshot.empty() ||
                           selected_phone_id_snapshot == PhoneDiscoveryReceiver::kAutoPhoneId;
    for (const PhoneDevice &phone : ctx->phone_discovery.devices()) {
      obs_property_list_add_string(phone_list, phone_label(phone).c_str(), phone.instance_id.c_str());
      if (phone.instance_id == selected_phone_id_snapshot) {
        selected_listed = true;
      }
    }
    if (!selected_listed) {
      obs_property_list_add_string(
          phone_list, "Selected phone unavailable", selected_phone_id_snapshot.c_str());
    }
  }
  obs_property_t *refresh_button =
      obs_properties_add_button(slot_group, "refresh_devices", "Refresh Phones", [](obs_properties_t *properties, obs_property_t *, void *data) {
    const auto owned = lookup_source_context_by_raw(static_cast<OpenStreamSource *>(data));
    auto *list = obs_properties_get(properties, "selected_phone_id");
    if (!owned || !list) return false;
    std::string selected;
    {
      std::lock_guard<std::mutex> lock(owned->settings_mutex);
      selected = owned->selected_phone_id;
    }
    obs_property_list_clear(list);
    obs_property_list_add_string(list, "Pair from the phone app", PhoneDiscoveryReceiver::kAutoPhoneId);
    bool selected_listed = selected.empty() || selected == PhoneDiscoveryReceiver::kAutoPhoneId;
    for (const auto &phone : owned->phone_discovery.devices()) {
      obs_property_list_add_string(list, phone_label(phone).c_str(), phone.instance_id.c_str());
      selected_listed = selected_listed || phone.instance_id == selected;
    }
    if (!selected_listed) {
      obs_property_list_add_string(list, "Selected phone unavailable", selected.c_str());
    }
    return true;
  });
  obs_property_set_long_description(
      refresh_button,
      "Refreshes the discovered phone list without closing this properties window.");

  obs_property_t *connect_button =
      obs_properties_add_button(slot_group, "connect", "Test connection", [](obs_properties_t *, obs_property_t *, void *data) {
    auto *raw = static_cast<OpenStreamSource *>(data);
    const auto owned = lookup_source_context_by_raw(raw);
    if (!owned) {
      return false;
    }
    persist_connection_enabled(owned, true);
    return queue_lifecycle_request(owned, true);
  });
  obs_property_set_long_description(
      connect_button,
      "Connects your phone, or retries the current connection.");

  obs_property_t *disconnect_button =
      obs_properties_add_button(slot_group, "disconnect", "Disconnect / release phone", [](obs_properties_t *, obs_property_t *, void *data) {
    auto *raw = static_cast<OpenStreamSource *>(data);
    const auto owned = lookup_source_context_by_raw(raw);
    if (!owned) {
      return false;
    }
    persist_connection_enabled(owned, false);
    return queue_lifecycle_request(owned, false);
  });
  obs_property_set_long_description(
      disconnect_button,
      "Stops the stream and releases the phone reservation (use when stuck on Reserved).");

  obs_properties_add_group(props, "slot_setup", "1. Camera", OBS_GROUP_NORMAL, slot_group);

  obs_properties_t *advanced_group = obs_properties_create();
  obs_properties_add_bool(advanced_group, "listener_enabled", "Enable camera connection");
  auto *manual_receive = obs_properties_add_bool(
      advanced_group, "manual_receive", "Receive manual connection from phone");
  obs_property_set_long_description(manual_receive,
      "Enable only when discovery fails. Apply these settings, then enter this computer's IPv4 address and SRT port in the phone's manual connection settings. Camera controls remain on the phone in this mode.");
  obs_properties_add_text(advanced_group, "source_instance_id", "Source instance ID", OBS_TEXT_INFO);
  obs_properties_add_text(advanced_group, "slot_id", "Legacy pairing ID", OBS_TEXT_INFO);
  obs_property_t *listener_port =
      obs_properties_add_int(advanced_group, "listener_port", "Phone SRT port", 1024, 65535, 1);
  obs_property_set_long_description(listener_port, "The SRT port used to connect your phone.");
  obs_properties_add_text(advanced_group, "srt_url", "SRT mode", OBS_TEXT_INFO);
  obs_property_t *pairing_url =
      obs_properties_add_text(advanced_group, "pairing_url", "Deep-link pairing URL", OBS_TEXT_INFO);
  obs_property_text_set_info_word_wrap(pairing_url, true);
  obs_property_t *latency =
      obs_properties_add_int_slider(advanced_group, "latency_ms", "SRT latency (ms)", 80, 200, 10);
  obs_property_int_set_suffix(latency, " ms");
  obs_property_set_long_description(latency, "Higher values are more stable on Wi-Fi; lower values reduce delay.");
  obs_property_t *bitrate =
      obs_properties_add_int_slider(advanced_group,
                                    "bitrate_mbps",
                                    "Expected bitrate (Mbps)",
                                    kMinBitrateMbps,
                                    kMaxBitrateMbps,
                                    1);
  obs_property_int_set_suffix(bitrate, " Mbps");
  obs_property_set_long_description(bitrate, "Used in discovery so the phone can tune stream quality.");
  obs_property_t *require_enc = obs_properties_add_bool(
      advanced_group, "require_srt_encryption", "Require SRT encryption");
  obs_property_set_long_description(
      require_enc,
      "When enabled, reject automatic connections from phones that do not negotiate per-session SRT encryption.");
  obs_property_t *passphrase_prop = obs_properties_add_text(
      advanced_group, "srt_passphrase", "Manual SRT passphrase (optional)", OBS_TEXT_PASSWORD);
  obs_property_set_long_description(
      passphrase_prop,
      "Optional 10-79 character passphrase used only when Receive manual connection from phone is enabled.");
  obs_property_t *pbkeylen_prop = obs_properties_add_list(
      advanced_group, "srt_pbkeylen", "Manual SRT key length",
      OBS_COMBO_TYPE_LIST, OBS_COMBO_FORMAT_INT);
  obs_property_list_add_int(pbkeylen_prop, "AES-256 (32 bytes)", 32);
  obs_property_list_add_int(pbkeylen_prop, "AES-192 (24 bytes)", 24);
  obs_property_list_add_int(pbkeylen_prop, "AES-128 (16 bytes)", 16);
  obs_properties_add_bool(advanced_group, "sync_auto_align", "Auto-align multi-cam sync");
  obs_property_t *sync_offset = obs_properties_add_int_slider(
      advanced_group,
      "sync_manual_offset_ms",
      "Manual sync offset (ms)",
      static_cast<int>(MultiCamSyncCoordinator::kMinManualOffsetMs),
      static_cast<int>(MultiCamSyncCoordinator::kMaxManualOffsetMs),
      5);
  obs_property_int_set_suffix(sync_offset, " ms");
  obs_property_set_long_description(
      sync_offset,
      "Fine-tune per-camera sync delay on top of multi-cam auto-alignment.");
  obs_property_t *sync_status = obs_properties_add_text(
      advanced_group, "sync_status", "Multi-cam sync telemetry", OBS_TEXT_INFO);
  obs_property_text_set_info_word_wrap(sync_status, true);
  obs_properties_add_group(props, "show_advanced", "3. Network & Pairing (Advanced)", OBS_GROUP_CHECKABLE, advanced_group);

  obs_properties_t *camera_group = obs_properties_create();

  obs_property_t *zoom_prop = obs_properties_add_float_slider(camera_group, "cam_zoom", "Zoom", 1.0, 10.0, 0.1);
  obs_property_float_set_suffix(zoom_prop, "x");
  obs_property_set_modified_callback2(zoom_prop, [](void *priv, obs_properties_t *, obs_property_t *, obs_data_t *settings) -> bool {
    auto *ctx = static_cast<OpenStreamSource *>(priv);
    if (!ctx) return false;
    double zoom = obs_data_get_double(settings, "cam_zoom");
    if (std::abs(zoom - ctx->last_cam_zoom) < 0.05) return false;
    ctx->last_cam_zoom = zoom;
    std::ostringstream body;
    body << "{\"value\":" << zoom << "}";
    queue_control_command(ctx, "/zoom", body.str());
    return false;
  }, static_cast<OpenStreamSource *>(data));

  // Minimal live controls: Zoom + Identify only. Torch/lens live in the dock
  // (peer-bound, bounded send) so the two surfaces do not duplicate commands.
  obs_properties_add_button(camera_group, "identify_camera", "Identify Phone", [](obs_properties_t *, obs_property_t *, void *data) {
    auto *ctx = static_cast<OpenStreamSource *>(data);
    if (!ctx) return false;
    std::ostringstream body;
    body << "{\"label\":\"" << json_escape(ctx->slot_label) << "\","
         << "\"subtitle\":\"" << json_escape(ctx->device_name) << "\"}";
    const bool sent = queue_control_command(ctx, "/identify", body.str());
    blog(LOG_INFO,
         "[OpenStream] Identify %s%s",
         ctx->slot_label.c_str(),
         sent ? "" : " failed");
    return sent;
  });

  obs_properties_add_group(props, "camera_controls", "2. Live Camera Controls (Zoom + Test)", OBS_GROUP_NORMAL, camera_group);
  obs_properties_add_text(props, "credit", "About", OBS_TEXT_INFO);

  return props;
}

obs_source_info openstream_source_info = {
    .id = "shin_phone_source",
    .type = OBS_SOURCE_TYPE_INPUT,
    .output_flags = OBS_SOURCE_ASYNC_VIDEO | OBS_SOURCE_AUDIO,
    .get_name = openstream_get_name,
    .create = openstream_create,
    .destroy = openstream_destroy,
    .get_defaults = openstream_defaults,
    .get_properties = openstream_properties,
    .update = openstream_update,
};

}  // namespace

bool openstream_is_camera_source(obs_source_t *source) {
  if (!source) return false;
  const char *id = obs_source_get_id(source);
  return id && strcmp(id, "shin_phone_source") == 0;
}

// Shared lookup+forward tail for the openstream_*_camera_source entry points:
// rejects non-camera sources and forwards shared ownership (so a concurrent
// openstream_destroy() cannot UAF mid-call). fn(null shared_ptr) defines the
// failure value.
template <typename Fn>
auto forward_to_camera(obs_source_t *source, Fn &&fn)
    -> decltype(fn(std::declval<const std::shared_ptr<OpenStreamSource> &>())) {
  if (!openstream_is_camera_source(source)) {
    static const std::shared_ptr<OpenStreamSource> empty;
    return fn(empty);
  }
  return fn(lookup_source_context(source));
}

bool openstream_post_camera_command(obs_source_t *source, const char *path,
                                    const char *json_body) {
  if (!path || !json_body) return false;
  return forward_to_camera(
      source, [&](const std::shared_ptr<OpenStreamSource> &owned) {
        if (!owned) return false;
        return queue_control_command(owned.get(), path, json_body);
      });
}

bool openstream_request_camera_status(obs_source_t *source) {
  return forward_to_camera(source, [&](const std::shared_ptr<OpenStreamSource> &owned) {
    return queue_camera_status_request(owned);
  });
}

size_t openstream_camera_lens_count(obs_source_t *source) {
  return forward_to_camera(source, [](const std::shared_ptr<OpenStreamSource> &owned) {
    if (!owned) return size_t{0};
    std::lock_guard<std::mutex> lock(owned->settings_mutex);
    return owned->available_camera_lenses.size();
  });
}

const char *openstream_camera_lens_label(obs_source_t *source, size_t index) {
  thread_local std::string label;
  return forward_to_camera(source, [&](const std::shared_ptr<OpenStreamSource> &owned) {
    label.clear();
    if (!owned) return label.c_str();
    std::lock_guard<std::mutex> lock(owned->settings_mutex);
    if (index < owned->available_camera_lenses.size()) {
      label = owned->available_camera_lenses[index];
    }
    return label.c_str();
  });
}

const char *openstream_camera_current_lens(obs_source_t *source) {
  thread_local std::string label;
  return forward_to_camera(source, [&](const std::shared_ptr<OpenStreamSource> &owned) {
    label.clear();
    if (!owned) return label.c_str();
    std::lock_guard<std::mutex> lock(owned->settings_mutex);
    label = owned->current_camera_lens;
    return label.c_str();
  });
}

void openstream_camera_zoom_state(obs_source_t *source, double *zoom,
                                  double *zoom_min, double *zoom_max) {
  forward_to_camera(source, [&](const std::shared_ptr<OpenStreamSource> &owned) {
    if (!owned) return 0;
    std::lock_guard<std::mutex> lock(owned->settings_mutex);
    if (zoom) *zoom = owned->camera_zoom;
    if (zoom_min) *zoom_min = owned->camera_zoom_min;
    if (zoom_max) *zoom_max = owned->camera_zoom_max;
    return 0;
  });
}

void openstream_camera_torch_state(obs_source_t *source, bool *available,
                                   bool *enabled) {
  forward_to_camera(source, [&](const std::shared_ptr<OpenStreamSource> &owned) {
    if (!owned) return 0;
    std::lock_guard<std::mutex> lock(owned->settings_mutex);
    if (available) *available = owned->camera_torch_available;
    if (enabled) *enabled = owned->camera_torch_enabled;
    return 0;
  });
}

bool openstream_start_camera_source(obs_source_t *source) {
  return forward_to_camera(
      source, [&](const std::shared_ptr<OpenStreamSource> &owned) {
        if (!owned) return false;
        persist_connection_enabled(owned, true);
        return queue_lifecycle_request(owned, true);
      });
}

bool openstream_stop_camera_source(obs_source_t *source) {
  return forward_to_camera(
      source, [&](const std::shared_ptr<OpenStreamSource> &owned) {
        if (!owned) return false;
        persist_connection_enabled(owned, false);
        return queue_lifecycle_request(owned, false);
      });
}

size_t openstream_camera_phone_count(obs_source_t *source) {
  return forward_to_camera(source, [](const std::shared_ptr<OpenStreamSource> &owned) {
    return owned ? owned->phone_discovery.devices().size() : 0u;
  });
}

const char *openstream_camera_phone_id(obs_source_t *source, size_t index) {
  thread_local std::string value;
  value.clear();
  forward_to_camera(source, [&](const std::shared_ptr<OpenStreamSource> &owned) {
    if (!owned) return 0;
    const auto phones = owned->phone_discovery.devices();
    if (index < phones.size()) value = phones[index].instance_id;
    return 0;
  });
  return value.c_str();
}

const char *openstream_camera_phone_name(obs_source_t *source, size_t index) {
  thread_local std::string value;
  value.clear();
  forward_to_camera(source, [&](const std::shared_ptr<OpenStreamSource> &owned) {
    if (!owned) return 0;
    const auto phones = owned->phone_discovery.devices();
    if (index < phones.size()) value = phone_label(phones[index]);
    return 0;
  });
  return value.c_str();
}

bool openstream_select_camera_phone(obs_source_t *source, const char *phone_id) {
  if (!phone_id || !phone_id[0]) return false;
  return forward_to_camera(source, [&](const std::shared_ptr<OpenStreamSource> &owned) {
    if (!owned) return false;
    const auto phones = owned->phone_discovery.devices();
    const auto found = std::find_if(phones.begin(), phones.end(), [&](const PhoneDevice &phone) {
      return phone.instance_id == phone_id;
    });
    if (found == phones.end()) return false;
    {
      std::lock_guard<std::mutex> lock(owned->settings_mutex);
      owned->selected_phone_id = phone_id;
    }
    if (!owned->source) return true;
    obs_data_t *settings = obs_source_get_settings(owned->source);
    if (!settings) return true;
    obs_data_set_string(settings, "selected_phone_id", phone_id);
    obs_source_update(owned->source, settings);
    obs_data_release(settings);
    return true;
  });
}

bool openstream_set_camera_label(obs_source_t *source, const char *label) {
  if (!label || !label[0] || std::strlen(label) > 128) return false;
  return forward_to_camera(source, [&](const std::shared_ptr<OpenStreamSource> &owned) {
    if (!owned) return false;
    {
      std::lock_guard<std::mutex> lock(owned->settings_mutex);
      owned->device_name = label;
      owned->slot_label = label;
      owned->pairing_hint = "Open OpenStream on your phone, choose " + owned->slot_label +
                            ", and connect over Wi-Fi or USB tethering.";
    }
    owned->discovery.set_source_name(label);
    if (owned->source) {
      obs_data_t *settings = obs_source_get_settings(owned->source);
      if (settings) {
        obs_data_set_string(settings, "device_name", label);
        obs_data_set_string(settings, "slot_label", label);
        obs_data_release(settings);
      }
    }
    reconcile_wifi_bandwidth_budget();
    return true;
  });
}

const char *openstream_source_status(obs_source_t *source) {
  thread_local std::string status;
  return forward_to_camera(
      source, [&](const std::shared_ptr<OpenStreamSource> &owned) -> const char * {
        status = "Camera unavailable";
        if (!owned) return status.c_str();
        std::lock_guard<std::mutex> lock(owned->settings_mutex);
        status = owned->slot_label + " — " + owned->slot_status;
        if (owned->active_phone.has_value()) {
          status += " — " + owned->active_phone->name;
          if (is_usb_phone(*owned->active_phone)) {
            status += " [USB]";
          }
        }
        return status.c_str();
      });
}

bool obs_module_load(void) {
#ifdef _WIN32
  WSADATA data = {};
  if (WSAStartup(MAKEWORD(2, 2), &data) == 0) {
    g_winsock_started = true;
  } else {
    blog(LOG_WARNING, "[OpenStream] WSAStartup failed; discovery may not advertise");
  }
#endif
  obs_register_source(&openstream_source_info);
#if defined(__linux__) || defined(_WIN32)
  openstream_register_dock();
#endif
  blog(LOG_INFO, "[OpenStream] OBS plugin loaded: protocol 1, video + audio + remote controls");
  return true;
}

void obs_module_unload(void) {
#if defined(__linux__) || defined(_WIN32)
  openstream_unregister_dock();
#endif
#ifdef _WIN32
  if (g_winsock_started) {
    WSACleanup();
    g_winsock_started = false;
  }
#endif
}

double openstream_camera_temperature(obs_source_t *source) {
  return forward_to_camera(source, [&](const std::shared_ptr<OpenStreamSource> &owned) -> double {
    if (!owned) return NAN;
    std::lock_guard<std::mutex> lock(owned->settings_mutex);
    return owned->battery_temperature;
  });
}

int openstream_camera_battery_percent(obs_source_t *source) {
  return forward_to_camera(source, [&](const std::shared_ptr<OpenStreamSource> &owned) -> int {
    if (!owned) return -1;
    std::lock_guard<std::mutex> lock(owned->settings_mutex);
    return owned->battery_percent;
  });
}

namespace {
void copy_cstr_bounded(char *dst, size_t dst_size, const std::string &src) {
  if (!dst || dst_size == 0) return;
  const size_t n = std::min(src.size(), dst_size - 1);
  if (n > 0) std::memcpy(dst, src.data(), n);
  dst[n] = '\0';
}
}  // namespace

bool openstream_camera_telemetry(obs_source_t *source,
                                 OpenStreamCameraTelemetry *out) {
  if (!out) return false;
  std::memset(out, 0, sizeof(*out));
  out->live_bitrate_mbps = NAN;
  out->srt_rtt_ms = NAN;
  out->srt_loss_percent = NAN;
  out->battery_percent = -1;
  out->battery_temperature_c = NAN;
  return forward_to_camera(
      source, [&](const std::shared_ptr<OpenStreamSource> &owned) -> bool {
        if (!owned) return false;
        std::lock_guard<std::mutex> lock(owned->settings_mutex);
        out->connected = owned->phone_connected.load();
        out->has_active_phone = owned->active_phone.has_value();
        copy_cstr_bounded(out->slot_label, sizeof(out->slot_label), owned->slot_label);
        copy_cstr_bounded(out->slot_status, sizeof(out->slot_status), owned->slot_status);
        if (owned->active_phone.has_value()) {
          copy_cstr_bounded(out->phone_name, sizeof(out->phone_name), owned->active_phone->name);
          copy_cstr_bounded(out->transport, sizeof(out->transport), owned->active_phone->transport);
        }
        out->live_bitrate_mbps = owned->live_bitrate_mbps;
        out->srt_rtt_ms = owned->srt_rtt_ms;
        out->srt_loss_percent = owned->srt_loss_percent;
        out->battery_percent = owned->battery_percent;
        out->battery_temperature_c = owned->battery_temperature;
        return true;
      });
}

const char *openstream_camera_pro_state(obs_source_t *source) {
  thread_local std::string state;
  state = "{}";
  forward_to_camera(source, [&](const std::shared_ptr<OpenStreamSource> &owned) {
    if (!owned) return;
    std::lock_guard<std::mutex> lock(owned->settings_mutex);
    state = owned->camera_pro_state;
  });
  return state.c_str();
}

void openstream_camera_sync_state(obs_source_t *source,
                                  OpenStreamSyncState *state_out) {
  if (!state_out) return;
  *state_out = OpenStreamSyncState{};
  state_out->auto_align_enabled =
      MultiCamSyncCoordinator::shared().auto_align_enabled();
  state_out->active_source_count =
      MultiCamSyncCoordinator::shared().active_source_count();
  state_out->target_latency_ms =
      MultiCamSyncCoordinator::shared().target_latency_ms();
  forward_to_camera(source, [&](const std::shared_ptr<OpenStreamSource> &owned) {
    if (!owned) return;
    const auto snap = MultiCamSyncCoordinator::shared().snapshot_for(owned->instance_id);
    state_out->active = snap.active;
    state_out->auto_align_enabled = snap.auto_align_enabled;
    state_out->active_source_count = snap.active_source_count;
    state_out->measured_latency_ms = snap.measured_latency_ms;
    state_out->target_latency_ms = snap.target_latency_ms;
    state_out->auto_offset_ms = snap.auto_offset_ms;
    state_out->manual_offset_ms = snap.manual_offset_ms;
    state_out->applied_offset_ms = snap.applied_offset_ms;
  });
}

bool openstream_set_multicam_auto_align(bool enabled) {
  MultiCamSyncCoordinator::shared().set_auto_align_enabled(enabled);
  return true;
}

bool openstream_get_multicam_auto_align() {
  return MultiCamSyncCoordinator::shared().auto_align_enabled();
}

bool openstream_set_camera_sync_manual_offset(obs_source_t *source,
                                              int offset_ms) {
  const int clamped = std::clamp(
      offset_ms,
      static_cast<int>(MultiCamSyncCoordinator::kMinManualOffsetMs),
      static_cast<int>(MultiCamSyncCoordinator::kMaxManualOffsetMs));
  return forward_to_camera(source, [&](const std::shared_ptr<OpenStreamSource> &owned) {
    if (!owned) return false;
    {
      std::lock_guard<std::mutex> lock(owned->settings_mutex);
      owned->sync_manual_offset_ms = clamped;
    }
    MultiCamSyncCoordinator::shared().set_source_manual_offset_ms(
        owned->instance_id, static_cast<double>(clamped));
    if (owned->source) {
      obs_data_t *settings = obs_source_get_settings(owned->source);
      if (settings) {
        obs_data_set_int(settings, "sync_manual_offset_ms", clamped);
        obs_data_release(settings);
      }
    }
    return true;
  });
}

bool openstream_wifi_budget_enabled() {
  return g_wifi_budget.enabled();
}

void openstream_set_wifi_budget_enabled(bool enabled) {
  g_wifi_budget.set_enabled(enabled);
  reconcile_wifi_bandwidth_budget();
}

int openstream_wifi_budget_total_mbps() {
  return g_wifi_budget.total_budget_mbps();
}

void openstream_set_wifi_budget_total_mbps(int total_mbps) {
  g_wifi_budget.set_total_budget_mbps(total_mbps);
  reconcile_wifi_bandwidth_budget();
}

const char *openstream_wifi_budget_summary_json() {
  thread_local std::string summary;
  summary = openstream::WifiBandwidthBudgetCoordinator::snapshot_to_json(
      g_wifi_budget.last_snapshot());
  return summary.c_str();
}
