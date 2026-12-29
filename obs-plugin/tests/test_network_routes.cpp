#include "../src/network-routes.hpp"
#include "../src/discovery-network.hpp"
#include "contract_helpers.hpp"

#include <array>
#include <thread>

namespace {
struct TestClock {
  using time_point = std::chrono::steady_clock::time_point;
  static inline time_point current{};
  static time_point now() { return current; }
};

void test_discovery_snapshot() {
  openstream::DiscoveryNetworkCache<TestClock> cache;
  int reads = 0;
  const auto load = [&] {
    openstream::DiscoveryNetwork network;
    if (++reads == 1) {
      network.local_addresses = {"0.0.0.0"};
      network.discovery_broadcast_addresses = {"255.255.255.255"};
    } else {
      network.local_addresses = {"192.168.42.10"};
      network.discovery_broadcast_addresses = {"192.168.42.255", "255.255.255.255"};
      network.gateways = {"192.168.42.1"};
      network.multicast_interfaces = {{4, 123}};
    }
    return network;
  };
  const auto before_tethering = cache.get(load);
  check(before_tethering->pairing_host() == "<OBS-PC-IP>");
  TestClock::current += std::chrono::milliseconds(999);
  check(cache.get(load) == before_tethering && reads == 1);

  TestClock::current += std::chrono::milliseconds(1);
  std::array<std::shared_ptr<const openstream::DiscoveryNetwork>, 4> snapshots;
  {
    std::array<std::jthread, 4> slots;
    for (size_t i = 0; i < slots.size(); ++i) {
      slots[i] = std::jthread([&, i] { snapshots[i] = cache.get(load); });
    }
  }
  check(reads == 2);
  const auto &after_tethering = snapshots.front();
  for (const auto &snapshot : snapshots) check(snapshot == after_tethering);
  check(after_tethering->pairing_host() == "192.168.42.10");
  check(after_tethering->discovery_broadcast_addresses.front() == "192.168.42.255");
  check(after_tethering->gateways.front() == "192.168.42.1");
  check(after_tethering->multicast_interfaces.front().ifindex == 4);
  check(before_tethering->gateways.empty());

  // Saving pairing settings must pick up a network change during a cache interval.
  const auto pairing = cache.get([] {
    openstream::DiscoveryNetwork network;
    network.local_addresses = {"192.168.43.10"};
    return network;
  }, /*refresh=*/true);
  check(pairing->pairing_host() == "192.168.43.10");
  check(cache.get(load) == pairing && reads == 2);
}
}  // namespace

int main() {
  test_discovery_snapshot();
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
