#pragma once

#include "adb-framing.hpp"

#include <atomic>
#include <chrono>
#include <cstdint>
#include <functional>
#include <map>
#include <mutex>
#include <optional>
#include <string>
#include <string_view>
#include <thread>
#include <vector>

struct AVFormatContext;
struct AVIOContext;

namespace openstream::adb {

enum class AdbDeviceState {
  Ready,
  Unauthorized,
  Offline,
  NoPermissions,
  WirelessRejected,
  EmulatorRejected,
  Other,
};

struct AdbDeviceEntry {
  std::string serial;
  std::string raw_state;
  AdbDeviceState state = AdbDeviceState::Other;
  std::string model;
  std::string product;
  std::string device;
  std::string usb_path;
  std::string transport_id;

  bool is_usb_ready() const { return state == AdbDeviceState::Ready; }
  std::string display_name() const {
    if (!model.empty()) {
      std::string pretty = model;
      for (char &ch : pretty) {
        if (ch == '_') ch = ' ';
      }
      return pretty;
    }
    return serial;
  }
};

// Strictly rejects wireless ADB (IPv4/IPv6 host:port, mDNS _adb-tls-connect._tcp,
// tcp: prefix) and emulators so USB-only high modes (4K/HDR) never run over Wi-Fi.
bool is_wireless_adb_serial(std::string_view serial);
bool is_emulator_adb_serial(std::string_view serial);

// Parses `adb devices -l` stdout into structured entries.
std::vector<AdbDeviceEntry> parse_adb_devices_output(std::string_view output);

struct AdbSelectionOutcome {
  std::optional<AdbDeviceEntry> selected;
  std::string diagnostic;
  bool multiple_ready = false;
  std::vector<AdbDeviceEntry> ready_usb_devices;
};

// Evaluates parsed `adb devices -l` entries given an optional requested serial.
// Produces clear user-facing diagnostics for unauthorized, offline, wireless-only,
// no-permissions, or multi-device ambiguity.
AdbSelectionOutcome select_adb_usb_device(const std::vector<AdbDeviceEntry> &entries,
                                          std::string_view requested_serial);

struct CommandResult {
  bool launched = false;
  bool timed_out = false;
  bool cancelled = false;
  int exit_code = -1;
  std::string stdout_text;
  std::string stderr_text;
};

// Validates that [path] is an absolute local path (no UNC, no relative path)
// whose filename is `adb` (Linux) or `adb.exe` (Windows).
bool is_valid_adb_executable_path(std::string_view path);

// Locates the adb binary: validated configured_path -> absolute PATH entries ->
// usual Android SDK locations. Returns UTF-8 path or empty string if not found.
std::string find_adb_executable(std::string_view configured_path);

// Runs [executable] with [args] passed directly as an argv list (never via a
// shell), with explicit handle/FD isolation (no inherited OBS sockets/files,
// no console window on Windows), bounded by [timeout_ms], and abortable via
// [cancel_flag].
CommandResult run_adb_command(const std::string &executable,
                              const std::vector<std::string> &args,
                              int timeout_ms = 3000,
                              const std::atomic<bool> *cancel_flag = nullptr);

// Tracks and cleans up ONLY the `adb forward` mappings created by this plugin.
// Never invokes `adb kill-server` or `adb forward --remove-all`.
class AdbForwardManager {
 public:
  struct ForwardEntry {
    std::string serial;
    std::string transport_id;
    int local_port = 0;
    int remote_port = 0;
  };

  using Runner = std::function<CommandResult(const std::string &,
                                             const std::vector<std::string> &,
                                             int,
                                             const std::atomic<bool> *)>;

  explicit AdbForwardManager(Runner runner = run_adb_command);
  ~AdbForwardManager();

  // Checks `adb forward --list` and drops any cached entries that disappeared
  // (e.g. after a quick unplug/replug or adb server restart).
  void reconcile_with_forward_list(const std::string &adb_path,
                                   const std::atomic<bool> *cancel_flag = nullptr);

  // Ensures a `tcp:<local_port> -> tcp:<remote_port>` forward exists for [serial]
  // with [transport_id]. Recreates if the transport_id changed. Returns local port or 0.
  int ensure_forward(const std::string &adb_path,
                     const std::string &serial,
                     int remote_port,
                     const std::string &transport_id = "",
                     const std::atomic<bool> *cancel_flag = nullptr);

  // Removes all forwards this manager created for [serial].
  void remove_forwards_for_serial(const std::string &adb_path,
                                  const std::string &serial,
                                  const std::atomic<bool> *cancel_flag = nullptr);

  // Removes all forwards this manager created across all serials, bounded by
  // [total_budget_ms] so shutdown never stalls.
  void remove_all_owned_forwards(int total_budget_ms = 2000,
                                 const std::atomic<bool> *cancel_flag = nullptr);

  std::vector<ForwardEntry> owned_forwards() const;

 private:
  Runner runner_;
  mutable std::mutex mutex_;
  std::string last_adb_path_;
  std::vector<ForwardEntry> forwards_;
};

// Framed, authenticated TCP loopback media client wrapped as an FFmpeg AVIOContext.
class AdbMediaInput {
 public:
  AdbMediaInput() = default;
  ~AdbMediaInput();

  AdbMediaInput(const AdbMediaInput &) = delete;
  AdbMediaInput &operator=(const AdbMediaInput &) = delete;

  // Connects to 127.0.0.1:[local_port], authenticates with [reservation_token],
  // and attaches a custom AVIOContext to [format_ctx]. Returns 0 on success or
  // a negative AVERROR / custom error code.
  int open(AVFormatContext *format_ctx,
           int local_port,
           const std::string &reservation_token,
           std::atomic<bool> *stop_flag,
           std::atomic<bool> *renegotiate_flag,
           std::string *error_out = nullptr);

  void close();

 private:
  static int read_packet_cb(void *opaque, uint8_t *buf, int buf_size);
  int read_some(uint8_t *buf, int buf_size);
  bool send_all(const uint8_t *data, size_t size, int timeout_ms);
  int recv_with_interrupt(uint8_t *buf, size_t size, int timeout_ms);

  intptr_t sock_ = -1;
  AVIOContext *avio_ = nullptr;
  std::atomic<bool> *stop_flag_ = nullptr;
  std::atomic<bool> *renegotiate_flag_ = nullptr;
  FrameParser parser_;
  std::vector<uint8_t> raw_buf_;
  size_t raw_offset_ = 0;
  std::vector<uint8_t> ready_ts_;
  size_t ready_offset_ = 0;
};

}  // namespace openstream::adb
