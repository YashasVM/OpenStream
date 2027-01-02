#ifdef _WIN32
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <winsock2.h>
#include <ws2tcpip.h>
#include <iphlpapi.h>
#else
#include <arpa/inet.h>
#include <fcntl.h>
#include <ifaddrs.h>
#include <net/if.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <poll.h>
#include <sys/select.h>
#include <sys/socket.h>
#include <unistd.h>
#endif

#include <obs-module.h>
#include <QCryptographicHash>

#include "async-control-client.hpp"
#include "deferred-audio.hpp"
#include "iso-recorder.hpp"
#include "openstream-control-api.hpp"
#include "media-clock.hpp"
#include "smooth-playout.hpp"
#include "live-latency.hpp"
#include "video-load.hpp"
#include "camera-sync.hpp"
#include "playback-queue.hpp"
#include "ts-frame-ends.hpp"
#include "control-json.hpp"
#include <QJsonArray>
#include <QPromise>
#include "network-routes.hpp"
#include "discovery-network.hpp"
#include "socket-send.hpp"
#include "adb-transport.hpp"
#include <util/platform.h>

#include <chrono>
#include <atomic>
#include <condition_variable>
#include <string_view>
#include <cctype>
#include <cerrno>
#include <charconv>
#include <cstdint>
#include <inttypes.h>
#include <cstdlib>
#include <cstring>
#include <map>
#include <set>
#include <memory>
#include <mutex>
#include <optional>
#include <random>
#include <fstream>
#include <future>
#include <sstream>
#include <string>
#include <thread>
#include <tuple>
#include <type_traits>
#include <vector>
#include <algorithm>
#include "hw-transfer.hpp"

extern "C" {
#include <libavcodec/avcodec.h>
#include <libavformat/avformat.h>
#include <libavutil/error.h>
#include <libavutil/hwcontext.h>
#include <libavutil/imgutils.h>
#include <libavutil/opt.h>
#include <libavutil/pixdesc.h>
#include <libavutil/pixfmt.h>
#include <libavutil/samplefmt.h>
#include <libswscale/swscale.h>
}

#include "camera-picture.hpp"

OBS_DECLARE_MODULE()

namespace {
// Single deleter for all FFmpeg/libswscale handles (unique_ptr needs a type;
// the correct free function is selected by pointee type at compile time).
struct AvDeleter {
  template <typename T>
  void operator()(T *ptr) const {
    if constexpr (std::is_same_v<T, AVPacket>) {
      av_packet_free(&ptr);
    } else if constexpr (std::is_same_v<T, AVCodecParameters>) {
      avcodec_parameters_free(&ptr);
    } else if constexpr (std::is_same_v<T, AVFrame>) {
      av_frame_free(&ptr);
    } else if constexpr (std::is_same_v<T, AVCodecContext>) {
      avcodec_free_context(&ptr);
    } else if constexpr (std::is_same_v<T, AVFormatContext>) {
      avformat_close_input(&ptr);
    } else if constexpr (std::is_same_v<T, SwsContext>) {
      sws_freeContext(ptr);
    } else if constexpr (std::is_same_v<T, AVBufferRef>) {
      av_buffer_unref(&ptr);
    }
  }
};

using PacketPtr = std::unique_ptr<AVPacket, AvDeleter>;
using FramePtr = std::unique_ptr<AVFrame, AvDeleter>;
using CodecContextPtr = std::unique_ptr<AVCodecContext, AvDeleter>;
using FormatContextPtr = std::unique_ptr<AVFormatContext, AvDeleter>;
using SwsContextPtr = std::unique_ptr<SwsContext, AvDeleter>;
using BufferRefPtr = std::unique_ptr<AVBufferRef, AvDeleter>;

constexpr int kDiscoveryPort = 51615;
constexpr int kDefaultListenerPort = 9100;
constexpr int kDefaultBitrateMbps = 12;
constexpr int kDefaultLatencyMs = 80;
constexpr int kMinBitrateMbps = 1;
constexpr int kMaxBitrateMbps = 50;
constexpr int kMinLatencyMs = 40;
constexpr int kMaxLatencyMs = 1000;
constexpr int64_t kSrtIoTimeoutUs = 4'500'000;
constexpr int64_t kSrtConnectTimeoutMs = 2'000;
constexpr auto kControlConnectTimeout = std::chrono::milliseconds(1000);
constexpr auto kKeyframeRequestMinInterval = std::chrono::milliseconds(300);
#ifndef OPENSTREAM_RECONNECT_HOLD_S  // Shorter in phone_stream_host.cpp.
#define OPENSTREAM_RECONNECT_HOLD_S 45
#endif
constexpr auto kReconnectReservationWindow = std::chrono::seconds(OPENSTREAM_RECONNECT_HOLD_S);
constexpr uint64_t kReconnectRecoveryVideoFrames = 30;
// Keep the historical source IDs below for scene compatibility, but expose the
// installed release as V1 in the OBS UI and logs.
constexpr const char *kOpenStreamSourceName = "OpenStream Camera";
constexpr const char *kDiscoveryMulticastAddress = "239.255.43.99";
constexpr const char *kPhoneDiscoveryPrefix = "SHIN_PHONE/1 ";
// Legacy 1.x phones used the OpenStream namespace. Keep this adapter at the
// discovery boundary; the engine continues to use one PhoneDevice model.
constexpr const char *kLegacyPhoneDiscoveryPrefix = "OPENSTREAM_PHONE/1 ";

#include "source-net.inc"
#include "source-discovery.inc"
#include "source-session.inc"
#include "source-adb.inc"
#include "source-media.inc"
#include "source-worker.inc"
void openstream_start_worker(OpenStreamSource *ctx) {
  if (!ctx || ctx->destroying.load()) return;
  // Serialize against concurrent stop()/start() from dock, properties, and
  // update paths. Holds start_stop_mutex across the active_* snapshot and the
  // worker assign/join so two starters cannot double-launch or tear down a
  // freshly launched thread. Recursive: calls openstream_stop_worker() below.
  std::lock_guard<std::recursive_mutex> guard(ctx->start_stop_mutex);
  if (ctx->destroying.load()) return;
  std::string srt_url;
  int listener_port = kDefaultListenerPort;
  bool hardware_decode = true;
  int latency_ms = 120;
  int bitrate_mbps = kDefaultBitrateMbps;
  std::string source_name;
  std::string instance_id;
  std::string slot_id;
  std::string slot_label;
  std::string selected_phone_id;
  std::string connection_transport;
  std::string adb_path;
  std::string adb_serial;
  {
    std::lock_guard<std::mutex> lock(ctx->settings_mutex);
    srt_url = ctx->srt_url;
    connection_transport = ctx->connection_transport;
    adb_path = ctx->adb_path;
    adb_serial = ctx->adb_serial;
    listener_port = ctx->listener_port;
    hardware_decode = ctx->hardware_decode;
    latency_ms = ctx->latency_ms;
    bitrate_mbps = ctx->bitrate_mbps;
    source_name = ctx->device_name.empty() ? kOpenStreamSourceName : ctx->device_name;
    instance_id = ctx->instance_id;
    slot_id = ctx->slot_id;
    slot_label = ctx->slot_label;
    selected_phone_id = ctx->selected_phone_id.empty()
                            ? PhoneDiscoveryReceiver::kAutoPhoneId
                            : ctx->selected_phone_id;
  }

  // active_* snapshot is guarded by start_stop_mutex (held above).
  const bool same_active_config =
      ctx->active_srt_url == srt_url &&
      ctx->active_listener_port == listener_port &&
      ctx->active_hardware_decode == hardware_decode &&
      ctx->active_latency_ms == latency_ms &&
      ctx->active_bitrate_mbps == bitrate_mbps &&
      ctx->active_device_name == source_name &&
      ctx->active_slot_id == slot_id &&
      ctx->active_slot_label == slot_label &&
      ctx->active_selected_phone_id == selected_phone_id &&
      ctx->active_connection_transport == connection_transport &&
      ctx->active_adb_path == adb_path &&
      ctx->active_adb_serial == adb_serial;
  if (same_active_config && ctx->listener_running.load() && ctx->worker.joinable() &&
      !ctx->stop_requested.load()) {
    return;
  }

  openstream_stop_worker(ctx);

  ctx->active_srt_url = srt_url;
  ctx->active_listener_port = listener_port;
  ctx->active_hardware_decode = hardware_decode;
  ctx->active_latency_ms = latency_ms;
  ctx->active_bitrate_mbps = bitrate_mbps;
  ctx->active_device_name = source_name;
  ctx->active_slot_id = slot_id;
  ctx->active_slot_label = slot_label;
  ctx->active_selected_phone_id = selected_phone_id;
  ctx->active_connection_transport = connection_transport;
  ctx->active_adb_path = adb_path;
  ctx->active_adb_serial = adb_serial;
  ctx->clock_sync_generation.fetch_add(1, std::memory_order_acq_rel);
  ctx->clock_synced.store(false, std::memory_order_release);
  ctx->clock_offset_ns.store(0, std::memory_order_release);
  ctx->measured_video_latency_ns.store(0, std::memory_order_release);
  ctx->last_clock_sync_at = std::chrono::steady_clock::time_point{};
  ctx->stop_requested = false;
  ctx->listener_running = true;
  ctx->phone_connected = false;
  if (srt_url == "shin:auto") {
    ctx->discovery.start(listener_port,
                       latency_ms,
                       bitrate_mbps,
                       source_name,
                       instance_id,
                       slot_id,
                       slot_label,
                         &ctx->slot_busy);
  }
  ctx->worker = std::thread(openstream_worker, ctx, srt_url, selected_phone_id,
                            connection_transport, adb_serial);
}

void openstream_update(void *data, obs_data_t *settings) {
  auto *ctx = static_cast<OpenStreamSource *>(data);
  ctx->discovery.set_phone_address(obs_data_get_string(settings, "phone_address"));
  const auto pairing_host = discovery_network(/*refresh=*/true)->pairing_host();
  bool should_start = false;
  bool audio_only_changed = false;
  bool next_audio_only = false;
  bool previous_audio_only = false;
  std::optional<PhoneDevice> active_phone_for_mic;
  {
    std::lock_guard<std::mutex> lock(ctx->settings_mutex);
    // Older saved scenes only have listener_enabled. An explicit enabled
    // value takes precedence, including enabled=false.
    ctx->enabled = obs_data_has_user_value(settings, "enabled")
                       ? obs_data_get_bool(settings, "enabled")
                       : obs_data_get_bool(settings, "listener_enabled");
    ctx->listener_enabled = ctx->enabled;
    obs_data_set_bool(settings, "enabled", ctx->enabled);
    obs_data_set_bool(settings, "listener_enabled", ctx->enabled);
    ctx->device_name = obs_data_get_string(settings, "device_name");
    int requested_port = static_cast<int>(obs_data_get_int(settings, "listener_port"));
    if (requested_port <= 0) {
      requested_port = kDefaultListenerPort;
      obs_data_set_int(settings, "listener_port", requested_port);
    }
    ctx->listener_port = requested_port;
    ctx->auto_sync = obs_data_get_bool(settings, "auto_sync");
    ctx->manual_sync_ms = static_cast<int>(std::clamp<long long>(
        obs_data_get_int(settings, "manual_sync_ms"), -openstream::kMaxSyncMs, openstream::kMaxSyncMs));
    const char *decode = obs_data_get_string(settings, "hardware_decode");
    ctx->hardware_decode = !decode || std::strcmp(decode, "off") != 0;
    ctx->latency_ms = std::clamp(
        static_cast<int>(obs_data_get_int(settings, "latency_ms")), kMinLatencyMs, kMaxLatencyMs);
    ctx->bitrate_mbps = std::clamp(
        static_cast<int>(obs_data_get_int(settings, "bitrate_mbps")),
        kMinBitrateMbps,
        kMaxBitrateMbps);
    const char *slot_id = obs_data_get_string(settings, "slot_id");
    if (slot_id && slot_id[0] != '\0') {
      ctx->slot_id = slot_id;
    }
    const char *slot_label = obs_data_get_string(settings, "slot_label");
    if (slot_label && slot_label[0] != '\0') {
      ctx->slot_label = slot_label;
    }
    if (ctx->slot_id.empty()) {
      ctx->slot_id = ctx->instance_id;
      obs_data_set_string(settings, "slot_id", ctx->slot_id.c_str());
    }
    obs_data_set_string(settings, "source_instance_id", ctx->instance_id.c_str());
    if (ctx->slot_label.empty()) {
      ctx->slot_label = "Phone Camera";
      obs_data_set_string(settings, "slot_label", ctx->slot_label.c_str());
    }
    const char *selected_phone = obs_data_get_string(settings, "selected_phone_id");
    ctx->selected_phone_id =
        (selected_phone && selected_phone[0] != '\0') ? selected_phone : PhoneDiscoveryReceiver::kAutoPhoneId;
    ctx->connection_transport =
        normalize_transport(obs_data_get_string(settings, "connection_transport"));
    const char *adb_path_raw = obs_data_get_string(settings, "adb_path");
    ctx->adb_path = adb_path_raw ? adb_path_raw : "";
    const char *adb_serial_raw = obs_data_get_string(settings, "adb_serial");
    ctx->adb_serial = adb_serial_raw ? adb_serial_raw : "";
    const bool want_adb = ctx->connection_transport == kTransportUsbAdb;
    if (want_adb && !ctx->adb_discovery_acquired) {
      AdbPhoneDiscovery().acquire(ctx->adb_path, ctx->adb_serial);
      ctx->adb_discovery_acquired = true;
    } else if (want_adb) {
      AdbPhoneDiscovery().update_config(ctx->adb_path);
    } else if (!want_adb && ctx->adb_discovery_acquired) {
      AdbPhoneDiscovery().release();
      ctx->adb_discovery_acquired = false;
    }
    const char *profile_raw = obs_data_get_string(settings, "stream_profile");
    next_audio_only = (profile_raw && std::string(profile_raw) == "audio_only");
    if (next_audio_only != ctx->audio_only) {
      previous_audio_only = ctx->audio_only;
      ctx->audio_only = next_audio_only;
      audio_only_changed = true;
      active_phone_for_mic = ctx->active_phone;
    }
    // Legacy phone manual-connect is an SRT caller. It needs an actual OBS
    // listener; automatic pairing instead calls the phone's SRT listener.
    ctx->srt_url = obs_data_get_bool(settings, "manual_receive")
        ? "srt://0.0.0.0:" + std::to_string(ctx->listener_port) +
              "?mode=listener&latency=" + std::to_string(ctx->latency_ms)
        : "shin:auto";
    obs_data_set_string(settings, "srt_url", ctx->srt_url.c_str());
    const auto pairing_url = pairing_url_for_slot(pairing_host, ctx->listener_port, ctx->latency_ms,
                                                   ctx->bitrate_mbps, ctx->slot_id, ctx->slot_label,
                                                   ctx->instance_id);
    ctx->pairing_hint = ctx->connection_transport == kTransportUsbAdb
                            ? "Enable Developer options and USB debugging on your phone, connect a USB data cable, and tap Allow on the 'Allow USB debugging?' prompt. USB tethering is not needed."
                            : "Open OpenStream on your phone, choose " + ctx->slot_label +
                                  ", and connect over Wi-Fi or USB tethering. Pairing URL is in Advanced.";
    const std::vector<PhoneDevice> phones = ctx->phone_discovery.devices();
    ctx->phone_target_hint = "Waiting for a phone to choose " + ctx->slot_label;
    if (ctx->selected_phone_id == PhoneDiscoveryReceiver::kAutoPhoneId) {
      int available = 0;
      for (const PhoneDevice &phone : phones) {
        if (!phone.busy || phone.reserved_by == ctx->instance_id) {
          ++available;
        }
      }
      if (!phones.empty()) {
        ctx->phone_target_hint = ctx->slot_label + ": " + std::to_string(available) + " available / " +
                                 std::to_string(phones.size()) + " discovered";
      }
    } else {
      for (const PhoneDevice &phone : phones) {
        if (phone.instance_id == ctx->selected_phone_id) {
          ctx->phone_target_hint = phone_label(phone);
          break;
        }
      }
    }
    obs_data_set_string(settings, "slot_status", ctx->slot_status.c_str());
    obs_data_set_string(settings, "phone_target_hint", ctx->phone_target_hint.c_str());
    obs_data_set_string(settings, "pairing_hint", ctx->pairing_hint.c_str());
    obs_data_set_string(settings, "pairing_url", pairing_url.c_str());
    should_start = ctx->enabled;
  }
  if (audio_only_changed && active_phone_for_mic.has_value()) {
    const std::string host = active_phone_for_mic->host;
    const int port = active_phone_for_mic->control_port;
    const std::string token = active_phone_for_mic->reservation_token;
    const auto owned_ctx = lookup_source_context_by_raw(ctx);
    const bool queued = ctx->camera_controls->post(
        [owned_ctx, host, port, token, next_audio_only, previous_audio_only] {
          if (!owned_ctx) return;
          const bool ok = apply_mic_only_profile(
              owned_ctx.get(), host, port, next_audio_only,
              /*trigger_renegotiate=*/true, token);
          if (!ok) {
            bool reverted = false;
            {
              std::lock_guard<std::mutex> lock(owned_ctx->settings_mutex);
              if (owned_ctx->audio_only == next_audio_only) {
                owned_ctx->audio_only = previous_audio_only;
                reverted = true;
              }
            }
            if (reverted && owned_ctx->source && !owned_ctx->destroying.load()) {
              obs_data_t *current_settings = obs_source_get_settings(owned_ctx->source);
              if (current_settings) {
                obs_data_set_string(
                    current_settings, "stream_profile",
                    previous_audio_only ? "audio_only" : "video");
                obs_data_release(current_settings);
              }
            }
          }
        });
    if (!queued) {
      blog(LOG_WARNING, "[OpenStream] Profile switch dropped: control queue is full or stopping");
      {
        std::lock_guard<std::mutex> lock(ctx->settings_mutex);
        if (ctx->audio_only == next_audio_only) {
          ctx->audio_only = previous_audio_only;
        }
        ctx->slot_status = "Profile switch busy; try again";
      }
      obs_data_set_string(settings, "stream_profile", previous_audio_only ? "audio_only" : "video");
      obs_data_set_string(settings, "slot_status", "Profile switch busy; try again");
    }
  }
  if (should_start) {
    queue_lifecycle_request(lookup_source_context_by_raw(ctx), true);
  } else {
    queue_lifecycle_request(lookup_source_context_by_raw(ctx), false);
  }
}

void *openstream_create(obs_data_t *settings, obs_source_t *source) {
  auto shared = std::make_shared<OpenStreamSource>();
  OpenStreamSource *ctx = shared.get();
  ctx->source = source;
  // Start without OBS's async video buffer so the first frame shows at once.
  // SmoothPlayout turns it on per session while frames arrive steadily.
  if (ctx->source) {
    obs_source_set_async_unbuffered(ctx->source, true);
  }
  const char *saved_source_instance_id = obs_data_get_string(settings, "source_instance_id");
  ctx->instance_id =
      (saved_source_instance_id && saved_source_instance_id[0] != '\0')
          ? saved_source_instance_id
          : make_instance_id(source);
  const char *saved_slot_id = obs_data_get_string(settings, "slot_id");
  const char *saved_slot_label = obs_data_get_string(settings, "slot_label");
  ctx->slot_id = (saved_slot_id && saved_slot_id[0] != '\0') ? saved_slot_id : ctx->instance_id;
  {
    std::lock_guard<std::mutex> lock(g_slot_registry_mutex);
    ctx->slot_label =
        (saved_slot_label && saved_slot_label[0] != '\0') ? saved_slot_label : "Phone Camera";
    g_source_contexts[source] = shared;
  }
  ctx->lifecycle_worker = std::thread(run_lifecycle_worker, ctx);
  obs_data_set_string(settings, "source_instance_id", ctx->instance_id.c_str());
  obs_data_set_string(settings, "slot_id", ctx->slot_id.c_str());
  obs_data_set_string(settings, "slot_label", ctx->slot_label.c_str());
  ctx->phone_discovery.start();
  openstream_update(ctx, settings);
  return ctx;
}

void openstream_destroy(void *data) {
  auto *raw = static_cast<OpenStreamSource *>(data);
  // Hold shared ownership across teardown so concurrent dock/properties paths
  // that already copied their shared_ptr cannot UAF. Erase first so late
  // lookups miss instead of resurrecting a dying source.
  std::shared_ptr<OpenStreamSource> owned;
  {
    std::lock_guard<std::mutex> lock(g_slot_registry_mutex);
    for (auto it = g_source_contexts.begin(); it != g_source_contexts.end(); ++it) {
      if (it->second.get() == raw) {
        owned = it->second;
        g_source_contexts.erase(it);
        break;
      }
    }
  }
  if (!owned) {
    return;
  }
  OpenStreamSource *ctx = owned.get();
  ctx->destroying = true;
  {
    std::lock_guard<std::mutex> lock(ctx->lifecycle_mutex);
    ctx->lifecycle_shutdown = true;
    ctx->lifecycle_request.reset();
  }
  ctx->lifecycle_wake.notify_one();
  if (ctx->lifecycle_worker.joinable()) ctx->lifecycle_worker.join();
  openstream_stop_worker(ctx);
  {
    bool release_adb = false;
    {
      std::lock_guard<std::mutex> lock(ctx->settings_mutex);
      release_adb = ctx->adb_discovery_acquired;
      ctx->adb_discovery_acquired = false;
    }
    if (release_adb) AdbPhoneDiscovery().release();
  }
  ctx->iso_recorder.shutdown();
  ctx->phone_discovery.stop();
  ctx->camera_controls->stop();
  ctx->sync_controls->stop();
  ctx->picture.destroy();
  // owned releases here; object is deleted once concurrent lookups release.
}

void openstream_defaults(obs_data_t *settings) {
  obs_data_set_default_bool(settings, "enabled", false);
  // Retain the old key for saved scenes and third party callers. Connection
  // actions update the canonical enabled key below.
  obs_data_set_default_bool(settings, "listener_enabled", false);
  obs_data_set_default_string(settings, "device_name", "Phone Camera");
  obs_data_set_default_string(settings, "slot_id", "");
  obs_data_set_default_string(settings, "source_instance_id", "");
  obs_data_set_default_string(settings, "slot_label", "");
  obs_data_set_default_string(settings, "slot_status", "Waiting for phone");
  obs_data_set_default_string(settings, "srt_url", "shin:auto");
  obs_data_set_default_string(settings, "selected_phone_id", PhoneDiscoveryReceiver::kAutoPhoneId);
  obs_data_set_default_string(settings, "connection_transport", kTransportAuto);
  obs_data_set_default_string(settings, "adb_path", "");
  obs_data_set_default_string(settings, "adb_serial", "");
  obs_data_set_default_string(settings, "stream_profile", "video");
  obs_data_set_default_string(settings, "phone_target_hint", "Open OpenStream on your phone to pair");
  obs_data_set_default_string(settings, "pairing_hint", "Open OpenStream on your phone and choose this OBS computer over Wi-Fi or USB tethering.");
  obs_data_set_default_string(settings, "pairing_url", "shin://connect");
  obs_data_set_default_bool(settings, "show_advanced", false);
  obs_data_set_default_string(settings, "hardware_decode", "auto");
  obs_data_set_default_bool(settings, "manual_receive", false);
  obs_data_set_default_int(settings, "listener_port", kDefaultListenerPort);
  obs_data_set_default_bool(settings, "auto_sync", true);
  obs_data_set_default_int(settings, "manual_sync_ms", 0);
  obs_data_set_default_int(settings, "latency_ms", kDefaultLatencyMs);
  obs_data_set_default_int(settings, "bitrate_mbps", kDefaultBitrateMbps);
  obs_data_set_default_double(settings, "cam_zoom", 1.0);
}

obs_properties_t *openstream_properties(void *data) {
  obs_properties_t *props = obs_properties_create();
  auto *ctx = static_cast<OpenStreamSource *>(data);
  std::string slot_status_snapshot;
  std::string selected_phone_id_snapshot;
  if (ctx) {
    std::lock_guard<std::mutex> lock(ctx->settings_mutex);
    slot_status_snapshot = ctx->slot_status;
    selected_phone_id_snapshot = ctx->selected_phone_id;
  }

  obs_properties_t *slot_group = obs_properties_create();
  obs_property_t *slot_summary = obs_properties_add_text(
      slot_group,
      "phone_target_hint",
      "Connection",
      OBS_TEXT_INFO);
  obs_property_text_set_info_word_wrap(slot_summary, true);
  obs_property_set_long_description(
      slot_summary,
      "Shows whether this OBS source has an available phone or is waiting for one.");

  obs_property_t *slot_label =
      obs_properties_add_text(slot_group, "slot_label", "Camera name", OBS_TEXT_DEFAULT);
  obs_property_set_long_description(
      slot_label,
      "The name of this camera shown on your phone.");

  obs_property_t *camera_label =
      obs_properties_add_text(slot_group, "device_name", "Connection label", OBS_TEXT_DEFAULT);
  obs_property_set_long_description(
      camera_label,
      "A friendly label for this source in discovery messages and phone identify overlays.");

  obs_property_t *slot_status = obs_properties_add_text(
      slot_group,
      "slot_status",
      "Stream state",
      OBS_TEXT_INFO);
  obs_property_text_set_info_word_wrap(slot_status, true);
  if (ctx) {
    if (slot_status_snapshot == "Reconnecting" ||
        slot_status_snapshot == "Offline" ||
        slot_status_snapshot == "Waiting for phone") {
      obs_property_text_set_info_type(slot_status, OBS_TEXT_INFO_WARNING);
    }
  }

  obs_property_t *pairing_hint = obs_properties_add_text(
      slot_group,
      "pairing_hint",
      "Phone setup",
      OBS_TEXT_INFO);
  obs_property_text_set_info_word_wrap(pairing_hint, true);

  obs_property_t *transport_list = obs_properties_add_list(
      slot_group, "connection_transport", "Connect over", OBS_COMBO_TYPE_LIST, OBS_COMBO_FORMAT_STRING);
  obs_property_list_add_string(transport_list, "Automatic (USB first, Wi-Fi backup)", kTransportAuto);
  obs_property_list_add_string(transport_list, "USB cable only", kTransportUsb);
  obs_property_list_add_string(transport_list, "USB cable (ADB, no tethering)", kTransportUsbAdb);
  obs_property_list_add_string(transport_list, "Wi-Fi only", kTransportWifi);
  obs_property_set_long_description(
      transport_list,
      "USB needs a USB data cable and USB tethering turned on in Android Settings. "
      "USB (ADB) uses a USB data cable with USB debugging enabled instead of USB tethering. "
      "Automatic uses USB tethering when available and falls back to Wi-Fi.");

  obs_property_t *adb_path_prop = obs_properties_add_text(
      slot_group, "adb_path", "ADB executable path (optional)", OBS_TEXT_DEFAULT);
  obs_property_set_long_description(
      adb_path_prop,
      "Leave blank to find adb on PATH or standard Android SDK locations. Only used when Connect over is USB (ADB).");

  obs_property_t *adb_serial_prop = obs_properties_add_text(
      slot_group, "adb_serial", "USB ADB device serial (optional)", OBS_TEXT_DEFAULT);
  obs_property_set_long_description(
      adb_serial_prop,
      "Optional USB serial from 'adb devices' when multiple phones are attached. Wireless ADB serials are rejected.");

  obs_property_t *profile_list = obs_properties_add_list(
      slot_group, "stream_profile", "Stream profile", OBS_COMBO_TYPE_LIST, OBS_COMBO_FORMAT_STRING);
  obs_property_list_add_string(profile_list, "Camera + Audio (Video)", "video");
  obs_property_list_add_string(profile_list, "Audio Only (Mic Only)", "audio_only");
  obs_property_set_long_description(
      profile_list,
      "Audio Only turns off the phone camera and streams only the phone microphone in the background.");

  obs_property_t *phone_list = obs_properties_add_list(
      slot_group, "selected_phone_id", "Discovered phones", OBS_COMBO_TYPE_LIST, OBS_COMBO_FORMAT_STRING);
  obs_property_set_long_description(
      phone_list,
      "Choose a specific Android phone, or let any available phone connect from the app.");
  obs_property_list_add_string(phone_list, "Pair from the phone app", PhoneDiscoveryReceiver::kAutoPhoneId);
  if (ctx) {
    bool selected_listed = selected_phone_id_snapshot.empty() ||
                           selected_phone_id_snapshot == PhoneDiscoveryReceiver::kAutoPhoneId;
    for (const PhoneDevice &phone : ctx->phone_discovery.devices()) {
      obs_property_list_add_string(phone_list, phone_label(phone).c_str(), phone.instance_id.c_str());
      if (phone.instance_id == selected_phone_id_snapshot) {
        selected_listed = true;
      }
    }
    if (!selected_listed) {
      obs_property_list_add_string(
          phone_list, "Selected phone unavailable", selected_phone_id_snapshot.c_str());
    }
  }
  obs_property_t *refresh_button =
      obs_properties_add_button(slot_group, "refresh_devices", "Refresh Phones", [](obs_properties_t *properties, obs_property_t *, void *data) {
    const auto owned = lookup_source_context_by_raw(static_cast<OpenStreamSource *>(data));
    auto *list = obs_properties_get(properties, "selected_phone_id");
    if (!owned || !list) return false;
    std::string selected;
    {
      std::lock_guard<std::mutex> lock(owned->settings_mutex);
      selected = owned->selected_phone_id;
    }
    obs_property_list_clear(list);
    obs_property_list_add_string(list, "Pair from the phone app", PhoneDiscoveryReceiver::kAutoPhoneId);
    bool selected_listed = selected.empty() || selected == PhoneDiscoveryReceiver::kAutoPhoneId;
    for (const auto &phone : owned->phone_discovery.devices()) {
      obs_property_list_add_string(list, phone_label(phone).c_str(), phone.instance_id.c_str());
      selected_listed = selected_listed || phone.instance_id == selected;
    }
    if (!selected_listed) {
      obs_property_list_add_string(list, "Selected phone unavailable", selected.c_str());
    }
    return true;
  });
  obs_property_set_long_description(
      refresh_button,
      "Refreshes the discovered phone list without closing this properties window.");

  obs_property_t *connect_button =
      obs_properties_add_button(slot_group, "connect", "Test connection", [](obs_properties_t *, obs_property_t *, void *data) {
    auto *raw = static_cast<OpenStreamSource *>(data);
    const auto owned = lookup_source_context_by_raw(raw);
    if (!owned) {
      return false;
    }
    persist_connection_enabled(owned, true);
    return queue_lifecycle_request(owned, true);
  });
  obs_property_set_long_description(
      connect_button,
      "Connects your phone, or retries the current connection.");

  obs_property_t *disconnect_button =
      obs_properties_add_button(slot_group, "disconnect", "Disconnect / release phone", [](obs_properties_t *, obs_property_t *, void *data) {
    auto *raw = static_cast<OpenStreamSource *>(data);
    const auto owned = lookup_source_context_by_raw(raw);
    if (!owned) {
      return false;
    }
    persist_connection_enabled(owned, false);
    return queue_lifecycle_request(owned, false);
  });
  obs_property_set_long_description(
      disconnect_button,
      "Stops the stream and releases the phone reservation (use when stuck on Reserved).");

  auto *decode = obs_properties_add_list(slot_group, "hardware_decode", "Hardware decode",
                                          OBS_COMBO_TYPE_LIST, OBS_COMBO_FORMAT_STRING);
  obs_property_list_add_string(decode, "Auto", "auto");
  obs_property_list_add_string(decode, "Off", "off");
  obs_property_set_long_description(decode, "Auto uses the GPU when available and falls back to software decoding.");
  obs_properties_add_group(props, "slot_setup", "1. Camera", OBS_GROUP_NORMAL, slot_group);

  obs_properties_t *advanced_group = obs_properties_create();
  obs_properties_add_bool(advanced_group, "listener_enabled", "Enable camera connection");
  auto *manual_receive = obs_properties_add_bool(
      advanced_group, "manual_receive", "Receive manual connection from phone");
  obs_property_set_long_description(manual_receive,
      "Enable only when discovery fails. Apply these settings, then enter this computer's IPv4 address and SRT port in the phone's manual connection settings. Camera controls remain on the phone in this mode.");
  obs_property_t *phone_address = obs_properties_add_text(
      advanced_group, "phone_address", "Phone address (if not found)", OBS_TEXT_DEFAULT);
  obs_property_set_long_description(phone_address,
      "OpenStream finds phones by itself. If a hotspot blocks that, enter the phone's IPv4 address from Settings, Phone check in the app.");
  obs_properties_add_text(advanced_group, "source_instance_id", "Source instance ID", OBS_TEXT_INFO);
  obs_properties_add_text(advanced_group, "slot_id", "Legacy pairing ID", OBS_TEXT_INFO);
  obs_property_t *listener_port =
      obs_properties_add_int(advanced_group, "listener_port", "Phone SRT port", 1024, 65535, 1);
  obs_property_set_long_description(listener_port, "The SRT port used to connect your phone.");
  obs_properties_add_text(advanced_group, "srt_url", "SRT mode", OBS_TEXT_INFO);
  obs_property_t *pairing_url =
      obs_properties_add_text(advanced_group, "pairing_url", "Deep-link pairing URL", OBS_TEXT_INFO);
  obs_property_text_set_info_word_wrap(pairing_url, true);
  obs_property_t *latency =
      obs_properties_add_int_slider(
          advanced_group, "latency_ms", "SRT latency (ms)", kMinLatencyMs, kMaxLatencyMs, 10);
  obs_property_int_set_suffix(latency, " ms");
  obs_property_set_long_description(
      latency, "Higher values (200-500 ms) absorb weak Wi-Fi jitter; lower values (40-80 ms) minimize delay on LAN/USB.");
  obs_property_t *bitrate =
      obs_properties_add_int_slider(advanced_group,
                                    "bitrate_mbps",
                                    "Expected bitrate (Mbps)",
                                    kMinBitrateMbps,
                                    kMaxBitrateMbps,
                                    1);
  obs_property_int_set_suffix(bitrate, " Mbps");
  obs_property_set_long_description(bitrate, "Used in discovery so the phone can tune stream quality.");
  obs_properties_add_group(props, "show_advanced", "3. Network & Pairing (Advanced)", OBS_GROUP_CHECKABLE, advanced_group);

  obs_properties_t *camera_group = obs_properties_create();

  obs_property_t *zoom_prop = obs_properties_add_float_slider(camera_group, "cam_zoom", "Zoom", 1.0, 10.0, 0.1);
  obs_property_float_set_suffix(zoom_prop, "x");
  obs_property_set_modified_callback2(zoom_prop, [](void *priv, obs_properties_t *, obs_property_t *, obs_data_t *settings) -> bool {
    auto *ctx = static_cast<OpenStreamSource *>(priv);
    if (!ctx) return false;
    double zoom = obs_data_get_double(settings, "cam_zoom");
    if (std::abs(zoom - ctx->last_cam_zoom) < 0.05) return false;
    ctx->last_cam_zoom = zoom;
    std::ostringstream body;
    body << "{\"value\":" << zoom << "}";
    queue_control_command(ctx, "/zoom", body.str());
    return false;
  }, static_cast<OpenStreamSource *>(data));

  // Minimal live controls: Zoom + Identify only. Torch/lens live in the dock
  // (peer-bound, bounded send) so the two surfaces do not duplicate commands.
  obs_properties_add_button(camera_group, "identify_camera", "Identify Phone", [](obs_properties_t *, obs_property_t *, void *data) {
    auto *ctx = static_cast<OpenStreamSource *>(data);
    if (!ctx) return false;
    std::ostringstream body;
    body << "{\"label\":\"" << json_escape(ctx->slot_label) << "\","
         << "\"subtitle\":\"" << json_escape(ctx->device_name) << "\"}";
    const bool sent = queue_control_command(ctx, "/identify", body.str());
    blog(LOG_INFO,
         "[OpenStream] Identify %s%s",
         ctx->slot_label.c_str(),
         sent ? "" : " failed");
    return sent;
  });

  obs_properties_add_group(props, "camera_controls", "2. Live Camera Controls (Zoom + Test)", OBS_GROUP_NORMAL, camera_group);
  obs_properties_add_text(props, "credit", "About", OBS_TEXT_INFO);

  return props;
}

void openstream_video_tick([[maybe_unused]] void *data, float) {
  obs_video_info video = {};
  if (obs_get_video_info(&video) && video.fps_num != 0) {
    canvas_frame_period_ns = 1'000'000'000ULL * video.fps_den / video.fps_num;
  }
#ifdef __linux__
  auto *ctx = static_cast<OpenStreamSource *>(data);
  ctx->picture.tick(ctx->source);
#endif
}

#ifdef __linux__
// See camera-picture.hpp.
obs_source_info openstream_helper_source_info = {
    .id = openstream::CameraPicture::kHelperId,
    .type = OBS_SOURCE_TYPE_INPUT,
    .output_flags = OBS_SOURCE_ASYNC_VIDEO | OBS_SOURCE_CAP_DISABLED,
    .get_name = [](void *) { return "OpenStream picture"; },
    .create = [](obs_data_t *, obs_source_t *source) -> void * { return source; },
    .destroy = [](void *) {},
};
#endif

obs_source_info openstream_source_info = {
    .id = "shin_phone_source",
    .type = OBS_SOURCE_TYPE_INPUT,
#ifdef __linux__
    .output_flags = OBS_SOURCE_ASYNC_VIDEO | OBS_SOURCE_AUDIO | OBS_SOURCE_CUSTOM_DRAW | OBS_SOURCE_SRGB,
#else
    .output_flags = OBS_SOURCE_ASYNC_VIDEO | OBS_SOURCE_AUDIO,
#endif
    .get_name = openstream_get_name,
    .create = openstream_create,
    .destroy = openstream_destroy,
#ifdef __linux__
    .get_width = [](void *data) { return static_cast<OpenStreamSource *>(data)->picture.width(); },
    .get_height = [](void *data) { return static_cast<OpenStreamSource *>(data)->picture.height(); },
#endif
    .get_defaults = openstream_defaults,
    .get_properties = openstream_properties,
    .update = openstream_update,
    .video_tick = openstream_video_tick,
#ifdef __linux__
    .video_render = [](void *data, gs_effect_t *) { static_cast<OpenStreamSource *>(data)->picture.draw(); },
#endif
};

}  // namespace

bool openstream_is_camera_source(obs_source_t *source) {
  if (!source) return false;
  const char *id = obs_source_get_id(source);
  return id && strcmp(id, "shin_phone_source") == 0;
}

// Shared lookup+forward tail for the openstream_*_camera_source entry points:
// rejects non-camera sources and forwards shared ownership (so a concurrent
// openstream_destroy() cannot UAF mid-call). fn(null shared_ptr) defines the
// failure value.
template <typename Fn>
auto forward_to_camera(obs_source_t *source, Fn &&fn)
    -> decltype(fn(std::declval<const std::shared_ptr<OpenStreamSource> &>())) {
  if (!openstream_is_camera_source(source)) {
    static const std::shared_ptr<OpenStreamSource> empty;
    return fn(empty);
  }
  return fn(lookup_source_context(source));
}

void openstream_set_tally(obs_source_t *source, Tally state) {
  const auto owned = lookup_source_context(source);
  if (!owned) return;
  std::lock_guard<std::mutex> lock(owned->tally_mutex);
  owned->desired_tally = state;
  flush_tally_locked(owned.get());
}

namespace {
struct PresetTarget {
  std::weak_ptr<OpenStreamSource> source;
  PhoneDevice phone;

  bool active() const {
    auto ctx = source.lock();
    if (!ctx || ctx->destroying) return false;
    std::lock_guard<std::mutex> lock(ctx->settings_mutex);
    const auto &current = ctx->active_phone;
    return current && current->instance_id == phone.instance_id &&
           current->host == phone.host && current->control_port == phone.control_port;
  }

  QJsonObject status() const {
    QJsonObject body;
    if (active()) {
      send_control_request(phone.host, phone.control_port, "GET", "/status", "", &body, nullptr,
                           phone.reservation_token);
    }
    return body;
  }

  bool post(const char *path, const QJsonObject &data) const {
    return active() && send_control_command(phone.host, phone.control_port, path,
        QJsonDocument(data).toJson(QJsonDocument::Compact).toStdString(), nullptr, nullptr,
        phone.reservation_token);
  }
};

template <typename Fn>
bool queue_preset(obs_source_t *source, Fn work) {
  return forward_to_camera(source, [&](const std::shared_ptr<OpenStreamSource> &ctx) {
    if (!ctx || ctx->destroying) return false;
    std::lock_guard<std::mutex> lock(ctx->settings_mutex);
    if (!ctx->active_phone) return false;
    return ctx->camera_controls->post([target = PresetTarget{ctx, *ctx->active_phone}, work] {
      work(target);
    });
  });
}
}  // namespace

QFuture<QJsonObject> openstream_capture_preset(obs_source_t *source) {
  auto promise = std::make_shared<QPromise<QJsonObject>>();
  promise->start();
  auto future = promise->future();
  if (!queue_preset(source, [promise](const PresetTarget &target) {
        promise->addResult(camera_presets::snapshot(target.status()));
        promise->finish();
      })) {
    promise->finish();
  }
  return future;
}

std::optional<QFuture<camera_presets::ApplyResult>> openstream_apply_preset(
    obs_source_t *source, const QJsonObject &preset, camera_presets::Scope scope,
    camera_presets::Generation::Ticket ticket) {
  if (!camera_presets::valid(preset)) return std::nullopt;
  auto promise = std::make_shared<QPromise<camera_presets::ApplyResult>>();
  promise->start();
  auto future = promise->future();
  if (!queue_preset(source, [preset, scope, ticket, promise](const PresetTarget &target) {
        const auto result = camera_presets::apply(target, preset, scope, ticket, [] {
          std::this_thread::sleep_for(std::chrono::milliseconds(150));
        });
        if (result == camera_presets::ApplyResult::Partial || result == camera_presets::ApplyResult::Failed)
          blog(LOG_WARNING, "[OpenStream] Could not apply all camera settings to %s", target.phone.name.c_str());
        promise->addResult(result);
        promise->finish();
      })) return std::nullopt;
  return future;
}

bool openstream_post_camera_command(obs_source_t *source, const char *path,
                                    const char *json_body) {
  if (!path || !json_body) return false;
  return forward_to_camera(
      source, [&](const std::shared_ptr<OpenStreamSource> &owned) {
        if (!owned) return false;
        return queue_control_command(owned.get(), path, json_body);
      });
}

bool openstream_request_camera_status(obs_source_t *source) {
  return forward_to_camera(source, [&](const std::shared_ptr<OpenStreamSource> &owned) {
    return queue_camera_status_request(owned);
  });
}

size_t openstream_camera_lens_count(obs_source_t *source) {
  return forward_to_camera(source, [](const std::shared_ptr<OpenStreamSource> &owned) {
    if (!owned) return size_t{0};
    std::lock_guard<std::mutex> lock(owned->settings_mutex);
    return owned->available_camera_lenses.size();
  });
}

const char *openstream_camera_lens_label(obs_source_t *source, size_t index) {
  thread_local std::string label;
  return forward_to_camera(source, [&](const std::shared_ptr<OpenStreamSource> &owned) {
    label.clear();
    if (!owned) return label.c_str();
    std::lock_guard<std::mutex> lock(owned->settings_mutex);
    if (index < owned->available_camera_lenses.size()) {
      label = owned->available_camera_lenses[index];
    }
    return label.c_str();
  });
}

const char *openstream_camera_current_lens(obs_source_t *source) {
  thread_local std::string label;
  return forward_to_camera(source, [&](const std::shared_ptr<OpenStreamSource> &owned) {
    label.clear();
    if (!owned) return label.c_str();
    std::lock_guard<std::mutex> lock(owned->settings_mutex);
    label = owned->current_camera_lens;
    return label.c_str();
  });
}

void openstream_camera_zoom_state(obs_source_t *source, double *zoom,
                                  double *zoom_min, double *zoom_max) {
  forward_to_camera(source, [&](const std::shared_ptr<OpenStreamSource> &owned) {
    if (!owned) return 0;
    std::lock_guard<std::mutex> lock(owned->settings_mutex);
    if (zoom) *zoom = owned->camera_zoom;
    if (zoom_min) *zoom_min = owned->camera_zoom_min;
    if (zoom_max) *zoom_max = owned->camera_zoom_max;
    return 0;
  });
}

void openstream_camera_torch_state(obs_source_t *source, bool *available,
                                   bool *enabled) {
  forward_to_camera(source, [&](const std::shared_ptr<OpenStreamSource> &owned) {
    if (!owned) return 0;
    std::lock_guard<std::mutex> lock(owned->settings_mutex);
    if (available) *available = owned->camera_torch_available;
    if (enabled) *enabled = owned->camera_torch_enabled;
    return 0;
  });
}

bool openstream_start_camera_source(obs_source_t *source) {
  return forward_to_camera(
      source, [&](const std::shared_ptr<OpenStreamSource> &owned) {
        if (!owned) return false;
        persist_connection_enabled(owned, true);
        return queue_lifecycle_request(owned, true);
      });
}

bool openstream_stop_camera_source(obs_source_t *source) {
  return forward_to_camera(
      source, [&](const std::shared_ptr<OpenStreamSource> &owned) {
        if (!owned) return false;
        persist_connection_enabled(owned, false);
        return queue_lifecycle_request(owned, false);
      });
}

size_t openstream_camera_phone_count(obs_source_t *source) {
  return forward_to_camera(source, [](const std::shared_ptr<OpenStreamSource> &owned) {
    return owned ? owned->phone_discovery.devices().size() : 0u;
  });
}

const char *openstream_camera_phone_id(obs_source_t *source, size_t index) {
  thread_local std::string value;
  value.clear();
  forward_to_camera(source, [&](const std::shared_ptr<OpenStreamSource> &owned) {
    if (!owned) return 0;
    const auto phones = owned->phone_discovery.devices();
    if (index < phones.size()) value = phones[index].instance_id;
    return 0;
  });
  return value.c_str();
}

const char *openstream_camera_phone_name(obs_source_t *source, size_t index) {
  thread_local std::string value;
  value.clear();
  forward_to_camera(source, [&](const std::shared_ptr<OpenStreamSource> &owned) {
    if (!owned) return 0;
    const auto phones = owned->phone_discovery.devices();
    if (index < phones.size()) value = phone_label(phones[index]);
    return 0;
  });
  return value.c_str();
}

bool openstream_select_camera_phone(obs_source_t *source, const char *phone_id) {
  if (!phone_id || !phone_id[0]) return false;
  return forward_to_camera(source, [&](const std::shared_ptr<OpenStreamSource> &owned) {
    if (!owned) return false;
    {
      std::lock_guard<std::mutex> lock(owned->settings_mutex);
      const bool valid_selection =
          owned->connection_transport == kTransportUsbAdb
              ? AdbPhoneDiscovery::select(phone_id, owned->adb_serial, owned->instance_id).has_value()
              : owned->phone_discovery.select(phone_id, owned->instance_id,
                                              owned->connection_transport).has_value();
      if (owned->srt_url != "shin:auto" ||
          std::strcmp(phone_id, PhoneDiscoveryReceiver::kAutoPhoneId) == 0 ||
          !valid_selection) {
        return false;
      }
      owned->selected_phone_id = phone_id;
    }
    if (!owned->source) return true;
    obs_data_t *settings = obs_source_get_settings(owned->source);
    if (!settings) return true;
    obs_data_set_string(settings, "selected_phone_id", phone_id);
    obs_source_update(owned->source, settings);
    obs_data_release(settings);
    return true;
  });
}

const char *openstream_camera_phones_json(obs_source_t *source) {
  thread_local std::string value;
  value = "[]";
  forward_to_camera(source, [&](const std::shared_ptr<OpenStreamSource> &owned) {
    if (!owned) return 0;
    std::string transport;
    std::string instance_id;
    {
      std::lock_guard<std::mutex> lock(owned->settings_mutex);
      transport = owned->connection_transport;
      instance_id = owned->instance_id;
    }
    const auto now = std::chrono::steady_clock::now();
    QJsonArray phones;
    const auto list = transport == kTransportUsbAdb
                          ? AdbPhoneDiscovery::devices()
                          : owned->phone_discovery.devices();
    for (const PhoneDevice &phone : list) {
      QJsonObject entry;
      entry.insert("id", QString::fromUtf8(phone.instance_id.c_str()));
      entry.insert("name", QString::fromUtf8(phone.name.c_str()));
      entry.insert("usb", is_usb_phone(phone));
      entry.insert("usbAdb", is_usb_adb_phone(phone));
      if (!phone.adb_serial.empty()) {
        entry.insert("serial", QString::fromUtf8(phone.adb_serial.c_str()));
      }
      entry.insert("wifi", phone_has_wifi_route(phone, now));
      entry.insert("hotspot", phone.hotspot);
      entry.insert("busy", phone.busy && phone.reserved_by != instance_id);
      entry.insert("match", phone_matches_transport(phone, transport, now));
      phones.append(entry);
    }
    value = QJsonDocument(phones).toJson(QJsonDocument::Compact).toStdString();
    return 0;
  });
  return value.c_str();
}

bool openstream_set_camera_transport(obs_source_t *source, const char *transport) {
  if (!transport) return false;
  const std::string normalized = normalize_transport(transport);
  if (normalized != transport) return false;
  return forward_to_camera(source, [&](const std::shared_ptr<OpenStreamSource> &owned) {
    if (!owned) return false;
    {
      std::lock_guard<std::mutex> lock(owned->settings_mutex);
      if (owned->srt_url != "shin:auto") return false;
      if (owned->connection_transport == normalized) return true;
      owned->connection_transport = normalized;
    }
    if (!owned->source) return true;
    obs_data_t *settings = obs_source_get_settings(owned->source);
    if (!settings) return true;
    obs_data_set_string(settings, "connection_transport", normalized.c_str());
    // update() re-queues the lifecycle; a running worker restarts with the
    // new transport because it is part of the active config snapshot.
    obs_source_update(owned->source, settings);
    obs_data_release(settings);
    return true;
  });
}

bool openstream_set_camera_label(obs_source_t *source, const char *label) {
  if (!label || !label[0] || std::strlen(label) > 128) return false;
  return forward_to_camera(source, [&](const std::shared_ptr<OpenStreamSource> &owned) {
    if (!owned) return false;
    {
      std::lock_guard<std::mutex> lock(owned->settings_mutex);
      owned->device_name = label;
      owned->slot_label = label;
      owned->pairing_hint = "Open OpenStream on your phone, choose " + owned->slot_label +
                            ", and connect over Wi-Fi or USB tethering.";
    }
    owned->discovery.set_source_name(label);
    if (owned->source) {
      obs_data_t *settings = obs_source_get_settings(owned->source);
      if (settings) {
        obs_data_set_string(settings, "device_name", label);
        obs_data_set_string(settings, "slot_label", label);
        obs_data_release(settings);
      }
    }
    return true;
  });
}

OpenStreamConnectionStatus openstream_camera_connection_status(obs_source_t *source) {
  return forward_to_camera(source, [](const std::shared_ptr<OpenStreamSource> &owned) {
    OpenStreamConnectionStatus status;
    if (!owned) return status;
    std::lock_guard<std::mutex> lock(owned->settings_mutex);
    status.enabled = owned->enabled;
    status.receiving = status.enabled && owned->phone_connected.load();
    status.manual = owned->srt_url != "shin:auto";
    status.message = owned->slot_status;
    status.transport = owned->connection_transport;
    if (owned->active_phone) {
      status.phone = owned->active_phone->name;
      status.phone_transport =
          owned->active_phone->hotspot ? "hotspot" : owned->active_phone->transport;
    }
    return status;
  });
}

bool obs_module_load(void) {
#ifdef _WIN32
  WSADATA data = {};
  if (WSAStartup(MAKEWORD(2, 2), &data) == 0) {
    g_winsock_started = true;
  } else {
    blog(LOG_WARNING, "[OpenStream] WSAStartup failed; discovery may not advertise");
  }
#endif
  obs_register_source(&openstream_source_info);
#ifdef __linux__
  obs_register_source(&openstream_helper_source_info);
#endif
#if defined(__linux__) || defined(_WIN32)
  openstream_register_dock();
#endif
  blog(LOG_INFO, "[OpenStream] OBS plugin loaded: protocol 1, video + audio + remote controls");
  return true;
}

void obs_module_unload(void) {
  AdbPhoneDiscovery::shutdown_all();
#if defined(__linux__) || defined(_WIN32)
  openstream_unregister_dock();
#endif
#ifdef _WIN32
  if (g_winsock_started) {
    WSACleanup();
    g_winsock_started = false;
  }
#endif
}

CameraSafety openstream_camera_safety(obs_source_t *source) {
  return forward_to_camera(source, [&](const std::shared_ptr<OpenStreamSource> &owned) -> CameraSafety {
    if (!owned) return {};
    std::lock_guard<std::mutex> lock(owned->settings_mutex);
    return owned->camera_safety;
  });
}

CameraLink openstream_camera_link(obs_source_t *source) {
  return forward_to_camera(source, [](const std::shared_ptr<OpenStreamSource> &owned) -> CameraLink {
    if (!owned) return {};
    std::lock_guard<std::mutex> lock(owned->settings_mutex);
    return owned->link_meter.link;
  });
}

void openstream_set_bitrate_limit(obs_source_t *source, int kbps) {
  forward_to_camera(source, [kbps](const std::shared_ptr<OpenStreamSource> &owned) {
    if (owned) owned->bitrate_limit_kbps = kbps;
  });
}

QJsonObject openstream_camera_pro_state(obs_source_t *source) {
  return forward_to_camera(source, [](const std::shared_ptr<OpenStreamSource> &owned) {
    if (!owned) return QJsonObject{};
    std::lock_guard<std::mutex> lock(owned->settings_mutex);
    return owned->camera_pro_state;
  });
}

bool openstream_calibrate_external_mic_sync(obs_source_t *source,
                                            const char *audio_source_name) {
  const auto owned = lookup_source_context(source);
  if (!owned || owned->destroying.load()) return false;
  if (!audio_source_name || audio_source_name[0] == '\0') return false;

  std::optional<PhoneDevice> phone;
  uint64_t sync_gen = 0;
  {
    std::lock_guard<std::mutex> lock(owned->settings_mutex);
    phone = owned->active_phone;
    if (!phone.has_value() || owned->mic_sync_active.load(std::memory_order_acquire)) {
      return false;
    }
    sync_gen = owned->clock_sync_generation.load(std::memory_order_acquire);
    owned->mic_sync_audio_source = audio_source_name;
    owned->mic_sync_status_msg = "Measuring optical flash + 1 kHz chirp...";
  }

  obs_source_t *audio_source = obs_get_source_by_name(audio_source_name);
  if (!audio_source) {
    std::lock_guard<std::mutex> lock(owned->settings_mutex);
    owned->mic_sync_status_msg = "External audio source not found";
    return false;
  }

  // Owning RAII guard guarantees callback detachment and obs_source_release()
  // EVEN IF the queued task is discarded on source teardown (zero UAF!).
  struct AudioCaptureGuard {
    obs_source_t *src = nullptr;
    std::shared_ptr<OpenStreamSource> ctx;
    AudioCaptureGuard(obs_source_t *s, std::shared_ptr<OpenStreamSource> c)
        : src(s), ctx(std::move(c)) {
      obs_source_add_audio_capture_callback(src, external_mic_audio_capture_cb, ctx.get());
    }
    ~AudioCaptureGuard() {
      if (src && ctx) {
        obs_source_remove_audio_capture_callback(src, external_mic_audio_capture_cb, ctx.get());
        ctx->mic_sync_active.store(false, std::memory_order_release);
        ctx->mic_sync_armed.store(false, std::memory_order_release);
      }
      if (src) {
        obs_source_release(src);
      }
    }
  };

  uint32_t sample_rate = 48000;
  if (audio_t *audio_out = obs_get_audio()) {
    const uint32_t sr = audio_output_get_sample_rate(audio_out);
    if (sr >= 8000 && sr <= 192000) sample_rate = sr;
  }
  owned->mic_sync_sample_rate.store(sample_rate, std::memory_order_relaxed);
  owned->mic_sync_pulse_time_us.store(0, std::memory_order_release);
  owned->mic_sync_video_ns.store(0, std::memory_order_release);
  owned->mic_sync_audio_ns.store(0, std::memory_order_release);
  owned->mic_sync_luma_baseline.store(-1.0, std::memory_order_release);
  owned->mic_sync_audio_baseline.store(0.0f, std::memory_order_release);
  owned->mic_sync_armed.store(false, std::memory_order_release);
  owned->mic_sync_active.store(true, std::memory_order_release);

  auto guard = std::make_shared<AudioCaptureGuard>(audio_source, owned);
  const std::string host = phone->host;
  const int port = phone->control_port;
  const std::string token = phone->reservation_token;
  const std::string target_name(audio_source_name);

  // Run on dedicated sync_controls worker so calibration never blocks /keyframe or camera controls.
  const bool queued = owned->sync_controls->post([guard, host, port, token, target_name, sync_gen] {
    const auto &owned = guard->ctx;
    // Capture 150 ms of ambient video luma + 1 kHz mic noise floor before pulsing.
    std::this_thread::sleep_for(std::chrono::milliseconds(150));
    if (owned->clock_sync_generation.load(std::memory_order_acquire) != sync_gen) return;
    owned->mic_sync_armed.store(true, std::memory_order_release);

    QJsonObject response;
    const bool pulsed = send_control_request(
        host, port, "POST", "/sync-pulse", R"({"durationMs":80})", &response, nullptr, token);
    if (!pulsed) {
      std::lock_guard<std::mutex> lock(owned->settings_mutex);
      owned->mic_sync_status_msg = "Phone did not acknowledge sync pulse";
      return;
    }
    const auto pulse_val = response.value("pulseTimeUs");
    if (pulse_val.isDouble() && pulse_val.toDouble() > 0.0) {
      owned->mic_sync_pulse_time_us.store(
          static_cast<uint64_t>(pulse_val.toDouble()), std::memory_order_release);
    }

    const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(1500);
    while (!owned->destroying.load() && std::chrono::steady_clock::now() < deadline) {
      if (owned->mic_sync_video_ns.load(std::memory_order_acquire) != 0 &&
          owned->mic_sync_audio_ns.load(std::memory_order_acquire) != 0) {
        break;
      }
      std::this_thread::sleep_for(std::chrono::milliseconds(10));
    }

    const uint64_t t_vid = owned->mic_sync_video_ns.load(std::memory_order_acquire);
    const uint64_t t_mic = owned->mic_sync_audio_ns.load(std::memory_order_acquire);
    const int64_t sei_lat_ns = owned->measured_video_latency_ns.load(std::memory_order_acquire);

    std::lock_guard<std::mutex> lock(owned->settings_mutex);
    if (owned->clock_sync_generation.load(std::memory_order_acquire) != sync_gen) {
      return;
    }
    if (t_vid != 0 && t_mic != 0 && t_vid >= t_mic &&
        (t_vid - t_mic) <= 1'200'000'000ULL) {
      const int64_t offset_ns = static_cast<int64_t>(t_vid - t_mic);
      obs_source_set_sync_offset(guard->src, offset_ns);
      owned->mic_sync_applied_offset_ms = static_cast<double>(offset_ns) / 1'000'000.0;
      std::ostringstream msg;
      msg << "Synced " << target_name << " to +"
          << static_cast<int>(std::llround(owned->mic_sync_applied_offset_ms))
          << " ms (optical + 1 kHz chirp)";
      owned->mic_sync_status_msg = msg.str();
      blog(LOG_INFO, "[OpenStream] %s", owned->mic_sync_status_msg.c_str());
    } else {
      std::ostringstream msg;
      if (t_mic == 0) {
        msg << "1 kHz chirp not detected on " << target_name << " (check mic volume)";
      } else if (t_vid == 0) {
        msg << "Optical flash not detected in video";
      } else {
        msg << "Invalid sync delta; retry in quieter room";
      }
      if (sei_lat_ns > 0) {
        msg << " · live delay ~" << static_cast<int>(std::llround(sei_lat_ns / 1'000'000.0)) << " ms";
      }
      owned->mic_sync_status_msg = msg.str();
      blog(LOG_WARNING, "[OpenStream] External mic auto-sync not applied: %s",
           owned->mic_sync_status_msg.c_str());
    }
  });
  return queued;
}

OpenStreamSyncStatus openstream_camera_alignment(obs_source_t *source) {
  OpenStreamSyncStatus status;
  forward_to_camera(source, [&](const std::shared_ptr<OpenStreamSource> &owned) {
    if (!owned) return;
    const auto timing = camera_sync.status(owned.get(), os_gettime_ns());
    status = {owned->auto_sync.load(), owned->manual_sync_ms.load(), timing.latency_ms,
              double(owned->applied_delay_ns.load()) / openstream::kNsPerMs, timing.measured};
  });
  return status;
}

void openstream_set_camera_alignment(obs_source_t *source, bool automatic, int manual_ms) {
  if (!openstream_is_camera_source(source)) return;
  obs_data_t *settings = obs_source_get_settings(source);
  if (!settings) return;
  obs_data_set_bool(settings, "auto_sync", automatic);
  obs_data_set_int(settings, "manual_sync_ms", manual_ms);
  obs_source_update(source, settings);
  obs_data_release(settings);
}

const char *openstream_camera_sync_status(obs_source_t *source) {
  thread_local std::string payload;
  payload = "{}";
  forward_to_camera(source, [&](const std::shared_ptr<OpenStreamSource> &owned) {
    if (!owned) return;
    std::lock_guard<std::mutex> lock(owned->settings_mutex);
    const double lat_ms =
        static_cast<double>(owned->measured_video_latency_ns.load(std::memory_order_acquire)) /
        1'000'000.0;
    const double rtt_ms = owned->clock_rtt_ms.load(std::memory_order_acquire);
    const bool synced = owned->clock_synced.load(std::memory_order_acquire);
    const bool active = owned->mic_sync_active.load(std::memory_order_acquire);
    QJsonObject obj;
    obj.insert("active", active);
    obj.insert("clockSynced", synced);
    obj.insert("clockRttMs", rtt_ms);
    obj.insert("measuredLatencyMs", lat_ms);
    obj.insert("appliedOffsetMs", owned->mic_sync_applied_offset_ms);
    obj.insert("audioSource", QString::fromStdString(owned->mic_sync_audio_source));
    obj.insert("message", QString::fromStdString(owned->mic_sync_status_msg));
    payload = QJsonDocument(obj).toJson(QJsonDocument::Compact).toStdString();
  });
  return payload.c_str();
}

bool openstream_start_iso_recording(obs_source_t *source,
                                    const OpenStreamIsoRecordConfig &config) {
  return forward_to_camera(
      source, [&](const std::shared_ptr<OpenStreamSource> &owned) -> bool {
        if (!owned) return false;
        std::string label;
        if (source) {
          const char *name = obs_source_get_name(source);
          if (name && name[0] != '\0') label = name;
        }
        if (label.empty()) {
          std::lock_guard<std::mutex> lock(owned->settings_mutex);
          label = owned->slot_label.empty() ? "Camera" : owned->slot_label;
        }
        const bool started = owned->iso_recorder.start(config, label);
        if (started && owned->phone_connected.load()) {
          maybe_request_keyframe(owned.get(), "iso recording start", true);
        }
        return started;
      });
}

bool openstream_stop_iso_recording(obs_source_t *source) {
  return forward_to_camera(
      source, [&](const std::shared_ptr<OpenStreamSource> &owned) -> bool {
        if (!owned) return false;
        const bool was_recording = owned->iso_recorder.is_recording();
        owned->iso_recorder.stop();
        return was_recording;
      });
}

OpenStreamIsoRecordStatus openstream_iso_recording_status(obs_source_t *source) {
  return forward_to_camera(
      source,
      [&](const std::shared_ptr<OpenStreamSource> &owned)
          -> OpenStreamIsoRecordStatus {
        if (!owned) return {};
        return owned->iso_recorder.status();
      });
}

int openstream_start_all_iso_recordings(const OpenStreamIsoRecordConfig &config) {
  std::vector<std::pair<std::string, std::shared_ptr<OpenStreamSource>>> snapshot;
  {
    std::lock_guard<std::mutex> lock(g_slot_registry_mutex);
    snapshot.reserve(g_source_contexts.size());
    for (const auto &entry : g_source_contexts) {
      if (entry.first && entry.second && !entry.second->destroying.load()) {
        std::string label;
        const char *name = obs_source_get_name(entry.first);
        if (name && name[0] != '\0') {
          label = name;
        }
        snapshot.emplace_back(std::move(label), entry.second);
      }
    }
  }
  int started_count = 0;
  for (auto &[label, owned] : snapshot) {
    if (owned->iso_recorder.is_recording()) {
      ++started_count;
      continue;
    }
    if (label.empty()) {
      std::lock_guard<std::mutex> lock(owned->settings_mutex);
      label = owned->slot_label.empty() ? "Camera" : owned->slot_label;
    }
    if (owned->iso_recorder.start(config, label)) {
      if (owned->phone_connected.load()) {
        maybe_request_keyframe(owned.get(), "iso recording start all", true);
      }
      ++started_count;
    }
  }
  return started_count;
}

int openstream_stop_all_iso_recordings() {
  std::vector<std::shared_ptr<OpenStreamSource>> snapshot;
  {
    std::lock_guard<std::mutex> lock(g_slot_registry_mutex);
    snapshot.reserve(g_source_contexts.size());
    for (const auto &entry : g_source_contexts) {
      if (entry.second) {
        snapshot.push_back(entry.second);
      }
    }
  }
  int stopped_count = 0;
  for (const auto &owned : snapshot) {
    if (owned->iso_recorder.is_recording()) {
      owned->iso_recorder.stop();
      ++stopped_count;
    }
  }
  return stopped_count;
}

bool openstream_camera_preview_frame(obs_source_t *source,
                                     int *width,
                                     int *height,
                                     std::vector<uint8_t> *rgba_out,
                                     uint64_t *generation_out) {
  return forward_to_camera(
      source, [&](const std::shared_ptr<OpenStreamSource> &owned) -> bool {
        if (!owned) return false;
        owned->preview_requested_until_ns.store(
            os_gettime_ns() + 2'000'000'000ULL, std::memory_order_release);
        std::lock_guard<std::mutex> lock(owned->preview_mutex);
        if (owned->preview_rgba.empty() || owned->preview_width <= 0 ||
            owned->preview_height <= 0) {
          return false;
        }
        if (width) *width = owned->preview_width;
        if (height) *height = owned->preview_height;
        if (generation_out && *generation_out == owned->preview_generation) {
          return true;
        }
        if (rgba_out) {
          *rgba_out = owned->preview_rgba;
        }
        if (generation_out) {
          *generation_out = owned->preview_generation;
        }
        return true;
      });
}
