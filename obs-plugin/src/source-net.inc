// Part of openstream-source.cpp, included inside its unnamed namespace.
// Sockets, control requests, string helpers and local network addresses.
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

openstream::DiscoveryNetwork read_discovery_network() {
  openstream::DiscoveryNetwork network;
  auto &broadcasts = network.discovery_broadcast_addresses;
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
  auto *adapters = result == NO_ERROR ? reinterpret_cast<IP_ADAPTER_ADDRESSES *>(buffer.data()) : nullptr;
  for (auto *adapter = adapters; adapter; adapter = adapter->Next) {
    if (adapter->OperStatus != IfOperStatusUp) continue;
    for (auto *unicast = adapter->FirstUnicastAddress; unicast; unicast = unicast->Next) {
      const auto *addr = reinterpret_cast<const sockaddr_in *>(unicast->Address.lpSockaddr);
      if (!addr || addr->sin_family != AF_INET) continue;
      const uint32_t ip = ntohl(addr->sin_addr.s_addr);
      if ((ip >> 24u) == 127u) continue;
      char host[INET_ADDRSTRLEN] = {};
      if (inet_ntop(AF_INET, &addr->sin_addr, host, sizeof(host))) network.local_addresses.emplace_back(host);
      const unsigned prefix = unicast->OnLinkPrefixLength;
      if (prefix > 32) continue;
      const uint32_t mask = prefix == 0 ? 0u : (0xffffffffu << (32u - prefix));
      in_addr broadcast_addr = {};
      broadcast_addr.s_addr = htonl((ip & mask) | ~mask);
      if (inet_ntop(AF_INET, &broadcast_addr, host, sizeof(host))) broadcasts.emplace_back(host);
    }
    for (auto *gateway = adapter->FirstGatewayAddress; gateway; gateway = gateway->Next) {
      const auto *address = reinterpret_cast<const sockaddr_in *>(gateway->Address.lpSockaddr);
      char host[INET_ADDRSTRLEN] = {};
      if (address && address->sin_family == AF_INET &&
          inet_ntop(AF_INET, &address->sin_addr, host, sizeof(host))) {
        network.gateways.emplace_back(host);
      }
    }
  }
#else
  ifaddrs *interfaces = nullptr;
  if (getifaddrs(&interfaces) == 0) {
    for (ifaddrs *iface = interfaces; iface; iface = iface->ifa_next) {
      if (!iface->ifa_addr || iface->ifa_addr->sa_family != AF_INET ||
          (iface->ifa_flags & IFF_LOOPBACK) != 0) continue;
      const auto address = reinterpret_cast<sockaddr_in *>(iface->ifa_addr)->sin_addr;
      char host[INET_ADDRSTRLEN] = {};
      if (inet_ntop(AF_INET, &address, host, sizeof(host))) network.local_addresses.emplace_back(host);
      if ((iface->ifa_flags & IFF_BROADCAST) != 0 && iface->ifa_broadaddr) {
        const auto broadcast = reinterpret_cast<sockaddr_in *>(iface->ifa_broadaddr)->sin_addr;
        if (inet_ntop(AF_INET, &broadcast, host, sizeof(host))) broadcasts.emplace_back(host);
      }
      if ((iface->ifa_flags & IFF_UP) != 0 && iface->ifa_name) {
        const int ifindex = static_cast<int>(if_nametoindex(iface->ifa_name));
        auto &active = network.multicast_interfaces;
        if (ifindex != 0 && std::none_of(active.begin(), active.end(), [ifindex](const auto &item) {
              return item.ifindex == ifindex;
            })) {
          active.push_back({ifindex, address.s_addr});
        }
      }
    }
    freeifaddrs(interfaces);
  }
  // A phone or laptop that shares its hotspot is the gateway of that network.
  std::ifstream routes("/proc/net/route");
  network.gateways = openstream::parse_route_gateways(routes);
#endif
  broadcasts.emplace_back("255.255.255.255");
  std::sort(broadcasts.begin(), broadcasts.end());
  broadcasts.erase(std::unique(broadcasts.begin(), broadcasts.end()), broadcasts.end());
  return network;
}

std::shared_ptr<const openstream::DiscoveryNetwork> discovery_network() {
  static openstream::DiscoveryNetworkCache<> cache;
  return cache.get(read_discovery_network);
}

std::string first_pairing_host() {
  return discovery_network()->pairing_host();
}
