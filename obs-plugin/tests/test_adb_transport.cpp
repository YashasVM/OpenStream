#include "adb-framing.hpp"
#include "adb-transport.hpp"

#include <atomic>
#include <cassert>
#include <cstring>
#include <iostream>
#include <string>
#include <thread>
#include <vector>

#ifdef _WIN32
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <winsock2.h>
#include <ws2tcpip.h>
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

  // Feed 1 byte at a time to exercise every partial-read boundary.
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
  // Oversize media payload (> kMaxFrameBytes)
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

  // Non-188-aligned media payload
  uint8_t unaligned_hdr[kFrameHeaderBytes] = {kFrameTypeMedia, 0, 0, 0, 0, 0, 0, 100};
  {
    FrameParser parser;
    size_t consumed = 0;
    FrameHeader hdr{};
    std::vector<uint8_t> payload;
    assert(parser.feed(unaligned_hdr, sizeof(unaligned_hdr), consumed, hdr, payload) ==
           ParseResult::ProtocolError);
  }

  // Heartbeat with non-zero payload
  uint8_t bad_hb[kFrameHeaderBytes] = {kFrameTypeHeartbeat, 0, 0, 0, 0, 0, 0, 4};
  {
    FrameParser parser;
    size_t consumed = 0;
    FrameHeader hdr{};
    std::vector<uint8_t> payload;
    assert(parser.feed(bad_hb, sizeof(bad_hb), consumed, hdr, payload) ==
           ParseResult::ProtocolError);
  }

  // Non-zero reserved bytes
  uint8_t bad_reserved[kFrameHeaderBytes] = {kFrameTypeHeartbeat, 0, 0x01, 0, 0, 0, 0, 0};
  {
    FrameParser parser;
    size_t consumed = 0;
    FrameHeader hdr{};
    std::vector<uint8_t> payload;
    assert(parser.feed(bad_reserved, sizeof(bad_reserved), consumed, hdr, payload) ==
           ParseResult::ProtocolError);
  }

  // Unknown frame type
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

  // Multiple USB phones without serial -> ambiguous diagnostic
  const auto multi = select_adb_usb_device(entries, "");
  assert(!multi.selected.has_value());
  assert(multi.multiple_ready);
  assert(multi.ready_usb_devices.size() == 2);
  assert(multi.diagnostic.find("Multiple USB phones") != std::string::npos);

  // Selecting by explicit USB serial succeeds
  const auto picked = select_adb_usb_device(entries, "PIXEL8USB99");
  assert(picked.selected.has_value());
  assert(picked.selected->serial == "PIXEL8USB99");

  // Selecting a wireless serial is strictly rejected
  const auto wireless_pick = select_adb_usb_device(entries, "192.168.1.42:5555");
  assert(!wireless_pick.selected.has_value());
  assert(wireless_pick.diagnostic.find("Wireless ADB") != std::string::npos);

  // Unauthorized-only output produces clear trust prompt message
  const auto unauth_only = select_adb_usb_device(
      parse_adb_devices_output("List of devices attached\nABC123\tunauthorized usb:1-1\n"), "");
  assert(!unauth_only.selected.has_value());
  assert(unauth_only.diagnostic.find("unauthorized") != std::string::npos);
  assert(unauth_only.diagnostic.find("Allow USB debugging") != std::string::npos);

  // Wireless-only output produces clear wireless-rejected message
  const auto wifi_only = select_adb_usb_device(
      parse_adb_devices_output(
          "List of devices attached\nadb-12345-xyz._adb-tls-connect._tcp\tdevice model:Pixel\n"),
      "");
  assert(!wifi_only.selected.has_value());
  assert(wifi_only.diagnostic.find("Wireless ADB") != std::string::npos);
}

void test_forward_manager_tracks_and_cleans_only_owned_forwards() {
  std::vector<std::vector<std::string>> invocations;
  int next_port = 41001;
  AdbForwardManager mgr([&](const std::string &, const std::vector<std::string> &args, int) {
    invocations.push_back(args);
    CommandResult res;
    res.launched = true;
    res.exit_code = 0;
    if (args.size() >= 5 && args[2] == "forward" && args[3] == "tcp:0") {
      res.stdout_text = std::to_string(next_port++) + "\n";
    }
    return res;
  });

  // Rejects wireless serials
  assert(mgr.ensure_forward("/usr/bin/adb", "192.168.1.10:5555", 9101) == 0);
  assert(mgr.ensure_forward("/usr/bin/adb", "adb-x-y._adb-tls-connect._tcp", 9101) == 0);
  assert(invocations.empty());

  const int p1 = mgr.ensure_forward("/usr/bin/adb", "USB1", 9101);
  const int p2 = mgr.ensure_forward("/usr/bin/adb", "USB1", 9102);
  const int p1_cached = mgr.ensure_forward("/usr/bin/adb", "USB1", 9101);
  assert(p1 == 41001 && p2 == 41002 && p1_cached == 41001);
  assert(mgr.owned_forwards().size() == 2);

  mgr.remove_forwards_for_serial("/usr/bin/adb", "USB1");
  assert(mgr.owned_forwards().empty());

  // Verify ONLY --remove tcp:<port> was called, NEVER --remove-all or kill-server.
  for (const auto &cmd : invocations) {
    for (const auto &arg : cmd) {
      assert(arg != "--remove-all");
      assert(arg != "kill-server");
    }
  }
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

}  // namespace

int main() {
  test_framing_roundtrip_and_partial_reads();
  test_framing_oversize_and_malformed();
  test_auth_handshake_and_reply();
  test_adb_devices_parsing_and_route_gating();
  test_forward_manager_tracks_and_cleans_only_owned_forwards();
  test_loopback_media_input_auth_failure();
  std::cout << "All ADB transport tests passed.\n";
  return 0;
}
