// Part of openstream-source.cpp, included inside its unnamed namespace.
// Opt-in USB (ADB) phone discovery and port-forward lifecycle off UI/render threads.

class AdbPhoneDiscovery {
 public:
  void acquire(const std::string &adb_path, const std::string &adb_serial) {
    Core &core = shared_core();
    std::thread stale;
    bool need_launch = false;
    {
      std::lock_guard<std::mutex> lock(core.mutex);
      if (!adb_path.empty()) core.configured_adb_path = adb_path;
      else if (core.refcount == 0) core.configured_adb_path.clear();
      (void)adb_serial;
      if (++core.refcount == 1) {
        if (core.worker.joinable()) stale = std::move(core.worker);
        core.running = true;
        need_launch = true;
      }
      core.wake_now = true;
    }
    if (stale.joinable()) stale.join();
    if (need_launch) {
      std::lock_guard<std::mutex> lock(core.mutex);
      if (!core.worker.joinable() && core.running.load()) {
        core.worker = std::thread(&AdbPhoneDiscovery::run_shared, &core);
      }
    }
    core.cv.notify_all();
  }

  void update_config(const std::string &adb_path) {
    Core &core = shared_core();
    {
      std::lock_guard<std::mutex> lock(core.mutex);
      if (core.configured_adb_path != adb_path) {
        core.configured_adb_path = adb_path;
        core.wake_now = true;
      }
    }
    core.cv.notify_all();
  }

  void release() {
    Core &core = shared_core();
    std::thread to_join;
    {
      std::lock_guard<std::mutex> lock(core.mutex);
      if (core.refcount == 0) return;
      if (--core.refcount == 0) {
        core.running = false;
        if (core.worker.joinable()) to_join = std::move(core.worker);
      }
    }
    core.cv.notify_all();
    if (to_join.joinable()) to_join.join();
  }

  static void shutdown_all() {
    Core &core = shared_core();
    std::thread to_join;
    {
      std::lock_guard<std::mutex> lock(core.mutex);
      core.refcount = 0;
      core.running = false;
      if (core.worker.joinable()) to_join = std::move(core.worker);
    }
    core.cv.notify_all();
    if (to_join.joinable()) to_join.join();
    core.forwards.remove_all_owned_forwards();
  }

  static std::vector<PhoneDevice> devices() {
    Core &core = shared_core();
    std::lock_guard<std::mutex> lock(core.mutex);
    return core.phones;
  }

  static std::string diagnostic(const std::string &requested_serial) {
    Core &core = shared_core();
    std::lock_guard<std::mutex> lock(core.mutex);
    if (!core.base_error.empty()) return core.base_error;
    const auto outcome = openstream::adb::select_adb_usb_device(core.raw_entries, requested_serial);
    if (outcome.selected.has_value()) {
      const auto it = std::find_if(core.phones.begin(), core.phones.end(), [&](const PhoneDevice &p) {
        return p.adb_serial == outcome.selected->serial;
      });
      if (it == core.phones.end()) {
        return "USB phone " + outcome.selected->display_name() + " (" + outcome.selected->serial +
               ") detected. Open OpenStream on the phone to connect.";
      }
      return {};
    }
    return outcome.diagnostic;
  }

  static std::optional<PhoneDevice> select(const std::string &selected_phone_id,
                                           const std::string &requested_serial,
                                           const std::string &source_instance_id) {
    Core &core = shared_core();
    std::lock_guard<std::mutex> lock(core.mutex);
    const auto is_available = [&](const PhoneDevice &p) {
      return !p.busy || p.reserved_by == source_instance_id;
    };

    if (!selected_phone_id.empty() && selected_phone_id != PhoneDiscoveryReceiver::kAutoPhoneId) {
      for (const auto &p : core.phones) {
        if (p.instance_id == selected_phone_id && is_available(p)) {
          return p;
        }
      }
      return std::nullopt;
    }

    if (!requested_serial.empty()) {
      if (openstream::adb::is_wireless_adb_serial(requested_serial)) return std::nullopt;
      for (const auto &p : core.phones) {
        if (p.adb_serial == requested_serial && is_available(p)) {
          return p;
        }
      }
      return std::nullopt;
    }

    // Auto-select only when exactly one USB phone is attached and ready (no ambiguity).
    const auto outcome = openstream::adb::select_adb_usb_device(core.raw_entries, "");
    if (!outcome.selected.has_value()) return std::nullopt;
    for (const auto &p : core.phones) {
      if (p.adb_serial == outcome.selected->serial && is_available(p)) {
        return p;
      }
    }
    return std::nullopt;
  }

  static void notify_now() {
    Core &core = shared_core();
    {
      std::lock_guard<std::mutex> lock(core.mutex);
      core.wake_now = true;
    }
    core.cv.notify_all();
  }

 private:
  struct Core {
    std::atomic<bool> running{false};
    std::thread worker;
    std::mutex mutex;
    std::condition_variable cv;
    int refcount = 0;
    bool wake_now = false;
    std::string configured_adb_path;
    std::string base_error;
    std::vector<openstream::adb::AdbDeviceEntry> raw_entries;
    std::vector<PhoneDevice> phones;
    openstream::adb::AdbForwardManager forwards;
  };

  static Core &shared_core() {
    static Core core;
    return core;
  }

  static void run_shared(Core *core) {
    std::set<std::string> active_serials;
    std::string last_adb_exe;

    while (core->running.load()) {
      std::string configured_path;
      {
        std::lock_guard<std::mutex> lock(core->mutex);
        configured_path = core->configured_adb_path;
        core->wake_now = false;
      }

      const std::string adb_exe = openstream::adb::find_adb_executable(configured_path);
      std::string base_error;
      std::vector<openstream::adb::AdbDeviceEntry> entries;
      std::vector<PhoneDevice> discovered;

      if (adb_exe.empty()) {
        base_error = configured_path.empty()
                         ? "adb not found. Install Android Platform-Tools or set the ADB path in Properties."
                         : "Configured adb path was not found: " + configured_path;
        if (!last_adb_exe.empty()) {
          core->forwards.remove_all_owned_forwards();
          active_serials.clear();
        }
      } else {
        last_adb_exe = adb_exe;
        const auto res = openstream::adb::run_adb_command(adb_exe, {"devices", "-l"}, 3000);
        if (!res.launched || res.timed_out || res.exit_code != 0) {
          base_error = res.timed_out
                           ? "adb devices timed out. Check your USB cable or Android Platform-Tools."
                           : "Could not run adb devices. Check the ADB path in Properties.";
        } else {
          entries = openstream::adb::parse_adb_devices_output(res.stdout_text);
          std::set<std::string> current_ready;
          for (const auto &entry : entries) {
            if (entry.is_usb_ready()) current_ready.insert(entry.serial);
          }

          // Clean up forwards we created for any unplugged/disappeared serial.
          for (const auto &old_serial : active_serials) {
            if (current_ready.find(old_serial) == current_ready.end()) {
              core->forwards.remove_forwards_for_serial(adb_exe, old_serial);
            }
          }
          active_serials = current_ready;

          for (const auto &entry : entries) {
            if (!entry.is_usb_ready() || !core->running.load()) continue;
            const int local_ctrl = core->forwards.ensure_forward(
                adb_exe, entry.serial, openstream::adb::kDefaultAdbControlPort);
            if (local_ctrl <= 0) continue;

            QJsonObject hello;
            if (!send_control_request("127.0.0.1", local_ctrl, "GET", "/hello", "", &hello)) {
              continue;
            }
            const int remote_media = std::clamp(
                json_int_value(hello, "adbMediaPort").value_or(openstream::adb::kDefaultAdbMediaPort),
                1, 65535);
            const int local_media = core->forwards.ensure_forward(adb_exe, entry.serial, remote_media);
            if (local_media <= 0) continue;

            PhoneDevice phone;
            phone.instance_id = "adb:" + entry.serial;
            phone.adb_serial = entry.serial;
            phone.name = json_string_value(hello, "name").value_or(entry.display_name());
            if (phone.name.size() > 128) phone.name.resize(128);
            phone.host = "127.0.0.1";
            phone.control_port = local_ctrl;
            phone.port = local_media;
            phone.adb_media_port = local_media;
            phone.transport = kTransportUsbAdb;
            phone.width = std::clamp(json_int_value(hello, "width").value_or(1920), 16, 8192);
            phone.height = std::clamp(json_int_value(hello, "height").value_or(1080), 16, 8192);
            phone.fps = std::clamp(json_int_value(hello, "fps").value_or(30), 1, 240);
            phone.bitrate_mbps = std::clamp(
                json_int_value(hello, "bitrateMbps").value_or(kDefaultBitrateMbps),
                kMinBitrateMbps, kMaxBitrateMbps);
            phone.latency_ms = std::clamp(
                json_int_value(hello, "latencyMs").value_or(80), kMinLatencyMs, kMaxLatencyMs);
            phone.busy = json_bool_value(hello, "busy").value_or(false);
            phone.reserved_by = json_string_value(hello, "reservedBy").value_or("");
            phone.last_seen = std::chrono::steady_clock::now();
            discovered.push_back(std::move(phone));
          }
        }
      }

      bool changed = false;
      {
        std::lock_guard<std::mutex> lock(core->mutex);
        changed = (core->base_error != base_error) ||
                  (core->phones.size() != discovered.size()) ||
                  (core->raw_entries.size() != entries.size());
        if (!changed) {
          for (size_t i = 0; i < core->phones.size(); ++i) {
            if (core->phones[i].instance_id != discovered[i].instance_id ||
                core->phones[i].control_port != discovered[i].control_port ||
                core->phones[i].port != discovered[i].port ||
                core->phones[i].busy != discovered[i].busy ||
                core->phones[i].reserved_by != discovered[i].reserved_by) {
              changed = true;
              break;
            }
          }
        }
        core->base_error = std::move(base_error);
        core->raw_entries = std::move(entries);
        core->phones = std::move(discovered);
      }
      if (changed) {
        PhoneDiscoveryReceiver::notify_external_change();
      }

      std::unique_lock<std::mutex> lock(core->mutex);
      core->cv.wait_for(lock, std::chrono::seconds(2), [&] {
        return !core->running.load() || core->wake_now;
      });
    }

    core->forwards.remove_all_owned_forwards();
  }
};
