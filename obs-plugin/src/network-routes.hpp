#pragma once

#include <algorithm>
#include <cstdint>
#include <istream>
#include <sstream>
#include <string>
#include <vector>

namespace openstream {

// Default gateways from Linux /proc/net/route. Addresses there are the raw
// network-order bytes printed as one little-endian hexadecimal number.
inline std::vector<std::string> parse_route_gateways(std::istream &routes) {
  std::vector<std::string> gateways;
  std::string line;
  std::getline(routes, line);  // Column names.
  while (std::getline(routes, line)) {
    std::istringstream row(line);
    std::string interface_name;
    uint32_t destination = 0, gateway = 0, flags = 0;
    if (!(row >> interface_name >> std::hex >> destination >> gateway >> flags)) continue;
    constexpr uint32_t up_and_gateway = 0x3;
    if (destination != 0 || gateway == 0 || (flags & up_and_gateway) != up_and_gateway) continue;
    std::ostringstream host;
    host << (gateway & 0xffu) << '.' << ((gateway >> 8u) & 0xffu) << '.'
         << ((gateway >> 16u) & 0xffu) << '.' << ((gateway >> 24u) & 0xffu);
    if (std::find(gateways.begin(), gateways.end(), host.str()) == gateways.end())
      gateways.push_back(host.str());
  }
  return gateways;
}

// Accepts only a plain IPv4 address of one device. Returns "" for anything else.
inline std::string normalize_direct_host(const std::string &value) {
  const auto first = value.find_first_not_of(" \t\r\n");
  if (first == std::string::npos) return {};
  const std::string host = value.substr(first, value.find_last_not_of(" \t\r\n") - first + 1);
  int parts = 0, number = -1, leading = 0;
  for (size_t i = 0; i <= host.size(); ++i) {
    if (i == host.size() || host[i] == '.') {
      if (number < 0) return {};
      if (parts++ == 0) leading = number;
      number = -1;
    } else if (host[i] >= '0' && host[i] <= '9') {
      number = (number < 0 ? 0 : number) * 10 + (host[i] - '0');
      if (number > 255) return {};
    } else {
      return {};
    }
  }
  // Not "this network", loopback, multicast or broadcast.
  return parts == 4 && leading != 0 && leading != 127 && leading < 224 ? host : std::string();
}

}  // namespace openstream
