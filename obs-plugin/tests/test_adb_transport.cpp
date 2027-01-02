#include "adb-framing.hpp"
#include "adb-transport.hpp"

#include <atomic>
#include <cassert>
#include <chrono>
#include <cstring>
#include <iostream>
#include <string>
#include <thread>
#include <vector>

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
#include <netinet/in.h>
#include <sys/socket.h>
#include <unistd.h>
#endif

namespace {

using namespace openstream::adb;

void test_framing_roundtrip_and_partial_reads() {
  std::vector<uint8_t> ts_payload(kMpegTsPacketSize * 3, 0xAB);
  ts_payload[0] = 0x47;
  ts_payload[188] = 0x47;
  ts_payload[376] = 0x47;

  std::vector<uint8_t> wire;
  assert(encode_frame(kFrameTypeMedia, kFrameFlagKeyframe, ts_payload.data(), ts_payload.size(), wire));
  assert(encode_frame(kFrameTypeHeartbeat, 0, nullptr, 0, wire));

  FrameParser parser;
  int frames_seen = 0;
  for (size_t i = 0; i < wire.size(); ++i) {
    size_t consumed = 0;
    FrameHeader hdr{};
    std::vector<uint8_t> payload;
    const ParseResult res = parser.feed(&wire[i], 1, consumed, hdr, payload);
    assert(consumed == 1);
    if (res == ParseResult::FrameReady) {
      ++frames_seen;
      if (frames_seen == 1) {
        assert(hdr.type == kFrameTypeMedia);
        assert(hdr.flags == kFrameFlagKeyframe);
        assert(hdr.length == ts_payload.size());
        assert(payload == ts_payload);
      } else if (frames_seen == 2) {
        assert(hdr.type == kFrameTypeHeartbeat);
        assert(hdr.length == 0);
        assert(payload.empty());
      }
    } else {
      assert(res == ParseResult::NeedMore);
    }
  }
  assert(frames_seen == 2);
}

void test_framing_oversize_and_malformed() {
  uint8_t oversize_hdr[kFrameHeaderBytes] = {kFrameTypeMedia, 0, 0, 0, 0, 0, 0, 0};
  write_be32(oversize_hdr + 4, static_cast<uint32_t>(kMaxFrameBytes + kMpegTsPacketSize));
  {
    FrameParser parser;
    size_t consumed = 0;
    FrameHeader hdr{};
    std::vector<uint8_t> payload;
    assert(parser.feed(oversize_hdr, sizeof(oversize_hdr), consumed, hdr, payload) ==
           ParseResult::ProtocolError);
  }

  uint8_t unaligned_hdr[kFrameHeaderBytes] = {kFrameTypeMedia, 0, 0, 0, 0, 0, 0, 100};
  {
    FrameParser parser;
    size_t consumed = 0;
    FrameHeader hdr{};
    std::vector<uint8_t> payload;
    assert(parser.feed(unaligned_hdr, sizeof(unaligned_hdr), consumed, hdr, payload) ==
           ParseResult::ProtocolError);
  }

  uint8_t bad_hb[kFrameHeaderBytes] = {kFrameTypeHeartbeat, 0, 0, 0, 0, 0, 0, 4};
  {
    FrameParser parser;
    size_t consumed = 0;
    FrameHeader hdr{};
    std::vector<uint8_t> payload;
    assert(parser.feed(bad_hb, sizeof(bad_hb), consumed, hdr, payload) ==
           ParseResult::ProtocolError);
  }

  uint8_t bad_reserved[kFrameHeaderBytes] = {kFrameTypeHeartbeat, 0, 0x01, 0, 0, 0, 0, 0};
  {
    FrameParser parser;
    size_t consumed = 0;
    FrameHeader hdr{};
    std::vector<uint8_t> payload;
    assert(parser.feed(bad_reserved, sizeof(bad_reserved), consumed, hdr, payload) ==
           ParseResult::ProtocolError);
  }

  uint8_t bad_type[kFrameHeaderBytes] = {0x99, 0, 0, 0, 0, 0, 0, 0};
  {
    FrameParser parser;
    size_t consumed = 0;
    FrameHeader hdr{};
    std::vector<uint8_t> payload;
    assert(parser.feed(bad_type, sizeof(bad_type), consumed, hdr, payload) ==
           ParseResult::ProtocolError);
  }
}

void test_auth_handshake_and_reply() {
  std::vector<uint8_t> hs;
  assert(!build_auth_handshake("too-short", hs));
  assert(!build_auth_handshake(std::string(kMaxTokenBytes + 1, 'a'), hs));

  const std::string token = "0123456789abcdef0123456789abcdef";
  assert(build_auth_handshake(token, hs));
  assert(hs.size() == kHandshakeHeaderBytes + token.size());
  assert(std::memcmp(hs.data(), "OSADB1", 6) == 0);
  assert(hs[6] == kProtocolVersion);
  assert(read_be16(hs.data() + 8) == token.size());

  const auto ok_reply = build_auth_reply(true);
  assert(parse_auth_reply(ok_reply.data(), ok_reply.size()) == AuthReplyStatus::Ok);
  const auto err_reply = build_auth_reply(false);
  assert(parse_auth_reply(err_reply.data(), err_reply.size()) == AuthReplyStatus::Unauthorized);
  const uint8_t garbage[4] = {'X', 'Y', 9, 0};
  assert(parse_auth_reply(garbage, 4) == AuthReplyStatus::Malformed);
}

void test_adb_path_validation() {
  assert(!is_valid_adb_executable_path(""));
  assert(!is_valid_adb_executable_path("adb"));
  assert(!is_valid_adb_executable_path("adb.exe"));
  assert(!is_valid_adb_executable_path(".\\adb.exe"));
  assert(!is_valid_adb_executable_path("./adb"));
  assert(!is_valid_adb_executable_path("\\\\server\\share\\adb.exe"));
  assert(!is_valid_adb_executable_path("//server/share/adb"));
  assert(!is_valid_adb_executable_path("\\\\?\\UNC\\server\\share\\adb.exe"));
#ifdef _WIN32
  assert(is_valid_adb_executable_path("C:\\Android\\platform-tools\\adb.exe"));
  assert(is_valid_adb_executable_path("C:\\Users\\J\xC3\xB6hn\\Sdk\\platform-tools\\ADB.EXE"));
  assert(!is_valid_adb_executable_path("C:\\Windows\\System32\\calc.exe"));
  assert(!is_valid_adb_executable_path("C:\\Android\\platform-tools\\adb"));
  assert(!is_valid_adb_executable_path("\\Android\\platform-tools\\adb.exe"));
#else
  assert(is_valid_adb_executable_path("/usr/bin/adb"));
  assert(is_valid_adb_executable_path("/home/j\xC3\xB6hn/Android/Sdk/platform-tools/adb"));
  assert(!is_valid_adb_executable_path("/bin/sh"));
  assert(!is_valid_adb_executable_path("/usr/bin/adb.exe"));
#endif
}

void test_adb_devices_parsing_and_route_gating() {
  const std::string sample =
      "* daemon not running; starting now at tcp:5037\n"
      "* daemon started successfully\n"
      "List of devices attached\n"
      "R5CX12345AB            device usb:1-2 product:e3qxxx model:SM_S928B device:e3q transport_id:1\n"
      "PIXEL8USB99            device product:shiba model:Pixel_8 device:shiba transport_id:2\n"
      "UNAUTH001              unauthorized usb:1-3 transport_id:3\n"
      "OFFLINE01              offline transport_id:4\n"
      "NOPERM001              no permissions (user in plugdev group); see [http://developer.android.com] usb:1-4 transport_id:5\n"
      "192.168.1.42:5555      device product:panther model:Pixel_7 device:panther transport_id:6\n"
      "[fe80::1]:5555         device model:Pixel_7 transport_id:7\n"
      "adb-R5CX12345AB-aBcDeF._adb-tls-connect._tcp device product:e3qxxx model:SM_S928B transport_id:8\n"
      "emulator-5554          device product:sdk_gphone64 model:sdk_gphone64 transport_id:9\n";

  const auto entries = parse_adb_devices_output(sample);
  assert(entries.size() == 9);
  assert(entries[0].serial == "R5CX12345AB" && entries[0].is_usb_ready() && entries[0].display_name() == "SM S928B");
  assert(entries[1].serial == "PIXEL8USB99" && entries[1].is_usb_ready() && entries[1].display_name() == "Pixel 8");
  assert(entries[2].state == AdbDeviceState::Unauthorized);
  assert(entries[3].state == AdbDeviceState::Offline);
  assert(entries[4].state == AdbDeviceState::NoPermissions);
  assert(entries[5].state == AdbDeviceState::WirelessRejected);
  assert(entries[6].state == AdbDeviceState::WirelessRejected);
  assert(entries[7].state == AdbDeviceState::WirelessRejected);
  assert(entries[8].state == AdbDeviceState::EmulatorRejected);

  const auto multi = select_adb_usb_device(entries, "");
  assert(!multi.selected.has_value());
  assert(multi.multiple_ready);
  assert(multi.ready_usb_devices.size() == 2);
  assert(multi.diagnostic.find("Multiple USB phones") != std::string::npos);

  const auto picked = select_adb_usb_device(entries, "PIXEL8USB99");
  assert(picked.selected.has_value());
  assert(picked.selected->serial == "PIXEL8USB99");

  const auto wireless_pick = select_adb_usb_device(entries, "192.168.1.42:5555");
  assert(!wireless_pick.selected.has_value());
  assert(wireless_pick.diagnostic.find("Wireless ADB") != std::string::npos);

  const auto unauth_only = select_adb_usb_device(
      parse_adb_devices_output("List of devices attached\nABC123\tunauthorized usb:1-1\n"), "");
  assert(!unauth_only.selected.has_value());
  assert(unauth_only.diagnostic.find("unauthorized") != std::string::npos);
  assert(unauth_only.diagnostic.find("Allow USB debugging") != std::string::npos);

  const auto wifi_only = select_adb_usb_device(
      parse_adb_devices_output(
          "List of devices attached\nadb-12345-xyz._adb-tls-connect._tcp\tdevice model:Pixel\n"),
      "");
  assert(!wifi_only.selected.has_value());
  assert(wifi_only.diagnostic.find("Wireless ADB") != std::string::npos);
}

void test_forward_manager_replug_and_server_restart_recovery() {
  std::vector<std::vector<std::string>> invocations;
  int next_port = 41001;
  std::string forward_list_output;

  AdbForwardManager mgr([&](const std::string &, const std::vector<std::string> &args, int,
                            const std::atomic<bool> *) {
    invocations.push_back(args);
    CommandResult res;
    res.launched = true;
    res.exit_code = 0;
    if (args.size() >= 5 && args[2] == "forward" && args[3] == "tcp:0") {
      res.stdout_text = std::to_string(next_port++) + "\n";
    } else if (args.size() == 2 && args[0] == "forward" && args[1] == "--list") {
      res.stdout_text = forward_list_output;
    }
    return res;
  });

  // Rejects wireless serials.
  assert(mgr.ensure_forward("/usr/bin/adb", "192.168.1.10:5555", 9101, "1") == 0);
  assert(mgr.ensure_forward("/usr/bin/adb", "adb-x-y._adb-tls-connect._tcp", 9101, "2") == 0);
  assert(invocations.empty());

  const int p1 = mgr.ensure_forward("/usr/bin/adb", "USB1", 9101, "10");
  const int p2 = mgr.ensure_forward("/usr/bin/adb", "USB1", 9102, "10");
  const int p1_cached = mgr.ensure_forward("/usr/bin/adb", "USB1", 9101, "10");
  assert(p1 == 41001 && p2 == 41002 && p1_cached == 41001);
  assert(mgr.owned_forwards().size() == 2);

  // Quick unplug/replug changes transport_id ("10" -> "11"): cached port must be replaced.
  const int p1_replugged = mgr.ensure_forward("/usr/bin/adb", "USB1", 9101, "11");
  assert(p1_replugged == 41003);

  // ADB server restart clears `adb forward --list`: reconcile must drop dead forwards.
  forward_list_output = "";
  mgr.reconcile_with_forward_list("/usr/bin/adb");
  assert(mgr.owned_forwards().empty());
  const int p1_after_restart = mgr.ensure_forward("/usr/bin/adb", "USB1", 9101, "11");
  assert(p1_after_restart == 41004);

  mgr.remove_forwards_for_serial("/usr/bin/adb", "USB1");
  assert(mgr.owned_forwards().empty());

  for (const auto &cmd : invocations) {
    for (const auto &arg : cmd) {
      assert(arg != "--remove-all");
      assert(arg != "kill-server");
    }
  }
}

void test_grandchild_holding_stdout_does_not_hang(const std::string &self_exe) {
  const auto started = std::chrono::steady_clock::now();
  const CommandResult res = run_adb_command(self_exe, {"--spawn-grandchild"}, 3000);
  const auto elapsed_ms = std::chrono::duration_cast<std::chrono::milliseconds>(
      std::chrono::steady_clock::now() - started).count();

  assert(res.launched);
  assert(!res.timed_out);
  assert(res.exit_code == 0);
  assert(res.stdout_text.find("child-ok") != std::string::npos);
  // Grandchild sleeps for 4 seconds holding stdout; parent must return promptly.
  assert(elapsed_ms < 2000);
}

void test_loopback_media_input_auth_failure() {
#ifdef _WIN32
  WSADATA wsa{};
  WSAStartup(MAKEWORD(2, 2), &wsa);
#endif
  auto srv = ::socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
#ifdef _WIN32
  assert(srv != INVALID_SOCKET);
#else
  assert(srv >= 0);
#endif
  sockaddr_in addr{};
  addr.sin_family = AF_INET;
  addr.sin_port = 0;
  inet_pton(AF_INET, "127.0.0.1", &addr.sin_addr);
  assert(::bind(srv, reinterpret_cast<sockaddr *>(&addr), sizeof(addr)) == 0);
  assert(::listen(srv, 1) == 0);
#ifdef _WIN32
  int addrlen = sizeof(addr);
#else
  socklen_t addrlen = sizeof(addr);
#endif
  assert(::getsockname(srv, reinterpret_cast<sockaddr *>(&addr), &addrlen) == 0);
  const int port = ntohs(addr.sin_port);

  std::thread server([srv] {
    auto client = ::accept(srv, nullptr, nullptr);
    uint8_t buf[256];
    ::recv(client, reinterpret_cast<char *>(buf), sizeof(buf), 0);
    const auto reject = build_auth_reply(false);
    ::send(client, reinterpret_cast<const char *>(reject.data()), static_cast<int>(reject.size()), 0);
#ifdef _WIN32
    closesocket(client);
    closesocket(srv);
#else
    ::close(client);
    ::close(srv);
#endif
  });

  std::atomic<bool> stop{false};
  std::atomic<bool> reneg{false};
  AdbMediaInput input;
  std::string err;
  const int rc = input.open(nullptr, port, "0123456789abcdef0123456789abcdef", &stop, &reneg, &err);
  assert(rc < 0);
  assert(err.find("rejected") != std::string::npos);
  server.join();
#ifdef _WIN32
  WSACleanup();
#endif
}

int run_grandchild_helper() {
  std::this_thread::sleep_for(std::chrono::seconds(4));
  return 0;
}

int run_spawn_grandchild_helper(const char *self_exe) {
  std::cout << "child-ok\n" << std::flush;
#ifdef _WIN32
  std::string cmd = std::string("\"") + self_exe + "\" --grandchild";
  std::vector<char> mutable_cmd(cmd.begin(), cmd.end());
  mutable_cmd.push_back('\0');
  STARTUPINFOA si{};
  si.cb = sizeof(si);
  PROCESS_INFORMATION pi{};
  if (CreateProcessA(self_exe, mutable_cmd.data(), nullptr, nullptr, TRUE,
                     CREATE_NO_WINDOW, nullptr, nullptr, &si, &pi)) {
    CloseHandle(pi.hProcess);
    CloseHandle(pi.hThread);
  }
#else
  const pid_t pid = ::fork();
  if (pid == 0) {
    char *const argv[] = {const_cast<char *>(self_exe), const_cast<char *>("--grandchild"), nullptr};
    ::execv(self_exe, argv);
    ::_exit(127);
  }
#endif
  return 0;
}

}  // namespace

int main(int argc, char **argv) {
  if (argc >= 2 && std::strcmp(argv[1], "--grandchild") == 0) {
    return run_grandchild_helper();
  }
  if (argc >= 2 && std::strcmp(argv[1], "--spawn-grandchild") == 0) {
    return run_spawn_grandchild_helper(argv[0]);
  }

  test_framing_roundtrip_and_partial_reads();
  test_framing_oversize_and_malformed();
  test_auth_handshake_and_reply();
  test_adb_path_validation();
  test_adb_devices_parsing_and_route_gating();
  test_forward_manager_replug_and_server_restart_recovery();
  test_grandchild_holding_stdout_does_not_hang(argv[0]);
  test_loopback_media_input_auth_failure();
  std::cout << "All ADB transport tests passed.\n";
  return 0;
}
