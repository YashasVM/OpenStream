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
#include <netinet/tcp.h>
#include <poll.h>
#include <sys/select.h>
#include <sys/socket.h>
#include <unistd.h>
#endif

#include <obs-module.h>
#include <QCryptographicHash>

#include "async-control-client.hpp"
#include "iso-recorder.hpp"
#include "openstream-control-api.hpp"
#include "media-clock.hpp"
#include "control-json.hpp"
#include <QJsonArray>
#include <QPromise>
#include "network-routes.hpp"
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
#include <fstream>
#include <sstream>
#include <string>
#include <thread>
#include <type_traits>
#include <vector>
#include <algorithm>
#include "hw-transfer.hpp"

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
    } else if constexpr (std::is_same_v<T, AVBufferRef>) {
      av_buffer_unref(&ptr);
    }
  }
};

using PacketPtr = std::unique_ptr<AVPacket, AvDeleter>;
using FramePtr = std::unique_ptr<AVFrame, AvDeleter>;
using CodecContextPtr = std::unique_ptr<AVCodecContext, AvDeleter>;
using FormatContextPtr = std::unique_ptr<AVFormatContext, AvDeleter>;
using SwsContextPtr = std::unique_ptr<SwsContext, AvDeleter>;
using BufferRefPtr = std::unique_ptr<AVBufferRef, AvDeleter>;

constexpr int kDiscoveryPort = 51615;
constexpr int kDefaultListenerPort = 9100;
constexpr int kDefaultBitrateMbps = 12;
constexpr int kDefaultLatencyMs = 80;
constexpr int kMinBitrateMbps = 1;
constexpr int kMaxBitrateMbps = 50;
constexpr int kMinLatencyMs = 40;
constexpr int kMaxLatencyMs = 1000;
constexpr uint64_t kMaximumMediaBacklogNs = 250'000'000;
constexpr int64_t kSrtIoTimeoutUs = 4'500'000;
constexpr int64_t kSrtConnectTimeoutMs = 2'000;
constexpr auto kControlConnectTimeout = std::chrono::milliseconds(1000);
constexpr auto kKeyframeRequestMinInterval = std::chrono::milliseconds(300);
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

// A phone or laptop that shares its hotspot is the gateway of that network.
std::vector<std::string> default_gateways() {
#ifdef _WIN32
  constexpr ULONG flags = GAA_FLAG_SKIP_ANYCAST | GAA_FLAG_SKIP_MULTICAST |
                          GAA_FLAG_SKIP_DNS_SERVER | GAA_FLAG_INCLUDE_GATEWAYS;
  ULONG size = 15 * 1024;
  std::vector<uint8_t> buffer;
  ULONG result = ERROR_BUFFER_OVERFLOW;
  for (int attempt = 0; attempt < 3 && result == ERROR_BUFFER_OVERFLOW; ++attempt) {
    buffer.assign(size, 0);
    result = GetAdaptersAddresses(AF_INET, flags, nullptr,
                                  reinterpret_cast<IP_ADAPTER_ADDRESSES *>(buffer.data()), &size);
  }
  std::vector<std::string> gateways;
  if (result != NO_ERROR) return gateways;
  for (auto *adapter = reinterpret_cast<IP_ADAPTER_ADDRESSES *>(buffer.data()); adapter;
       adapter = adapter->Next) {
    if (adapter->OperStatus != IfOperStatusUp) continue;
    for (auto *gateway = adapter->FirstGatewayAddress; gateway; gateway = gateway->Next) {
      const auto *address = reinterpret_cast<const sockaddr_in *>(gateway->Address.lpSockaddr);
      char host[INET_ADDRSTRLEN] = {};
      if (address && address->sin_family == AF_INET &&
          inet_ntop(AF_INET, &address->sin_addr, host, sizeof(host))) {
        gateways.emplace_back(host);
      }
    }
  }
  return gateways;
#else
  std::ifstream routes("/proc/net/route");
  return openstream::parse_route_gateways(routes);
#endif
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
  bool hotspot = false;  // Label only. Hotspots use the Wi-Fi transport.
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

// Per-source connection preference. "auto" keeps USB primary with Wi-Fi
// failover, "usb" never leaves the cable, and "wifi" never uses it.
constexpr const char *kTransportAuto = "auto";
constexpr const char *kTransportUsb = "usb";
constexpr const char *kTransportWifi = "wifi";

std::string normalize_transport(const char *value) {
  if (value && std::strcmp(value, kTransportUsb) == 0) return kTransportUsb;
  if (value && std::strcmp(value, kTransportWifi) == 0) return kTransportWifi;
  return kTransportAuto;
}

bool phone_has_wifi_route(const PhoneDevice &phone,
                          std::chrono::steady_clock::time_point now) {
  return !is_usb_phone(phone) || has_fresh_fallback_host(phone, now);
}

bool phone_matches_transport(const PhoneDevice &phone, const std::string &transport,
                             std::chrono::steady_clock::time_point now) {
  if (transport == kTransportUsb) return is_usb_phone(phone);
  if (transport == kTransportWifi) return phone_has_wifi_route(phone, now);
  return true;
}

// Points the phone at the route for the chosen transport. Returns false when
// the phone cannot be reached that way, so the caller keeps waiting.
bool apply_transport_preference(PhoneDevice &phone, const std::string &transport,
                                std::chrono::steady_clock::time_point now) {
  if (!phone_matches_transport(phone, transport, now)) return false;
  if (transport == kTransportWifi && is_usb_phone(phone)) {
    apply_fallback_route(phone, now);
  }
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
                                    const std::string &transport,
                                    const std::string &deprioritized_id = "") {
    Core &core = shared_core();
    std::lock_guard<std::mutex> lock(core.mutex);
    pruneExpiredLocked(core);
    const auto now = std::chrono::steady_clock::now();
    const auto route = [&](PhoneDevice phone) -> std::optional<PhoneDevice> {
      if (!apply_transport_preference(phone, transport, now)) return std::nullopt;
      return phone;
    };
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
        auto phone = route(entry.second);
        if (!phone.has_value()) continue;
        if (entry.second.instance_id == deprioritized_id) {
          deprioritized = std::move(phone);
          continue;
        }
        return phone;
      }
      return deprioritized;
    }

    const auto found = core.devices_.find(selected_id);
    if (found == core.devices_.end() ||
        (found->second.busy && found->second.reserved_by != source_instance_id)) {
      return std::nullopt;
    }
    return route(found->second);
  }

  static std::vector<std::string> known_hosts() {
    Core &core = shared_core();
    std::lock_guard<std::mutex> lock(core.mutex);
    std::vector<std::string> hosts;
    for (const auto &entry : core.devices_) hosts.push_back(entry.second.host);
    return hosts;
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
      device.hotspot = !is_usb_phone(device) && json_string_value(json, "link").value_or("") == "hotspot";
      device.port = json_int_value(json, "listenerPort").value_or(-1);
      device.control_port = json_int_value(json, "controlPort").value_or(-1);
      if (device.port < 1 || device.port > 65535 ||
          device.control_port < 1 || device.control_port > 65535) {
        continue;
      }
      if (device.instance_id.empty()) {
        device.instance_id = device.host + ":" + std::to_string(device.port);
      }
      device.latency_ms = std::clamp(
          json_int_value(json, "latencyMs").value_or(120), kMinLatencyMs, kMaxLatencyMs);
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
      (hevc ? ",\"hlg10\"" : "") + "]}";
}

bool accept_receiver_session(const std::string &response, PhoneDevice &phone) {
  const auto value = control_json_value(response, "session");
  if (value.isUndefined()) {
    phone.session_codec.clear();
    phone.session_dynamic_range.clear();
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

  void set_phone_address(const std::string &address) {
    std::lock_guard<std::mutex> lock(mutex_);
    phone_address_ = openstream::normalize_direct_host(address);
  }

 private:
  // Some hotspots drop broadcast and multicast, so contact the gateway, phones
  // already heard and the typed address directly. The phone answers the sender.
  std::vector<std::string> direct_hosts() const {
    std::vector<std::string> hosts = default_gateways();
    for (std::string &host : PhoneDiscoveryReceiver::known_hosts()) hosts.push_back(std::move(host));
    {
      std::lock_guard<std::mutex> lock(mutex_);
      if (!phone_address_.empty()) hosts.push_back(phone_address_);
    }
    std::sort(hosts.begin(), hosts.end());
    hosts.erase(std::unique(hosts.begin(), hosts.end()), hosts.end());
    return hosts;
  }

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

#ifdef _WIN32
    // A closed port on one device must not make later sends on this socket fail.
    BOOL report_reset = FALSE;
    DWORD ignored = 0;
    constexpr DWORD udp_connection_reset = _WSAIOW(IOC_VENDOR, 12);
    WSAIoctl(socket, udp_connection_reset, &report_reset, sizeof(report_reset), nullptr, 0,
             &ignored, nullptr, nullptr);
#endif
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
      std::vector<std::string> addresses = discovery_broadcast_addresses();
      for (std::string &host : direct_hosts()) addresses.push_back(std::move(host));
      for (const std::string &address : addresses) {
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
  std::string phone_address_;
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
  std::string connection_transport = kTransportAuto;
  int listener_port = 0;
  bool hardware_decode = true;
  int latency_ms = 120;
  int bitrate_mbps = kDefaultBitrateMbps;
  bool audio_only = false;
  bool listener_enabled = true;
  bool enabled = false;
  std::atomic<bool> listener_running = false;
  std::atomic<bool> phone_connected = false;
  std::mutex tally_mutex;
  Tally desired_tally = Tally::Off;
  std::shared_ptr<TallyState> tally;
  std::optional<PhoneDevice> tally_phone;
  std::atomic<bool> slot_busy = false;
  std::atomic<bool> stop_requested = false;
  std::atomic<bool> renegotiate_requested = false;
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
  bool active_hardware_decode = true;
  int active_latency_ms = 0;
  int active_bitrate_mbps = 0;
  std::string active_device_name;
  std::string active_slot_id;
  std::string active_slot_label;
  std::string active_selected_phone_id = PhoneDiscoveryReceiver::kAutoPhoneId;
  std::string active_connection_transport = kTransportAuto;
  std::optional<PhoneDevice> active_phone;
  std::vector<std::string> available_camera_lenses;
  std::string current_camera_lens;
  double camera_zoom = 1.0;
  double camera_zoom_min = 1.0;
  double camera_zoom_max = 10.0;
  CameraSafety camera_safety;
  LinkMeter link_meter;
  std::atomic<int> bitrate_limit_kbps = 0;
  std::string camera_pro_state = "{}";
  bool camera_torch_available = false;
  bool camera_torch_enabled = false;
  bool camera_status_fetch_pending = false;
  std::string reservation_token;
  std::string reservation_token_phone_id;
  std::string reservation_token_host;
  bool reservation_rebind_pending = false;
  std::chrono::steady_clock::time_point reservation_token_expires_at{};
  uint64_t frames_output = 0;
  uint64_t stale_video_frames = 0;
  uint64_t stale_audio_frames = 0;
  double last_cam_zoom = 1.0;
  std::chrono::steady_clock::time_point last_keyframe_request_at{};
  // Feature #5: NTP control clock sync + per-frame capture-timestamp SEI state.
  std::atomic<uint64_t> clock_sync_generation = 0;
  std::atomic<bool> clock_synced = false;
  std::atomic<int64_t> clock_offset_ns = 0;  // phone_boottime_ns - obs_monotonic_ns
  std::atomic<double> clock_rtt_ms = 0.0;
  std::atomic<int64_t> measured_video_latency_ns = 0;
  std::chrono::steady_clock::time_point last_clock_sync_at{};
  // Feature #1: 1-Click Optical-Acoustic External Mic Auto-Sync state.
  std::atomic<bool> mic_sync_active = false;
  std::atomic<uint64_t> mic_sync_pulse_time_us = 0;
  std::atomic<uint64_t> mic_sync_video_ns = 0;
  std::atomic<uint64_t> mic_sync_audio_ns = 0;
  std::atomic<double> mic_sync_luma_baseline = -1.0;
  std::atomic<float> mic_sync_audio_baseline = 0.0f;
  std::atomic<uint32_t> mic_sync_sample_rate = 48000;
  std::atomic<bool> mic_sync_armed = false;
  std::string mic_sync_audio_source;
  std::string mic_sync_status_msg = "Idle";
  double mic_sync_applied_offset_ms = 0.0;
  // Feature #3: Track active decoded resolution for seamless mid-stream scaling logs.
  int last_decoded_width = 0;
  int last_decoded_height = 0;
  // Dedicated control worker for camera actions & urgent IDR PLI recovery.
  std::shared_ptr<AsyncControlClient> camera_controls =
      std::make_shared<AsyncControlClient>();
  // Separate worker for multi-RTT NTP clock sync & 1.65 s mic calibration so
  // they NEVER starve /keyframe (PLI) or live camera controls.
  std::shared_ptr<AsyncControlClient> sync_controls =
      std::make_shared<AsyncControlClient>();
  // Zero-CPU stream-copy ISO recorder (captures compressed SRT packets directly).
  openstream::iso::IsoRecorder iso_recorder;
  // On-demand low-FPS thumbnail preview for the dock's Recording tab.
  std::atomic<uint64_t> preview_requested_until_ns = 0;
  std::mutex preview_mutex;
  std::vector<uint8_t> preview_rgba;
  int preview_width = 0;
  int preview_height = 0;
  uint64_t preview_generation = 0;
  uint64_t last_preview_capture_ns = 0;
};

// Context registry with UAF mitigation (see comment at forward declaration).
// The map holds shared ownership so a lookup can keep the source alive across
// the lock boundary.
std::map<obs_source_t *, std::shared_ptr<OpenStreamSource>> g_source_contexts;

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
                          std::string *response_body_out = nullptr,
                          std::string *error_body_out = nullptr);
bool send_control_command(const std::string &host, int port,
                          const std::string &path, const std::string &body,
                          std::string *response_body_out = nullptr,
                          std::string *error_body_out = nullptr);
std::optional<PhoneDevice> control_phone(OpenStreamSource *ctx);

std::string tally_body(Tally state, const std::string &token) {
  return std::string("{\"state\":\"") + tally_name(state) +
         "\",\"reservationToken\":\"" + json_escape(token) + "\"}";
}

bool send_tally(const PhoneDevice &phone, Tally state) {
  const auto &host = phone.host;
  const int port = phone.control_port;
  const auto body = tally_body(state, phone.reservation_token);
  return send_control_command(host, port, "/tally", body);
}

// Caller holds tally_mutex. Never target an unreserved/manual SRT address.
void flush_tally_locked(OpenStreamSource *ctx) {
  if (!ctx->tally_phone) return;
  ctx->tally->desired = ctx->desired_tally;
  ctx->tally->flush([&] {
    // Drop queued updates if the media connection ends before they run.
    std::weak_ptr<TallyState> session = ctx->tally;
    return ctx->camera_controls->post([session, phone = *ctx->tally_phone] {
      if (auto tally = session.lock()) {
        tally->deliver([&](Tally state) { return send_tally(phone, state); });
      }
    });
  });
}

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
                          std::string *response_body_out,
                          std::string *error_body_out) {
  if (port < 1 || port > 65535 || body.size() > 8192 || path.empty() || path.front() != '/') {
    return false;
  }
  SocketHandle sock = ::socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
  if (sock == kInvalidSocket) return false;

  int nodelay = 1;
  setsockopt(sock,
             IPPROTO_TCP,
             TCP_NODELAY,
             reinterpret_cast<const char *>(&nodelay),
             sizeof(nodelay));

  const int recv_timeout_ms = (path == "/mic-only") ? 3500 : 1000;
#ifdef _WIN32
  DWORD send_timeout = 1000;
  DWORD recv_timeout = static_cast<DWORD>(recv_timeout_ms);
  setsockopt(sock, SOL_SOCKET, SO_RCVTIMEO, reinterpret_cast<const char *>(&recv_timeout), sizeof(recv_timeout));
  setsockopt(sock, SOL_SOCKET, SO_SNDTIMEO, reinterpret_cast<const char *>(&send_timeout), sizeof(send_timeout));
#else
  timeval send_timeout = {};
  send_timeout.tv_sec = 1;
  timeval recv_timeout = {};
  recv_timeout.tv_sec = recv_timeout_ms / 1000;
  recv_timeout.tv_usec = (recv_timeout_ms % 1000) * 1000;
  setsockopt(sock, SOL_SOCKET, SO_RCVTIMEO, &recv_timeout, sizeof(recv_timeout));
  setsockopt(sock, SOL_SOCKET, SO_SNDTIMEO, &send_timeout, sizeof(send_timeout));
#endif

  sockaddr_in addr = {};
  addr.sin_family = AF_INET;
  addr.sin_port = htons(static_cast<uint16_t>(port));
  if (inet_pton(AF_INET, host.c_str(), &addr.sin_addr) != 1) {
    close_socket(sock);
    return false;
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
  if (header_end == std::string::npos) {
    return false;
  }
  const bool status_ok =
      response.rfind("HTTP/1.1 200 ", 0) == 0 || response.rfind("HTTP/1.0 200 ", 0) == 0;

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
  if (!status_ok || (method != "GET" && !json_bool_value(response_body, "ok").value_or(false))) {
    if (error_body_out != nullptr) {
      *error_body_out = response_body;
    }
    return false;
  }
  if (response_body_out != nullptr) {
    *response_body_out = response_body;
  }
  return true;
}

bool send_control_command(const std::string &host, int port,
                          const std::string &path, const std::string &body,
                          std::string *response_body_out,
                          std::string *error_body_out) {
  return send_control_request(host, port, "POST", path, body, response_body_out, error_body_out);
}

bool apply_mic_only_profile(OpenStreamSource *ctx, const std::string &host, int port,
                            bool audio_only, bool trigger_renegotiate) {
  const std::string body = audio_only ? "{\"enabled\":true}" : "{\"enabled\":false}";
  std::string response_body;
  std::string error_body;
  const bool ok = send_control_command(host, port, "/mic-only", body, &response_body, &error_body);
  const bool applied =
      ok &&
      json_bool_value(response_body, "applied").value_or(true) &&
      json_bool_value(response_body, "micOnly").value_or(audio_only) == audio_only;
  if (applied) {
    if (audio_only && ctx && ctx->source) {
      obs_source_output_video(ctx->source, nullptr);
    }
    if (trigger_renegotiate && ctx) {
      ctx->renegotiate_requested = true;
    }
    blog(LOG_INFO, "[OpenStream] Phone confirmed stream profile: %s",
         audio_only ? "Audio Only" : "Camera + Audio");
    return true;
  }
  const std::string &diag_body = !error_body.empty() ? error_body : response_body;
  const std::string phone_error = json_string_value(diag_body, "error").value_or("");
  // Older OpenStream Android builds (v1.4.0 and earlier) do not implement /mic-only
  // and always stream Camera + Audio. Accept "not found" when video mode is requested
  // so older phones stay compatible, while failing explicitly for Audio Only.
  if (!audio_only && phone_error == "not found") {
    blog(LOG_INFO, "[OpenStream] Phone does not expose /mic-only; assuming Camera + Audio");
    return true;
  }
  const bool requires_foreground =
      json_bool_value(diag_body, "requiresForeground").value_or(false);
  std::string status_message;
  if (audio_only && phone_error == "not found") {
    status_message = "Update OpenStream on phone to use Audio Only";
  } else if (requires_foreground) {
    status_message = !phone_error.empty()
                         ? phone_error
                         : "Reopen OpenStream on phone to restore camera";
  } else if (!phone_error.empty()) {
    status_message = "Profile switch rejected: " + phone_error;
  } else {
    status_message = audio_only
                         ? "Phone did not switch to Audio Only"
                         : "Phone did not restore Camera + Audio";
  }
  blog(LOG_WARNING, "[OpenStream] %s", status_message.c_str());
  if (ctx) {
    set_slot_status(ctx, status_message);
  }
  return false;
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
    ctx->camera_safety = {};
    ctx->link_meter = {};
    ctx->camera_torch_available = false;
    ctx->camera_torch_enabled = false;
    ctx->clock_sync_generation.fetch_add(1, std::memory_order_acq_rel);
    ctx->clock_synced.store(false, std::memory_order_release);
    ctx->clock_offset_ns.store(0, std::memory_order_release);
    ctx->clock_rtt_ms.store(0.0, std::memory_order_release);
    ctx->measured_video_latency_ns.store(0, std::memory_order_release);
    ctx->last_clock_sync_at = std::chrono::steady_clock::time_point{};
    ctx->mic_sync_status_msg = "Idle";
    ctx->last_decoded_width = 0;
    ctx->last_decoded_height = 0;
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
        ctx->selected_phone_id != PhoneDiscoveryReceiver::kAutoPhoneId &&
        ctx->srt_url == "shin:auto") {
      return ctx->phone_discovery.select(ctx->selected_phone_id, ctx->instance_id,
                                         ctx->connection_transport);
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
    ctx->camera_safety = {};
    ctx->link_meter = {};
    ctx->camera_torch_available = false;
    ctx->camera_torch_enabled = false;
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
      ctx->camera_safety = received ? parse_camera_safety(response) : CameraSafety{};
      ctx->link_meter.add(received ? parse_link_sample(response) : std::nullopt);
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
    }
    if (!received) {
      blog(LOG_WARNING, "[OpenStream] Could not fetch camera lens status from active phone");
    }
    // The phone reports the limit it holds, so a reconnect or a lost request
    // corrects itself. Older apps do not report one and are left alone.
    const int limit = ctx->bitrate_limit_kbps.load();
    if (const auto held = json_int_value(response, "bitrateLimitKbps"); held && *held != limit)
      send_control_command(host, port, "/bitrate-limit", "{\"limitKbps\":" + std::to_string(limit) + "}");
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
  if (!accept_receiver_session(response_body, phone)) {
    queue_release_phone(ctx, phone);
    phone.reservation_token.clear();
    return false;
  }
  bool send_audio_only = false;
  {
    std::lock_guard<std::mutex> lock(ctx->settings_mutex);
    ctx->reservation_token = candidate_token;
    ctx->reservation_token_phone_id = phone.instance_id;
    ctx->reservation_token_host = phone.host;
    ctx->reservation_rebind_pending = false;
    ctx->reservation_token_expires_at = std::chrono::steady_clock::now() + kReconnectReservationWindow;
    send_audio_only = ctx->audio_only;
  }
  // Always synchronize the desired profile (both true and false) so a phone
  // with persisted Mic-Only mode restores Camera + Audio when connecting to a
  // video source. If the phone rejects the switch (e.g., backgrounded or missing
  // mic permission), release the reservation and preserve the phone's diagnostic
  // status message instead of starting a mismatched stream.
  if (!apply_mic_only_profile(ctx, phone.host, phone.control_port, send_audio_only,
                              /*trigger_renegotiate=*/false)) {
    queue_release_phone(ctx, phone);
    phone.reservation_token.clear();
    {
      std::lock_guard<std::mutex> lock(ctx->settings_mutex);
      ctx->reservation_token.clear();
      ctx->reservation_token_phone_id.clear();
      ctx->reservation_token_host.clear();
      ctx->reservation_rebind_pending = false;
      ctx->reservation_token_expires_at = std::chrono::steady_clock::time_point{};
    }
    return false;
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
      [host, port, source_instance_id, reservation_token, reset = true]() mutable {
        if (reset) {
          reset = false;
          send_control_command(host, port, "/tally", tally_body(Tally::Off, reservation_token));
        }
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
      return frame->height >= 480 ? VIDEO_CS_709 : VIDEO_CS_601;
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
  return (ctx->stop_requested.load() || ctx->renegotiate_requested.load()) ? 1 : 0;
}

const char *openstream_get_name(void *) {
  return kOpenStreamSourceName;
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
  set_slot_status(ctx, "Offline");
}

struct CachedHwDecodeDevice {
  std::mutex mutex;
  bool probed = false;
  AVHWDeviceType hw_device_type = AV_HWDEVICE_TYPE_NONE;
  AVBufferRef *hw_device_ctx = nullptr;
  const char *hw_device_name = nullptr;

  ~CachedHwDecodeDevice() {
    if (hw_device_ctx) {
      av_buffer_unref(&hw_device_ctx);
    }
  }
};

struct VideoDecoderHwState {
  AVPixelFormat hw_pix_fmt = AV_PIX_FMT_NONE;
  AVHWDeviceType hw_device_type = AV_HWDEVICE_TYPE_NONE;
  std::string hw_device_name;
  bool hw_active = false;
  bool hw_negotiated = false;
};

CachedHwDecodeDevice &shared_hw_decode_device() {
  static CachedHwDecodeDevice cache;
  return cache;
}

bool acquire_cached_hw_device(AVHWDeviceType *out_hw_type,
                              AVBufferRef **out_device_ref,
                              const char **out_name) {
  auto &cache = shared_hw_decode_device();
  std::lock_guard<std::mutex> lock(cache.mutex);
  if (!cache.probed) {
    cache.probed = true;
#ifdef _WIN32
    constexpr AVHWDeviceType kCandidates[] = {AV_HWDEVICE_TYPE_D3D11VA, AV_HWDEVICE_TYPE_CUDA};
#elif defined(__APPLE__)
    constexpr AVHWDeviceType kCandidates[] = {AV_HWDEVICE_TYPE_VIDEOTOOLBOX};
#else
    constexpr AVHWDeviceType kCandidates[] = {AV_HWDEVICE_TYPE_VAAPI, AV_HWDEVICE_TYPE_CUDA};
#endif
    for (const auto candidate_hw : kCandidates) {
      const char *hw_name = av_hwdevice_get_type_name(candidate_hw);
      if (!hw_name) continue;
      AVBufferRef *created = nullptr;
      if (av_hwdevice_ctx_create(&created, candidate_hw, nullptr, nullptr, 0) == 0 && created) {
        cache.hw_device_type = candidate_hw;
        cache.hw_device_ctx = created;
        cache.hw_device_name = hw_name;
        blog(LOG_INFO, "[OpenStream] Cached hardware decode device %s", hw_name);
        break;
      }
    }
  }
  if (!cache.hw_device_ctx) return false;
  AVBufferRef *ref = av_buffer_ref(cache.hw_device_ctx);
  if (!ref) return false;
  *out_hw_type = cache.hw_device_type;
  *out_device_ref = ref;
  *out_name = cache.hw_device_name;
  return true;
}

AVPixelFormat select_video_hw_format(AVCodecContext *ctx, const AVPixelFormat *pix_fmts) {
  auto *hw_state = static_cast<VideoDecoderHwState *>(ctx->opaque);
  if (hw_state && hw_state->hw_pix_fmt != AV_PIX_FMT_NONE) {
    for (const AVPixelFormat *p = pix_fmts; *p != AV_PIX_FMT_NONE; ++p) {
      if (*p == hw_state->hw_pix_fmt) {
        hw_state->hw_negotiated = true;
        return *p;
      }
    }
  }
  if (hw_state) {
    // FFmpeg may retry get_format after a device rejects the codec profile.
    if (hw_state->hw_pix_fmt != AV_PIX_FMT_NONE) {
      blog(LOG_INFO, "[OpenStream] Hardware format unavailable, using software decode");
      hw_state->hw_pix_fmt = AV_PIX_FMT_NONE;
    }
    hw_state->hw_active = false;
    hw_state->hw_negotiated = false;
  }
  for (const AVPixelFormat *p = pix_fmts; *p != AV_PIX_FMT_NONE; ++p) {
    const AVPixFmtDescriptor *desc = av_pix_fmt_desc_get(*p);
    if (desc && !(desc->flags & AV_PIX_FMT_FLAG_HWACCEL)) return *p;
  }
  return AV_PIX_FMT_NONE;
}

bool open_sw_video_decoder_ctx(const AVCodec *decoder,
                               const AVCodecParameters *codecpar,
                               CodecContextPtr *out_ctx) {
  CodecContextPtr codec_ctx(avcodec_alloc_context3(decoder));
  if (!codec_ctx) {
    blog(LOG_WARNING, "[OpenStream] Could not allocate decoder context");
    return false;
  }
  int result = avcodec_parameters_to_context(codec_ctx.get(), codecpar);
  if (result < 0) {
    blog(LOG_WARNING,
         "[OpenStream] Could not copy decoder parameters: %s",
         av_error(result).c_str());
    return false;
  }
  codec_ctx->flags |= AV_CODEC_FLAG_LOW_DELAY;
  codec_ctx->flags2 |= AV_CODEC_FLAG2_FAST;
  // Slice-only threading avoids frame-threading's multi-frame latency penalty
  // while still utilizing multiple CPU cores when slices are present.
  codec_ctx->thread_type = FF_THREAD_SLICE;
  codec_ctx->err_recognition |= AV_EF_CAREFUL | AV_EF_BITSTREAM | AV_EF_BUFFER;
  codec_ctx->error_concealment = FF_EC_GUESS_MVS | FF_EC_DEBLOCK;
  result = avcodec_open2(codec_ctx.get(), decoder, nullptr);
  if (result < 0) {
    blog(LOG_WARNING,
         "[OpenStream] Could not open decoder: %s",
         av_error(result).c_str());
    return false;
  }
  *out_ctx = std::move(codec_ctx);
  return true;
}

bool maybe_request_keyframe(OpenStreamSource *ctx,
                            const char *reason,
                            bool bypass_rate_limit = false) {
  if (!ctx) return false;
  const auto now = std::chrono::steady_clock::now();
  if (!bypass_rate_limit &&
      ctx->last_keyframe_request_at != std::chrono::steady_clock::time_point{} &&
      (now - ctx->last_keyframe_request_at) < kKeyframeRequestMinInterval) {
    return false;
  }
  if (!queue_control_command(ctx, "/keyframe", "{}")) {
    return false;
  }
  ctx->last_keyframe_request_at = now;
  blog(LOG_INFO, "[OpenStream] Requested keyframe from phone (%s)", reason ? reason : "recovery");
  return true;
}

struct OpenStreamCaptureSei {
  uint64_t capture_time_us = 0;
  uint32_t sequence = 0;
  uint32_t flags = 0;
};

// Scans an Annex-B H.264/HEVC access unit for OpenStream's user_data_unregistered
// SEI payload ("OPENSTREAMTSV1\x00\x01") carrying the exact Camera2 capture time.
std::optional<OpenStreamCaptureSei> parse_openstream_capture_sei(const uint8_t *data,
                                                                 size_t size) {
  if (!data || size < 40) return std::nullopt;
  static constexpr uint8_t kUuid[16] = {
      'O', 'P', 'E', 'N', 'S', 'T', 'R', 'E',
      'A', 'M', 'T', 'S', 'V', '1', 0x00, 0x01,
  };
  size_t pos = 0;
  while (pos + 5 < size) {
    size_t start_len = 0;
    if (pos + 4 <= size && data[pos] == 0x00 && data[pos + 1] == 0x00 &&
        data[pos + 2] == 0x00 && data[pos + 3] == 0x01) {
      start_len = 4;
    } else if (data[pos] == 0x00 && data[pos + 1] == 0x00 && data[pos + 2] == 0x01) {
      start_len = 3;
    } else {
      ++pos;
      continue;
    }
    const size_t nal_start = pos + start_len;
    if (nal_start + 2 >= size) break;
    size_t nal_end = nal_start;
    while (nal_end + 3 <= size) {
      if (data[nal_end] == 0x00 && data[nal_end + 1] == 0x00 &&
          (data[nal_end + 2] == 0x01 ||
           (nal_end + 3 < size && data[nal_end + 2] == 0x00 && data[nal_end + 3] == 0x01))) {
        break;
      }
      ++nal_end;
    }
    if (nal_end + 3 > size) nal_end = size;

    const uint8_t h0 = data[nal_start];
    const bool is_h264_sei = (h0 & 0x1fu) == 6u;
    const bool is_hevc_prefix_sei = ((h0 >> 1u) & 0x3fu) == 39u;
    if (is_h264_sei || is_hevc_prefix_sei) {
      const size_t rbsp_offset = nal_start + (is_hevc_prefix_sei ? 2u : 1u);
      if (rbsp_offset < nal_end) {
        std::array<uint8_t, 64> rbsp{};
        size_t r = 0;
        int zeros = 0;
        for (size_t i = rbsp_offset; i < nal_end && r < rbsp.size(); ++i) {
          const uint8_t b = data[i];
          if (zeros >= 2 && b == 0x03) {
            zeros = 0;
            continue;
          }
          rbsp[r++] = b;
          zeros = (b == 0x00) ? (zeros + 1) : 0;
        }
        if (r >= 34 && rbsp[0] == 0x05 && rbsp[1] == 32 &&
            std::memcmp(&rbsp[2], kUuid, 16) == 0) {
          OpenStreamCaptureSei sei{};
          for (int i = 0; i < 8; ++i) {
            sei.capture_time_us = (sei.capture_time_us << 8u) | rbsp[18 + i];
          }
          for (int i = 0; i < 4; ++i) {
            sei.sequence = (sei.sequence << 8u) | rbsp[26 + i];
          }
          for (int i = 0; i < 4; ++i) {
            sei.flags = (sei.flags << 8u) | rbsp[30 + i];
          }
          return sei;
        }
      }
    }
    pos = nal_end;
  }
  return std::nullopt;
}

// Runs a 5-sample NTP-style RTT/offset sync over POST /clock-sync on the phone's
// control channel using the isolated sync_controls worker (never blocks /keyframe).
// Results are scoped to clock_sync_generation so late replies after switching
// phones are discarded cleanly.
bool queue_clock_sync(OpenStreamSource *ctx, bool force = false) {
  if (!ctx || ctx->destroying.load()) return false;
  std::optional<PhoneDevice> phone;
  const auto now = std::chrono::steady_clock::now();
  uint64_t sync_gen = 0;
  {
    std::lock_guard<std::mutex> lock(ctx->settings_mutex);
    if (!force && ctx->last_clock_sync_at != std::chrono::steady_clock::time_point{} &&
        now - ctx->last_clock_sync_at < std::chrono::seconds(10)) {
      return false;
    }
    phone = ctx->active_phone;
    if (!phone.has_value()) return false;
    ctx->last_clock_sync_at = now;
    sync_gen = ctx->clock_sync_generation.load(std::memory_order_acquire);
  }
  const auto owned = lookup_source_context(ctx->source);
  if (!owned) return false;
  const std::string host = phone->host;
  const int port = phone->control_port;
  return owned->sync_controls->post([owned, host, port, sync_gen] {
    int64_t best_rtt_us = INT64_MAX;
    int64_t best_offset_us = 0;
    for (int i = 0; i < 5 && !owned->destroying.load(); ++i) {
      if (owned->clock_sync_generation.load(std::memory_order_acquire) != sync_gen) {
        return;
      }
      const int64_t t1_us = static_cast<int64_t>(os_gettime_ns() / 1000ULL);
      std::ostringstream req;
      req << "{\"t1Us\":" << t1_us << "}";
      std::string response;
      if (!send_control_request(host, port, "POST", "/clock-sync", req.str(), &response)) {
        continue;
      }
      const int64_t t4_us = static_cast<int64_t>(os_gettime_ns() / 1000ULL);
      const auto t2_val = control_json_value(response, "t2Us");
      const auto t3_val = control_json_value(response, "t3Us");
      if (!t2_val.isDouble() || !t3_val.isDouble()) continue;
      const int64_t t2_us = static_cast<int64_t>(t2_val.toDouble());
      const int64_t t3_us = static_cast<int64_t>(t3_val.toDouble());
      const int64_t rtt_us = (t4_us - t1_us) - (t3_us - t2_us);
      if (rtt_us >= 0 && rtt_us < best_rtt_us) {
        best_rtt_us = rtt_us;
        best_offset_us = ((t2_us - t1_us) + (t3_us - t4_us)) / 2;
      }
    }
    if (best_rtt_us != INT64_MAX) {
      std::lock_guard<std::mutex> lock(owned->settings_mutex);
      if (owned->clock_sync_generation.load(std::memory_order_acquire) == sync_gen) {
        owned->clock_offset_ns.store(best_offset_us * 1000LL, std::memory_order_release);
        owned->clock_rtt_ms.store(static_cast<double>(best_rtt_us) / 1000.0,
                                  std::memory_order_release);
        owned->clock_synced.store(true, std::memory_order_release);
        blog(LOG_INFO,
             "[OpenStream] NTP clock sync locked (min RTT=%.2f ms, offset=%.2f ms)",
             static_cast<double>(best_rtt_us) / 1000.0,
             static_cast<double>(best_offset_us) / 1000.0);
      }
    }
  });
}

// Fast 16x16 strided Y-plane mean luma sample (<1 us) used ONLY while 1-click
// external mic optical-acoustic sync calibration is active. Correctly normalizes
// both P010LE (MSB-aligned, >> 8) and YUV420P10LE/I010 (LSB-aligned, >> 2).
double sample_frame_mean_luma(const AVFrame *frame) {
  if (!frame || !frame->data[0] || frame->width <= 0 || frame->height <= 0 ||
      frame->linesize[0] <= 0) {
    return -1.0;
  }
  const int step_x = std::max(1, frame->width / 16);
  const int step_y = std::max(1, frame->height / 16);
  const bool is_p010 = frame->format == AV_PIX_FMT_P010LE;
  const bool is_i010 = frame->format == AV_PIX_FMT_YUV420P10LE;
  double sum = 0.0;
  int count = 0;
  for (int y = step_y / 2; y < frame->height; y += step_y) {
    const uint8_t *row = frame->data[0] + y * frame->linesize[0];
    for (int x = step_x / 2; x < frame->width; x += step_x) {
      if (is_p010) {
        uint16_t px = 0;
        std::memcpy(&px, row + x * 2, 2);
        sum += static_cast<double>(px >> 8u);
      } else if (is_i010) {
        uint16_t px = 0;
        std::memcpy(&px, row + x * 2, 2);
        sum += static_cast<double>((px >> 2u) & 0xffu);
      } else {
        sum += static_cast<double>(row[x]);
      }
      ++count;
    }
  }
  return count > 0 ? sum / static_cast<double>(count) : -1.0;
}

// Matched 1 kHz Goertzel narrowband detector across all active planar float32
// audio channels. Rejects arbitrary voice/desk bumps and latches OBS's exact
// audio sample timestamp (audio_data->timestamp) rather than callback wake time.
void external_mic_audio_capture_cb(void *param,
                                   obs_source_t *,
                                   const struct audio_data *audio_data,
                                   bool muted) {
  auto *ctx = static_cast<OpenStreamSource *>(param);
  if (!ctx || muted || !audio_data || !audio_data->data[0] || audio_data->frames == 0) return;
  if (!ctx->mic_sync_active.load(std::memory_order_acquire)) return;

  int active_channels = 0;
  for (int ch = 0; ch < MAX_AV_PLANES; ++ch) {
    if (audio_data->data[ch]) ++active_channels;
  }
  if (active_channels <= 0) return;

  const uint32_t count = std::min<uint32_t>(audio_data->frames, 1024u);
  const double sr = static_cast<double>(
      std::max<uint32_t>(8000u, ctx->mic_sync_sample_rate.load(std::memory_order_relaxed)));
  const double omega = 2.0 * 3.14159265358979323846 * 1000.0 / sr;
  const double coeff = 2.0 * std::cos(omega);
  double s1 = 0.0, s2 = 0.0, total_energy = 0.0;
  const double inv_ch = 1.0 / static_cast<double>(active_channels);

  for (uint32_t i = 0; i < count; ++i) {
    double mono = 0.0;
    for (int ch = 0; ch < MAX_AV_PLANES; ++ch) {
      if (audio_data->data[ch]) {
        mono += static_cast<double>(reinterpret_cast<const float *>(audio_data->data[ch])[i]);
      }
    }
    mono *= inv_ch;
    total_energy += mono * mono;
    const double s0 = mono + coeff * s1 - s2;
    s2 = s1;
    s1 = s0;
  }
  const double tone_power = std::max(0.0, s1 * s1 + s2 * s2 - coeff * s1 * s2);
  const double tone_rms = std::sqrt(tone_power) / static_cast<double>(count);
  const double broadband_rms = std::sqrt(total_energy / static_cast<double>(count));
  const float metric = static_cast<float>(tone_rms);

  if (!ctx->mic_sync_armed.load(std::memory_order_acquire)) {
    const float prev = ctx->mic_sync_audio_baseline.load(std::memory_order_relaxed);
    const float next = prev <= 0.0f ? metric : (prev * 0.8f + metric * 0.2f);
    ctx->mic_sync_audio_baseline.store(next, std::memory_order_relaxed);
    return;
  }
  if (ctx->mic_sync_audio_ns.load(std::memory_order_acquire) != 0) return;
  const float base = ctx->mic_sync_audio_baseline.load(std::memory_order_relaxed);
  // Require both strong 1 kHz tone above baseline AND tonal purity (>35% of broadband RMS).
  if (tone_rms > std::max(0.025, static_cast<double>(base) * 5.0) &&
      broadband_rms > 0.01 &&
      (tone_rms / broadband_rms) > 0.35) {
    const uint64_t sample_ts = audio_data->timestamp != 0 ? audio_data->timestamp : os_gettime_ns();
    uint64_t expected = 0;
    ctx->mic_sync_audio_ns.compare_exchange_strong(
        expected, sample_ts, std::memory_order_acq_rel);
  }
}

bool open_video_decoder(AVFormatContext *format_ctx,
                        int *video_stream_index,
                        CodecContextPtr *decoder_ctx,
                        VideoDecoderHwState *hw_state = nullptr,
                        bool stream_info_ready = false,
                        bool audio_only_expected = false) {
  if (!stream_info_ready) {
    const int stream_result = avformat_find_stream_info(format_ctx, nullptr);
    if (stream_result < 0) {
      blog(LOG_WARNING,
           "[OpenStream] Could not read stream info: %s",
           av_error(stream_result).c_str());
      return false;
    }
  }

  const int best_stream = av_find_best_stream(
      format_ctx, AVMEDIA_TYPE_VIDEO, -1, -1, nullptr, 0);
  if (best_stream < 0) {
    if (!audio_only_expected) {
      blog(LOG_INFO,
           "[OpenStream] No video stream found in SRT input: %s",
           av_error(best_stream).c_str());
    }
    *video_stream_index = -1;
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

  const char *codec_name = avcodec_get_name(stream->codecpar->codec_id);
  if (hw_state) {
    *hw_state = VideoDecoderHwState{};
    AVHWDeviceType hw_dev_kind = AV_HWDEVICE_TYPE_NONE;
    AVBufferRef *hw_dev_ref = nullptr;
    const char *hw_dev_name = nullptr;
    if (acquire_cached_hw_device(&hw_dev_kind, &hw_dev_ref, &hw_dev_name)) {
      AVPixelFormat matched_hw_fmt = AV_PIX_FMT_NONE;
      for (int i = 0;; ++i) {
        const AVCodecHWConfig *config = avcodec_get_hw_config(decoder, i);
        if (!config) break;
        if ((config->methods & AV_CODEC_HW_CONFIG_METHOD_HW_DEVICE_CTX) &&
            config->device_type == hw_dev_kind) {
          matched_hw_fmt = config->pix_fmt;
          break;
        }
      }
      if (matched_hw_fmt != AV_PIX_FMT_NONE) {
        CodecContextPtr codec_ctx(avcodec_alloc_context3(decoder));
        if (codec_ctx &&
            avcodec_parameters_to_context(codec_ctx.get(), stream->codecpar) >= 0) {
          hw_state->hw_pix_fmt = matched_hw_fmt;
          hw_state->hw_device_type = hw_dev_kind;
          hw_state->hw_device_name = hw_dev_name ? hw_dev_name : "";
          codec_ctx->hw_device_ctx = hw_dev_ref;
          hw_dev_ref = nullptr;
          codec_ctx->opaque = hw_state;
          codec_ctx->get_format = select_video_hw_format;
          codec_ctx->flags |= AV_CODEC_FLAG_LOW_DELAY;
          codec_ctx->flags2 |= AV_CODEC_FLAG2_FAST;
          codec_ctx->thread_type = FF_THREAD_SLICE;
          codec_ctx->err_recognition |= AV_EF_CAREFUL | AV_EF_BITSTREAM | AV_EF_BUFFER;
          codec_ctx->error_concealment = FF_EC_GUESS_MVS | FF_EC_DEBLOCK;
          if (avcodec_open2(codec_ctx.get(), decoder, nullptr) == 0) {
            hw_state->hw_active = true;
            blog(LOG_INFO,
                 "[OpenStream] Opened hardware video decoder %s for codec %s",
                 hw_state->hw_device_name.c_str(),
                 codec_name ? codec_name : "unknown");
            *video_stream_index = best_stream;
            *decoder_ctx = std::move(codec_ctx);
            return true;
          }
          *hw_state = VideoDecoderHwState{};
        }
      }
      if (hw_dev_ref) {
        av_buffer_unref(&hw_dev_ref);
      }
    }
  }

  blog(LOG_INFO,
       "[OpenStream] Hardware decode %s; using software FF_THREAD_SLICE decode (codec=%s)",
       hw_state ? "unavailable" : "disabled",
       codec_name ? codec_name : "unknown");
  CodecContextPtr codec_ctx;
  if (!open_sw_video_decoder_ctx(decoder, stream->codecpar, &codec_ctx)) {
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

  if (ctx->last_decoded_width != width || ctx->last_decoded_height != height) {
    if (ctx->last_decoded_width > 0 && ctx->last_decoded_height > 0) {
      blog(LOG_INFO,
           "[OpenStream] Seamless mid-stream resolution transition: %dx%d -> %dx%d",
           ctx->last_decoded_width,
           ctx->last_decoded_height,
           width,
           height);
    }
    ctx->last_decoded_width = width;
    ctx->last_decoded_height = height;
  }

  // Feature #1: Optical flash detector (runs ONLY during active 1-click mic sync).
  if (ctx->mic_sync_active.load(std::memory_order_acquire)) {
    const double mean_y = sample_frame_mean_luma(decoded_frame);
    if (mean_y >= 0.0) {
      if (!ctx->mic_sync_armed.load(std::memory_order_acquire)) {
        const double prev = ctx->mic_sync_luma_baseline.load(std::memory_order_relaxed);
        const double next = prev < 0.0 ? mean_y : (prev * 0.8 + mean_y * 0.2);
        ctx->mic_sync_luma_baseline.store(next, std::memory_order_relaxed);
      } else if (ctx->mic_sync_video_ns.load(std::memory_order_acquire) == 0) {
        const double base = ctx->mic_sync_luma_baseline.load(std::memory_order_relaxed);
        // Require a crisp optical flash: either a +30 luma jump over baseline, or
        // hitting solid white (>= 235) from a non-saturated baseline (< 220).
        if (base >= 0.0 && ((mean_y - base) >= 30.0 || (base < 220.0 && mean_y >= 235.0))) {
          uint64_t expected = 0;
          ctx->mic_sync_video_ns.compare_exchange_strong(
              expected, os_gettime_ns(), std::memory_order_acq_rel);
        }
      }
    }
  }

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
      decoded_frame->linesize[0] > 0 && decoded_frame->linesize[1] > 0 && decoded_frame->linesize[2] > 0;
  const bool can_output_nv12 =
      source_format == AV_PIX_FMT_NV12 && decoded_frame->data[0] && decoded_frame->data[1] &&
      decoded_frame->linesize[0] > 0 && decoded_frame->linesize[1] > 0;
  const bool can_output_i010 = source_format == AV_PIX_FMT_YUV420P10LE &&
      decoded_frame->data[0] && decoded_frame->data[1] && decoded_frame->data[2] &&
      decoded_frame->linesize[0] > 0 && decoded_frame->linesize[1] > 0 && decoded_frame->linesize[2] > 0;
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

void maybe_capture_preview_thumbnail(OpenStreamSource *ctx,
                                     const AVFrame *decoded_frame,
                                     SwsContextPtr *preview_sws_ctx) {
  if (!ctx || !decoded_frame || !preview_sws_ctx) return;
  const uint64_t now_ns = os_gettime_ns();
  if (now_ns > ctx->preview_requested_until_ns.load(std::memory_order_relaxed)) {
    return;
  }
  constexpr uint64_t kPreviewMinIntervalNs = 200'000'000ULL;  // ~5 FPS max
  if (ctx->last_preview_capture_ns != 0 &&
      now_ns - ctx->last_preview_capture_ns < kPreviewMinIntervalNs) {
    return;
  }
  const int src_w = decoded_frame->width;
  const int src_h = decoded_frame->height;
  const AVPixelFormat src_fmt = static_cast<AVPixelFormat>(decoded_frame->format);
  if (src_w <= 0 || src_h <= 0 || src_fmt == AV_PIX_FMT_NONE) return;

  constexpr int kMaxPreviewW = 320;
  constexpr int kMaxPreviewH = 180;
  int dst_w = src_w;
  int dst_h = src_h;
  if (dst_w > kMaxPreviewW) {
    dst_h = static_cast<int>(static_cast<int64_t>(dst_h) * kMaxPreviewW / dst_w);
    dst_w = kMaxPreviewW;
  }
  if (dst_h > kMaxPreviewH) {
    dst_w = static_cast<int>(static_cast<int64_t>(dst_w) * kMaxPreviewH / dst_h);
    dst_h = kMaxPreviewH;
  }
  dst_w = std::max(16, dst_w & ~1);
  dst_h = std::max(16, dst_h & ~1);

  SwsContext *prev_sws = preview_sws_ctx->release();
  SwsContext *sws = sws_getCachedContext(
      prev_sws, src_w, src_h, src_fmt, dst_w, dst_h, AV_PIX_FMT_RGBA,
      SWS_FAST_BILINEAR, nullptr, nullptr, nullptr);
  preview_sws_ctx->reset(sws);
  if (!sws) return;

  const int dst_stride = dst_w * 4;
  std::vector<uint8_t> rgba(static_cast<size_t>(dst_stride) * static_cast<size_t>(dst_h));
  uint8_t *dst_data[4] = {rgba.data(), nullptr, nullptr, nullptr};
  int dst_linesize[4] = {dst_stride, 0, 0, 0};
  const int scaled = sws_scale(
      sws, decoded_frame->data, decoded_frame->linesize, 0, src_h, dst_data, dst_linesize);
  if (scaled != dst_h) return;

  ctx->last_preview_capture_ns = now_ns;
  std::lock_guard<std::mutex> lock(ctx->preview_mutex);
  ctx->preview_rgba = std::move(rgba);
  ctx->preview_width = dst_w;
  ctx->preview_height = dst_h;
  ++ctx->preview_generation;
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

const char *live_decode_status(AVHWDeviceType type) {
  switch (type) {
    case AV_HWDEVICE_TYPE_D3D11VA: return "Live - HW (D3D11VA)";
    case AV_HWDEVICE_TYPE_VAAPI: return "Live - HW (VA-API)";
    case AV_HWDEVICE_TYPE_CUDA: return "Live - HW (CUDA)";
    case AV_HWDEVICE_TYPE_VIDEOTOOLBOX: return "Live - HW (VideoToolbox)";
    default: return "Live - SW";
  }
}

uint64_t decode_packets(OpenStreamSource *ctx,
                        AVFormatContext *format_ctx,
                        int video_stream_index,
                        CodecContextPtr *video_decoder_ctx_ptr,
                        VideoDecoderHwState *video_hw_state,
                        int audio_stream_index,
                        AVCodecContext *audio_decoder_ctx,
                        uint64_t *audio_frames_out = nullptr) {
  PacketPtr packet(av_packet_alloc());
  FramePtr frame(av_frame_alloc());
  FramePtr sw_frame(av_frame_alloc());
  FramePtr audio_frame(av_frame_alloc());
  if (!packet || !frame || !sw_frame || !audio_frame ||
      ((!video_decoder_ctx_ptr || !*video_decoder_ctx_ptr) && !audio_decoder_ctx)) {
    blog(LOG_WARNING, "[OpenStream] Could not allocate decode packet/frame");
    return 0;
  }

  AVCodecContext *video_decoder_ctx = video_decoder_ctx_ptr ? video_decoder_ctx_ptr->get() : nullptr;
  SwsContextPtr sws_ctx(nullptr);
  SwsContextPtr preview_sws_ctx(nullptr);
  std::vector<uint8_t> bgra_buffer;
  AVStream *video_stream = video_stream_index >= 0
                               ? format_ctx->streams[video_stream_index]
                               : nullptr;
  AVStream *audio_stream = audio_stream_index >= 0
                               ? format_ctx->streams[audio_stream_index]
                               : nullptr;
  ctx->iso_recorder.on_stream_opened(video_stream, audio_stream);
  struct IsoStreamGuard {
    openstream::iso::IsoRecorder &recorder;
    ~IsoStreamGuard() { recorder.on_stream_closed(); }
  } iso_stream_guard{ctx->iso_recorder};
  bool skipped_hidden_video_decode = false;
  // One clock preserves the shared MPEG-TS A/V epoch. Gap observations are
  // tracked per stream inside MediaClock so interleaved audio/video frames do
  // not look like timestamp rewinds.
  MediaClock media_clock;
  uint64_t video_frames_output = 0;
  uint64_t audio_frames_output = 0;
  uint64_t consecutive_stale_video = 0;
  constexpr uint64_t kStaleVideoReanchorThreshold = 10;
  BufferRefPtr cached_hw_frames_ctx(nullptr);
  std::unique_ptr<AVPixelFormat, decltype(&av_free)> cached_formats(nullptr, av_free);
  AVHWDeviceType reported_device = AV_HWDEVICE_TYPE_NONE;
  int consecutive_hw_errors = 0;
  constexpr int kHwFallbackErrorThreshold = 3;
  // Zero-tear / zero-glitch reference-chain gate:
  // Start waiting for a clean IDR; on ANY packet corruption or decode error,
  // flush decoder buffers, quarantine the immediately following video packet
  // (FFmpeg's MPEG-TS parser can propagate corruption flags one buffered access
  // unit early), hold OBS's last crisp frame, and fire an immediate PLI keyframe.
  bool awaiting_clean_keyframe = true;
  bool keyframe_candidate_pending = false;
  bool quarantine_next_video_packet = false;
  uint64_t decoder_epoch = 0;
  uint64_t last_video_out_ns = 0;
  std::map<int64_t, uint64_t> sei_capture_by_pts;
  int64_t keyframe_candidate_pts = AV_NOPTS_VALUE;
  uint64_t audio_clock_ns = 0;

  const auto select_hw_transfer_format = [&](const AVFrame *hw_frame) -> AVPixelFormat {
    if (!hw_frame || !hw_frame->hw_frames_ctx) return AV_PIX_FMT_NONE;
    // Cache capabilities per pool, but check precision and HDR on every frame.
    if (!cached_hw_frames_ctx || hw_frame->hw_frames_ctx->data != cached_hw_frames_ctx->data) {
      AVPixelFormat *formats = nullptr;
      if (av_hwframe_transfer_get_formats(hw_frame->hw_frames_ctx,
                                          AV_HWFRAME_TRANSFER_DIRECTION_FROM,
                                          &formats, 0) < 0) return AV_PIX_FMT_NONE;
      cached_formats.reset(formats);
      cached_hw_frames_ctx.reset(av_buffer_ref(hw_frame->hw_frames_ctx));
    }
    const auto *pool = reinterpret_cast<const AVHWFramesContext *>(hw_frame->hw_frames_ctx->data);
    const auto *desc = av_pix_fmt_desc_get(pool->sw_format);
    return openstream::choose_transfer_format(cached_formats.get(), desc ? desc->comp[0].depth : 0,
                                              hw_frame->color_trc);
  };

  const auto invalidate_video_chain = [&](const char *reason, bool immediate_pli = false) {
    av_frame_unref(frame.get());
    av_frame_unref(sw_frame.get());
    const bool newly_invalidated = !awaiting_clean_keyframe || keyframe_candidate_pending;
    if (newly_invalidated && video_decoder_ctx) {
      avcodec_flush_buffers(video_decoder_ctx);
      ++decoder_epoch;
    }
    awaiting_clean_keyframe = true;
    keyframe_candidate_pending = false;
    keyframe_candidate_pts = AV_NOPTS_VALUE;
    sei_capture_by_pts.clear();
    maybe_request_keyframe(ctx, reason, immediate_pli || newly_invalidated);
  };

  const auto fallback_to_sw_decoder = [&](const char *reason, bool force = false) -> bool {
    if (!video_hw_state || !video_hw_state->hw_active) return false;
    if (!force && ++consecutive_hw_errors < kHwFallbackErrorThreshold) {
      return false;
    }
    blog(LOG_WARNING,
         "[OpenStream] Hardware decode failed (%s); switching live to software FF_THREAD_SLICE decode",
         reason ? reason : "unknown");
    const AVCodec *sw_codec = avcodec_find_decoder(video_stream->codecpar->codec_id);
    if (!sw_codec) return false;
    CodecContextPtr sw_ctx;
    if (!open_sw_video_decoder_ctx(sw_codec, video_stream->codecpar, &sw_ctx)) {
      return false;
    }
    av_frame_unref(frame.get());
    av_frame_unref(sw_frame.get());
    *video_decoder_ctx_ptr = std::move(sw_ctx);
    video_decoder_ctx = video_decoder_ctx_ptr->get();
    video_hw_state->hw_active = false;
    video_hw_state->hw_negotiated = false;
    video_hw_state->hw_pix_fmt = AV_PIX_FMT_NONE;
    cached_hw_frames_ctx.reset();
    cached_formats.reset();
    keyframe_candidate_pts = AV_NOPTS_VALUE;
    sei_capture_by_pts.clear();
    consecutive_hw_errors = 0;
    awaiting_clean_keyframe = true;
    keyframe_candidate_pending = false;
    ++decoder_epoch;
    maybe_request_keyframe(ctx, "hw-to-sw fallback", true);
    return true;
  };

  const auto drain_video = [&]() -> int {
    if (!video_decoder_ctx) return 0;
    while (!ctx->stop_requested.load() && !ctx->renegotiate_requested.load()) {
      const int result = avcodec_receive_frame(video_decoder_ctx, frame.get());
      if (result == AVERROR(EAGAIN) || result == AVERROR_EOF) {
        return 0;
      }
      if (result < 0) {
        blog(LOG_WARNING,
             "[OpenStream] Could not decode frame: %s",
             av_error(result).c_str());
        if (fallback_to_sw_decoder("receive_frame error")) {
          return 0;
        }
        invalidate_video_chain("receive_frame error");
        return 0;
      }
      if ((frame->flags & AV_FRAME_FLAG_CORRUPT) != 0 || frame->decode_error_flags != 0) {
        invalidate_video_chain("corrupt decoded frame");
        return 0;
      }

      AVFrame *frame_to_output = frame.get();
      if (frame->hw_frames_ctx != nullptr ||
          (video_hw_state && video_hw_state->hw_active && video_hw_state->hw_negotiated &&
           frame->format == video_hw_state->hw_pix_fmt)) {
        const AVPixelFormat transfer_fmt = select_hw_transfer_format(frame.get());
        av_frame_unref(sw_frame.get());
        if (transfer_fmt != AV_PIX_FMT_NONE) {
          sw_frame->format = transfer_fmt;
        }
        const int transfer_res =
            transfer_fmt == AV_PIX_FMT_NONE
                ? AVERROR(EINVAL)
                : av_hwframe_transfer_data(sw_frame.get(), frame.get(), 0);
        if (transfer_res < 0 || av_frame_copy_props(sw_frame.get(), frame.get()) < 0) {
          av_frame_unref(sw_frame.get());
          av_frame_unref(frame.get());
          if (fallback_to_sw_decoder("hwframe transfer error", true)) {
            return 0;
          }
          invalidate_video_chain("hwframe transfer error");
          return 0;
        }
        frame_to_output = sw_frame.get();
      }
      consecutive_hw_errors = 0;
      if (keyframe_candidate_pending) {
        const bool verified_keyframe =
            (frame_to_output->flags & AV_FRAME_FLAG_KEY) != 0 ||
            frame_to_output->pict_type == AV_PICTURE_TYPE_I ||
            (keyframe_candidate_pts != AV_NOPTS_VALUE &&
             frame_to_output->pts == keyframe_candidate_pts);
        if (!verified_keyframe) {
          if (frame_to_output == sw_frame.get()) av_frame_unref(sw_frame.get());
          av_frame_unref(frame.get());
          continue;
        }
        awaiting_clean_keyframe = false;
        keyframe_candidate_pending = false;
        keyframe_candidate_pts = AV_NOPTS_VALUE;
      }

      // Feature #5: Look up exact per-frame Camera2 capture SEI matched by frame PTS.
      uint64_t frame_sei_capture_us = 0;
      if (frame_to_output->pts != AV_NOPTS_VALUE) {
        const auto sei_it = sei_capture_by_pts.find(frame_to_output->pts);
        if (sei_it != sei_capture_by_pts.end()) {
          frame_sei_capture_us = sei_it->second;
          sei_capture_by_pts.erase(sei_capture_by_pts.begin(), std::next(sei_it));
        }
      }
      const uint64_t now_ns = os_gettime_ns();
      uint64_t out_timestamp_ns = now_ns;
      const int64_t lat_ns = ctx->measured_video_latency_ns.load(std::memory_order_acquire);
      if (ctx->clock_synced.load(std::memory_order_acquire) &&
          frame_sei_capture_us > 0 && lat_ns > 0) {
        const int64_t obs_capture_ns =
            static_cast<int64_t>(frame_sei_capture_us) * 1000LL -
            ctx->clock_offset_ns.load(std::memory_order_acquire);
        const int64_t aligned_ns = obs_capture_ns + lat_ns;
        const int64_t drift_ns = aligned_ns - static_cast<int64_t>(now_ns);
        if (drift_ns >= -35'000'000LL && drift_ns <= 35'000'000LL && aligned_ns > 0) {
          out_timestamp_ns = static_cast<uint64_t>(aligned_ns);
        }
      }
      if (last_video_out_ns != 0 && out_timestamp_ns <= last_video_out_ns) {
        const uint64_t nudged = last_video_out_ns + 1'000'000ULL;
        if (nudged > now_ns + 40'000'000ULL) {
          if (frame_to_output == sw_frame.get()) {
            av_frame_unref(sw_frame.get());
          }
          av_frame_unref(frame.get());
          continue;
        }
        out_timestamp_ns = nudged;
      }
      if (output_decoded_frame(ctx,
                               video_decoder_ctx,
                               frame_to_output,
                               out_timestamp_ns,
                               &sws_ctx,
                               &bgra_buffer)) {
        maybe_capture_preview_thumbnail(ctx, frame_to_output, &preview_sws_ctx);
        last_video_out_ns = out_timestamp_ns;
        ++video_frames_output;
        const auto device = frame_to_output == sw_frame.get() && video_hw_state
                                ? video_hw_state->hw_device_type : AV_HWDEVICE_TYPE_NONE;
        if (video_frames_output == 1 || device != reported_device) {
          reported_device = device;
          set_slot_status(ctx, live_decode_status(device));
        }
        if (video_frames_output == 1) {
          queue_clock_sync(ctx, true);
        } else if (video_frames_output % 300 == 0) {
          queue_clock_sync(ctx, false);
        }
      }
      if (frame_to_output == sw_frame.get()) {
        av_frame_unref(sw_frame.get());
      }
      av_frame_unref(frame.get());
    }
    return AVERROR_EXIT;
  };

  const auto drain_audio = [&]() -> int {
    if (!audio_decoder_ctx) return 0;
    while (!ctx->stop_requested.load() && !ctx->renegotiate_requested.load()) {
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

      // Sample-continuous audio timeline prevents wireless burst clicks/crackles,
      // re-anchoring cleanly if network stalls cause >80 ms drift from live clock.
      const uint64_t now_ns = os_gettime_ns();
      const uint64_t frame_duration_ns =
          static_cast<uint64_t>(audio_frame->nb_samples) * 1'000'000'000ULL /
          static_cast<uint64_t>(sample_rate);
      if (audio_clock_ns == 0 ||
          (now_ns > audio_clock_ns && now_ns - audio_clock_ns > 80'000'000ULL) ||
          (audio_clock_ns > now_ns && audio_clock_ns - now_ns > 80'000'000ULL)) {
        audio_clock_ns = now_ns;
      }

      struct obs_source_audio obs_audio = {};
      obs_audio.samples_per_sec = sample_rate;
      obs_audio.frames = static_cast<uint32_t>(audio_frame->nb_samples);
      obs_audio.timestamp = audio_clock_ns;
      audio_clock_ns += frame_duration_ns;
      obs_audio.format = obs_format;
      obs_audio.speakers = speakers;
      for (int i = 0; i < MAX_AV_PLANES && audio_frame->data[i]; i++) {
        obs_audio.data[i] = audio_frame->data[i];
      }

      obs_source_output_audio(ctx->source, &obs_audio);
      ++audio_frames_output;
      if (!video_decoder_ctx && audio_frames_output == 1) {
        set_slot_status(ctx, "Live (Audio Only)");
      }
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

  while (!ctx->stop_requested.load() && !ctx->renegotiate_requested.load()) {
    const int read_result = av_read_frame(format_ctx, packet.get());
    if (read_result == AVERROR_EXIT &&
        (ctx->stop_requested.load() || ctx->renegotiate_requested.load())) {
      break;
    }
    if (read_result == AVERROR(EAGAIN)) {
      std::this_thread::sleep_for(std::chrono::milliseconds(1));
      continue;
    }
    if (read_result < 0) {
      blog(LOG_INFO,
           "[OpenStream] SRT input ended or disconnected: %s",
           av_error(read_result).c_str());
      break;
    }

    if (video_decoder_ctx && packet->stream_index == video_stream_index) {
      if ((packet->flags & AV_PKT_FLAG_CORRUPT) == 0) {
        ctx->iso_recorder.push_packet(packet.get(), true);
      }
      const bool preview_wanted =
          os_gettime_ns() <=
          ctx->preview_requested_until_ns.load(std::memory_order_relaxed);
      const bool skip_hidden_decode =
          ctx->source && ctx->iso_recorder.should_skip_hidden_decode() &&
          !obs_source_showing(ctx->source) && !preview_wanted;
      if (skip_hidden_decode) {
        skipped_hidden_video_decode = true;
        av_packet_unref(packet.get());
        continue;
      }
      if (skipped_hidden_video_decode) {
        skipped_hidden_video_decode = false;
        invalidate_video_chain("source became visible", true);
      }
      if ((packet->flags & AV_PKT_FLAG_CORRUPT) != 0) {
        quarantine_next_video_packet = true;
        invalidate_video_chain("corrupt video packet");
        av_packet_unref(packet.get());
        continue;
      }
      if (quarantine_next_video_packet) {
        quarantine_next_video_packet = false;
        // Allow a clean recovery IDR arriving right after a corrupt packet to
        // pass immediately instead of waiting for another GOP.
        if ((packet->flags & AV_PKT_FLAG_KEY) == 0) {
          av_packet_unref(packet.get());
          continue;
        }
      }
      if (awaiting_clean_keyframe && !keyframe_candidate_pending) {
        if ((packet->flags & AV_PKT_FLAG_KEY) == 0) {
          maybe_request_keyframe(ctx, "waiting for clean keyframe");
          av_packet_unref(packet.get());
          continue;
        }
        keyframe_candidate_pending = true;
        keyframe_candidate_pts = packet->pts;
      }
      // Feature #5: Extract per-frame Camera2 capture timestamp from SEI NAL and
      // bind it to packet->pts so decoded frames always read their own SEI.
      if (const auto sei = parse_openstream_capture_sei(
              packet->data, static_cast<size_t>(std::max(0, packet->size)))) {
        if (packet->pts != AV_NOPTS_VALUE) {
          if (sei_capture_by_pts.size() >= 32) {
            sei_capture_by_pts.erase(sei_capture_by_pts.begin());
          }
          sei_capture_by_pts[packet->pts] = sei->capture_time_us;
        }
        if (ctx->clock_synced.load(std::memory_order_acquire) && sei->capture_time_us > 0) {
          const int64_t obs_capture_ns =
              static_cast<int64_t>(sei->capture_time_us) * 1000LL -
              ctx->clock_offset_ns.load(std::memory_order_acquire);
          const int64_t obs_now_ns = static_cast<int64_t>(os_gettime_ns());
          const int64_t latency_ns = obs_now_ns - obs_capture_ns;
          if (latency_ns >= 10'000'000LL && latency_ns <= 2'000'000'000LL) {
            const int64_t prev = ctx->measured_video_latency_ns.load(std::memory_order_relaxed);
            const int64_t smoothed = prev <= 0 ? latency_ns : (prev * 7 + latency_ns) / 8;
            ctx->measured_video_latency_ns.store(smoothed, std::memory_order_release);
          }
        }
      }
      const uint64_t epoch_before = decoder_epoch;
      int result = avcodec_send_packet(video_decoder_ctx, packet.get());
      if (result == AVERROR(EAGAIN)) {
        const int drain_result = drain_video();
        if (decoder_epoch != epoch_before) {
          // Decoder flushed or fell back during drain: re-evaluate clean-keyframe gate.
          if ((packet->flags & AV_PKT_FLAG_KEY) != 0) {
            keyframe_candidate_pending = true;
            result = avcodec_send_packet(video_decoder_ctx, packet.get());
          } else {
            av_packet_unref(packet.get());
            continue;
          }
        } else if (drain_result >= 0) {
          result = avcodec_send_packet(video_decoder_ctx, packet.get());
        } else {
          result = drain_result;
        }
      }
      if (result < 0 && fallback_to_sw_decoder("send_packet error")) {
        if ((packet->flags & AV_PKT_FLAG_KEY) != 0) {
          keyframe_candidate_pending = true;
          result = avcodec_send_packet(video_decoder_ctx, packet.get());
        } else {
          result = 0;
        }
      }
      av_packet_unref(packet.get());
      if (result < 0) {
        blog(LOG_WARNING,
             "[OpenStream] Could not send packet to decoder: %s",
             av_error(result).c_str());
        invalidate_video_chain("send_packet error");
        continue;
      }
      drain_video();
    } else if (audio_stream_index >= 0 && packet->stream_index == audio_stream_index) {
      if ((packet->flags & AV_PKT_FLAG_CORRUPT) == 0) {
        ctx->iso_recorder.push_packet(packet.get(), false);
      }
      if (!audio_decoder_ctx) {
        av_packet_unref(packet.get());
        continue;
      }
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
  if (audio_frames_out != nullptr) {
    *audio_frames_out = audio_frames_output;
  }
  return video_frames_output;
}

void openstream_worker(OpenStreamSource *ctx, std::string base_srt_url, std::string selected_phone_id,
                       std::string connection_transport) {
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
      set_slot_status(ctx, connection_transport == kTransportUsb    ? "Waiting for USB phone"
                           : connection_transport == kTransportWifi ? "Waiting for Wi-Fi phone"
                                                                    : "Waiting");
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
            effective_phone_id, ctx->instance_id, connection_transport, deprioritized_phone_id);
        const auto attempt_now = std::chrono::steady_clock::now();
        if (phone.has_value() && fallback_for_phone_id == phone->instance_id) {
          // USB-only sources never fail over to the phone's Wi-Fi route.
          if (connection_transport == kTransportAuto) {
            apply_fallback_route(*phone, attempt_now);
          }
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
        const int poll_ms = !reconnect_phone_id.empty() ? 200 : 500;
        std::this_thread::sleep_for(std::chrono::milliseconds(poll_ms));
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
      int configured_latency_ms = 120;
      {
        std::lock_guard<std::mutex> lock(ctx->settings_mutex);
        configured_latency_ms = ctx->latency_ms;
      }
      // FFmpeg's libsrt protocol expects latency in MICROSECONDS, not ms!
      const int effective_latency_ms = std::clamp(
          std::max(phone->latency_ms, configured_latency_ms), kMinLatencyMs, kMaxLatencyMs);
      srt_url = "srt://" + phone->host + ":" + std::to_string(phone->port) +
                "?mode=caller&latency=" + std::to_string(static_cast<int64_t>(effective_latency_ms) * 1000LL);
      // Distinguish control-OK vs media-blocked: reserve can succeed on TCP
      // 9101 while SRT 9100 is firewalled/isolated. Surface the media target
      // so "Reserved" is diagnosable instead of stuck.
      set_slot_status(ctx, "Reserved — waiting for SRT media to " + phone->host + ":" +
                               std::to_string(phone->port));
      blog(LOG_INFO,
           "[OpenStream] Connecting source to phone %s at %s (control OK; waiting for media)",
           phone->name.c_str(),
           srt_url.c_str());
    } else {
      set_active_phone(ctx, std::nullopt);
      set_slot_status(ctx, "Waiting for manual phone connection");
      // Manual URL stores user-facing milliseconds in ctx->srt_url; convert to
      // microseconds for FFmpeg's libsrt protocol right before opening.
      const size_t lat_pos = srt_url.find("latency=");
      if (lat_pos != std::string::npos) {
        int manual_ms = 120;
        const size_t val_start = lat_pos + 8;
        const size_t val_end = srt_url.find('&', val_start);
        const std::string raw = srt_url.substr(val_start, val_end == std::string::npos ? std::string::npos : val_end - val_start);
        const auto parsed = std::from_chars(raw.data(), raw.data() + raw.size(), manual_ms);
        if (parsed.ec == std::errc{} && manual_ms > 0 && manual_ms <= kMaxLatencyMs) {
          srt_url.replace(val_start, raw.size(), std::to_string(static_cast<int64_t>(manual_ms) * 1000LL));
        }
      }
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

    AVDictionary *options = nullptr;
    // Keep the first IDR read by the bounded stream-info probe. On a
    // non-seekable input it cannot be replayed if the control path is down.
    av_dict_set(&options, "flags", "low_delay", 0);
    // Compact probesize (64 KB) + 250 ms analyzeduration locks onto low-bandwidth
    // streams 4x faster than 256 KB while reliably detecting both video and AAC audio.
    av_dict_set(&options, "probesize", "65536", 0);
    av_dict_set(&options, "analyzeduration", "250000", 0);
    av_dict_set(&options, "fpsprobesize", "0", 0);
    av_dict_set(&options, "max_delay", "0", 0);
    av_dict_set(&options, "flush_packets", "1", 0);
    av_dict_set_int(&options, "timeout", kSrtIoTimeoutUs, 0);
    av_dict_set_int(&options, "connect_timeout", kSrtConnectTimeoutMs, 0);
    // Wireless & low-signal SRT receiver tuning: periodic NAKs, reorder
    // tolerance, late-packet drop, retransmit headroom, WMM VI priority, and
    // generous receive buffers for 4K USB bursts.
    av_dict_set(&options, "tlpktdrop", "1", 0);
    av_dict_set(&options, "nakreport", "1", 0);
    av_dict_set_int(&options, "oheadbw", 30, 0);
    av_dict_set_int(&options, "lossmaxttl", 10, 0);
    av_dict_set_int(&options, "iptos", 0x88, 0);
    av_dict_set_int(&options, "rcvbuf", 4 * 1024 * 1024, 0);

    ctx->renegotiate_requested = false;
    blog(LOG_INFO,
         "[OpenStream] Opening Android stream at %s",
         srt_url.c_str());
    const AVInputFormat *mpegts_input = av_find_input_format("mpegts");
    int result =
        avformat_open_input(&raw_format_ctx, srt_url.c_str(), mpegts_input, &options);
    av_dict_free(&options);
    if (result < 0) {
      if (!ctx->stop_requested.load()) {
        const bool renegotiating = ctx->renegotiate_requested.exchange(false);
        blog(LOG_WARNING,
             "[OpenStream] Could not open SRT input: %s",
             av_error(result).c_str());
        avformat_close_input(&raw_format_ctx);
        if (reserved_phone.has_value()) {
          if (!renegotiating && is_usb_phone(*reserved_phone)) {
            fallback_for_phone_id = reserved_phone->instance_id;
          }
          hold_phone_for_reconnect(reserved_phone);
          if (renegotiating) {
            set_slot_status(ctx, "Switching stream profile");
          } else {
            set_slot_status(ctx, "Reconnecting");
          }
          set_active_phone(ctx, reserved_phone);
        } else {
          set_active_phone(ctx, std::nullopt);
        }
        std::this_thread::sleep_for(std::chrono::milliseconds(renegotiating ? 150 : 250));
        continue;
      }
      avformat_close_input(&raw_format_ctx);
      break;
    }

    FormatContextPtr format_ctx(raw_format_ctx);
    raw_format_ctx = nullptr;
    ctx->phone_connected = true;
    bool expect_audio_only = false;
    {
      std::lock_guard<std::mutex> lock(ctx->settings_mutex);
      expect_audio_only = ctx->audio_only;
    }
    set_slot_status(ctx, expect_audio_only ? "Receiving audio" : "Receiving video");
    ctx->stale_video_frames = 0;
    ctx->stale_audio_frames = 0;

    const int stream_info_result = avformat_find_stream_info(format_ctx.get(), nullptr);
    int video_stream_index = -1;
    // Declare VideoDecoderHwState BEFORE video_decoder_ctx so codec_ctx->opaque
    // outlives avcodec_free_context() on every scope exit.
    VideoDecoderHwState video_hw_state;
    CodecContextPtr video_decoder_ctx;
    int audio_stream_index = -1;
    CodecContextPtr audio_decoder_ctx;
    ctx->last_keyframe_request_at = std::chrono::steady_clock::time_point{};
    if (stream_info_result >= 0) {
      open_video_decoder(format_ctx.get(), &video_stream_index, &video_decoder_ctx,
                         ctx->active_hardware_decode ? &video_hw_state : nullptr,
                         /*stream_info_ready=*/true, expect_audio_only);
      open_audio_decoder(format_ctx.get(), &audio_stream_index, &audio_decoder_ctx);
    } else {
      blog(LOG_WARNING,
           "[OpenStream] Could not read stream info: %s",
           av_error(stream_info_result).c_str());
    }

    const bool has_video = video_stream_index >= 0 && video_decoder_ctx != nullptr;
    const bool has_audio = audio_stream_index >= 0 && audio_decoder_ctx != nullptr;
    if (!has_video && !has_audio) {
      ctx->phone_connected = false;
      const bool renegotiating = ctx->renegotiate_requested.exchange(false);
      {
        std::lock_guard<std::mutex> lock(ctx->settings_mutex);
        ctx->reservation_token_expires_at =
            std::chrono::steady_clock::now() + kReconnectReservationWindow;
      }
      if (reserved_phone.has_value()) {
        hold_phone_for_reconnect(reserved_phone);
        if (renegotiating) {
          set_slot_status(ctx, "Switching stream profile");
        } else {
          set_slot_status(ctx, "Reconnecting");
        }
        set_active_phone(ctx, reserved_phone);
      } else {
        set_active_phone(ctx, std::nullopt);
      }
      if (!ctx->stop_requested.load()) {
        std::this_thread::sleep_for(std::chrono::milliseconds(renegotiating ? 150 : 250));
        continue;
      }
      break;
    }

    if (has_video) {
      // Request an immediate IDR frame on stream open/reconnect so OBS locks onto
      // clean video right away without waiting up to 2-4 seconds for the next GOP.
      maybe_request_keyframe(ctx, "decoder opened", true);
      const AVCodecParameters *codecpar =
          format_ctx->streams[video_stream_index]->codecpar;
      blog(LOG_INFO,
           "[OpenStream] Receiving %dx%d video stream codec=%s%s",
           codecpar->width,
           codecpar->height,
           avcodec_get_name(codecpar->codec_id),
           has_audio ? " + audio" : "");
    } else {
      obs_source_output_video(ctx->source, nullptr);
      set_slot_status(ctx, "Receiving audio");
      const AVCodecParameters *audio_par =
          format_ctx->streams[audio_stream_index]->codecpar;
      blog(LOG_INFO,
           "[OpenStream] Receiving audio-only stream codec=%s, %d Hz, %d ch",
           avcodec_get_name(audio_par->codec_id),
           audio_par->sample_rate,
           audio_par->ch_layout.nb_channels);
    }

    {
      std::lock_guard<std::mutex> lock(ctx->tally_mutex);
      ctx->tally_phone = reserved_phone;
      ctx->tally = std::make_shared<TallyState>();
      flush_tally_locked(ctx);
    }
    uint64_t reconnect_attempt_audio_frames = 0;
    const uint64_t reconnect_attempt_video_frames =
        decode_packets(ctx, format_ctx.get(), video_stream_index, &video_decoder_ctx,
                       &video_hw_state, audio_stream_index, audio_decoder_ctx.get(),
                       &reconnect_attempt_audio_frames);
    {
      std::lock_guard<std::mutex> lock(ctx->tally_mutex);
      // A reconnect holds its reservation. Normal stop resets in the urgent release.
      if (!ctx->stop_requested.load() && ctx->tally_phone) {
        ctx->camera_controls->post([phone = *ctx->tally_phone] {
          send_tally(phone, Tally::Off);
        });
      }
      ctx->tally.reset();
      ctx->tally_phone.reset();
    }
    ctx->phone_connected = false;
    const bool renegotiating = ctx->renegotiate_requested.exchange(false);
    {
      std::lock_guard<std::mutex> lock(ctx->settings_mutex);
      ctx->reservation_token_expires_at =
          std::chrono::steady_clock::now() + kReconnectReservationWindow;
    }
    if (reconnect_attempt_video_frames >= kReconnectRecoveryVideoFrames) {
      reset_reconnect_episode();
    } else if (!has_video && reconnect_attempt_audio_frames >= kReconnectRecoveryVideoFrames) {
      reset_reconnect_episode();
    }
    if (!ctx->stop_requested.load()) {
      hold_phone_for_reconnect(reserved_phone);
      if (renegotiating) {
        set_slot_status(ctx, "Switching stream profile");
      } else {
        set_slot_status(ctx, "Reconnecting");
      }
      blog(LOG_INFO, "[OpenStream] Holding %s for %s",
           ctx->slot_label.c_str(),
           renegotiating ? "profile switch" : "reconnect");
      std::this_thread::sleep_for(std::chrono::milliseconds(renegotiating ? 150 : 250));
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
  bool hardware_decode = true;
  int latency_ms = 120;
  int bitrate_mbps = kDefaultBitrateMbps;
  std::string source_name;
  std::string instance_id;
  std::string slot_id;
  std::string slot_label;
  std::string pairing_url;
  std::string selected_phone_id;
  std::string connection_transport;
  {
    std::lock_guard<std::mutex> lock(ctx->settings_mutex);
    srt_url = ctx->srt_url;
    connection_transport = ctx->connection_transport;
    listener_port = ctx->listener_port;
    hardware_decode = ctx->hardware_decode;
    latency_ms = ctx->latency_ms;
    bitrate_mbps = ctx->bitrate_mbps;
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
      ctx->active_hardware_decode == hardware_decode &&
      ctx->active_latency_ms == latency_ms &&
      ctx->active_bitrate_mbps == bitrate_mbps &&
      ctx->active_device_name == source_name &&
      ctx->active_slot_id == slot_id &&
      ctx->active_slot_label == slot_label &&
      ctx->active_selected_phone_id == selected_phone_id &&
      ctx->active_connection_transport == connection_transport;
  if (same_active_config && ctx->listener_running.load() && ctx->worker.joinable() &&
      !ctx->stop_requested.load()) {
    return;
  }

  openstream_stop_worker(ctx);

  ctx->active_srt_url = srt_url;
  ctx->active_listener_port = listener_port;
  ctx->active_hardware_decode = hardware_decode;
  ctx->active_latency_ms = latency_ms;
  ctx->active_bitrate_mbps = bitrate_mbps;
  ctx->active_device_name = source_name;
  ctx->active_slot_id = slot_id;
  ctx->active_slot_label = slot_label;
  ctx->active_selected_phone_id = selected_phone_id;
  ctx->active_connection_transport = connection_transport;
  ctx->clock_sync_generation.fetch_add(1, std::memory_order_acq_rel);
  ctx->clock_synced.store(false, std::memory_order_release);
  ctx->clock_offset_ns.store(0, std::memory_order_release);
  ctx->measured_video_latency_ns.store(0, std::memory_order_release);
  ctx->last_clock_sync_at = std::chrono::steady_clock::time_point{};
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
  ctx->worker = std::thread(openstream_worker, ctx, srt_url, selected_phone_id,
                            connection_transport);
}

void openstream_update(void *data, obs_data_t *settings) {
  auto *ctx = static_cast<OpenStreamSource *>(data);
  ctx->discovery.set_phone_address(obs_data_get_string(settings, "phone_address"));
  bool should_start = false;
  bool audio_only_changed = false;
  bool next_audio_only = false;
  bool previous_audio_only = false;
  std::optional<PhoneDevice> active_phone_for_mic;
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
    const char *decode = obs_data_get_string(settings, "hardware_decode");
    ctx->hardware_decode = !decode || std::strcmp(decode, "off") != 0;
    ctx->latency_ms = std::clamp(
        static_cast<int>(obs_data_get_int(settings, "latency_ms")), kMinLatencyMs, kMaxLatencyMs);
    ctx->bitrate_mbps = std::clamp(
        static_cast<int>(obs_data_get_int(settings, "bitrate_mbps")),
        kMinBitrateMbps,
        kMaxBitrateMbps);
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
    ctx->connection_transport =
        normalize_transport(obs_data_get_string(settings, "connection_transport"));
    const char *profile_raw = obs_data_get_string(settings, "stream_profile");
    next_audio_only = (profile_raw && std::string(profile_raw) == "audio_only");
    if (next_audio_only != ctx->audio_only) {
      previous_audio_only = ctx->audio_only;
      ctx->audio_only = next_audio_only;
      audio_only_changed = true;
      active_phone_for_mic = ctx->active_phone;
    }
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
  if (audio_only_changed && active_phone_for_mic.has_value()) {
    const std::string host = active_phone_for_mic->host;
    const int port = active_phone_for_mic->control_port;
    const auto owned_ctx = lookup_source_context_by_raw(ctx);
    const bool queued = ctx->camera_controls->post(
        [owned_ctx, host, port, next_audio_only, previous_audio_only] {
          if (!owned_ctx) return;
          const bool ok = apply_mic_only_profile(
              owned_ctx.get(), host, port, next_audio_only,
              /*trigger_renegotiate=*/true);
          if (!ok) {
            bool reverted = false;
            {
              std::lock_guard<std::mutex> lock(owned_ctx->settings_mutex);
              if (owned_ctx->audio_only == next_audio_only) {
                owned_ctx->audio_only = previous_audio_only;
                reverted = true;
              }
            }
            if (reverted && owned_ctx->source && !owned_ctx->destroying.load()) {
              obs_data_t *current_settings = obs_source_get_settings(owned_ctx->source);
              if (current_settings) {
                obs_data_set_string(
                    current_settings, "stream_profile",
                    previous_audio_only ? "audio_only" : "video");
                obs_data_release(current_settings);
              }
            }
          }
        });
    if (!queued) {
      blog(LOG_WARNING, "[OpenStream] Profile switch dropped: control queue is full or stopping");
      {
        std::lock_guard<std::mutex> lock(ctx->settings_mutex);
        if (ctx->audio_only == next_audio_only) {
          ctx->audio_only = previous_audio_only;
        }
        ctx->slot_status = "Profile switch busy; try again";
      }
      obs_data_set_string(settings, "stream_profile", previous_audio_only ? "audio_only" : "video");
      obs_data_set_string(settings, "slot_status", "Profile switch busy; try again");
    }
  }
  if (should_start) {
    queue_lifecycle_request(lookup_source_context_by_raw(ctx), true);
  } else {
    queue_lifecycle_request(lookup_source_context_by_raw(ctx), false);
  }
}

void *openstream_create(obs_data_t *settings, obs_source_t *source) {
  auto shared = std::make_shared<OpenStreamSource>();
  OpenStreamSource *ctx = shared.get();
  ctx->source = source;
  // Disable OBS's hidden async video frame buffer (~100-300 ms lag) so every
  // decoded frame renders on the very next compositor tick for tight mic sync.
  if (ctx->source) {
    obs_source_set_async_unbuffered(ctx->source, true);
  }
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
  ctx->iso_recorder.shutdown();
  ctx->phone_discovery.stop();
  ctx->camera_controls->stop();
  ctx->sync_controls->stop();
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
  obs_data_set_default_string(settings, "connection_transport", kTransportAuto);
  obs_data_set_default_string(settings, "stream_profile", "video");
  obs_data_set_default_string(settings, "phone_target_hint", "Open OpenStream on your phone to pair");
  obs_data_set_default_string(settings, "pairing_hint", "Open OpenStream on your phone and choose this OBS computer over Wi-Fi or USB tethering.");
  obs_data_set_default_string(settings, "pairing_url", "shin://connect");
  obs_data_set_default_bool(settings, "show_advanced", false);
  obs_data_set_default_string(settings, "hardware_decode", "auto");
  obs_data_set_default_bool(settings, "manual_receive", false);
  obs_data_set_default_int(settings, "listener_port", kDefaultListenerPort);
  obs_data_set_default_int(settings, "latency_ms", kDefaultLatencyMs);
  obs_data_set_default_int(settings, "bitrate_mbps", kDefaultBitrateMbps);
  obs_data_set_default_double(settings, "cam_zoom", 1.0);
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

  obs_property_t *transport_list = obs_properties_add_list(
      slot_group, "connection_transport", "Connect over", OBS_COMBO_TYPE_LIST, OBS_COMBO_FORMAT_STRING);
  obs_property_list_add_string(transport_list, "Automatic (USB first, Wi-Fi backup)", kTransportAuto);
  obs_property_list_add_string(transport_list, "USB cable only", kTransportUsb);
  obs_property_list_add_string(transport_list, "Wi-Fi only", kTransportWifi);
  obs_property_set_long_description(
      transport_list,
      "USB needs a USB data cable and USB tethering turned on in Android Settings. "
      "Automatic uses USB when the phone is plugged in and falls back to Wi-Fi.");

  obs_property_t *profile_list = obs_properties_add_list(
      slot_group, "stream_profile", "Stream profile", OBS_COMBO_TYPE_LIST, OBS_COMBO_FORMAT_STRING);
  obs_property_list_add_string(profile_list, "Camera + Audio (Video)", "video");
  obs_property_list_add_string(profile_list, "Audio Only (Mic Only)", "audio_only");
  obs_property_set_long_description(
      profile_list,
      "Audio Only turns off the phone camera and streams only the phone microphone in the background.");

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

  auto *decode = obs_properties_add_list(slot_group, "hardware_decode", "Hardware decode",
                                          OBS_COMBO_TYPE_LIST, OBS_COMBO_FORMAT_STRING);
  obs_property_list_add_string(decode, "Auto", "auto");
  obs_property_list_add_string(decode, "Off", "off");
  obs_property_set_long_description(decode, "Auto uses the GPU when available and falls back to software decoding.");
  obs_properties_add_group(props, "slot_setup", "1. Camera", OBS_GROUP_NORMAL, slot_group);

  obs_properties_t *advanced_group = obs_properties_create();
  obs_properties_add_bool(advanced_group, "listener_enabled", "Enable camera connection");
  auto *manual_receive = obs_properties_add_bool(
      advanced_group, "manual_receive", "Receive manual connection from phone");
  obs_property_set_long_description(manual_receive,
      "Enable only when discovery fails. Apply these settings, then enter this computer's IPv4 address and SRT port in the phone's manual connection settings. Camera controls remain on the phone in this mode.");
  obs_property_t *phone_address = obs_properties_add_text(
      advanced_group, "phone_address", "Phone address (if not found)", OBS_TEXT_DEFAULT);
  obs_property_set_long_description(phone_address,
      "OpenStream finds phones by itself. If a hotspot blocks that, enter the phone's IPv4 address from Settings, Phone check in the app.");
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
      obs_properties_add_int_slider(
          advanced_group, "latency_ms", "SRT latency (ms)", kMinLatencyMs, kMaxLatencyMs, 10);
  obs_property_int_set_suffix(latency, " ms");
  obs_property_set_long_description(
      latency, "Higher values (200-500 ms) absorb weak Wi-Fi jitter; lower values (40-80 ms) minimize delay on LAN/USB.");
  obs_property_t *bitrate =
      obs_properties_add_int_slider(advanced_group,
                                    "bitrate_mbps",
                                    "Expected bitrate (Mbps)",
                                    kMinBitrateMbps,
                                    kMaxBitrateMbps,
                                    1);
  obs_property_int_set_suffix(bitrate, " Mbps");
  obs_property_set_long_description(bitrate, "Used in discovery so the phone can tune stream quality.");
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

void openstream_set_tally(obs_source_t *source, Tally state) {
  const auto owned = lookup_source_context(source);
  if (!owned) return;
  std::lock_guard<std::mutex> lock(owned->tally_mutex);
  owned->desired_tally = state;
  flush_tally_locked(owned.get());
}

namespace {
struct PresetTarget {
  std::weak_ptr<OpenStreamSource> source;
  PhoneDevice phone;

  bool active() const {
    auto ctx = source.lock();
    if (!ctx || ctx->destroying) return false;
    std::lock_guard<std::mutex> lock(ctx->settings_mutex);
    const auto &current = ctx->active_phone;
    return current && current->instance_id == phone.instance_id &&
           current->host == phone.host && current->control_port == phone.control_port;
  }

  QJsonObject status() const {
    std::string body;
    if (!active() || !send_control_request(phone.host, phone.control_port, "GET", "/status", "", &body) ||
        body.size() > 8192) return {};
    return QJsonDocument::fromJson(QByteArray::fromStdString(body)).object();
  }

  bool post(const char *path, const QJsonObject &data) const {
    return active() && send_control_command(phone.host, phone.control_port, path,
        QJsonDocument(data).toJson(QJsonDocument::Compact).toStdString());
  }
};

template <typename Fn>
bool queue_preset(obs_source_t *source, Fn work) {
  return forward_to_camera(source, [&](const std::shared_ptr<OpenStreamSource> &ctx) {
    if (!ctx || ctx->destroying) return false;
    std::lock_guard<std::mutex> lock(ctx->settings_mutex);
    if (!ctx->active_phone) return false;
    return ctx->camera_controls->post([target = PresetTarget{ctx, *ctx->active_phone}, work] {
      work(target);
    });
  });
}
}  // namespace

QFuture<QJsonObject> openstream_capture_preset(obs_source_t *source) {
  auto promise = std::make_shared<QPromise<QJsonObject>>();
  promise->start();
  auto future = promise->future();
  if (!queue_preset(source, [promise](const PresetTarget &target) {
        promise->addResult(camera_presets::snapshot(target.status()));
        promise->finish();
      })) {
    promise->finish();
  }
  return future;
}

std::optional<QFuture<camera_presets::ApplyResult>> openstream_apply_preset(
    obs_source_t *source, const QJsonObject &preset, camera_presets::Scope scope,
    camera_presets::Generation::Ticket ticket) {
  if (!camera_presets::valid(preset)) return std::nullopt;
  auto promise = std::make_shared<QPromise<camera_presets::ApplyResult>>();
  promise->start();
  auto future = promise->future();
  if (!queue_preset(source, [preset, scope, ticket, promise](const PresetTarget &target) {
        const auto result = camera_presets::apply(target, preset, scope, ticket, [] {
          std::this_thread::sleep_for(std::chrono::milliseconds(150));
        });
        if (result == camera_presets::ApplyResult::Partial || result == camera_presets::ApplyResult::Failed)
          blog(LOG_WARNING, "[OpenStream] Could not apply all camera settings to %s", target.phone.name.c_str());
        promise->addResult(result);
        promise->finish();
      })) return std::nullopt;
  return future;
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
    {
      std::lock_guard<std::mutex> lock(owned->settings_mutex);
      if (owned->srt_url != "shin:auto" || std::strcmp(phone_id, PhoneDiscoveryReceiver::kAutoPhoneId) == 0 ||
          !owned->phone_discovery.select(phone_id, owned->instance_id,
                                        owned->connection_transport)) {
        return false;
      }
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

const char *openstream_camera_phones_json(obs_source_t *source) {
  thread_local std::string value;
  value = "[]";
  forward_to_camera(source, [&](const std::shared_ptr<OpenStreamSource> &owned) {
    if (!owned) return 0;
    std::string transport;
    std::string instance_id;
    {
      std::lock_guard<std::mutex> lock(owned->settings_mutex);
      transport = owned->connection_transport;
      instance_id = owned->instance_id;
    }
    const auto now = std::chrono::steady_clock::now();
    QJsonArray phones;
    for (const PhoneDevice &phone : owned->phone_discovery.devices()) {
      QJsonObject entry;
      entry.insert("id", QString::fromUtf8(phone.instance_id.c_str()));
      entry.insert("name", QString::fromUtf8(phone.name.c_str()));
      entry.insert("usb", is_usb_phone(phone));
      entry.insert("wifi", phone_has_wifi_route(phone, now));
      entry.insert("hotspot", phone.hotspot);
      entry.insert("busy", phone.busy && phone.reserved_by != instance_id);
      entry.insert("match", phone_matches_transport(phone, transport, now));
      phones.append(entry);
    }
    value = QJsonDocument(phones).toJson(QJsonDocument::Compact).toStdString();
    return 0;
  });
  return value.c_str();
}

bool openstream_set_camera_transport(obs_source_t *source, const char *transport) {
  if (!transport) return false;
  const std::string normalized = normalize_transport(transport);
  if (normalized != transport) return false;
  return forward_to_camera(source, [&](const std::shared_ptr<OpenStreamSource> &owned) {
    if (!owned) return false;
    {
      std::lock_guard<std::mutex> lock(owned->settings_mutex);
      if (owned->srt_url != "shin:auto") return false;
      if (owned->connection_transport == normalized) return true;
      owned->connection_transport = normalized;
    }
    if (!owned->source) return true;
    obs_data_t *settings = obs_source_get_settings(owned->source);
    if (!settings) return true;
    obs_data_set_string(settings, "connection_transport", normalized.c_str());
    // update() re-queues the lifecycle; a running worker restarts with the
    // new transport because it is part of the active config snapshot.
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
    return true;
  });
}

OpenStreamConnectionStatus openstream_camera_connection_status(obs_source_t *source) {
  return forward_to_camera(source, [](const std::shared_ptr<OpenStreamSource> &owned) {
    OpenStreamConnectionStatus status;
    if (!owned) return status;
    std::lock_guard<std::mutex> lock(owned->settings_mutex);
    status.enabled = owned->enabled;
    status.receiving = status.enabled && owned->phone_connected.load();
    status.manual = owned->srt_url != "shin:auto";
    status.message = owned->slot_status;
    status.transport = owned->connection_transport;
    if (owned->active_phone) {
      status.phone = owned->active_phone->name;
      status.phone_transport =
          owned->active_phone->hotspot ? "hotspot" : owned->active_phone->transport;
    }
    return status;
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

CameraSafety openstream_camera_safety(obs_source_t *source) {
  return forward_to_camera(source, [&](const std::shared_ptr<OpenStreamSource> &owned) -> CameraSafety {
    if (!owned) return {};
    std::lock_guard<std::mutex> lock(owned->settings_mutex);
    return owned->camera_safety;
  });
}

CameraLink openstream_camera_link(obs_source_t *source) {
  return forward_to_camera(source, [](const std::shared_ptr<OpenStreamSource> &owned) -> CameraLink {
    if (!owned) return {};
    std::lock_guard<std::mutex> lock(owned->settings_mutex);
    return owned->link_meter.link;
  });
}

void openstream_set_bitrate_limit(obs_source_t *source, int kbps) {
  forward_to_camera(source, [kbps](const std::shared_ptr<OpenStreamSource> &owned) {
    if (owned) owned->bitrate_limit_kbps = kbps;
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

bool openstream_calibrate_external_mic_sync(obs_source_t *source,
                                            const char *audio_source_name) {
  const auto owned = lookup_source_context(source);
  if (!owned || owned->destroying.load()) return false;
  if (!audio_source_name || audio_source_name[0] == '\0') return false;

  std::optional<PhoneDevice> phone;
  uint64_t sync_gen = 0;
  {
    std::lock_guard<std::mutex> lock(owned->settings_mutex);
    phone = owned->active_phone;
    if (!phone.has_value() || owned->mic_sync_active.load(std::memory_order_acquire)) {
      return false;
    }
    sync_gen = owned->clock_sync_generation.load(std::memory_order_acquire);
    owned->mic_sync_audio_source = audio_source_name;
    owned->mic_sync_status_msg = "Measuring optical flash + 1 kHz chirp...";
  }

  obs_source_t *audio_source = obs_get_source_by_name(audio_source_name);
  if (!audio_source) {
    std::lock_guard<std::mutex> lock(owned->settings_mutex);
    owned->mic_sync_status_msg = "External audio source not found";
    return false;
  }

  // Owning RAII guard guarantees callback detachment and obs_source_release()
  // EVEN IF the queued task is discarded on source teardown (zero UAF!).
  struct AudioCaptureGuard {
    obs_source_t *src = nullptr;
    std::shared_ptr<OpenStreamSource> ctx;
    AudioCaptureGuard(obs_source_t *s, std::shared_ptr<OpenStreamSource> c)
        : src(s), ctx(std::move(c)) {
      obs_source_add_audio_capture_callback(src, external_mic_audio_capture_cb, ctx.get());
    }
    ~AudioCaptureGuard() {
      if (src && ctx) {
        obs_source_remove_audio_capture_callback(src, external_mic_audio_capture_cb, ctx.get());
        ctx->mic_sync_active.store(false, std::memory_order_release);
        ctx->mic_sync_armed.store(false, std::memory_order_release);
      }
      if (src) {
        obs_source_release(src);
      }
    }
  };

  uint32_t sample_rate = 48000;
  if (audio_t *audio_out = obs_get_audio()) {
    const uint32_t sr = audio_output_get_sample_rate(audio_out);
    if (sr >= 8000 && sr <= 192000) sample_rate = sr;
  }
  owned->mic_sync_sample_rate.store(sample_rate, std::memory_order_relaxed);
  owned->mic_sync_pulse_time_us.store(0, std::memory_order_release);
  owned->mic_sync_video_ns.store(0, std::memory_order_release);
  owned->mic_sync_audio_ns.store(0, std::memory_order_release);
  owned->mic_sync_luma_baseline.store(-1.0, std::memory_order_release);
  owned->mic_sync_audio_baseline.store(0.0f, std::memory_order_release);
  owned->mic_sync_armed.store(false, std::memory_order_release);
  owned->mic_sync_active.store(true, std::memory_order_release);

  auto guard = std::make_shared<AudioCaptureGuard>(audio_source, owned);
  const std::string host = phone->host;
  const int port = phone->control_port;
  const std::string target_name(audio_source_name);

  // Run on dedicated sync_controls worker so calibration never blocks /keyframe or camera controls.
  const bool queued = owned->sync_controls->post([guard, host, port, target_name, sync_gen] {
    const auto &owned = guard->ctx;
    // Capture 150 ms of ambient video luma + 1 kHz mic noise floor before pulsing.
    std::this_thread::sleep_for(std::chrono::milliseconds(150));
    if (owned->clock_sync_generation.load(std::memory_order_acquire) != sync_gen) return;
    owned->mic_sync_armed.store(true, std::memory_order_release);

    std::string response;
    const bool pulsed = send_control_request(
        host, port, "POST", "/sync-pulse", R"({"durationMs":80})", &response);
    if (!pulsed) {
      std::lock_guard<std::mutex> lock(owned->settings_mutex);
      owned->mic_sync_status_msg = "Phone did not acknowledge sync pulse";
      return;
    }
    const auto pulse_val = control_json_value(response, "pulseTimeUs");
    if (pulse_val.isDouble() && pulse_val.toDouble() > 0.0) {
      owned->mic_sync_pulse_time_us.store(
          static_cast<uint64_t>(pulse_val.toDouble()), std::memory_order_release);
    }

    const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(1500);
    while (!owned->destroying.load() && std::chrono::steady_clock::now() < deadline) {
      if (owned->mic_sync_video_ns.load(std::memory_order_acquire) != 0 &&
          owned->mic_sync_audio_ns.load(std::memory_order_acquire) != 0) {
        break;
      }
      std::this_thread::sleep_for(std::chrono::milliseconds(10));
    }

    const uint64_t t_vid = owned->mic_sync_video_ns.load(std::memory_order_acquire);
    const uint64_t t_mic = owned->mic_sync_audio_ns.load(std::memory_order_acquire);
    const int64_t sei_lat_ns = owned->measured_video_latency_ns.load(std::memory_order_acquire);

    std::lock_guard<std::mutex> lock(owned->settings_mutex);
    if (owned->clock_sync_generation.load(std::memory_order_acquire) != sync_gen) {
      return;
    }
    if (t_vid != 0 && t_mic != 0 && t_vid >= t_mic &&
        (t_vid - t_mic) <= 1'200'000'000ULL) {
      const int64_t offset_ns = static_cast<int64_t>(t_vid - t_mic);
      obs_source_set_sync_offset(guard->src, offset_ns);
      owned->mic_sync_applied_offset_ms = static_cast<double>(offset_ns) / 1'000'000.0;
      std::ostringstream msg;
      msg << "Synced " << target_name << " to +"
          << static_cast<int>(std::llround(owned->mic_sync_applied_offset_ms))
          << " ms (optical + 1 kHz chirp)";
      owned->mic_sync_status_msg = msg.str();
      blog(LOG_INFO, "[OpenStream] %s", owned->mic_sync_status_msg.c_str());
    } else {
      std::ostringstream msg;
      if (t_mic == 0) {
        msg << "1 kHz chirp not detected on " << target_name << " (check mic volume)";
      } else if (t_vid == 0) {
        msg << "Optical flash not detected in video";
      } else {
        msg << "Invalid sync delta; retry in quieter room";
      }
      if (sei_lat_ns > 0) {
        msg << " · live delay ~" << static_cast<int>(std::llround(sei_lat_ns / 1'000'000.0)) << " ms";
      }
      owned->mic_sync_status_msg = msg.str();
      blog(LOG_WARNING, "[OpenStream] External mic auto-sync not applied: %s",
           owned->mic_sync_status_msg.c_str());
    }
  });
  return queued;
}

const char *openstream_camera_sync_status(obs_source_t *source) {
  thread_local std::string payload;
  payload = "{}";
  forward_to_camera(source, [&](const std::shared_ptr<OpenStreamSource> &owned) {
    if (!owned) return;
    std::lock_guard<std::mutex> lock(owned->settings_mutex);
    const double lat_ms =
        static_cast<double>(owned->measured_video_latency_ns.load(std::memory_order_acquire)) /
        1'000'000.0;
    const double rtt_ms = owned->clock_rtt_ms.load(std::memory_order_acquire);
    const bool synced = owned->clock_synced.load(std::memory_order_acquire);
    const bool active = owned->mic_sync_active.load(std::memory_order_acquire);
    QJsonObject obj;
    obj.insert("active", active);
    obj.insert("clockSynced", synced);
    obj.insert("clockRttMs", rtt_ms);
    obj.insert("measuredLatencyMs", lat_ms);
    obj.insert("appliedOffsetMs", owned->mic_sync_applied_offset_ms);
    obj.insert("audioSource", QString::fromStdString(owned->mic_sync_audio_source));
    obj.insert("message", QString::fromStdString(owned->mic_sync_status_msg));
    payload = QJsonDocument(obj).toJson(QJsonDocument::Compact).toStdString();
  });
  return payload.c_str();
}

bool openstream_start_iso_recording(obs_source_t *source,
                                    const OpenStreamIsoRecordConfig &config) {
  return forward_to_camera(
      source, [&](const std::shared_ptr<OpenStreamSource> &owned) -> bool {
        if (!owned) return false;
        std::string label;
        if (source) {
          const char *name = obs_source_get_name(source);
          if (name && name[0] != '\0') label = name;
        }
        if (label.empty()) {
          std::lock_guard<std::mutex> lock(owned->settings_mutex);
          label = owned->slot_label.empty() ? "Camera" : owned->slot_label;
        }
        const bool started = owned->iso_recorder.start(config, label);
        if (started && owned->phone_connected.load()) {
          maybe_request_keyframe(owned.get(), "iso recording start", true);
        }
        return started;
      });
}

bool openstream_stop_iso_recording(obs_source_t *source) {
  return forward_to_camera(
      source, [&](const std::shared_ptr<OpenStreamSource> &owned) -> bool {
        if (!owned) return false;
        const bool was_recording = owned->iso_recorder.is_recording();
        owned->iso_recorder.stop();
        return was_recording;
      });
}

OpenStreamIsoRecordStatus openstream_iso_recording_status(obs_source_t *source) {
  return forward_to_camera(
      source,
      [&](const std::shared_ptr<OpenStreamSource> &owned)
          -> OpenStreamIsoRecordStatus {
        if (!owned) return {};
        return owned->iso_recorder.status();
      });
}

int openstream_start_all_iso_recordings(const OpenStreamIsoRecordConfig &config) {
  std::vector<std::pair<std::string, std::shared_ptr<OpenStreamSource>>> snapshot;
  {
    std::lock_guard<std::mutex> lock(g_slot_registry_mutex);
    snapshot.reserve(g_source_contexts.size());
    for (const auto &entry : g_source_contexts) {
      if (entry.first && entry.second && !entry.second->destroying.load()) {
        std::string label;
        const char *name = obs_source_get_name(entry.first);
        if (name && name[0] != '\0') {
          label = name;
        }
        snapshot.emplace_back(std::move(label), entry.second);
      }
    }
  }
  int started_count = 0;
  for (auto &[label, owned] : snapshot) {
    if (owned->iso_recorder.is_recording()) {
      ++started_count;
      continue;
    }
    if (label.empty()) {
      std::lock_guard<std::mutex> lock(owned->settings_mutex);
      label = owned->slot_label.empty() ? "Camera" : owned->slot_label;
    }
    if (owned->iso_recorder.start(config, label)) {
      if (owned->phone_connected.load()) {
        maybe_request_keyframe(owned.get(), "iso recording start all", true);
      }
      ++started_count;
    }
  }
  return started_count;
}

int openstream_stop_all_iso_recordings() {
  std::vector<std::shared_ptr<OpenStreamSource>> snapshot;
  {
    std::lock_guard<std::mutex> lock(g_slot_registry_mutex);
    snapshot.reserve(g_source_contexts.size());
    for (const auto &entry : g_source_contexts) {
      if (entry.second) {
        snapshot.push_back(entry.second);
      }
    }
  }
  int stopped_count = 0;
  for (const auto &owned : snapshot) {
    if (owned->iso_recorder.is_recording()) {
      owned->iso_recorder.stop();
      ++stopped_count;
    }
  }
  return stopped_count;
}

bool openstream_camera_preview_frame(obs_source_t *source,
                                     int *width,
                                     int *height,
                                     std::vector<uint8_t> *rgba_out,
                                     uint64_t *generation_out) {
  return forward_to_camera(
      source, [&](const std::shared_ptr<OpenStreamSource> &owned) -> bool {
        if (!owned) return false;
        owned->preview_requested_until_ns.store(
            os_gettime_ns() + 2'000'000'000ULL, std::memory_order_release);
        std::lock_guard<std::mutex> lock(owned->preview_mutex);
        if (owned->preview_rgba.empty() || owned->preview_width <= 0 ||
            owned->preview_height <= 0) {
          return false;
        }
        if (width) *width = owned->preview_width;
        if (height) *height = owned->preview_height;
        if (generation_out && *generation_out == owned->preview_generation) {
          return true;
        }
        if (rgba_out) {
          *rgba_out = owned->preview_rgba;
        }
        if (generation_out) {
          *generation_out = owned->preview_generation;
        }
        return true;
      });
}
