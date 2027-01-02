// Part of openstream-source.cpp, included inside its unnamed namespace.
// Finding phones, and telling them about this source.
struct PhoneDevice {
  std::string name;
  std::string instance_id;
  std::string port_id;  // New each time the person connects the phone. Empty from older apps.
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
  std::string adb_serial;
  int adb_media_port = 0;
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

bool is_usb_adb_phone(const PhoneDevice &phone) {
  return phone.transport == "usb_adb";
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
// failover, "usb" never leaves the cable, "usb_adb" is opt-in wired USB via ADB
// (no tethering), and "wifi" never uses USB.
constexpr const char *kTransportAuto = "auto";
constexpr const char *kTransportUsb = "usb";
constexpr const char *kTransportUsbAdb = "usb_adb";
constexpr const char *kTransportWifi = "wifi";

std::string normalize_transport(const char *value) {
  if (value && std::strcmp(value, kTransportUsb) == 0) return kTransportUsb;
  if (value && std::strcmp(value, kTransportUsbAdb) == 0) return kTransportUsbAdb;
  if (value && std::strcmp(value, kTransportWifi) == 0) return kTransportWifi;
  return kTransportAuto;
}

bool phone_has_wifi_route(const PhoneDevice &phone,
                          std::chrono::steady_clock::time_point now) {
  return !is_usb_phone(phone) && !is_usb_adb_phone(phone) ||
         (is_usb_phone(phone) && has_fresh_fallback_host(phone, now));
}

bool phone_matches_transport(const PhoneDevice &phone, const std::string &transport,
                             std::chrono::steady_clock::time_point now) {
  if (transport == kTransportUsb) return is_usb_phone(phone);
  if (transport == kTransportUsbAdb) return is_usb_adb_phone(phone);
  if (transport == kTransportWifi) return phone_has_wifi_route(phone, now);
  return !is_usb_adb_phone(phone);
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
using MulticastInterface = openstream::DiscoveryNetwork::MulticastInterface;

void sync_discovery_multicast_interfaces(SocketHandle socket,
                                         std::vector<MulticastInterface> &joined) {
  const auto network = discovery_network();
  const auto &active = network->multicast_interfaces;

  // Drop memberships for vanished adapters first so Linux never accumulates
  // stale mc_list entries and hits ENOBUFS after repeated tether reconnects.
  for (auto it = joined.begin(); it != joined.end();) {
    const bool still_active = std::any_of(active.begin(), active.end(), [&](const auto &item) {
      return item.ifindex == it->ifindex;
    });
    if (!still_active) {
      ip_mreqn drop_req = {};
      drop_req.imr_multiaddr.s_addr = inet_addr(kDiscoveryMulticastAddress);
      drop_req.imr_address.s_addr = it->address;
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
    add_req.imr_address.s_addr = iface.address;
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
  const auto network = discovery_network();
  std::vector<std::string> active;
  for (const std::string &address : network->local_addresses) {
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

// Matches CameraControlServer.computeGoodbyeProof in the app.
std::string compute_goodbye_proof(const std::string &token, const std::string &port_id) {
  return QCryptographicHash::hash(QByteArray::fromStdString(token + "|goodbye|" + port_id),
                                  QCryptographicHash::Sha256)
      .toHex()
      .toStdString();
}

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

  // True once the person ended the stream on this phone. Only the source that
  // holds the phone knows [token], so nobody else on the network can say it.
  static bool said_goodbye(const std::string &instance_id, const std::string &token) {
    Core &core = shared_core();
    std::lock_guard<std::mutex> lock(core.mutex);
    const auto heard = core.goodbyes_.find(instance_id);
    if (heard == core.goodbyes_.end() || token.empty()) return false;
    const auto [port_id, proof] = heard->second;
    if (proof != compute_goodbye_proof(token, port_id)) return false;
    core.goodbyes_.erase(heard);
    const auto device = core.devices_.find(instance_id);
    if (device != core.devices_.end() && device->second.port_id == port_id) core.devices_.erase(device);
    // A beacon from before the goodbye can arrive after it.
    if (core.ended_ports_.size() >= kMaxDevices) core.ended_ports_.clear();
    core.ended_ports_.insert(port_id);
    return true;
  }

  static uint64_t selection_generation() {
    Core &core = shared_core();
    std::lock_guard<std::mutex> lock(core.mutex);
    return core.selection_generation;
  }

  static void wait_for_selection(const std::atomic<bool> &stop, uint64_t generation,
                                 std::chrono::steady_clock::time_point deadline) {
    Core &core = shared_core();
    std::unique_lock<std::mutex> lock(core.mutex);
    const auto changed = [&] { return stop.load() || core.selection_generation != generation; };
    if (deadline == std::chrono::steady_clock::time_point::max()) {
      core.changed.wait(lock, changed);
    } else {
      core.changed.wait_until(lock, deadline, changed);
    }
  }

  static void wait_for_retry(const std::atomic<bool> &stop, std::chrono::milliseconds delay) {
    Core &core = shared_core();
    std::unique_lock<std::mutex> lock(core.mutex);
    core.changed.wait_for(lock, delay, [&] { return stop.load(); });
  }

  static void request_stop(std::atomic<bool> &stop) {
    Core &core = shared_core();
    {
      std::lock_guard<std::mutex> lock(core.mutex);
      stop = true;
    }
    core.changed.notify_all();
  }

  static void notify_external_change() {
    Core &core = shared_core();
    {
      std::lock_guard<std::mutex> lock(core.mutex);
      ++core.selection_generation;
    }
    core.changed.notify_all();
  }

 private:
  static constexpr auto kDeviceTtl = std::chrono::seconds(5);
  // Bounded registry per AGENTS.md 3/16: capacity + overflow policy declared.
  static constexpr size_t kMaxDevices = 64;

  struct Core {
    std::atomic<bool> running{false};
    std::thread worker;
    std::mutex mutex;
    std::condition_variable changed;
    uint64_t selection_generation = 0;
    int refcount = 0;
    std::map<std::string, PhoneDevice> devices_;
    std::map<std::string, std::pair<std::string, std::string>> goodbyes_;  // Phone: port id, proof.
    std::set<std::string> ended_ports_;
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
    std::vector<MulticastInterface> joined_interfaces;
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
      const auto json = parse_control_json(std::string_view(payload).substr(std::strlen(prefix)));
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
      device.port_id = json_string_value(json, "portId").value_or("");
      if (device.port_id.size() > 64) continue;
      if (json_bool_value(json, "closed").value_or(false)) {
        const std::string proof = json_string_value(json, "proof").value_or("");
        if (device.port_id.empty() || proof.size() != 64) continue;
        {
          std::lock_guard<std::mutex> lock(core->mutex);
          if (core->goodbyes_.size() >= kMaxDevices) core->goodbyes_.clear();
          core->goodbyes_.insert_or_assign(device.instance_id, std::pair{device.port_id, proof});
          ++core->selection_generation;
        }
        core->changed.notify_all();
        continue;
      }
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
      bool discovered = false;
      bool selection_changed = false;
      {
        std::lock_guard<std::mutex> lock(core->mutex);
        pruneExpiredLocked(*core);
        if (core->ended_ports_.contains(device.port_id)) continue;
        const auto existing = core->devices_.find(device.instance_id);
        PhoneDevice *existing_ptr =
            existing != core->devices_.end() ? &existing->second : nullptr;
        const bool had_fallback = existing_ptr && has_fresh_fallback_host(*existing_ptr, device.last_seen);
        const std::string old_fallback = had_fallback ? existing_ptr->fallback_host : std::string{};
        if (merge_discovered_phone(existing_ptr, device, device.last_seen)) {
          discovered = !existing_ptr || existing_ptr->host != device.host ||
                       existing_ptr->transport != device.transport ||
                       existing_ptr->port != device.port || existing_ptr->busy != device.busy;
          selection_changed = discovered || existing_ptr->control_port != device.control_port ||
                              existing_ptr->reserved_by != device.reserved_by;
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
          existing_ptr = &core->devices_.insert_or_assign(device.instance_id, device).first->second;
        }
        const auto &selected = *existing_ptr;
        const bool has_fallback = has_fresh_fallback_host(selected, device.last_seen);
        selection_changed = selection_changed || had_fallback != has_fallback ||
                            (has_fallback && old_fallback != selected.fallback_host);
        if (selection_changed) ++core->selection_generation;
      }
      if (selection_changed) core->changed.notify_all();
      if (discovered) {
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

// Time between two frames of the OBS canvas, or 0 while unknown. libobs frees the
// video settings during a reset without a lock, and stops the graphics thread
// first. So only that thread reads them, in openstream_video_tick().
std::atomic<uint64_t> canvas_frame_period_ns{0};

// Capability version is independent of the legacy discovery envelope version.
std::string receiver_capabilities_json() {
  const bool hevc = avcodec_find_decoder(AV_CODEC_ID_HEVC) != nullptr;
  // Lets the phone avoid sending frames this canvas can never show.
  const uint64_t period_ns = canvas_frame_period_ns.load();
  const std::string canvas_fps =
      period_ns ? ",\"canvasFps\":" + std::to_string((1'000'000'000ULL + period_ns / 2) / period_ns) : "";
  return std::string("{\"version\":1,\"codecs\":[\"video/avc\"") +
      (hevc ? ",\"video/hevc\"" : "") +
      "],\"maxWidth\":3840,\"maxHeight\":2160,\"maxFps\":30,\"dynamicRanges\":[\"sdr\"" +
      (hevc ? ",\"hlg10\"" : "") + "]" + canvas_fps + "}";
}

bool accept_receiver_session(const QJsonObject &response, PhoneDevice &phone) {
  const auto value = response.value("session");
  if (value.isUndefined()) {
    phone.session_codec.clear();
    phone.session_dynamic_range.clear();
    return true; // Legacy phones remain SDR compatible.
  }
  if (!value.isObject()) return false;
  const auto session = value.toObject();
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
             std::atomic<bool> *busy) {
    stop();
    listener_port_ = listener_port;
    latency_ms_ = latency_ms;
    bitrate_mbps_ = bitrate_mbps;
    source_name_ = std::move(source_name);
    instance_id_ = std::move(instance_id);
    slot_id_ = std::move(slot_id);
    slot_label_ = std::move(slot_label);
    pairing_host_.clear();
    busy_ = busy;
    stop_requested_ = false;
    worker_ = std::thread(&DiscoveryAdvertiser::run, this);
  }

  void stop() {
    {
      std::lock_guard<std::mutex> lock(mutex_);
      stop_requested_ = true;
    }
    stopped_.notify_one();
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
  std::vector<std::string> direct_hosts(const openstream::DiscoveryNetwork &network) const {
    auto hosts = network.gateways;
    for (std::string &host : PhoneDiscoveryReceiver::known_hosts()) hosts.push_back(std::move(host));
    {
      std::lock_guard<std::mutex> lock(mutex_);
      if (!phone_address_.empty()) hosts.push_back(phone_address_);
    }
    std::sort(hosts.begin(), hosts.end());
    hosts.erase(std::unique(hosts.begin(), hosts.end()), hosts.end());
    return hosts;
  }

  std::string beacon_payload(const openstream::DiscoveryNetwork &network) {
    std::lock_guard<std::mutex> lock(mutex_);
    const std::string host = network.pairing_host();
    if (host != pairing_host_) {
      pairing_url_ = pairing_url_for_slot(host, listener_port_, latency_ms_, bitrate_mbps_,
                                          slot_id_, slot_label_, instance_id_);
      pairing_host_ = host;
    }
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
      const auto network = discovery_network();
      const std::string payload = beacon_payload(*network);
      auto addresses = network->discovery_broadcast_addresses;
      for (auto &host : direct_hosts(*network)) addresses.push_back(std::move(host));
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
      for (const std::string &local_address : network->local_addresses) {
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
      std::unique_lock<std::mutex> lock(mutex_);
      stopped_.wait_for(lock, std::chrono::seconds(1), [&] { return stop_requested_.load(); });
    }

    close_socket(socket);
  }

  std::atomic<bool> stop_requested_ = false;
  mutable std::mutex mutex_;
  std::condition_variable stopped_;
  std::thread worker_;
  int listener_port_ = 9100;
  int latency_ms_ = 120;
  int bitrate_mbps_ = kDefaultBitrateMbps;
  std::string source_name_ = kOpenStreamSourceName;
  std::string instance_id_;
  std::string slot_id_;
  std::string slot_label_ = "Phone Camera";
  std::string pairing_host_;
  std::string pairing_url_;
  std::string phone_address_;
  std::atomic<bool> *busy_ = nullptr;
};

openstream::CameraSync camera_sync;

