#include "../src/wifi-bandwidth-budget.hpp"
#include "contract_helpers.hpp"

#include <cmath>
#include <string>
#include <vector>

using openstream::WifiBandwidthBudgetCoordinator;
using openstream::WifiBudgetAllocation;
using openstream::WifiBudgetCameraInput;
using openstream::WifiBudgetCapUpdate;
using openstream::WifiBudgetSnapshot;

namespace {

WifiBudgetCameraInput make_wifi_cam(const std::string &id,
                                    const std::string &label,
                                    int requested_kbps = 16000,
                                    int min_kbps = 3000,
                                    int max_kbps = 16000,
                                    bool streaming = true) {
  WifiBudgetCameraInput cam;
  cam.source_id = id;
  cam.label = label;
  cam.streaming = streaming;
  cam.usb_verified = false;
  cam.abr_enabled = true;
  cam.requested_kbps = requested_kbps;
  cam.min_kbps = min_kbps;
  cam.max_kbps = max_kbps;
  return cam;
}

WifiBudgetCameraInput make_usb_cam(const std::string &id,
                                   const std::string &label,
                                   int requested_kbps = 40000) {
  WifiBudgetCameraInput cam;
  cam.source_id = id;
  cam.label = label;
  cam.streaming = true;
  cam.usb_verified = true;
  cam.abr_enabled = true;
  cam.requested_kbps = requested_kbps;
  cam.min_kbps = 10000;
  cam.max_kbps = requested_kbps;
  return cam;
}

const WifiBudgetAllocation *find_alloc(const WifiBudgetSnapshot &snap,
                                       const std::string &source_id) {
  for (const auto &a : snap.allocations) {
    if (a.source_id == source_id) return &a;
  }
  return nullptr;
}

const WifiBudgetCapUpdate *find_update(const std::vector<WifiBudgetCapUpdate> &updates,
                                       const std::string &source_id) {
  for (const auto &u : updates) {
    if (u.source_id == source_id) return &u;
  }
  return nullptr;
}

}  // namespace

int main() {
  // 1. Single Wi-Fi camera stays uncapped (standby mode).
  {
    WifiBandwidthBudgetCoordinator coordinator;
    WifiBudgetSnapshot snap;
    const auto updates = coordinator.recompute(
        {make_wifi_cam("cam-1", "CAM 1", 16000)}, &snap);
    check(snap.enabled);
    check(!snap.active);
    check(snap.active_wifi_count == 1);
    check(updates.empty());
    const auto *a1 = find_alloc(snap, "cam-1");
    check(a1 != nullptr && a1->exempt && a1->allocated_kbps == 0);
  }

  // 2. Two, three, and four Wi-Fi cameras use sensible defaults (24 / 30 / 32 Mbps).
  {
    WifiBandwidthBudgetCoordinator coordinator;
    WifiBudgetSnapshot snap;

    // 2 Wi-Fi cams -> 24 Mbps total -> 12 Mbps each.
    auto updates = coordinator.recompute(
        {make_wifi_cam("cam-1", "CAM 1", 16000),
         make_wifi_cam("cam-2", "CAM 2", 16000)},
        &snap);
    check(snap.active);
    check(snap.active_wifi_count == 2);
    check(snap.effective_total_kbps == 24000);
    check(updates.size() == 2);
    check(find_alloc(snap, "cam-1")->allocated_kbps == 12000);
    check(find_alloc(snap, "cam-2")->allocated_kbps == 12000);
    check(find_update(updates, "cam-1")->cap_bps == 12000000);
    check(find_update(updates, "cam-2")->cap_bps == 12000000);

    // Re-running with identical state emits no redundant control updates.
    check(coordinator.recompute(
              {make_wifi_cam("cam-1", "CAM 1", 16000),
               make_wifi_cam("cam-2", "CAM 2", 16000)},
              &snap)
              .empty());

    // 3rd Wi-Fi cam connects -> 30 Mbps total -> 10 Mbps each.
    updates = coordinator.recompute(
        {make_wifi_cam("cam-1", "CAM 1", 16000),
         make_wifi_cam("cam-2", "CAM 2", 16000),
         make_wifi_cam("cam-3", "CAM 3", 16000)},
        &snap);
    check(snap.active_wifi_count == 3);
    check(snap.effective_total_kbps == 30000);
    check(updates.size() == 3);
    check(find_alloc(snap, "cam-1")->allocated_kbps == 10000);
    check(find_alloc(snap, "cam-2")->allocated_kbps == 10000);
    check(find_alloc(snap, "cam-3")->allocated_kbps == 10000);

    // 4th Wi-Fi cam connects -> 32 Mbps total -> 8 Mbps each.
    updates = coordinator.recompute(
        {make_wifi_cam("cam-1", "CAM 1", 16000),
         make_wifi_cam("cam-2", "CAM 2", 16000),
         make_wifi_cam("cam-3", "CAM 3", 16000),
         make_wifi_cam("cam-4", "CAM 4", 16000)},
        &snap);
    check(snap.active_wifi_count == 4);
    check(snap.effective_total_kbps == 32000);
    check(updates.size() == 4);
    for (const char *id : {"cam-1", "cam-2", "cam-3", "cam-4"}) {
      check(find_alloc(snap, id)->allocated_kbps == 8000);
    }

    // Disconnect down to 1 Wi-Fi cam -> cap is explicitly cleared on remaining cam.
    updates = coordinator.recompute(
        {make_wifi_cam("cam-1", "CAM 1", 16000)}, &snap);
    check(!snap.active);
    check(snap.active_wifi_count == 1);
    check(updates.size() == 1);
    check(updates[0].source_id == "cam-1");
    check(!updates[0].cap_bps.has_value());
  }

  // 3. Mixed USB + Wi-Fi: verified USB 4K camera is completely exempt and does
  //    not count toward Wi-Fi cam count or consume Wi-Fi budget.
  {
    WifiBandwidthBudgetCoordinator coordinator;
    WifiBudgetSnapshot snap;

    // 1 USB + 1 Wi-Fi -> Wi-Fi count is 1, so neither camera is throttled.
    auto updates = coordinator.recompute(
        {make_usb_cam("usb-4k", "USB 4K", 40000),
         make_wifi_cam("wifi-1", "Wi-Fi 1", 16000)},
        &snap);
    check(!snap.active);
    check(snap.active_usb_count == 1);
    check(snap.active_wifi_count == 1);
    check(updates.empty());
    check(find_alloc(snap, "usb-4k")->exempt);
    check(find_alloc(snap, "usb-4k")->exempt_reason == "USB");

    // 1 USB + 2 Wi-Fi -> Wi-Fi cams split 24 Mbps (12 Mbps each); USB stays exempt.
    updates = coordinator.recompute(
        {make_usb_cam("usb-4k", "USB 4K", 40000),
         make_wifi_cam("wifi-1", "Wi-Fi 1", 16000),
         make_wifi_cam("wifi-2", "Wi-Fi 2", 16000)},
        &snap);
    check(snap.active);
    check(snap.active_usb_count == 1);
    check(snap.active_wifi_count == 2);
    check(find_alloc(snap, "usb-4k")->exempt);
    check(find_alloc(snap, "usb-4k")->allocated_kbps == 0);
    check(find_update(updates, "usb-4k") == nullptr);
    check(find_alloc(snap, "wifi-1")->allocated_kbps == 12000);
    check(find_alloc(snap, "wifi-2")->allocated_kbps == 12000);

    // Transition: wifi-2 plugs into verified USB -> cap is cleared on both
    // wifi-2 (now exempt USB) and wifi-1 (now sole Wi-Fi camera).
    auto wifi2_now_usb = make_usb_cam("wifi-2", "Wi-Fi 2", 40000);
    updates = coordinator.recompute(
        {make_usb_cam("usb-4k", "USB 4K", 40000),
         make_wifi_cam("wifi-1", "Wi-Fi 1", 16000),
         wifi2_now_usb},
        &snap);
    check(!snap.active);
    check(snap.active_usb_count == 2);
    check(snap.active_wifi_count == 1);
    check(find_update(updates, "wifi-1") != nullptr &&
          !find_update(updates, "wifi-1")->cap_bps.has_value());
    check(find_update(updates, "wifi-2") != nullptr &&
          !find_update(updates, "wifi-2")->cap_bps.has_value());

    // Transition: usb-4k unplugs and falls back to Wi-Fi -> 2 Wi-Fi cams active again.
    updates = coordinator.recompute(
        {make_wifi_cam("usb-4k", "USB 4K", 16000),
         make_wifi_cam("wifi-1", "Wi-Fi 1", 16000),
         wifi2_now_usb},
        &snap);
    check(snap.active);
    check(snap.active_usb_count == 1);
    check(snap.active_wifi_count == 2);
    check(find_alloc(snap, "usb-4k")->allocated_kbps == 12000);
    check(find_alloc(snap, "wifi-1")->allocated_kbps == 12000);
    check(find_alloc(snap, "wifi-2")->exempt);
  }

  // 4. Congestion handling: congested Wi-Fi camera backs off below fair share,
  //    healthy camera receives redistributed headroom up to its max, and
  //    all-congested backs off the shared pool while respecting min floors.
  {
    WifiBandwidthBudgetCoordinator coordinator;
    WifiBudgetSnapshot snap;

    auto cam1 = make_wifi_cam("cam-1", "CAM 1", 16000, 3000, 16000);
    auto cam2 = make_wifi_cam("cam-2", "CAM 2", 16000, 3000, 16000);
    coordinator.recompute({cam1, cam2}, &snap);
    check(find_alloc(snap, "cam-1")->allocated_kbps == 12000);
    check(find_alloc(snap, "cam-2")->allocated_kbps == 12000);

    // cam-1 reports SRT packet loss / congestion.
    cam1.congested = true;
    cam1.packet_loss_ratio = 0.05;
    auto updates = coordinator.recompute({cam1, cam2}, &snap);
    check(snap.congested_wifi_count == 1);
    const int c1_alloc = find_alloc(snap, "cam-1")->allocated_kbps;
    const int c2_alloc = find_alloc(snap, "cam-2")->allocated_kbps;
    check(c1_alloc <= 9000 && c1_alloc >= 3000);
    check(c2_alloc >= 12000 && c2_alloc <= 16000);
    check(c1_alloc + c2_alloc <= 24000);
    check(!updates.empty());

    // Both cameras congested -> shared pool backs off by 25% (18 Mbps -> 9 Mbps each).
    cam2.congested = true;
    cam2.send_buffer_ms = 180.0;
    coordinator.recompute({cam1, cam2}, &snap);
    check(snap.congested_wifi_count == 2);
    check(find_alloc(snap, "cam-1")->allocated_kbps +
              find_alloc(snap, "cam-2")->allocated_kbps <= 18000);

    // Both recover -> back to balanced 12 Mbps each.
    cam1.congested = false;
    cam1.packet_loss_ratio = 0.0;
    cam2.congested = false;
    cam2.send_buffer_ms = 10.0;
    coordinator.recompute({cam1, cam2}, &snap);
    check(snap.congested_wifi_count == 0);
    check(find_alloc(snap, "cam-1")->allocated_kbps == 12000);
    check(find_alloc(snap, "cam-2")->allocated_kbps == 12000);
  }

  // 5. ABR opt-out and per-camera min/max floor rules.
  {
    WifiBandwidthBudgetCoordinator coordinator;
    coordinator.set_total_budget_mbps(20);  // 20 Mbps manual cap
    WifiBudgetSnapshot snap;

    auto fixed_cam = make_wifi_cam("fixed", "Fixed", 12000, 3000, 12000);
    fixed_cam.abr_enabled = false;
    auto abr_cam1 = make_wifi_cam("abr-1", "ABR 1", 12000, 4000, 12000);
    auto abr_cam2 = make_wifi_cam("abr-2", "ABR 2", 12000, 5000, 12000);

    auto updates = coordinator.recompute({fixed_cam, abr_cam1, abr_cam2}, &snap);
    // Fixed cam is exempt (ABR opt-out), consuming 12 Mbps of the 20 Mbps pool.
    // Remaining 8 Mbps is less than min sum (4 + 5 = 9 Mbps), so both ABR cams
    // strictly honor their min_kbps floors!
    check(find_alloc(snap, "fixed")->exempt);
    check(find_alloc(snap, "fixed")->exempt_reason == "Fixed bitrate");
    check(find_update(updates, "fixed") == nullptr);
    check(find_alloc(snap, "abr-1")->allocated_kbps == 4000);
    check(find_alloc(snap, "abr-2")->allocated_kbps == 5000);

    // Disabling the Wi-Fi budget clears active caps on both ABR cams.
    coordinator.set_enabled(false);
    updates = coordinator.recompute({fixed_cam, abr_cam1, abr_cam2}, &snap);
    check(!snap.active);
    check(find_update(updates, "abr-1") != nullptr &&
          !find_update(updates, "abr-1")->cap_bps.has_value());
    check(find_update(updates, "abr-2") != nullptr &&
          !find_update(updates, "abr-2")->cap_bps.has_value());
  }

  // 6. Snapshot JSON contains expected keys for dock rendering.
  {
    WifiBandwidthBudgetCoordinator coordinator;
    WifiBudgetSnapshot snap;
    coordinator.recompute(
        {make_wifi_cam("c1", "CAM A", 12000), make_usb_cam("u1", "USB 4K", 40000)},
        &snap);
    const std::string json = WifiBandwidthBudgetCoordinator::snapshot_to_json(snap);
    check(json.find("\"activeWifiCount\":1") != std::string::npos);
    check(json.find("\"activeUsbCount\":1") != std::string::npos);
    check(json.find("\"usbVerified\":true") != std::string::npos);
    check(json.find("\"exemptReason\":\"USB\"") != std::string::npos);
  }

  return 0;
}
