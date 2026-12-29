#include "../src/network-routes.hpp"
#include "contract_helpers.hpp"

int main() {
  std::istringstream routes(
      "Iface\tDestination\tGateway\tFlags\tRefCnt\tUse\tMetric\tMask\tMTU\tWindow\tIRTT\n"
      "wlan0\t00000000\t012BA8C0\t0003\t0\t0\t600\t00000000\t0\t0\t0\n"
      "wlan0\t002BA8C0\t00000000\t0001\t0\t0\t600\t00FFFFFF\t0\t0\t0\n"
      "eth0\t00000000\t012BA8C0\t0003\t0\t0\t100\t00000000\t0\t0\t0\n"
      "eth1\t00000000\t0101A8C0\t0002\t0\t0\t100\t00000000\t0\t0\t0\n"
      "broken\n");
  const auto gateways = openstream::parse_route_gateways(routes);
  check(gateways.size() == 1 && gateways[0] == "192.168.43.1");

  using openstream::normalize_direct_host;
  check(normalize_direct_host(" 192.168.137.20 ") == "192.168.137.20");
  for (const char *bad : {"", " ", "phone.local", "192.168.1", "192.168.1.2.3", "192.168..1",
                          "192.168.1.256", "0.0.0.0", "127.0.0.1", "239.255.43.99",
                          "255.255.255.255", "99999999999.1.1.1", "192.168.1.2:9100"})
    check(normalize_direct_host(bad).empty());
}
