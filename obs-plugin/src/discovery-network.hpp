#pragma once

#include <chrono>
#include <cstdint>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

namespace openstream {

struct DiscoveryNetwork {
  struct MulticastInterface {
    int ifindex;
    uint32_t address;
  };
  std::vector<std::string> local_addresses;
  std::vector<std::string> discovery_broadcast_addresses;
  std::vector<std::string> gateways;
  std::vector<MulticastInterface> multicast_interfaces;

  std::string pairing_host() const {
    for (const auto &address : local_addresses) {
      if (address != "0.0.0.0") return address;
    }
    return "<OBS-PC-IP>";
  }
};

// All discovery sockets use the same immutable view. A new view is built on
// demand so an idle process does not need a network refresh timer.
template <class Clock = std::chrono::steady_clock>
class DiscoveryNetworkCache {
 public:
  template <class Load>
  std::shared_ptr<const DiscoveryNetwork> get(Load load, bool refresh = false) {
    std::lock_guard lock(mutex_);
    const auto now = Clock::now();
    if (refresh || !snapshot_ || now >= refresh_at_) {
      snapshot_ = std::make_shared<const DiscoveryNetwork>(load());
      refresh_at_ = now + std::chrono::seconds(1);
    }
    return snapshot_;
  }

 private:
  std::mutex mutex_;
  std::shared_ptr<const DiscoveryNetwork> snapshot_;
  typename Clock::time_point refresh_at_{};
};

}  // namespace openstream
