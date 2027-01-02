// Part of openstream-source.cpp, included inside its unnamed namespace.
// Opt-in USB (ADB) phone discovery and port-forward lifecycle off UI/render threads.

class AdbPhoneDiscovery {
 public:
  static constexpr const char *kSettingsOrg = "OpenStream";
  static constexpr const char *kSettingsApp = "OpenStreamOBS";
  static constexpr const char *kAdbPathKey = "adb/executablePath";

  static std::string configured_adb_path() {
    Core &core = shared_core();
    std::lock_guard<std::mutex> lock(core.mutex);
    ensure_path_loaded_locked(core);
    return core.configured_adb_path;
  }

  // Stores the per-computer ADB executable path in QSettings (never scene settings).
  // Empty string clears the override back to PATH / standard SDK auto-detection.
  // Returns false if a non-empty path is rejected by is_valid_adb_executable_path().
  static bool set_configured_adb_path(const std::string &path) {
    if (!path.empty() && !openstream::adb::is_valid_adb_executable_path(path)) {
      return false;
    }
    QSettings settings(kSettingsOrg, kSettingsApp);
    if (path.empty()) {
      settings.remove(kAdbPathKey);
    } else {
      settings.setValue(kAdbPathKey, QString::fromUtf8(path.c_str()));
    }
    Core &core = shared_core();
    {
      std::lock_guard<std::mutex> lock(core.mutex);
      core.path_loaded = true;
      core.configured_adb_path = path;
      core.wake_now = true;
    }
    core.cv.notify_all();
    return true;
  }

  // Non-blocking: never joins a thread and safe to call without holding settings_mutex.
  void acquire() {
    Core &core = shared_core();
    {
      std::lock_guard<std::mutex> lock(core.mutex);
      ensure_path_loaded_locked(core);
      if (core.shutdown) return;
      ++core.refcount;
      core.wake_now = true;
      if (!core.worker.joinable()) {
        core.worker = std::thread(&AdbPhoneDiscovery::run_shared, &core);
      }
    }
    core.cv.notify_all();
  }

  // Non-blocking: signals the worker to clean up forwards on its own thread and sleep.
  // Never joins on the UI thread or while holding settings_mutex.
  void release() {
    Core &core = shared_core();
    {
      std::lock_guard<std::mutex> lock(core.mutex);
      if (core.refcount == 0) return;
      --core.refcount;
      core.wake_now = true;
    }
    core.cv.notify_all();
  }

  // Called only from obs_module_unload(): cancels any in-flight adb command and
  // joins the worker with bounded cleanup time.
  static void shutdown_all() {
    Core &core = shared_core();
    std::thread to_join;
    {
      std::lock_guard<std::mutex> lock(core.mutex);
      core.refcount = 0;
      core.shutdown = true;
      core.cancel_adb.store(true);
      core.wake_now = true;
      if (core.worker.joinable()) to_join = std::move(core.worker);
    }
    core.cv.notify_all();
    if (to_join.joinable()) to_join.join();
    core.forwards.remove_all_owned_forwards(1500, nullptr);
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

    const auto outcome = openstream::adb::select_adb_usb_device(core.raw_entries, "");
    if (!outcome.selected.has_value()) return std::nullopt;
    for (const auto &p : core.phones) {
      if (p.adb_serial == outcome.selected->serial && is_available(p)) {
        return p;
      }
    }
    return std::nullopt;
  }

 private:
  struct Core {
    std::thread worker;
    std::mutex mutex;
    std::condition_variable cv;
    int refcount = 0;
    bool shutdown = false;
    bool wake_now = false;
    bool path_loaded = false;
    std::atomic<bool> cancel_adb{false};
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

  static void ensure_path_loaded_locked(Core &core) {
    if (core.path_loaded) return;
    core.path_loaded = true;
    const QSettings settings(kSettingsOrg, kSettingsApp);
    const std::string saved = settings.value(kAdbPathKey).toString().toUtf8().toStdString();
    if (!saved.empty() && openstream::adb::is_valid_adb_executable_path(saved)) {
      core.configured_adb_path = saved;
    }
  }

  static void run_shared(Core *core) {
    std::set<std::string> active_serials;
    std::string last_adb_exe;

    for (;;) {
      std::string configured_path;
      {
        std::unique_lock<std::mutex> lock(core->mutex);
        if (core->shutdown) break;
        if (core->refcount == 0) {
          const bool had_state =
              !core->phones.empty() || !core->raw_entries.empty() || !core->base_error.empty();
          core->phones.clear();
          core->raw_entries.clear();
          core->base_error.clear();
          lock.unlock();
          if (!active_serials.empty() || !core->forwards.owned_forwards().empty()) {
            core->forwards.remove_all_owned_forwards(1500, &core->cancel_adb);
            active_serials.clear();
          }
          if (had_state) PhoneDiscoveryReceiver::notify_external_change();
          lock.lock();
          core->cv.wait(lock, [&] { return core->shutdown || core->refcount > 0; });
          if (core->shutdown) break;
        }
        configured_path = core->configured_adb_path;
        core->wake_now = false;
      }

      const std::string adb_exe = openstream::adb::find_adb_executable(configured_path);
      std::string base_error;
      std::vector<openstream::adb::AdbDeviceEntry> entries;
      std::vector<PhoneDevice> discovered;

      if (adb_exe.empty()) {
        base_error = configured_path.empty()
                         ? "adb not found. Install Android Platform-Tools or set the ADB path in the dock."
                         : "Configured adb path was not found or invalid: " + configured_path;
        if (!last_adb_exe.empty()) {
          core->forwards.remove_all_owned_forwards(1500, &core->cancel_adb);
          active_serials.clear();
        }
      } else {
        last_adb_exe = adb_exe;
        const auto res =
            openstream::adb::run_adb_command(adb_exe, {"devices", "-l"}, 3000, &core->cancel_adb);
        if (res.cancelled) break;
        if (!res.launched || res.timed_out || res.exit_code != 0) {
          base_error = res.timed_out
                           ? "adb devices timed out. Check your USB cable or Android Platform-Tools."
                           : "Could not run adb devices. Check the ADB path in the dock.";
        } else {
          // Verify cached forwards still exist (recovers from quick unplug/replug
          // between polls or an adb server restart).
          core->forwards.reconcile_with_forward_list(adb_exe, &core->cancel_adb);

          entries = openstream::adb::parse_adb_devices_output(res.stdout_text);
          std::set<std::string> current_ready;
          for (const auto &entry : entries) {
            if (entry.is_usb_ready()) current_ready.insert(entry.serial);
          }

          for (const auto &old_serial : active_serials) {
            if (current_ready.find(old_serial) == current_ready.end()) {
              core->forwards.remove_forwards_for_serial(adb_exe, old_serial, &core->cancel_adb);
            }
          }
          active_serials = current_ready;

          for (const auto &entry : entries) {
            if (!entry.is_usb_ready() || core->cancel_adb.load()) continue;
            const int local_ctrl = core->forwards.ensure_forward(
                adb_exe, entry.serial, openstream::adb::kDefaultAdbControlPort,
                entry.transport_id, &core->cancel_adb);
            if (local_ctrl <= 0) continue;

            QJsonObject hello;
            if (!send_control_request("127.0.0.1", local_ctrl, "GET", "/hello", "", &hello)) {
              continue;
            }
            const int remote_media = std::clamp(
                json_int_value(hello, "adbMediaPort").value_or(openstream::adb::kDefaultAdbMediaPort),
                1, 65535);
            const int local_media = core->forwards.ensure_forward(
                adb_exe, entry.serial, remote_media, entry.transport_id, &core->cancel_adb);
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
        return core->shutdown || core->refcount == 0 || core->wake_now;
      });
    }

    core->forwards.remove_all_owned_forwards(1500, nullptr);
  }
};
