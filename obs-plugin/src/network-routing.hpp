#pragma once

#include <algorithm>
#include <charconv>
#include <cstdint>
#include <optional>
#include <string>
#include <utility>
#include <vector>

namespace openstream {

struct LocalAdapter {
  std::string address;
  unsigned prefix_length = 0;
  unsigned ifindex = 0;
  bool is_usb_hint = false;
};

inline std::optional<uint32_t> parse_ipv4_host_order(const std::string &ip) {
  uint32_t result = 0;
  size_t pos = 0;
  for (int part = 0; part < 4; ++part) {
    const size_t dot = ip.find('.', pos);
    if (part < 3 && dot == std::string::npos) return std::nullopt;
    if (part == 3 && dot != std::string::npos) return std::nullopt;
    const size_t end = (dot == std::string::npos) ? ip.size() : dot;
    if (end <= pos || end - pos > 3) return std::nullopt;
    unsigned octet = 0;
    const auto parsed = std::from_chars(ip.data() + pos, ip.data() + end, octet);
    if (parsed.ec != std::errc{} || parsed.ptr != ip.data() + end || octet > 255) {
      return std::nullopt;
    }
    result = (result << 8u) | octet;
    pos = end + 1;
  }
  return result;
}

inline bool ipv4_same_subnet(uint32_t a, uint32_t b, unsigned prefix_length) {
  if (prefix_length == 0 || prefix_length > 32) return false;
  const uint32_t mask = prefix_length == 32 ? 0xffffffffu : (0xffffffffu << (32u - prefix_length));
  return (a & mask) == (b & mask);
}

// Selects the best directly-attached local IPv4 adapter for a peer IP using
// longest-prefix match. When multiple Android phones are tethered over USB
// simultaneously, each phone's RNDIS/NCM adapter has its own subnet/interface
// index; pinning control/discovery traffic to the matching adapter prevents
// cross-interface leaks and Wi-Fi fallback confusion.
inline std::optional<LocalAdapter> select_local_adapter_for_peer(
    const std::string &peer_ip,
    const std::vector<LocalAdapter> &adapters) {
  const auto peer = parse_ipv4_host_order(peer_ip);
  if (!peer.has_value()) return std::nullopt;

  std::optional<LocalAdapter> best;
  for (const auto &adapter : adapters) {
    if (adapter.prefix_length == 0 || adapter.prefix_length > 32) continue;
    const auto local = parse_ipv4_host_order(adapter.address);
    if (!local.has_value()) continue;
    if (((*local) >> 24u) == 127u) continue;
    if (*local == *peer) continue;
    if (!ipv4_same_subnet(*local, *peer, adapter.prefix_length)) continue;

    if (!best.has_value() ||
        adapter.prefix_length > best->prefix_length ||
        (adapter.prefix_length == best->prefix_length && adapter.is_usb_hint && !best->is_usb_hint) ||
        (adapter.prefix_length == best->prefix_length && adapter.is_usb_hint == best->is_usb_hint &&
         adapter.ifindex < best->ifindex)) {
      best = adapter;
    }
  }
  return best;
}

inline bool is_valid_srt_passphrase(const std::string &passphrase) {
  if (passphrase.size() < 10 || passphrase.size() > 79) return false;
  return passphrase.find('\0') == std::string::npos;
}

inline bool is_valid_srt_pbkeylen(int pbkeylen) {
  return pbkeylen == 16 || pbkeylen == 24 || pbkeylen == 32;
}

// Strips query strings (passphrase, streamid, etc.) from an SRT URL before logging.
inline std::string redact_srt_url(const std::string &url) {
  if (url.rfind("srt://", 0) != 0) return url;
  const size_t query = url.find('?');
  if (query == std::string::npos) return url;
  return url.substr(0, query) + "?[redacted]";
}

// Overwrites sensitive string storage through a volatile pointer so optimizing
// compilers do not eliminate the zeroing before deallocation.
inline void secure_wipe_string(std::string &secret) {
  if (!secret.empty()) {
    volatile char *ptr = secret.data();
    for (size_t i = 0; i < secret.size(); ++i) {
      ptr[i] = '\0';
    }
    secret.clear();
  }
}

// Detects whether another OBS source is already configured for manual_receive
// on the same UDP listener port.
inline bool has_manual_port_collision(
    int listener_port,
    const std::string &self_instance_id,
    const std::vector<std::pair<std::string, int>> &active_manual_listeners) {
  if (listener_port <= 0) return false;
  for (const auto &[instance_id, port] : active_manual_listeners) {
    if (instance_id != self_instance_id && port == listener_port) {
      return true;
    }
  }
  return false;
}

}  // namespace openstream
