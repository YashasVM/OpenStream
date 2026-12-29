#include "camera-link.hpp"
#include "update-version.hpp"
#include "contract_helpers.hpp"

namespace {
LinkSample sample(int64_t at_ms, int64_t bytes, int64_t packets, int64_t lost, int64_t session = 1) {
  return {session, at_ms, bytes, packets, lost, 4.0};
}
}  // namespace

int main() {
  const auto parsed = parse_link_sample(parse_control_json(
      R"({"link":{"session":3,"atMs":5000000000,"bytes":10,"packets":2,"lost":1,"rttMs":3.5}})"));
  check(parsed && parsed->session == 3 && parsed->at_ms == 5000000000 && parsed->rtt_ms == 3.5);
  check(!parse_link_sample(parse_control_json("{}")));
  check(!parse_link_sample(parse_control_json(R"({"link":{"session":3,"atMs":1,"bytes":-1,"packets":2,"lost":1,"rttMs":3}})")));
  check(!parse_link_sample(parse_control_json(R"({"link":{"session":3,"atMs":1,"bytes":"1","packets":2,"lost":1,"rttMs":3}})")));

  LinkMeter meter;
  meter.add(sample(0, 0, 0, 0));
  check(meter.link.rtt_ms == 4.0 && !meter.link.mbps);
  meter.add(sample(200, 9'000'000, 500, 0));  // Too soon to measure.
  check(!meter.link.mbps);
  meter.add(sample(2000, 2'000'000, 1000, 10) );
  check(meter.link.mbps == 8.0 && meter.link.loss_percent == 1.0);
  meter.add(sample(4000, 2'000'000, 1000, 10));  // Stalled.
  check(meter.link.mbps == 0.0 && meter.link.loss_percent == 0.0);
  meter.add(sample(6000, 9'000'000, 9000, 20, 2));  // Reconnected.
  check(!meter.link.mbps && !meter.link.loss_percent);
  meter.add(std::nullopt);
  check(!meter.link.rtt_ms && !meter.base);

  check(shared_video_kbps(0, 3) == 0 && shared_video_kbps(20, 0) == 0);
  check(shared_video_kbps(20, 1) == 18000 && shared_video_kbps(20, 3) == 6000);
  check(shared_video_kbps(1, 10) == kMinSharedKbps);

  check(is_newer_release("v1.7.0", "1.6.0") && is_newer_release("v1.10.0", "1.9.9"));
  check(!is_newer_release("v1.6.0", "1.6.0") && !is_newer_release("v1.5.0", "1.6.0"));
  for (const char *odd : {"", "2.0.0", "v2", "latest", "v2.0.0-beta", "v2.0.0<b>"})
    check(!is_newer_release(odd, "1.6.0"));
}
