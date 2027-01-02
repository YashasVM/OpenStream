#include "adb-transport.hpp"

#include "socket-send.hpp"

#include <algorithm>
#include <cctype>
#include <charconv>
#include <chrono>
#include <cstdlib>
#include <cstring>
#include <filesystem>
#include <set>
#include <sstream>

#ifdef _WIN32
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <winsock2.h>
#include <ws2tcpip.h>
#include <windows.h>
#else
#include <arpa/inet.h>
#include <cerrno>
#include <fcntl.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <poll.h>
#include <signal.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <unistd.h>
#endif

#ifndef OPENSTREAM_ADB_NO_FFMPEG
extern "C" {
#include <libavformat/avformat.h>
#include <libavutil/error.h>
#include <libavutil/mem.h>
}
#endif

namespace openstream::adb {
namespace {

constexpr size_t kMaxCommandOutputBytes = 64 * 1024;
constexpr int kAdbConnectTimeoutMs = 2000;
constexpr int kAdbHandshakeTimeoutMs = 2000;
constexpr int kAdbReadTimeoutMs = 4500;
constexpr int kAdbSocketRcvBufBytes = 512 * 1024;

std::string to_lower_ascii(std::string_view input) {
  std::string out;
  out.reserve(input.size());
  for (unsigned char ch : input) {
    out.push_back(static_cast<char>(std::tolower(ch)));
  }
  return out;
}

std::string_view trim_ascii(std::string_view s) {
  const size_t first = s.find_first_not_of(" \t\r\n");
  if (first == std::string_view::npos) return {};
  const size_t last = s.find_last_not_of(" \t\r\n");
  return s.substr(first, last - first + 1);
}

#ifdef _WIN32
std::wstring utf8_to_wide(std::string_view text) {
  if (text.empty()) return {};
  const int needed = MultiByteToWideChar(
      CP_UTF8, 0, text.data(), static_cast<int>(text.size()), nullptr, 0);
  if (needed <= 0) return {};
  std::wstring out(static_cast<size_t>(needed), L'\0');
  MultiByteToWideChar(CP_UTF8, 0, text.data(), static_cast<int>(text.size()),
                      out.data(), needed);
  return out;
}

std::string wide_to_utf8(std::wstring_view text) {
  if (text.empty()) return {};
  const int needed = WideCharToMultiByte(
      CP_UTF8, 0, text.data(), static_cast<int>(text.size()), nullptr, 0, nullptr, nullptr);
  if (needed <= 0) return {};
  std::string out(static_cast<size_t>(needed), '\0');
  WideCharToMultiByte(CP_UTF8, 0, text.data(), static_cast<int>(text.size()),
                      out.data(), needed, nullptr, nullptr);
  return out;
}

std::filesystem::path utf8_to_path(std::string_view utf8) {
  return std::filesystem::path(utf8_to_wide(utf8));
}

std::string path_to_utf8(const std::filesystem::path &path) {
  return wide_to_utf8(path.wstring());
}

std::string get_env_utf8(const wchar_t *name) {
  const DWORD needed = GetEnvironmentVariableW(name, nullptr, 0);
  if (needed == 0) return {};
  std::wstring value(needed, L'\0');
  const DWORD written = GetEnvironmentVariableW(name, value.data(), needed);
  if (written == 0 || written >= needed) return {};
  value.resize(written);
  return wide_to_utf8(value);
}

bool is_unc_path_utf8(std::string_view path) {
  if (path.size() >= 2 &&
      ((path[0] == '\\' && path[1] == '\\') || (path[0] == '/' && path[1] == '/'))) {
    return true;
  }
  return false;
}

// Standard Windows CreateProcess argument quoting (CommandLineToArgvW rules).
std::wstring quote_win_arg(const std::wstring &arg) {
  if (!arg.empty() && arg.find_first_of(L" \t\n\v\"") == std::wstring::npos) {
    return arg;
  }
  std::wstring out;
  out.push_back(L'"');
  for (auto it = arg.begin();; ++it) {
    size_t backslashes = 0;
    while (it != arg.end() && *it == L'\\') {
      ++it;
      ++backslashes;
    }
    if (it == arg.end()) {
      out.append(backslashes * 2, L'\\');
      break;
    } else if (*it == L'"') {
      out.append(backslashes * 2 + 1, L'\\');
      out.push_back(*it);
    } else {
      out.append(backslashes, L'\\');
      out.push_back(*it);
    }
  }
  out.push_back(L'"');
  return out;
}

// Non-blocking drain using PeekNamedPipe so a longer-lived grandchild holding
// the write end of stdout/stderr can never block the parent indefinitely.
void peek_drain_win_pipe(HANDLE pipe, std::string &out) {
  char buf[2048];
  for (;;) {
    DWORD avail = 0;
    if (!PeekNamedPipe(pipe, nullptr, 0, nullptr, &avail, nullptr) || avail == 0) {
      break;
    }
    const DWORD to_read = std::min<DWORD>(avail, static_cast<DWORD>(sizeof(buf)));
    DWORD got = 0;
    if (!ReadFile(pipe, buf, to_read, &got, nullptr) || got == 0) {
      break;
    }
    if (out.size() < kMaxCommandOutputBytes) {
      const size_t take = std::min(static_cast<size_t>(got), kMaxCommandOutputBytes - out.size());
      out.append(buf, take);
    }
  }
}

void close_native_socket(intptr_t s) {
  if (s >= 0) closesocket(static_cast<SOCKET>(s));
}
#else
std::filesystem::path utf8_to_path(std::string_view utf8) {
  return std::filesystem::path(std::string(utf8));
}

std::string path_to_utf8(const std::filesystem::path &path) {
  return path.string();
}

std::string get_env_utf8(const char *name) {
  const char *v = std::getenv(name);
  return v ? std::string(v) : std::string{};
}

bool is_unc_path_utf8(std::string_view path) {
  return path.size() >= 2 &&
         ((path[0] == '\\' && path[1] == '\\') || (path[0] == '/' && path[1] == '/'));
}

void close_native_socket(intptr_t s) {
  if (s >= 0) ::close(static_cast<int>(s));
}
#endif

bool is_regular_executable_file(const std::filesystem::path &path) {
  std::error_code ec;
  if (!std::filesystem::is_regular_file(path, ec) || ec) return false;
#ifndef _WIN32
  return ::access(path.c_str(), X_OK) == 0;
#else
  return true;
#endif
}

bool is_absolute_local_dir(std::string_view dir) {
  const std::string_view trimmed = trim_ascii(dir);
  if (trimmed.empty() || is_unc_path_utf8(trimmed)) return false;
  const std::filesystem::path p = utf8_to_path(trimmed);
  return p.is_absolute();
}

}  // namespace

bool is_valid_adb_executable_path(std::string_view path) {
  const std::string_view trimmed = trim_ascii(path);
  if (trimmed.empty()) return false;
  if (is_unc_path_utf8(trimmed)) return false;
  const std::filesystem::path p = utf8_to_path(trimmed);
  if (!p.is_absolute()) return false;
#ifdef _WIN32
  // Require local drive root (e.g. "C:\..."), never drive-relative or UNC.
  const std::wstring w = p.wstring();
  if (w.size() < 3 || !((w[0] >= L'A' && w[0] <= L'Z') || (w[0] >= L'a' && w[0] <= L'z')) ||
      w[1] != L':' || (w[2] != L'\\' && w[2] != L'/')) {
    return false;
  }
  const std::string filename = to_lower_ascii(path_to_utf8(p.filename()));
  return filename == "adb.exe";
#else
  const std::string filename = path_to_utf8(p.filename());
  return filename == "adb";
#endif
}

bool is_wireless_adb_serial(std::string_view serial) {
  if (serial.empty()) return false;
  if (serial.find(':') != std::string_view::npos) return true;
  const std::string lower = to_lower_ascii(serial);
  if (lower.find("._adb-tls-connect._tcp") != std::string::npos ||
      lower.find("._adb-tls-pairing._tcp") != std::string::npos ||
      lower.find("._adb._tcp") != std::string::npos ||
      lower.find("._tcp") != std::string::npos) {
    return true;
  }
  return false;
}

bool is_emulator_adb_serial(std::string_view serial) {
  const std::string lower = to_lower_ascii(serial);
  return lower.rfind("emulator-", 0) == 0;
}

std::vector<AdbDeviceEntry> parse_adb_devices_output(std::string_view output) {
  std::vector<AdbDeviceEntry> entries;
  size_t pos = 0;
  while (pos < output.size()) {
    const size_t eol = output.find('\n', pos);
    const std::string_view raw_line =
        (eol == std::string_view::npos) ? output.substr(pos) : output.substr(pos, eol - pos);
    pos = (eol == std::string_view::npos) ? output.size() : eol + 1;

    const std::string_view line = trim_ascii(raw_line);
    if (line.empty()) continue;
    if (line.rfind("List of devices attached", 0) == 0) continue;
    if (line.front() == '*') continue;

    const size_t sep = line.find_first_of(" \t");
    if (sep == std::string_view::npos) continue;
    const std::string_view serial = line.substr(0, sep);
    const std::string_view rest = trim_ascii(line.substr(sep));
    if (serial.empty() || rest.empty()) continue;

    AdbDeviceEntry entry;
    entry.serial = std::string(serial);

    std::string_view kv_part;
    if (rest.rfind("no permissions", 0) == 0) {
      entry.raw_state = "no permissions";
      entry.state = AdbDeviceState::NoPermissions;
      kv_part = rest.substr(std::strlen("no permissions"));
    } else {
      const size_t state_end = rest.find_first_of(" \t");
      const std::string_view state_token =
          (state_end == std::string_view::npos) ? rest : rest.substr(0, state_end);
      entry.raw_state = std::string(state_token);
      kv_part = (state_end == std::string_view::npos) ? std::string_view{} : rest.substr(state_end);

      if (state_token == "device") {
        entry.state = AdbDeviceState::Ready;
      } else if (state_token == "unauthorized") {
        entry.state = AdbDeviceState::Unauthorized;
      } else if (state_token == "offline") {
        entry.state = AdbDeviceState::Offline;
      } else {
        entry.state = AdbDeviceState::Other;
      }
    }

    size_t kv_pos = 0;
    while (kv_pos < kv_part.size()) {
      const size_t tok_start = kv_part.find_first_not_of(" \t", kv_pos);
      if (tok_start == std::string_view::npos) break;
      const size_t tok_end = kv_part.find_first_of(" \t", tok_start);
      const std::string_view tok =
          (tok_end == std::string_view::npos)
              ? kv_part.substr(tok_start)
              : kv_part.substr(tok_start, tok_end - tok_start);
      kv_pos = (tok_end == std::string_view::npos) ? kv_part.size() : tok_end;

      const size_t colon = tok.find(':');
      if (colon == std::string_view::npos) continue;
      const std::string_view key = tok.substr(0, colon);
      const std::string_view val = tok.substr(colon + 1);
      if (key == "model") entry.model = std::string(val);
      else if (key == "product") entry.product = std::string(val);
      else if (key == "device") entry.device = std::string(val);
      else if (key == "usb") entry.usb_path = std::string(val);
      else if (key == "transport_id") entry.transport_id = std::string(val);
    }

    if (is_wireless_adb_serial(entry.serial)) {
      entry.state = AdbDeviceState::WirelessRejected;
    } else if (is_emulator_adb_serial(entry.serial)) {
      entry.state = AdbDeviceState::EmulatorRejected;
    }

    entries.push_back(std::move(entry));
  }
  return entries;
}

AdbSelectionOutcome select_adb_usb_device(const std::vector<AdbDeviceEntry> &entries,
                                          std::string_view requested_serial) {
  AdbSelectionOutcome out;
  const std::string_view wanted = trim_ascii(requested_serial);

  std::vector<AdbDeviceEntry> unauthorized;
  std::vector<AdbDeviceEntry> offline;
  std::vector<AdbDeviceEntry> no_perms;
  size_t wireless_count = 0;

  for (const auto &entry : entries) {
    switch (entry.state) {
      case AdbDeviceState::Ready:
        out.ready_usb_devices.push_back(entry);
        break;
      case AdbDeviceState::Unauthorized:
        unauthorized.push_back(entry);
        break;
      case AdbDeviceState::Offline:
        offline.push_back(entry);
        break;
      case AdbDeviceState::NoPermissions:
        no_perms.push_back(entry);
        break;
      case AdbDeviceState::WirelessRejected:
        ++wireless_count;
        break;
      case AdbDeviceState::EmulatorRejected:
      case AdbDeviceState::Other:
        break;
    }
  }

  if (!wanted.empty()) {
    if (is_wireless_adb_serial(wanted)) {
      out.diagnostic = "Wireless ADB serial is not allowed. Connect the phone with a USB data cable.";
      return out;
    }
    for (const auto &entry : out.ready_usb_devices) {
      if (entry.serial == wanted) {
        out.selected = entry;
        return out;
      }
    }
    for (const auto &entry : unauthorized) {
      if (entry.serial == wanted) {
        out.diagnostic = "USB device " + entry.serial +
                         " is unauthorized. Unlock the phone and tap Allow on the 'Allow USB debugging?' prompt.";
        return out;
      }
    }
    for (const auto &entry : offline) {
      if (entry.serial == wanted) {
        out.diagnostic = "USB device " + entry.serial +
                         " is offline. Unplug and replug the USB data cable.";
        return out;
      }
    }
    for (const auto &entry : no_perms) {
      if (entry.serial == wanted) {
        out.diagnostic = "No USB permission for " + entry.serial +
                         ". Check Linux udev rules or plugdev group membership.";
        return out;
      }
    }
    out.diagnostic = "Waiting for USB device " + std::string(wanted);
    return out;
  }

  if (out.ready_usb_devices.size() == 1) {
    out.selected = out.ready_usb_devices.front();
    return out;
  }
  if (out.ready_usb_devices.size() > 1) {
    out.multiple_ready = true;
    std::ostringstream msg;
    msg << "Multiple USB phones attached (";
    for (size_t i = 0; i < out.ready_usb_devices.size(); ++i) {
      if (i > 0) msg << ", ";
      msg << out.ready_usb_devices[i].serial;
    }
    msg << "). Pick one in the dock or set Device serial in Properties.";
    out.diagnostic = msg.str();
    return out;
  }
  if (!unauthorized.empty()) {
    out.diagnostic = "USB device " + unauthorized.front().serial +
                     " is unauthorized. Unlock the phone and tap Allow on the 'Allow USB debugging?' prompt.";
    return out;
  }
  if (!no_perms.empty()) {
    out.diagnostic = "No USB permission for " + no_perms.front().serial +
                     ". Check Linux udev rules or plugdev group membership.";
    return out;
  }
  if (!offline.empty()) {
    out.diagnostic = "USB device " + offline.front().serial +
                     " is offline. Unplug and replug the USB data cable.";
    return out;
  }
  if (wireless_count > 0) {
    out.diagnostic = "Wireless ADB devices are ignored. Connect the phone with a USB data cable.";
    return out;
  }
  out.diagnostic = "Waiting for USB (ADB) phone. Turn on USB debugging on the phone and connect a USB data cable.";
  return out;
}

std::string find_adb_executable(std::string_view configured_path) {
  const std::string_view trimmed = trim_ascii(configured_path);
  if (!trimmed.empty()) {
    if (!is_valid_adb_executable_path(trimmed)) {
      return {};
    }
    const std::filesystem::path p = utf8_to_path(trimmed);
    if (is_regular_executable_file(p)) {
      return path_to_utf8(p);
    }
    return {};
  }

#ifdef _WIN32
  constexpr const wchar_t *kExeNameW = L"adb.exe";
  constexpr char kPathSep = ';';
  const std::string path_env = get_env_utf8(L"PATH");
#else
  constexpr const char *kExeName = "adb";
  constexpr char kPathSep = ':';
  const std::string path_env = get_env_utf8("PATH");
#endif

  // 1. Search absolute, non-UNC entries in PATH (skip relative directories).
  size_t pos = 0;
  while (pos < path_env.size()) {
    const size_t sep = path_env.find(kPathSep, pos);
    const std::string_view dir =
        (sep == std::string::npos)
            ? std::string_view(path_env).substr(pos)
            : std::string_view(path_env).substr(pos, sep - pos);
    pos = (sep == std::string::npos) ? path_env.size() : sep + 1;
    if (!is_absolute_local_dir(dir)) continue;
#ifdef _WIN32
    const std::filesystem::path candidate = utf8_to_path(dir) / kExeNameW;
#else
    const std::filesystem::path candidate = utf8_to_path(dir) / kExeName;
#endif
    const std::string utf8 = path_to_utf8(candidate);
    if (is_valid_adb_executable_path(utf8) && is_regular_executable_file(candidate)) {
      return utf8;
    }
  }

  // 2. Search Android SDK environment variables and standard SDK locations.
  std::vector<std::filesystem::path> candidates;
#ifdef _WIN32
  for (const wchar_t *var : {L"ANDROID_SDK_ROOT", L"ANDROID_HOME"}) {
    const std::string root = get_env_utf8(var);
    if (is_absolute_local_dir(root)) {
      candidates.push_back(utf8_to_path(root) / L"platform-tools" / kExeNameW);
    }
  }
  const std::string local_app_data = get_env_utf8(L"LOCALAPPDATA");
  if (is_absolute_local_dir(local_app_data)) {
    candidates.push_back(utf8_to_path(local_app_data) / L"Android" / L"Sdk" /
                         L"platform-tools" / kExeNameW);
  }
  candidates.push_back(std::filesystem::path(L"C:\\Android\\platform-tools") / kExeNameW);
  candidates.push_back(std::filesystem::path(L"C:\\platform-tools") / kExeNameW);
#else
  for (const char *var : {"ANDROID_SDK_ROOT", "ANDROID_HOME"}) {
    const std::string root = get_env_utf8(var);
    if (is_absolute_local_dir(root)) {
      candidates.push_back(utf8_to_path(root) / "platform-tools" / kExeName);
    }
  }
  const std::string home = get_env_utf8("HOME");
  if (is_absolute_local_dir(home)) {
    candidates.push_back(utf8_to_path(home) / "Android" / "Sdk" / "platform-tools" / kExeName);
    candidates.push_back(utf8_to_path(home) / "android-sdk" / "platform-tools" / kExeName);
  }
  candidates.push_back("/usr/bin/adb");
  candidates.push_back("/usr/local/bin/adb");
#endif

  for (const auto &candidate : candidates) {
    const std::string utf8 = path_to_utf8(candidate);
    if (is_valid_adb_executable_path(utf8) && is_regular_executable_file(candidate)) {
      return utf8;
    }
  }
  return {};
}

CommandResult run_adb_command(const std::string &executable,
                              const std::vector<std::string> &args,
                              int timeout_ms,
                              const std::atomic<bool> *cancel_flag) {
  CommandResult result;
  if (executable.empty()) return result;
  if (cancel_flag && cancel_flag->load()) {
    result.cancelled = true;
    return result;
  }
  const int bounded_timeout_ms = std::clamp(timeout_ms, 200, 30000);

#ifdef _WIN32
  SECURITY_ATTRIBUTES sa = {};
  sa.nLength = sizeof(sa);
  sa.bInheritHandle = TRUE;

  HANDLE stdout_read = nullptr, stdout_write = nullptr;
  HANDLE stderr_read = nullptr, stderr_write = nullptr;
  if (!CreatePipe(&stdout_read, &stdout_write, &sa, 0)) return result;
  if (!CreatePipe(&stderr_read, &stderr_write, &sa, 0)) {
    CloseHandle(stdout_read);
    CloseHandle(stdout_write);
    return result;
  }
  SetHandleInformation(stdout_read, HANDLE_FLAG_INHERIT, 0);
  SetHandleInformation(stderr_read, HANDLE_FLAG_INHERIT, 0);

  // Use PROC_THREAD_ATTRIBUTE_HANDLE_LIST so ONLY stdout_write and stderr_write
  // are inherited by the child (and any adb server grandchild it spawns), never
  // arbitrary OBS sockets or open files.
  SIZE_T attr_size = 0;
  InitializeProcThreadAttributeList(nullptr, 1, 0, &attr_size);
  std::vector<uint8_t> attr_buf(attr_size);
  auto *attr_list = reinterpret_cast<LPPROC_THREAD_ATTRIBUTE_LIST>(attr_buf.data());
  bool attr_ready = false;
  HANDLE inherited_handles[2] = {stdout_write, stderr_write};
  if (attr_size > 0 && InitializeProcThreadAttributeList(attr_list, 1, 0, &attr_size)) {
    if (UpdateProcThreadAttribute(attr_list, 0, PROC_THREAD_ATTRIBUTE_HANDLE_LIST,
                                  inherited_handles, sizeof(inherited_handles), nullptr, nullptr)) {
      attr_ready = true;
    } else {
      DeleteProcThreadAttributeList(attr_list);
    }
  }
  if (!attr_ready) {
    CloseHandle(stdout_read);
    CloseHandle(stdout_write);
    CloseHandle(stderr_read);
    CloseHandle(stderr_write);
    return result;
  }

  std::wstring exe_w = utf8_to_wide(executable);
  std::wstring cmdline = quote_win_arg(exe_w);
  for (const auto &arg : args) {
    cmdline.push_back(L' ');
    cmdline += quote_win_arg(utf8_to_wide(arg));
  }

  STARTUPINFOEXW si = {};
  si.StartupInfo.cb = sizeof(si);
  si.StartupInfo.dwFlags = STARTF_USESTDHANDLES;
  si.StartupInfo.hStdOutput = stdout_write;
  si.StartupInfo.hStdError = stderr_write;
  si.StartupInfo.hStdInput = nullptr;
  si.lpAttributeList = attr_list;

  PROCESS_INFORMATION pi = {};
  // Direct CreateProcessW with explicit application name, CREATE_NO_WINDOW,
  // and EXTENDED_STARTUPINFO_PRESENT (never invokes a shell, no console window).
  const BOOL ok = CreateProcessW(
      exe_w.c_str(),
      cmdline.data(),
      nullptr,
      nullptr,
      TRUE,
      CREATE_NO_WINDOW | EXTENDED_STARTUPINFO_PRESENT,
      nullptr,
      nullptr,
      &si.StartupInfo,
      &pi);

  DeleteProcThreadAttributeList(attr_list);
  CloseHandle(stdout_write);
  CloseHandle(stderr_write);

  if (!ok) {
    CloseHandle(stdout_read);
    CloseHandle(stderr_read);
    return result;
  }
  result.launched = true;

  // Poll pipes with PeekNamedPipe alongside the child process handle so that
  // even if a longer-lived grandchild (e.g. adb server) holds the write end
  // open, we return as soon as the direct child exits (after draining buffered
  // bytes) or at the deadline / cancel_flag without ever deadlocking.
  const auto deadline =
      std::chrono::steady_clock::now() + std::chrono::milliseconds(bounded_timeout_ms);
  bool child_exited = false;
  for (;;) {
    peek_drain_win_pipe(stdout_read, result.stdout_text);
    peek_drain_win_pipe(stderr_read, result.stderr_text);

    if (cancel_flag && cancel_flag->load()) {
      result.cancelled = true;
      if (!child_exited) {
        TerminateProcess(pi.hProcess, 1);
        WaitForSingleObject(pi.hProcess, 500);
      }
      break;
    }

    const DWORD wait = WaitForSingleObject(pi.hProcess, 15);
    if (wait == WAIT_OBJECT_0) {
      child_exited = true;
      // Final drain of anything written right before child exit.
      peek_drain_win_pipe(stdout_read, result.stdout_text);
      peek_drain_win_pipe(stderr_read, result.stderr_text);
      break;
    }
    if (std::chrono::steady_clock::now() >= deadline) {
      result.timed_out = true;
      TerminateProcess(pi.hProcess, 1);
      WaitForSingleObject(pi.hProcess, 500);
      peek_drain_win_pipe(stdout_read, result.stdout_text);
      peek_drain_win_pipe(stderr_read, result.stderr_text);
      break;
    }
  }

  DWORD exit_code = 1;
  if (GetExitCodeProcess(pi.hProcess, &exit_code)) {
    result.exit_code = static_cast<int>(exit_code);
  }
  CloseHandle(pi.hProcess);
  CloseHandle(pi.hThread);
  CloseHandle(stdout_read);
  CloseHandle(stderr_read);
  return result;
#else
  int stdout_pipe[2] = {-1, -1};
  int stderr_pipe[2] = {-1, -1};
  if (::pipe2(stdout_pipe, O_CLOEXEC) != 0) return result;
  if (::pipe2(stderr_pipe, O_CLOEXEC) != 0) {
    ::close(stdout_pipe[0]);
    ::close(stdout_pipe[1]);
    return result;
  }

  // Prepare argv and max_fd BEFORE fork() so the child performs zero heap
  // allocations between fork() and execv().
  std::vector<char *> argv;
  argv.reserve(args.size() + 2);
  argv.push_back(const_cast<char *>(executable.c_str()));
  for (const auto &arg : args) {
    argv.push_back(const_cast<char *>(arg.c_str()));
  }
  argv.push_back(nullptr);

  long max_fd = ::sysconf(_SC_OPEN_MAX);
  if (max_fd < 3 || max_fd > 65536) max_fd = 1024;

  const pid_t pid = ::fork();
  if (pid < 0) {
    ::close(stdout_pipe[0]);
    ::close(stdout_pipe[1]);
    ::close(stderr_pipe[0]);
    ::close(stderr_pipe[1]);
    return result;
  }
  if (pid == 0) {
    ::dup2(stdout_pipe[1], STDOUT_FILENO);
    ::dup2(stderr_pipe[1], STDERR_FILENO);
    const int devnull = ::open("/dev/null", O_RDONLY);
    if (devnull >= 0) {
      ::dup2(devnull, STDIN_FILENO);
      if (devnull > STDERR_FILENO) ::close(devnull);
    }
    // Close every inherited descriptor >= 3 so adb / adb server never holds
    // OBS sockets, files, or pipe ends open after OBS exits.
    bool closed_via_range = false;
#if defined(__linux__) && defined(SYS_close_range)
    if (::syscall(SYS_close_range, 3u, ~0u, 0u) == 0) {
      closed_via_range = true;
    }
#endif
    if (!closed_via_range) {
      for (int fd = 3; fd < static_cast<int>(max_fd); ++fd) {
        ::close(fd);
      }
    }
    ::execv(executable.c_str(), argv.data());
    ::_exit(127);
  }

  result.launched = true;
  ::close(stdout_pipe[1]);
  ::close(stderr_pipe[1]);
  fcntl(stdout_pipe[0], F_SETFL, O_NONBLOCK);
  fcntl(stderr_pipe[0], F_SETFL, O_NONBLOCK);

  const auto drain_fd = [](int fd, std::string &dst, bool &open_flag) {
    char buf[1024];
    for (;;) {
      const ssize_t n = ::read(fd, buf, sizeof(buf));
      if (n > 0) {
        if (dst.size() < kMaxCommandOutputBytes) {
          const size_t take =
              std::min(static_cast<size_t>(n), kMaxCommandOutputBytes - dst.size());
          dst.append(buf, take);
        }
      } else if (n == 0) {
        open_flag = false;
        break;
      } else {
        if (errno == EINTR) continue;
        if (errno == EAGAIN || errno == EWOULDBLOCK) break;
        open_flag = false;
        break;
      }
    }
  };

  const auto deadline =
      std::chrono::steady_clock::now() + std::chrono::milliseconds(bounded_timeout_ms);
  bool out_open = true;
  bool err_open = true;
  int status = 0;
  bool exited = false;

  while (!exited || (out_open || err_open)) {
    if (cancel_flag && cancel_flag->load()) {
      result.cancelled = true;
      if (!exited) ::kill(pid, SIGKILL);
      break;
    }
    const auto now = std::chrono::steady_clock::now();
    if (now >= deadline) {
      result.timed_out = true;
      if (!exited) ::kill(pid, SIGKILL);
      break;
    }

    if (!exited) {
      const pid_t w = ::waitpid(pid, &status, WNOHANG);
      if (w == pid) {
        exited = true;
        // Final non-blocking drain in case a grandchild still holds the pipe
        // open; do not hang waiting for EOF from a grandchild.
        if (out_open) drain_fd(stdout_pipe[0], result.stdout_text, out_open);
        if (err_open) drain_fd(stderr_pipe[0], result.stderr_text, err_open);
        break;
      }
    }

    const int remaining_ms = static_cast<int>(
        std::chrono::duration_cast<std::chrono::milliseconds>(deadline - now).count());
    pollfd fds[2];
    nfds_t nfds = 0;
    int out_idx = -1, err_idx = -1;
    if (out_open) {
      out_idx = static_cast<int>(nfds);
      fds[nfds++] = {stdout_pipe[0], POLLIN, 0};
    }
    if (err_open) {
      err_idx = static_cast<int>(nfds);
      fds[nfds++] = {stderr_pipe[0], POLLIN, 0};
    }
    if (nfds == 0) {
      std::this_thread::sleep_for(std::chrono::milliseconds(10));
      continue;
    }
    const int ready = ::poll(fds, nfds, std::max(1, std::min(remaining_ms, 50)));
    if (ready > 0) {
      if (out_idx >= 0 && (fds[out_idx].revents & (POLLIN | POLLHUP | POLLERR))) {
        drain_fd(stdout_pipe[0], result.stdout_text, out_open);
      }
      if (err_idx >= 0 && (fds[err_idx].revents & (POLLIN | POLLHUP | POLLERR))) {
        drain_fd(stderr_pipe[0], result.stderr_text, err_open);
      }
    }
  }

  ::close(stdout_pipe[0]);
  ::close(stderr_pipe[0]);

  // Always reap the child so no zombie is ever left behind.
  while (!exited) {
    const pid_t w = ::waitpid(pid, &status, 0);
    if (w == pid) {
      exited = true;
    } else if (w < 0 && errno == EINTR) {
      continue;
    } else {
      break;
    }
  }
  if (exited && WIFEXITED(status)) {
    result.exit_code = WEXITSTATUS(status);
  }
  return result;
#endif
}

AdbForwardManager::AdbForwardManager(Runner runner)
    : runner_(runner ? std::move(runner) : Runner(run_adb_command)) {}

AdbForwardManager::~AdbForwardManager() {
  remove_all_owned_forwards();
}

void AdbForwardManager::reconcile_with_forward_list(const std::string &adb_path,
                                                    const std::atomic<bool> *cancel_flag) {
  if (adb_path.empty()) return;
  {
    std::lock_guard<std::mutex> lock(mutex_);
    if (forwards_.empty()) return;
  }
  const CommandResult res = runner_(adb_path, {"forward", "--list"}, 2000, cancel_flag);
  if (!res.launched || res.timed_out || res.cancelled || res.exit_code != 0) {
    return;
  }

  // Each line of `adb forward --list` is: "<serial> tcp:<local> tcp:<remote>"
  std::set<std::tuple<std::string, int, int>> live;
  size_t pos = 0;
  while (pos < res.stdout_text.size()) {
    const size_t eol = res.stdout_text.find('\n', pos);
    const std::string_view raw =
        (eol == std::string::npos)
            ? std::string_view(res.stdout_text).substr(pos)
            : std::string_view(res.stdout_text).substr(pos, eol - pos);
    pos = (eol == std::string::npos) ? res.stdout_text.size() : eol + 1;

    std::istringstream iss{std::string(trim_ascii(raw))};
    std::string serial, local_spec, remote_spec;
    if (!(iss >> serial >> local_spec >> remote_spec)) continue;
    if (local_spec.rfind("tcp:", 0) != 0 || remote_spec.rfind("tcp:", 0) != 0) continue;
    int local_port = 0, remote_port = 0;
    const auto lp = std::from_chars(local_spec.data() + 4,
                                    local_spec.data() + local_spec.size(), local_port);
    const auto rp = std::from_chars(remote_spec.data() + 4,
                                    remote_spec.data() + remote_spec.size(), remote_port);
    if (lp.ec == std::errc{} && rp.ec == std::errc{} &&
        local_port >= 1 && local_port <= 65535 && remote_port >= 1 && remote_port <= 65535) {
      live.emplace(std::move(serial), local_port, remote_port);
    }
  }

  std::lock_guard<std::mutex> lock(mutex_);
  std::erase_if(forwards_, [&](const ForwardEntry &e) {
    return live.find({e.serial, e.local_port, e.remote_port}) == live.end();
  });
}

int AdbForwardManager::ensure_forward(const std::string &adb_path,
                                      const std::string &serial,
                                      int remote_port,
                                      const std::string &transport_id,
                                      const std::atomic<bool> *cancel_flag) {
  if (adb_path.empty() || serial.empty() || remote_port < 1 || remote_port > 65535) {
    return 0;
  }
  if (is_wireless_adb_serial(serial) || is_emulator_adb_serial(serial)) {
    return 0;
  }

  int stale_local_port = 0;
  {
    std::lock_guard<std::mutex> lock(mutex_);
    last_adb_path_ = adb_path;
    for (auto it = forwards_.begin(); it != forwards_.end(); ++it) {
      if (it->serial == serial && it->remote_port == remote_port) {
        if (transport_id.empty() || it->transport_id.empty() ||
            it->transport_id == transport_id) {
          return it->local_port;
        }
        // Device re-enumerated with a new transport_id (quick unplug/replug).
        stale_local_port = it->local_port;
        forwards_.erase(it);
        break;
      }
    }
  }

  if (stale_local_port > 0) {
    runner_(adb_path,
            {"-s", serial, "forward", "--remove", "tcp:" + std::to_string(stale_local_port)},
            1000, cancel_flag);
  }

  const CommandResult res = runner_(
      adb_path,
      {"-s", serial, "forward", "tcp:0", "tcp:" + std::to_string(remote_port)},
      3000, cancel_flag);
  if (!res.launched || res.timed_out || res.cancelled || res.exit_code != 0) {
    return 0;
  }
  const std::string_view port_str = trim_ascii(res.stdout_text);
  int local_port = 0;
  const auto parsed =
      std::from_chars(port_str.data(), port_str.data() + port_str.size(), local_port);
  if (parsed.ec != std::errc{} || parsed.ptr != port_str.data() + port_str.size() ||
      local_port < 1 || local_port > 65535) {
    return 0;
  }

  std::lock_guard<std::mutex> lock(mutex_);
  last_adb_path_ = adb_path;
  forwards_.push_back({serial, transport_id, local_port, remote_port});
  return local_port;
}

void AdbForwardManager::remove_forwards_for_serial(const std::string &adb_path,
                                                   const std::string &serial,
                                                   const std::atomic<bool> *cancel_flag) {
  std::vector<ForwardEntry> to_remove;
  std::string exe;
  {
    std::lock_guard<std::mutex> lock(mutex_);
    exe = adb_path.empty() ? last_adb_path_ : adb_path;
    for (auto it = forwards_.begin(); it != forwards_.end();) {
      if (it->serial == serial) {
        to_remove.push_back(*it);
        it = forwards_.erase(it);
      } else {
        ++it;
      }
    }
  }
  if (exe.empty()) return;
  for (const auto &entry : to_remove) {
    // Remove ONLY the exact forward this plugin created.
    runner_(exe,
            {"-s", entry.serial, "forward", "--remove",
             "tcp:" + std::to_string(entry.local_port)},
            1500, cancel_flag);
  }
}

void AdbForwardManager::remove_all_owned_forwards(int total_budget_ms,
                                                  const std::atomic<bool> *cancel_flag) {
  std::vector<ForwardEntry> to_remove;
  std::string exe;
  {
    std::lock_guard<std::mutex> lock(mutex_);
    exe = last_adb_path_;
    to_remove.swap(forwards_);
  }
  if (exe.empty() || to_remove.empty()) return;
  const auto deadline =
      std::chrono::steady_clock::now() + std::chrono::milliseconds(std::max(200, total_budget_ms));
  for (const auto &entry : to_remove) {
    const auto now = std::chrono::steady_clock::now();
    if (now >= deadline) break;
    const int rem = static_cast<int>(
        std::chrono::duration_cast<std::chrono::milliseconds>(deadline - now).count());
    runner_(exe,
            {"-s", entry.serial, "forward", "--remove",
             "tcp:" + std::to_string(entry.local_port)},
            std::min(rem, 1000), cancel_flag);
  }
}

std::vector<AdbForwardManager::ForwardEntry> AdbForwardManager::owned_forwards() const {
  std::lock_guard<std::mutex> lock(mutex_);
  return forwards_;
}

AdbMediaInput::~AdbMediaInput() {
  close();
}

void AdbMediaInput::close() {
#ifndef OPENSTREAM_ADB_NO_FFMPEG
  if (avio_) {
    av_freep(&avio_->buffer);
    avio_context_free(&avio_);
  }
#endif
  if (sock_ >= 0) {
    close_native_socket(sock_);
    sock_ = -1;
  }
  parser_.reset();
  raw_buf_.clear();
  raw_offset_ = 0;
  ready_ts_.clear();
  ready_offset_ = 0;
}

bool AdbMediaInput::send_all(const uint8_t *data, size_t size, int timeout_ms) {
  if (sock_ < 0) return false;
  const int flags = openstream_socket_send_flags();
  const auto deadline =
      std::chrono::steady_clock::now() + std::chrono::milliseconds(timeout_ms);
  size_t sent_total = 0;
  while (sent_total < size) {
    if ((stop_flag_ && stop_flag_->load()) ||
        (renegotiate_flag_ && renegotiate_flag_->load())) {
      return false;
    }
    const auto now = std::chrono::steady_clock::now();
    if (now >= deadline) return false;
    const int wait_ms = static_cast<int>(
        std::min<int64_t>(200, std::chrono::duration_cast<std::chrono::milliseconds>(deadline - now).count()));
#ifdef _WIN32
    fd_set wfds;
    FD_ZERO(&wfds);
    FD_SET(static_cast<SOCKET>(sock_), &wfds);
    timeval tv = {wait_ms / 1000, (wait_ms % 1000) * 1000};
    const int ready = ::select(0, nullptr, &wfds, nullptr, &tv);
#else
    pollfd pfd = {static_cast<int>(sock_), POLLOUT, 0};
    const int ready = ::poll(&pfd, 1, std::max(1, wait_ms));
#endif
    if (ready == 0) continue;
    if (ready < 0) return false;
#ifdef _WIN32
    const int n = ::send(static_cast<SOCKET>(sock_),
                         reinterpret_cast<const char *>(data + sent_total),
                         static_cast<int>(size - sent_total), flags);
#else
    const ssize_t n = ::send(static_cast<int>(sock_), data + sent_total, size - sent_total, flags);
#endif
    if (n <= 0) return false;
    sent_total += static_cast<size_t>(n);
  }
  return true;
}

int AdbMediaInput::recv_with_interrupt(uint8_t *buf, size_t size, int timeout_ms) {
  if (sock_ < 0 || size == 0) return -1;
  const auto deadline =
      std::chrono::steady_clock::now() + std::chrono::milliseconds(timeout_ms);
  for (;;) {
    if ((stop_flag_ && stop_flag_->load()) ||
        (renegotiate_flag_ && renegotiate_flag_->load())) {
      return -2;
    }
    const auto now = std::chrono::steady_clock::now();
    if (now >= deadline) return -3;
    const int wait_ms = static_cast<int>(
        std::min<int64_t>(100, std::chrono::duration_cast<std::chrono::milliseconds>(deadline - now).count()));
#ifdef _WIN32
    fd_set rfds;
    FD_ZERO(&rfds);
    FD_SET(static_cast<SOCKET>(sock_), &rfds);
    timeval tv = {wait_ms / 1000, (wait_ms % 1000) * 1000};
    const int ready = ::select(0, &rfds, nullptr, nullptr, &tv);
#else
    pollfd pfd = {static_cast<int>(sock_), POLLIN, 0};
    const int ready = ::poll(&pfd, 1, std::max(1, wait_ms));
#endif
    if (ready == 0) continue;
    if (ready < 0) return -1;
#ifdef _WIN32
    const int n = ::recv(static_cast<SOCKET>(sock_),
                         reinterpret_cast<char *>(buf),
                         static_cast<int>(size), 0);
#else
    const ssize_t n = ::recv(static_cast<int>(sock_), buf, size, 0);
#endif
    if (n <= 0) return static_cast<int>(n);
    return static_cast<int>(n);
  }
}

int AdbMediaInput::open(AVFormatContext *format_ctx,
                        int local_port,
                        const std::string &reservation_token,
                        std::atomic<bool> *stop_flag,
                        std::atomic<bool> *renegotiate_flag,
                        std::string *error_out) {
  close();
  stop_flag_ = stop_flag;
  renegotiate_flag_ = renegotiate_flag;

  if (local_port < 1 || local_port > 65535) {
    if (error_out) *error_out = "Invalid local ADB media port";
    return -1;
  }
  std::vector<uint8_t> handshake;
  if (!build_auth_handshake(reservation_token, handshake)) {
    if (error_out) *error_out = "Missing or invalid reservation token for ADB media auth";
    return -1;
  }

#ifdef _WIN32
  SOCKET s = ::socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
  if (s == INVALID_SOCKET) {
    if (error_out) *error_out = "Could not create loopback TCP socket";
    return -1;
  }
  sock_ = static_cast<intptr_t>(s);
  u_long nonblock = 1;
  ioctlsocket(s, FIONBIO, &nonblock);
#else
  int s = ::socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
  if (s < 0) {
    if (error_out) *error_out = "Could not create loopback TCP socket";
    return -1;
  }
  sock_ = static_cast<intptr_t>(s);
  const int orig_flags = fcntl(s, F_GETFL, 0);
  if (orig_flags >= 0) fcntl(s, F_SETFL, orig_flags | O_NONBLOCK);
#endif

  int nodelay = 1;
  setsockopt(s, IPPROTO_TCP, TCP_NODELAY,
             reinterpret_cast<const char *>(&nodelay), sizeof(nodelay));
  int rcvbuf = kAdbSocketRcvBufBytes;
  setsockopt(s, SOL_SOCKET, SO_RCVBUF,
             reinterpret_cast<const char *>(&rcvbuf), sizeof(rcvbuf));
  openstream_suppress_send_sigpipe(s);

  // Strictly loopback 127.0.0.1 only.
  sockaddr_in addr = {};
  addr.sin_family = AF_INET;
  addr.sin_port = htons(static_cast<uint16_t>(local_port));
  inet_pton(AF_INET, "127.0.0.1", &addr.sin_addr);

  const int conn = ::connect(s, reinterpret_cast<sockaddr *>(&addr), sizeof(addr));
  bool connected = (conn == 0);
  if (!connected) {
#ifdef _WIN32
    const int err = WSAGetLastError();
    const bool in_progress = (err == WSAEWOULDBLOCK || err == WSAEINPROGRESS || err == WSAEALREADY);
#else
    const bool in_progress = (errno == EINPROGRESS || errno == EALREADY || errno == EWOULDBLOCK);
#endif
    if (in_progress) {
      const auto deadline =
          std::chrono::steady_clock::now() + std::chrono::milliseconds(kAdbConnectTimeoutMs);
      while (std::chrono::steady_clock::now() < deadline) {
        if ((stop_flag_ && stop_flag_->load()) ||
            (renegotiate_flag_ && renegotiate_flag_->load())) {
          break;
        }
#ifdef _WIN32
        fd_set wfds, efds;
        FD_ZERO(&wfds);
        FD_ZERO(&efds);
        FD_SET(s, &wfds);
        FD_SET(s, &efds);
        timeval tv = {0, 100 * 1000};
        const int sel = ::select(0, nullptr, &wfds, &efds, &tv);
#else
        pollfd pfd = {s, POLLOUT, 0};
        const int sel = ::poll(&pfd, 1, 100);
#endif
        if (sel > 0) {
          int so_err = 0;
#ifdef _WIN32
          int len = sizeof(so_err);
          connected = getsockopt(s, SOL_SOCKET, SO_ERROR,
                                 reinterpret_cast<char *>(&so_err), &len) == 0 && so_err == 0;
#else
          socklen_t len = sizeof(so_err);
          connected = getsockopt(s, SOL_SOCKET, SO_ERROR, &so_err, &len) == 0 && so_err == 0;
#endif
          break;
        }
        if (sel < 0) break;
      }
    }
  }
  if (!connected) {
    if (error_out) *error_out = "Could not connect to ADB media loopback port";
    close();
    return -1;
  }

  if (!send_all(handshake.data(), handshake.size(), kAdbHandshakeTimeoutMs)) {
    if (error_out) *error_out = "Failed to send ADB media auth handshake";
    close();
    return -1;
  }

  uint8_t reply[kAuthReplyBytes] = {};
  size_t reply_got = 0;
  while (reply_got < kAuthReplyBytes) {
    const int n = recv_with_interrupt(reply + reply_got, kAuthReplyBytes - reply_got,
                                      kAdbHandshakeTimeoutMs);
    if (n <= 0) {
      if (error_out) *error_out = "ADB media auth handshake timed out or closed";
      close();
      return -1;
    }
    reply_got += static_cast<size_t>(n);
  }

  const AuthReplyStatus auth = parse_auth_reply(reply, kAuthReplyBytes);
  if (auth != AuthReplyStatus::Ok) {
    if (error_out) {
      *error_out = (auth == AuthReplyStatus::Unauthorized)
                       ? "ADB media authentication rejected by phone"
                       : "Malformed ADB media auth reply";
    }
    close();
    return -1;
  }

#ifndef OPENSTREAM_ADB_NO_FFMPEG
  if (format_ctx) {
    constexpr int kAvioBufSize = 32 * 1024;
    auto *avio_buf = static_cast<uint8_t *>(av_malloc(kAvioBufSize));
    if (!avio_buf) {
      close();
      return AVERROR(ENOMEM);
    }
    avio_ = avio_alloc_context(avio_buf, kAvioBufSize, 0, this, &AdbMediaInput::read_packet_cb,
                               nullptr, nullptr);
    if (!avio_) {
      av_free(avio_buf);
      close();
      return AVERROR(ENOMEM);
    }
    format_ctx->pb = avio_;
    format_ctx->flags |= AVFMT_FLAG_CUSTOM_IO;
  }
#else
  (void)format_ctx;
#endif
  return 0;
}

int AdbMediaInput::read_packet_cb(void *opaque, uint8_t *buf, int buf_size) {
  auto *self = static_cast<AdbMediaInput *>(opaque);
  return self ? self->read_some(buf, buf_size) : -1;
}

int AdbMediaInput::read_some(uint8_t *buf, int buf_size) {
  if (!buf || buf_size <= 0) return -1;
  while (ready_offset_ >= ready_ts_.size()) {
    ready_ts_.clear();
    ready_offset_ = 0;

    if (raw_offset_ >= raw_buf_.size()) {
      raw_buf_.resize(32 * 1024);
      raw_offset_ = 0;
      const int n = recv_with_interrupt(raw_buf_.data(), raw_buf_.size(), kAdbReadTimeoutMs);
      if (n <= 0) {
        raw_buf_.clear();
#ifndef OPENSTREAM_ADB_NO_FFMPEG
        return (n == -2) ? AVERROR_EXIT : AVERROR_EOF;
#else
        return -1;
#endif
      }
      raw_buf_.resize(static_cast<size_t>(n));
    }

    size_t consumed = 0;
    FrameHeader header{};
    std::vector<uint8_t> payload;
    const ParseResult res = parser_.feed(
        raw_buf_.data() + raw_offset_, raw_buf_.size() - raw_offset_, consumed, header, payload);
    raw_offset_ += consumed;
    if (res == ParseResult::ProtocolError) {
#ifndef OPENSTREAM_ADB_NO_FFMPEG
      return AVERROR_INVALIDDATA;
#else
      return -1;
#endif
    }
    if (res == ParseResult::FrameReady) {
      if (header.type == kFrameTypeMedia && !payload.empty()) {
        ready_ts_ = std::move(payload);
        ready_offset_ = 0;
      }
    }
  }

  const size_t avail = ready_ts_.size() - ready_offset_;
  const size_t take = std::min(static_cast<size_t>(buf_size), avail);
  std::memcpy(buf, ready_ts_.data() + ready_offset_, take);
  ready_offset_ += take;
  return static_cast<int>(take);
}

}  // namespace openstream::adb
