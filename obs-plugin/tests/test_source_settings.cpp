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
  std::promise<std::string> request;
  std::thread worker;
};

void start_release_probe(ReleaseProbe &probe) {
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
  require(::listen(probe.listener, 1) == 0, "could not listen for release probe");

  const int listener = probe.listener;
  const std::string response_body = probe.response_body;
  probe.worker = std::thread([listener, response_body, &request = probe.request] {
    sockaddr_in peer = {};
    socklen_t peer_length = sizeof(peer);
    const int client = ::accept(listener,
                                reinterpret_cast<sockaddr *>(&peer),
                                &peer_length);
    if (client < 0) {
      request.set_value({});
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

    const std::string response = std::string("HTTP/1.1 200 OK\r\n") +
        "Content-Type: application/json\r\n" +
        "Content-Length: " + std::to_string(response_body.size()) + "\r\n" +
        "Connection: close\r\n\r\n" + response_body;
    ::send(client, response.data(), response.size(), 0);
    ::close(client);
    request.set_value(std::move(received));
  });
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
  const auto controls = QJsonDocument::fromJson(QByteArray::fromStdString(context->camera_pro_state)).object();
  require(controls.value("exposureMin").toInt() == -12 && controls.value("aeLock").toBool(),
          "pro control capabilities were not preserved in the dock status cache");
  set_active_phone(context.get(), std::nullopt);
  require(context->camera_pro_state == "{}", "pro controls from the prior phone leaked into a new selection");
  context->camera_controls->stop();
}

void test_worker_releases_reservation_on_exit() {
  ReleaseProbe probe;
  start_release_probe(probe);
  std::future<std::string> request = probe.request.get_future();

  OpenStreamSource context;
  context.instance_id = "source-a";
  context.stop_requested = true;

  PhoneDevice phone;
  phone.host = "127.0.0.1";
  phone.control_port = probe.port;
  phone.reservation_token = "source-a-token";
  set_active_phone(&context, phone);

  openstream_worker(&context, "shin:auto", PhoneDiscoveryReceiver::kAutoPhoneId);

  const auto wait_result = request.wait_for(std::chrono::seconds(3));
  const std::string captured = wait_result == std::future_status::ready ? request.get() : "";
  context.camera_controls->stop();
  probe.worker.join();
  ::close(probe.listener);

  require(wait_result == std::future_status::ready,
          "worker exit left the phone reservation without a release request");
  require(captured.find("POST /release HTTP/1.1") != std::string::npos,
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
  FramePtr truncated(av_frame_alloc());
  truncated->width = 64; truncated->height = 32;
  truncated->format = AV_PIX_FMT_YUV420P;
  truncated->color_trc = AVCOL_TRC_ARIB_STD_B67;
  require(av_frame_get_buffer(truncated.get(), 32) == 0, "SDR frame allocation failed");
  require(!output_decoded_frame(&context, decoder.get(), truncated.get(), 0, &converter, &pixels),
          "Eight-bit HDR was accepted");
}

void test_receiver_session_negotiation() {
  PhoneDevice phone;
  require(accept_receiver_session("{\"ok\":true}", phone), "Legacy SDR phone rejected");
  require(accept_receiver_session("{\"session\":{\"codec\":\"video/avc\",\"width\":1920,\"height\":1080,\"fps\":60,\"dynamicRange\":\"sdr\"}}", phone), "Existing 1080p60 SDR rejected");
  const std::string session = "{\"session\":{\"codec\":\"video/hevc\",\"width\":3840,\"height\":2160,\"fps\":30,\"dynamicRange\":\"hlg10\"}}";
  require(accept_receiver_session(session, phone), "Supported UHD HLG session rejected");
  require(phone.width == 3840 && phone.height == 2160 && phone.fps == 30, "Negotiated dimensions lost");
  for (const std::string invalid : {
      "{\"session\":null}",
      "{\"session\":{\"codec\":\"video/avc\",\"width\":3840,\"height\":2160,\"fps\":30,\"dynamicRange\":\"hlg10\"}}",
      "{\"session\":{\"codec\":\"video/hevc\",\"width\":7680,\"height\":2160,\"fps\":30,\"dynamicRange\":\"sdr\"}}"})
    require(!accept_receiver_session(invalid, phone), "Unsupported session accepted");
}

int main() {
  test_hdr_preserves_ten_bit_output();
  test_receiver_session_negotiation();
  test_converter_survives_format_changes();
  test_worker_releases_reservation_on_exit();
  test_async_camera_status_loads_phone_lenses_and_zoom_range();

  require(std::string(openstream_source_info.id) == "shin_phone_source",
          "shin source identity changed");
  obs_data_t *settings = obs_data_create();
  openstream_defaults(settings);
  auto context = std::make_shared<OpenStreamSource>();
  context->instance_id = "test-source";
  // No registration: update cannot schedule a worker or open a network socket.
  openstream_update(context.get(), settings);
  require(context->srt_url == "shin:auto", "automatic pairing default changed");
  require(context->bitrate_mbps == 0, "new sources should inherit the phone bitrate");
  require(reservation_bitrate_mbps(0, 24) == 24,
          "Auto reservation should use the bitrate advertised by the phone");
  require(reservation_bitrate_mbps(18, 24) == 18,
          "an explicit source bitrate should override the phone setting");
  require(reservation_bitrate_mbps(0, 100) == kMaxBitrateMbps,
          "Auto reservation should clamp invalid advertised phone bitrate");
  require(context->slot_label == "Phone Camera", "new source has a production slot label");
  require(!context->enabled, "new source unexpectedly starts enabled");

  obs_data_t *legacy_settings = obs_data_create();
  obs_data_set_bool(legacy_settings, "listener_enabled", true);
  openstream_update(context.get(), legacy_settings);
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
  obs_data_set_int(settings, "bitrate_mbps", 18);
  openstream_update(context.get(), settings);
  require(context->bitrate_mbps == 18, "explicit source bitrate override was not retained");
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
  require(obs_properties_get(properties, "manual_receive") != nullptr,
          "manual receive has no user-facing control");
  obs_properties_destroy(properties);
  obs_data_release(settings);
  std::cout << "Production source settings tests passed\n";
}
