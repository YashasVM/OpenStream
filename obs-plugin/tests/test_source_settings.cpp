// Exercise the production settings adapter without starting OBS or media I/O.
// The dock is not needed for this test; libobs data/properties APIs are.
#include "../src/openstream-source.cpp"
#include "contract_helpers.hpp"
#include <arpa/inet.h>
#include <netinet/in.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <unistd.h>
#include <chrono>
#include <cstdlib>
#include <future>
#include <iostream>
#include <string>
#include <thread>
#include <vector>

using openstream_test::require;

void openstream_register_dock() {}
void openstream_unregister_dock() {}

// Capture the OBS output boundary without starting its graphics runtime.
static uint32_t captured_video_width = 0;
void obs_source_output_video(obs_source_t *, const struct obs_source_frame *frame) {
  require(frame != nullptr && frame->format == VIDEO_FORMAT_BGRA,
          "converter did not deliver a BGRA frame to OBS");
  captured_video_width = frame->width;
}

static video_format captured_yuv_format = VIDEO_FORMAT_NONE;
static uint8_t captured_trc = VIDEO_TRC_DEFAULT;
static uint16_t captured_sample = 0;
void obs_source_output_video2(obs_source_t *, const struct obs_source_frame2 *frame) {
  require(frame != nullptr, "missing YUV frame");
  captured_yuv_format = frame->format;
  captured_trc = frame->trc;
  std::memcpy(&captured_sample, frame->data[0], sizeof(captured_sample));
}

struct ReleaseProbe {
  int listener = -1;
  int port = 0;
  std::string response_body = "{\"ok\":true}";
  std::vector<std::string> requests;
  std::promise<std::string> request;
  std::thread worker;
};

void start_control_probe(ReleaseProbe &probe,
                         std::function<std::string(const std::string &)> response_builder,
                         int expected_requests = 1,
                         bool keep_response_open = false) {
  probe.listener = ::socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
  require(probe.listener >= 0, "could not create release probe socket");

  timeval timeout = {};
  timeout.tv_sec = 2;
  require(::setsockopt(probe.listener,
                       SOL_SOCKET,
                       SO_RCVTIMEO,
                       &timeout,
                       sizeof(timeout)) == 0,
          "could not bound release probe accept");

  sockaddr_in address = {};
  address.sin_family = AF_INET;
  address.sin_port = htons(0);
  address.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
  require(::bind(probe.listener,
                 reinterpret_cast<sockaddr *>(&address),
                 sizeof(address)) == 0,
          "could not bind release probe socket");
  socklen_t address_length = sizeof(address);
  require(::getsockname(probe.listener,
                        reinterpret_cast<sockaddr *>(&address),
                        &address_length) == 0,
          "could not read release probe port");
  probe.port = ntohs(address.sin_port);
  require(::listen(probe.listener, 4) == 0, "could not listen for release probe");

  const int listener = probe.listener;
  probe.worker = std::thread([listener, expected_requests, keep_response_open, &probe,
                              builder = std::move(response_builder)] {
    auto &requests = probe.requests;
    for (int i = 0; i < expected_requests; ++i) {
      sockaddr_in peer = {};
      socklen_t peer_length = sizeof(peer);
      const int client = ::accept(listener,
                                  reinterpret_cast<sockaddr *>(&peer),
                                  &peer_length);
      if (client < 0) {
        probe.request.set_value({});
        return;
      }

      std::string received;
      char buffer[1024] = {};
      while (received.size() < 16 * 1024) {
        const ssize_t count = ::recv(client, buffer, sizeof(buffer), 0);
        if (count <= 0) break;
        received.append(buffer, static_cast<size_t>(count));
        const size_t header_end = received.find("\r\n\r\n");
        if (header_end == std::string::npos) continue;
        const size_t length_header = received.find("Content-Length:");
        if (length_header == std::string::npos) break;
        const size_t length_start = received.find_first_of("0123456789", length_header + 15);
        if (length_start == std::string::npos) break;
        const size_t length_end = received.find_first_not_of("0123456789", length_start);
        const size_t content_length = std::stoul(received.substr(
            length_start,
            length_end == std::string::npos ? std::string::npos : length_end - length_start));
        if (received.size() >= header_end + 4 + content_length) break;
      }

      const std::string body = builder(received);
      const std::string status = body.empty() ? "503 Service Unavailable" : "200 OK";
      const std::string response =
          "HTTP/1.1 " + status + "\r\n"
          "Content-Type: application/json\r\n"
          "content-length: " + std::to_string(body.size()) + "\r\n"
          "\r\n";
      if (keep_response_open) {
        ::send(client, response.data(), response.size(), 0);
        ::send(client, body.data(), body.size() - 1, 0);
        std::this_thread::sleep_for(std::chrono::milliseconds(20));
        ::send(client, body.data() + body.size() - 1, 1, MSG_NOSIGNAL);
        // The client should close first even though the server is waiting.
        pollfd peer{client, POLLIN, 0};
        poll(&peer, 1, 1500);
      } else {
        const auto message = response + body;
        ::send(client, message.data(), message.size(), 0);
      }
      ::close(client);
      requests.push_back(std::move(received));
    }
    probe.request.set_value(requests.front());
  });
}

void test_control_reply_completes_before_peer_closes() {
  ReleaseProbe probe;
  start_control_probe(probe, [](const std::string &) { return R"({"ok":true})"; }, 1, true);
  const auto start = std::chrono::steady_clock::now();
  const bool ok = send_control_command("127.0.0.1", probe.port, "/release", "{}");
  const auto elapsed = std::chrono::steady_clock::now() - start;
  probe.worker.join();
  ::close(probe.listener);
  require(ok, "fragmented control reply was not accepted");
  require(elapsed < std::chrono::milliseconds(750),
          "control client waited for the peer to close a complete reply");
}

void test_discovery_heartbeats_slow_during_media() {
  const auto network = discovery_network();
  if (network->local_addresses.empty()) return;
  const auto &host = network->local_addresses.front();
  const int socket = ::socket(AF_INET, SOCK_DGRAM, 0);
  require(socket >= 0, "could not create discovery probe socket");
  int reuse = 1;
  require(::setsockopt(socket, SOL_SOCKET, SO_REUSEADDR, &reuse, sizeof(reuse)) == 0,
          "could not share the discovery port");
  sockaddr_in address = {};
  address.sin_family = AF_INET;
  require(inet_pton(AF_INET, host.c_str(), &address.sin_addr) == 1,
          "discovery probe needs a local IPv4 address");
  address.sin_port = htons(kDiscoveryPort);
  require(::bind(socket, reinterpret_cast<sockaddr *>(&address), sizeof(address)) == 0,
          "could not bind discovery probe socket");

  DiscoveryAdvertiser advertiser;
  std::atomic<bool> busy{false};
  advertiser.set_phone_address(host);
  advertiser.start(9100, 120, 8, "Probe", "beacon-probe", "probe", "Probe", &busy);
  const auto beacon_arrives = [&](int timeout_ms) {
    pollfd input{socket, POLLIN, 0};
    if (poll(&input, 1, timeout_ms) != 1) return false;
    char buffer[1024];
    const auto count = recv(socket, buffer, sizeof(buffer), 0);
    return count > 0 && std::string_view(buffer, count).find("beacon-probe") != std::string_view::npos;
  };

  require(beacon_arrives(4000), "initial discovery beacon did not arrive");
  advertiser.set_receiving(true);
  require(beacon_arrives(1500), "connected state did not publish a beacon");
  require(!beacon_arrives(1400), "connected advertiser continued at its idle cadence");
  require(beacon_arrives(1700), "connected heartbeat did not keep the slot discoverable");
  advertiser.set_receiving(false);
  require(beacon_arrives(1500), "discovery did not resume promptly after media ended");
  require(beacon_arrives(1500), "reconnecting advertiser did not restore the idle cadence");
  advertiser.stop();
  close_socket(socket);
}

void start_release_probe(ReleaseProbe &probe, int expected_requests = 1) {
  const std::string body = probe.response_body;
  start_control_probe(probe, [body](const std::string &) { return body; }, expected_requests);
}

void test_async_camera_status_loads_phone_lenses_and_zoom_range() {
  ReleaseProbe probe;
  probe.response_body =
      R"({"zoom":0.6,"zoomMin":0.6,"zoomMax":8.0,"currentLens":"0.6×","availableLenses":["0.6×","1×","3×","5×","Front"],"torchAvailable":true,"torchEnabled":false,"cameraControls":{"exposureMin":-12,"exposureMax":12,"aeLock":true,"focusLocked":false}})";
  start_release_probe(probe);
  std::future<std::string> request = probe.request.get_future();

  auto context = std::make_shared<OpenStreamSource>();
  PhoneDevice phone;
  phone.host = "127.0.0.1";
  phone.control_port = probe.port;
  set_active_phone(context.get(), phone);
  require(queue_camera_status_request(context),
          "active phone status request was not queued asynchronously");

  const auto wait_result = request.wait_for(std::chrono::seconds(3));
  const std::string captured = wait_result == std::future_status::ready ? request.get() : "";
  probe.worker.join();
  ::close(probe.listener);
  require(wait_result == std::future_status::ready,
          "async status request did not reach the active phone");
  require(captured.find("GET /status HTTP/1.1") != std::string::npos,
          "lens discovery did not use GET /status");

  const auto cache_deadline = std::chrono::steady_clock::now() + std::chrono::seconds(2);
  while (context->available_camera_lenses.empty() &&
         std::chrono::steady_clock::now() < cache_deadline) {
    std::this_thread::sleep_for(std::chrono::milliseconds(10));
  }
  require(context->available_camera_lenses.size() == 5,
          "phone JSON lens array was not loaded into the dynamic lens cache");
  require(context->available_camera_lenses[2] == "3×" &&
              context->current_camera_lens == "0.6×",
          "dynamic lens labels or current lens were parsed incorrectly");
  require(context->camera_zoom == 0.6 && context->camera_zoom_min == 0.6 &&
              context->camera_zoom_max == 8.0,
          "phone zoom value or per-lens limits were not applied");
  require(context->camera_torch_available && !context->camera_torch_enabled,
          "torch availability or state was not parsed from phone status");
  const auto controls = context->camera_pro_state;
  require(controls.value("exposureMin").toInt() == -12 && controls.value("aeLock").toBool(),
          "pro control capabilities were not preserved in the dock status cache");
  set_active_phone(context.get(), std::nullopt);
  require(context->camera_pro_state.isEmpty(), "pro controls from the prior phone leaked into a new selection");
  context->camera_controls->stop();
}

void test_tally_retries_failed_program_update() {
  ReleaseProbe probe;
  start_control_probe(probe, [attempt = 0](const std::string &) mutable {
    return ++attempt == 3 ? "" : R"({"ok":true})";  // First Program POST gets HTTP 503.
  }, 4);
  OpenStreamSource context;
  PhoneDevice phone;
  phone.host = "127.0.0.1";
  phone.control_port = probe.port;
  phone.reservation_token = "source-a-token";
  context.tally_phone = phone;
  context.tally = std::make_shared<TallyState>();
  auto refresh = [&](Tally state) {
    context.desired_tally = state;
    flush_tally_locked(&context);
    // FIFO barrier keeps each simulated dock refresh after HTTP completion.
    std::promise<void> done;
    check(context.camera_controls->post([&] { done.set_value(); }));
    check(done.get_future().wait_for(std::chrono::seconds(3)) == std::future_status::ready);
  };
  refresh(Tally::Preview);
  check(context.tally->confirmed == Tally::Preview);
  refresh(Tally::Program);
  check(!context.tally->confirmed);
  refresh(Tally::Program);
  check(context.tally->confirmed == Tally::Program);
  context.camera_controls->stop();
  probe.worker.join();
  ::close(probe.listener);
  check(probe.requests.size() == 4);
  for (int i : {2, 3}) {
    check(probe.requests[i].starts_with("POST /tally HTTP/1.1"));
    check(probe.requests[i].find(R"("state":"program")") != std::string::npos);
  }
}

void test_worker_releases_reservation_on_exit() {
  ReleaseProbe probe;
  start_release_probe(probe, /*expected_requests=*/2);
  std::future<std::string> request = probe.request.get_future();

  OpenStreamSource context;
  context.instance_id = "source-a";
  context.stop_requested = true;

  PhoneDevice phone;
  phone.host = "127.0.0.1";
  phone.control_port = probe.port;
  phone.reservation_token = "source-a-token";
  set_active_phone(&context, phone);

  openstream_worker(&context, "shin:auto", PhoneDiscoveryReceiver::kAutoPhoneId,
                    kTransportAuto);

  const auto wait_result = request.wait_for(std::chrono::seconds(3));
  context.camera_controls->stop();
  probe.worker.join();
  ::close(probe.listener);

  require(wait_result == std::future_status::ready,
          "worker exit left the phone reservation without a release request");
  require(probe.requests.size() == 2, "expected a tally reset followed by release");
  const auto &reset = probe.requests[0];
  require(reset.starts_with("POST /tally HTTP/1.1") &&
              reset.find(R"("state":"off")") != std::string::npos &&
              reset.find(R"("reservationToken":"source-a-token")") != std::string::npos,
          "worker exit did not send an authenticated tally reset first");
  const auto &captured = probe.requests[1];
  require(captured.starts_with("POST /release HTTP/1.1"),
          "worker exit sent the wrong reservation control request");
  require(captured.find("sourceInstanceId\":\"source-a\"") != std::string::npos,
          "release request lost the source identity");
  require(captured.find("reservationToken\":\"source-a-token\"") != std::string::npos,
          "release request lost the reservation token");
  require(!context.active_phone.has_value(),
          "worker exit kept a stale active reservation after release");
}

void test_converter_survives_format_changes() {
  OpenStreamSource context;
  CodecContextPtr decoder(avcodec_alloc_context3(nullptr));
  SwsContextPtr converter(nullptr);
  std::vector<uint8_t> pixels;
  for (const auto &[width, format] : std::vector<std::pair<int, AVPixelFormat>>{
           {64, AV_PIX_FMT_RGB24}, {64, AV_PIX_FMT_RGB24},
           {128, AV_PIX_FMT_BGR24}, {32, AV_PIX_FMT_RGB24}, {64, AV_PIX_FMT_BGR24}}) {
    FramePtr frame(av_frame_alloc());
    frame->width = width;
    frame->height = 32;
    frame->format = format;
    require(av_frame_get_buffer(frame.get(), 32) == 0, "could not allocate test frame");
    for (int row = 0; row < frame->height; ++row) {
      std::memset(frame->data[0] + row * frame->linesize[0], 0, width * 3);
    }
    require(output_decoded_frame(&context, decoder.get(), frame.get(), 0,
                                 &converter, &pixels),
            "frame conversion failed after a size change");
    require(captured_video_width == static_cast<uint32_t>(width),
            "OBS received a frame with stale dimensions");
    require(pixels.size() == static_cast<size_t>(width * 32 * 4),
            "converted frame retained the old dimensions");
    require(pixels[0] == 0 && pixels[1] == 0 && pixels[2] == 0 && pixels[3] == 255,
            "converted black frame has incorrect BGRA pixels");
  }
}

void test_usb_route_preference_and_labeling() {
  const auto t0 = std::chrono::steady_clock::now();

  PhoneDevice usb_phone;
  usb_phone.name = "Pixel 8";
  usb_phone.instance_id = "phone-1";
  usb_phone.host = "192.168.42.129";
  usb_phone.transport = "usb";
  usb_phone.last_seen = t0;

  PhoneDevice wifi_phone = usb_phone;
  wifi_phone.host = "192.168.1.50";
  wifi_phone.transport = "wifi";
  wifi_phone.last_seen = t0 + std::chrono::seconds(1);

  require(!merge_discovered_phone(&usb_phone, wifi_phone, wifi_phone.last_seen),
          "Wi-Fi beacon should keep USB primary while retaining Wi-Fi fallback");
  require(usb_phone.fallback_host == "192.168.1.50",
          "USB phone should retain the fresh Wi-Fi fallback host");

  PhoneDevice preferred = usb_phone;
  require(apply_transport_preference(preferred, kTransportAuto, wifi_phone.last_seen) &&
              preferred.host == usb_phone.host && is_usb_phone(preferred),
          "Automatic should use USB when both routes are present");
  require(apply_transport_preference(preferred, kTransportWifi, wifi_phone.last_seen) &&
              preferred.host == wifi_phone.host && !is_usb_phone(preferred),
          "Wi-Fi only should select a fresh Wi-Fi route even when USB is available");
  require(!apply_transport_preference(preferred, kTransportUsb, wifi_phone.last_seen),
          "USB only should reject a Wi-Fi route");
  auto usb_only = usb_phone;
  require(apply_transport_preference(usb_only, kTransportUsb, wifi_phone.last_seen) &&
              usb_only.host == usb_phone.host && is_usb_phone(usb_only),
          "USB only should keep the USB route when a Wi-Fi route is available");
  require(!apply_transport_preference(
              usb_only, kTransportWifi, wifi_phone.last_seen + kFallbackRouteTtl),
          "Wi-Fi only should wait when the retained Wi-Fi route has expired");

  PhoneDevice failover_phone = usb_phone;
  require(apply_fallback_route(failover_phone, wifi_phone.last_seen),
          "Failover helper should switch to the retained Wi-Fi route when USB fails");
  require(failover_phone.host == "192.168.1.50" && !is_usb_phone(failover_phone),
          "Failover route should use Wi-Fi host and transport");

  PhoneDevice usb_refresh = usb_phone;
  usb_refresh.fallback_host.clear();
  usb_refresh.last_seen = t0 + std::chrono::seconds(1);
  require(merge_discovered_phone(&usb_phone, usb_refresh, usb_refresh.last_seen),
          "Fresh USB beacon should refresh an existing USB route");
  require(usb_refresh.fallback_host == "192.168.1.50",
          "USB refresh should carry forward a fresh Wi-Fi fallback host");
  require(merge_discovered_phone(&wifi_phone, usb_refresh, usb_refresh.last_seen),
          "USB beacon should immediately upgrade a Wi-Fi route");

  PhoneDevice wifi_after_hold = wifi_phone;
  wifi_after_hold.last_seen = t0 + kUsbRouteHold + std::chrono::milliseconds(1);
  require(merge_discovered_phone(&usb_phone, wifi_after_hold, wifi_after_hold.last_seen),
          "Wi-Fi fallback should take over once USB hold expires");

  require(phone_label(usb_phone) == "Pixel 8 [USB]  1920x1080@30  Available",
          "USB phone label should include the [USB] badge");
  require(phone_label(wifi_phone) == "Pixel 8  1920x1080@30  Available",
          "Wi-Fi phone label should remain unchanged");

  OpenStreamSource token_ctx;
  const std::string token_a1 = ensure_reservation_token_locked(&token_ctx, "phone-a");
  const std::string token_a2 = ensure_reservation_token_locked(&token_ctx, "phone-a");
  const std::string token_b = ensure_reservation_token_locked(&token_ctx, "phone-b");
  require(token_a1.size() == 32 && token_a1 == token_a2,
          "Same phone should keep its 128-bit reservation token across address changes");
  require(token_b.size() == 32 && token_b != token_a1,
          "Different phone should receive a fresh reservation token");

  const std::string proof_real =
      compute_rebind_proof("0123456789abcdef0123456789abcdef",
                           "192.168.1.50",
                           "fedcba9876543210fedcba9876543210");
  const std::string proof_spoof =
      compute_rebind_proof("0123456789abcdef0123456789abcdef",
                           "192.168.1.99",
                           "fedcba9876543210fedcba9876543210");
  require(proof_real.size() == 64 && proof_spoof.size() == 64 && proof_real != proof_spoof,
          "rebind proof should be a destination-bound 64-char SHA-256 hex digest");
}

void test_reserve_phone_uses_destination_bound_rebind_proof() {
  ReleaseProbe initial_probe;
  start_release_probe(initial_probe, /*expected_requests=*/2);
  std::future<std::string> initial_req = initial_probe.request.get_future();

  OpenStreamSource context;
  context.instance_id = "source-rebind";
  context.slot_id = "slot-1";
  context.slot_label = "CAM A";
  context.bitrate_mbps = 12;

  PhoneDevice phone;
  phone.instance_id = "phone-rebind";
  phone.host = "127.0.0.1";
  phone.control_port = initial_probe.port;

  require(reserve_phone(&context, phone), "initial reserve_phone failed");
  const auto initial_wait = initial_req.wait_for(std::chrono::seconds(3));
  const std::string initial_captured =
      initial_wait == std::future_status::ready ? initial_req.get() : "";
  initial_probe.worker.join();
  ::close(initial_probe.listener);

  require(initial_wait == std::future_status::ready, "initial reserve probe timed out");
  require(initial_captured.find("rebindProof") == std::string::npos,
          "initial reserve should not include a rebindProof");
  const std::string first_token = context.reservation_token;
  require(first_token.size() == 32 && context.reservation_token_host == "127.0.0.1",
          "initial reserve should commit token and bound host");

  // Simulate switching from a previously bound USB IP to a new host (127.0.0.1).
  context.reservation_token_host = "192.168.42.129";

  // A failed rebind attempt must preserve the existing active token and host.
  PhoneDevice unreachable_phone = phone;
  unreachable_phone.control_port = 1;
  require(!reserve_phone(&context, unreachable_phone),
          "reserve_phone to unreachable port should fail");
  require(context.reservation_token == first_token &&
              context.reservation_token_host == "192.168.42.129",
          "failed rebind must not rotate or clobber the active token");

  // A spoofed endpoint replying 200 OK without a valid rebindAck must be rejected
  // without discarding the active token that the real phone still holds.
  ReleaseProbe spoof_probe;
  start_release_probe(spoof_probe);
  std::future<std::string> spoof_req = spoof_probe.request.get_future();

  phone.control_port = spoof_probe.port;
  require(!reserve_phone(&context, phone),
          "unauthenticated 200 OK rebind reply must be rejected");
  const auto spoof_wait = spoof_req.wait_for(std::chrono::seconds(3));
  const std::string spoof_captured =
      spoof_wait == std::future_status::ready ? spoof_req.get() : "";
  spoof_probe.worker.join();
  ::close(spoof_probe.listener);

  require(spoof_wait == std::future_status::ready, "spoof probe timed out");
  require(spoof_captured.find(first_token) == std::string::npos,
          "rebind attempt to spoofed host leaked the active token");
  require(context.reservation_token == first_token &&
              context.reservation_token_host == "192.168.42.129",
          "unauthenticated 200 OK must not rotate or clobber the active token");

  // Returning to the original host while a rebind ACK was lost must still send
  // a destination-bound rebindProof instead of a plain reserve.
  context.reservation_token_host = "127.0.0.1";
  require(context.reservation_rebind_pending,
          "unacknowledged rebind attempt should keep reservation_rebind_pending set");

  // A legitimate phone returning a matching rebindAck succeeds and rotates state.
  ReleaseProbe rebind_probe;
  start_control_probe(rebind_probe, [first_token](const std::string &raw_request) {
    if (raw_request.find("POST /mic-only ") != std::string::npos) {
      return std::string(R"({"ok":true,"applied":true,"micOnly":false})");
    }
    const size_t body_pos = raw_request.find("\r\n\r\n");
    const std::string req_body =
        body_pos == std::string::npos ? "" : raw_request.substr(body_pos + 4);
    const std::string next_token = json_string_value(parse_control_json(req_body), "reservationToken").value_or("");
    const std::string ack = compute_rebind_ack(first_token, "127.0.0.1", next_token);
    return "{\"ok\":true,\"reservedBy\":\"source-rebind\",\"rebindAck\":\"" + ack + "\"}";
  }, /*expected_requests=*/2);
  std::future<std::string> rebind_req = rebind_probe.request.get_future();

  phone.control_port = rebind_probe.port;
  require(reserve_phone(&context, phone), "authenticated rebind reserve_phone failed");
  const auto rebind_wait = rebind_req.wait_for(std::chrono::seconds(3));
  const std::string rebind_captured =
      rebind_wait == std::future_status::ready ? rebind_req.get() : "";
  rebind_probe.worker.join();
  ::close(rebind_probe.listener);

  require(rebind_wait == std::future_status::ready, "rebind probe timed out");
  require(!context.reservation_rebind_pending,
          "authenticated rebind should clear reservation_rebind_pending");
  require(context.reservation_token.size() == 32 && context.reservation_token != first_token,
          "successful rebind should rotate to a fresh token");
  require(context.reservation_token_host == "127.0.0.1",
          "successful rebind should update bound host");
  require(rebind_captured.find(first_token) == std::string::npos,
          "rebind request leaked the previous active token to the new host");
  const std::string expected_proof =
      compute_rebind_proof(first_token, "127.0.0.1", context.reservation_token);
  require(rebind_captured.find("\"rebindProof\":\"" + expected_proof + "\"") != std::string::npos,
          "rebind request missing expected destination-bound SHA-256 proof");
}

void test_hdr_preserves_ten_bit_output() {
  OpenStreamSource context;
  CodecContextPtr decoder(avcodec_alloc_context3(nullptr));
  SwsContextPtr converter(nullptr);
  std::vector<uint8_t> pixels;
  for (const auto format : {AV_PIX_FMT_YUV420P10LE, AV_PIX_FMT_P010LE}) {
    for (const auto transfer : {AVCOL_TRC_ARIB_STD_B67, AVCOL_TRC_SMPTE2084}) {
      FramePtr frame(av_frame_alloc());
      frame->width = 64;
      frame->height = 32;
      frame->format = format;
      frame->color_primaries = AVCOL_PRI_BT2020;
      frame->colorspace = AVCOL_SPC_BT2020_NCL;
      frame->color_trc = transfer;
      frame->color_range = AVCOL_RANGE_MPEG;
      require(av_frame_get_buffer(frame.get(), 32) == 0, "HDR frame allocation failed");
      const uint16_t sample = format == AV_PIX_FMT_P010LE ? 513 << 6 : 513;
      std::memcpy(frame->data[0], &sample, sizeof(sample));
      require(output_decoded_frame(&context, decoder.get(), frame.get(), 0, &converter, &pixels),
              "HDR ten-bit output failed");
      require(captured_sample == sample, "HDR output truncated ten-bit sample");
      require(captured_yuv_format == (format == AV_PIX_FMT_P010LE ? VIDEO_FORMAT_P010 : VIDEO_FORMAT_I010),
              "HDR output chose an eight-bit pixel format");
      require(captured_trc == (transfer == AVCOL_TRC_ARIB_STD_B67 ? VIDEO_TRC_HLG : VIDEO_TRC_PQ),
              "HDR output lost transfer function");
      require(pixels.empty() && !converter, "HDR output allocated an eight-bit converter");
      PhoneDevice negotiated;
      negotiated.width = 64; negotiated.height = 32;
      negotiated.session_codec = "video/hevc";
      negotiated.session_dynamic_range = "hlg10";
      context.active_phone = negotiated;
      decoder->codec_id = AV_CODEC_ID_HEVC;
      require(output_decoded_frame(&context, decoder.get(), frame.get(), 0, &converter, &pixels) ==
                  (transfer == AVCOL_TRC_ARIB_STD_B67),
              "Negotiated HLG session accepted a different transfer function");
      context.active_phone->width = 128;
      require(!output_decoded_frame(&context, decoder.get(), frame.get(), 0, &converter, &pixels),
              "Negotiated high mode accepted different dimensions");
      context.active_phone.reset();
      frame->color_primaries = AVCOL_PRI_BT709;
      require(!output_decoded_frame(&context, decoder.get(), frame.get(), 0, &converter, &pixels),
              "HDR with incorrect primaries was accepted");
    }
  }
  for (const auto format : {AV_PIX_FMT_YUV420P, AV_PIX_FMT_NV12}) {
    FramePtr truncated(av_frame_alloc());
    truncated->width = 64; truncated->height = 32;
    truncated->format = format;
    truncated->color_primaries = AVCOL_PRI_BT2020;
    truncated->colorspace = AVCOL_SPC_BT2020_NCL;
    truncated->color_trc = AVCOL_TRC_ARIB_STD_B67;
    require(av_frame_get_buffer(truncated.get(), 32) == 0, "SDR frame allocation failed");
    require(!output_decoded_frame(&context, decoder.get(), truncated.get(), 0, &converter, &pixels),
            "Eight-bit HDR was accepted");
    truncated->color_trc = AVCOL_TRC_BT709;
    require(output_decoded_frame(&context, decoder.get(), truncated.get(), 0, &converter, &pixels) &&
                captured_yuv_format == (format == AV_PIX_FMT_NV12 ? VIDEO_FORMAT_NV12 : VIDEO_FORMAT_I420),
            "SDR output format changed");
  }
}

void test_receiver_session_negotiation() {
  PhoneDevice phone;
  require(accept_receiver_session(parse_control_json("{\"ok\":true}"), phone), "Legacy SDR phone rejected");
  require(accept_receiver_session(parse_control_json("{\"session\":{\"codec\":\"video/avc\",\"width\":1920,\"height\":1080,\"fps\":60,\"dynamicRange\":\"sdr\"}}"), phone), "Existing 1080p60 SDR rejected");
  const std::string session = "{\"session\":{\"codec\":\"video/hevc\",\"width\":3840,\"height\":2160,\"fps\":30,\"dynamicRange\":\"hlg10\"}}";
  require(accept_receiver_session(parse_control_json(session), phone), "Supported UHD HLG session rejected");
  require(phone.width == 3840 && phone.height == 2160 && phone.fps == 30, "Negotiated dimensions lost");
  for (const std::string invalid : {
      "{\"session\":null}",
      "{\"session\":{\"codec\":\"video/avc\",\"width\":3840,\"height\":2160,\"fps\":30,\"dynamicRange\":\"hlg10\"}}",
      "{\"session\":{\"codec\":\"video/hevc\",\"width\":7680,\"height\":2160,\"fps\":30,\"dynamicRange\":\"sdr\"}}"})
    require(!accept_receiver_session(parse_control_json(invalid), phone), "Unsupported session accepted");
}

void test_renegotiation_cancels_the_current_queue() {
  using namespace std::chrono;
  OpenStreamSource context;
  openstream::PlaybackQueue<PacketPtr> current;
  openstream::PlaybackQueue<PacketPtr> replacement;
  std::unique_lock lock(context.playback_mutex);
  context.active_playback = &current;
  std::promise<void> requesting;
  auto started = requesting.get_future();
  auto control = std::async(std::launch::async, [&] {
    requesting.set_value();
    context.request_renegotiation();
  });
  require(started.wait_for(seconds(1)) == std::future_status::ready,
          "Renegotiation request did not start");
  require(control.wait_for(milliseconds(100)) == std::future_status::timeout,
          "Renegotiation skipped the playback lock");
  require(!context.renegotiate_requested.load(), "Renegotiation flag escaped the playback lock");
  lock.unlock();
  control.get();
  require(context.renegotiate_requested.exchange(false), "Renegotiation was not requested");
  require(!current.push({nullptr, 0, 0, 1}), "Renegotiation left the previous queue open");
  context.active_playback = &replacement;
  require(replacement.push({nullptr, 0, 0, 1}), "Renegotiation cancelled the replacement queue");
  context.active_playback = nullptr;
}

void test_reservation_retry_survives_discovery_changes() {
  using namespace std::chrono_literals;
  ReservationRetries retries;
  const auto now = ReservationRetries::Clock::time_point{};
  PhoneDevice first;
  first.instance_id = "first";
  first.host = "192.168.42.10";
  PhoneDevice second = first;
  second.instance_id = "second";
  second.host = "192.168.42.20";

  retries.defer(first, now + 500ms);
  require(retries.next_attempt(first, now + 10ms) == now + 500ms,
          "Unrelated discovery change bypassed the first phone's retry deadline");
  require(retries.next_attempt(second, now + 10ms) == now + 10ms,
          "Different phone was delayed by the first phone's retry deadline");
  retries.defer(second, now + 510ms);
  require(retries.next_attempt(first, now + 20ms) == now + 500ms,
          "A second failure overwrote the first phone's retry deadline");

  auto fallback = first;
  fallback.host = "192.168.43.10";
  require(retries.next_attempt(fallback, now + 20ms) == now + 20ms,
          "An alternate route was delayed by the primary route's retry deadline");
  require(retries.next_attempt(first, now + 501ms) == now + 501ms,
          "The first phone remained delayed past its retry deadline");
}

int main() {
  test_control_reply_completes_before_peer_closes();
  test_discovery_heartbeats_slow_during_media();
  test_renegotiation_cancels_the_current_queue();
  test_reservation_retry_survives_discovery_changes();
  test_usb_route_preference_and_labeling();
  test_reserve_phone_uses_destination_bound_rebind_proof();
  test_hdr_preserves_ten_bit_output();
  test_receiver_session_negotiation();
  test_converter_survives_format_changes();
  test_tally_retries_failed_program_update();
  test_worker_releases_reservation_on_exit();

  require(std::string(openstream_source_info.id) == "shin_phone_source",
          "shin source identity changed");
  obs_data_t *settings = obs_data_create();
  openstream_defaults(settings);
  auto context = std::make_shared<OpenStreamSource>();
  context->instance_id = "test-source";
  // No registration: update cannot schedule a worker or open a network socket.
  openstream_update(context.get(), settings);
  require(context->srt_url == "shin:auto", "automatic pairing default changed");
  require(context->slot_label == "Phone Camera", "new source has a production slot label");
  require(!context->enabled, "new source unexpectedly starts enabled");

  require(context->hardware_decode, "hardware decode should default to Auto");
  obs_data_set_string(settings, "hardware_decode", "off");
  openstream_update(context.get(), settings);
  require(!context->hardware_decode, "Off did not disable hardware decoding");

  obs_data_t *legacy_settings = obs_data_create();
  obs_data_set_bool(legacy_settings, "listener_enabled", true);
  openstream_update(context.get(), legacy_settings);
  require(context->hardware_decode, "legacy scenes should default to Auto");
  require(context->enabled, "legacy listener_enabled setting was not migrated");
  require(obs_data_get_bool(legacy_settings, "enabled"),
          "migrated enabled setting was not persisted");

  obs_data_set_bool(legacy_settings, "enabled", false);
  openstream_update(context.get(), legacy_settings);
  require(!context->enabled,
          "explicit disabled value was overridden by the legacy setting");
  obs_data_release(legacy_settings);

  obs_data_set_bool(settings, "manual_receive", true);
  obs_data_set_int(settings, "listener_port", 9876);
  obs_data_set_int(settings, "latency_ms", 160);
  openstream_update(context.get(), settings);
  require(context->srt_url == "srt://0.0.0.0:9876?mode=listener&latency=160",
          "manual caller has no corresponding OBS listener");
  obs_data_set_string(settings, "slot_label", "Legacy CAM B");
  obs_data_set_string(settings, "slot_id", "saved-legacy-id");
  obs_data_set_bool(settings, "manual_receive", false);
  openstream_update(context.get(), settings);
  require(context->srt_url == "shin:auto", "automatic pairing cannot be restored");
  require(context->slot_label == "Legacy CAM B" && context->slot_id == "saved-legacy-id",
          "legacy scene identity was lost");
  auto *properties = openstream_properties(context.get());
  auto *decode = obs_properties_get(properties, "hardware_decode");
  require(decode && obs_property_list_item_count(decode) == 2, "missing Auto/Off decode control");
  require(obs_properties_get(properties, "manual_receive") != nullptr,
          "manual receive has no user-facing control");
  obs_properties_destroy(properties);
  obs_data_release(settings);
  std::cout << "Production source settings tests passed\n";
}
