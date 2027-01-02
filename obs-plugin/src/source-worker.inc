// Part of openstream-source.cpp, included inside its unnamed namespace.
// The receive loop: wait, reserve, connect, stream, reconnect.
class ReservationRetries {
 public:
  using Clock = std::chrono::steady_clock;

  Clock::time_point next_attempt(const PhoneDevice &phone, Clock::time_point now) {
    std::erase_if(retry_at_, [now](const auto &entry) { return entry.second <= now; });
    const auto it = retry_at_.find(key(phone));
    return it == retry_at_.end() ? now : it->second;
  }

  void defer(const PhoneDevice &phone, Clock::time_point until) {
    retry_at_.insert_or_assign(key(phone), until);
  }

 private:
  using Target = std::tuple<std::string, std::string, int>;
  static Target key(const PhoneDevice &phone) {
    return {phone.instance_id, phone.host, phone.control_port};
  }

  std::map<Target, Clock::time_point> retry_at_;
};

void openstream_worker(OpenStreamSource *ctx, std::string base_srt_url, std::string selected_phone_id,
                       std::string connection_transport, std::string adb_serial = "") {
  avformat_network_init();

  const bool auto_phone_selection =
      selected_phone_id.empty() || selected_phone_id == PhoneDiscoveryReceiver::kAutoPhoneId;
  std::string reconnect_phone_id;
  std::string expired_reconnect_phone_id;
  std::string fallback_for_phone_id;
  auto reconnect_deadline = std::chrono::steady_clock::time_point{};
  bool reconnect_hold_exhausted = false;
  const auto hold_phone_for_reconnect = [&](const std::optional<PhoneDevice> &phone) {
    if (!auto_phone_selection || !phone.has_value() || reconnect_hold_exhausted) {
      return;
    }
    if (!reconnect_phone_id.empty()) {
      return;
    }
    reconnect_phone_id = phone->instance_id;
    reconnect_deadline = std::chrono::steady_clock::now() + kReconnectReservationWindow;
  };
  const auto reset_reconnect_episode = [&]() {
    reconnect_phone_id.clear();
    expired_reconnect_phone_id.clear();
    fallback_for_phone_id.clear();
    reconnect_deadline = std::chrono::steady_clock::time_point{};
    reconnect_hold_exhausted = false;
  };

  // Frees this source when the phone it holds is gone: at once after End stream
  // on the phone, else when the reservation the phone holds for it runs out.
  // Only called while no media arrives. Returns when to check again.
  const auto let_go_of_gone_phone = [&]() {
    std::string name;
    bool ended = false;
    {
      std::lock_guard<std::mutex> lock(ctx->settings_mutex);
      if (!ctx->active_phone) return std::chrono::steady_clock::time_point::max();
      ended = PhoneDiscoveryReceiver::said_goodbye(ctx->active_phone->instance_id, ctx->reservation_token);
      const auto now = std::chrono::steady_clock::now();
      if (!ended && now < ctx->reservation_token_expires_at) return ctx->reservation_token_expires_at;
      name = ctx->active_phone->name;
      ctx->reservation_token_expires_at = now;
    }
    blog(LOG_INFO, "[OpenStream] %s %s; waiting until it connects again", name.c_str(),
         ended ? "ended the stream" : "did not come back");
    set_active_phone(ctx, std::nullopt);
    if (ended) {
      reset_reconnect_episode();
      clear_picture(ctx);
    }
    set_slot_status(ctx, "Phone disconnected");
    return std::chrono::steady_clock::time_point::max();
  };

  while (!ctx->stop_requested.load()) {
    std::string srt_url = base_srt_url;
    int buffer_ms = kDefaultLatencyMs;
    std::optional<PhoneDevice> reserved_phone;
    if (srt_url == "shin:auto") {
      std::optional<PhoneDevice> phone;
      bool reservation_acquired = false;
      ReservationRetries retries;
      set_slot_status(ctx, connection_transport == kTransportUsb       ? "Waiting for USB phone"
                           : connection_transport == kTransportUsbAdb  ? "Waiting for USB (ADB) phone"
                           : connection_transport == kTransportWifi    ? "Waiting for Wi-Fi phone"
                                                                       : "Waiting");
      std::string_view last_wait_message;
      while (!ctx->stop_requested.load()) {
        const auto selection_generation = ctx->phone_discovery.selection_generation();
        const auto hold_ends = let_go_of_gone_phone();
        std::string effective_phone_id = selected_phone_id;
        if (auto_phone_selection && !reconnect_phone_id.empty()) {
          if (std::chrono::steady_clock::now() < reconnect_deadline) {
            effective_phone_id = reconnect_phone_id;
          } else {
            blog(LOG_INFO,
                 "[OpenStream] Reconnect hold expired; allowing %s to choose another phone",
                 ctx->slot_label.c_str());
            expired_reconnect_phone_id = reconnect_phone_id;
            reconnect_phone_id.clear();
            reconnect_hold_exhausted = true;
          }
        }
        const std::string deprioritized_phone_id =
            auto_phone_selection && reconnect_hold_exhausted
                ? expired_reconnect_phone_id
                : std::string{};
        if (connection_transport == kTransportUsbAdb) {
          phone = AdbPhoneDiscovery::select(effective_phone_id, adb_serial, ctx->instance_id);
          if (!phone.has_value()) {
            const std::string diag = AdbPhoneDiscovery::diagnostic(adb_serial);
            if (!diag.empty()) set_slot_status(ctx, diag);
          }
        } else {
          phone = ctx->phone_discovery.select(
              effective_phone_id, ctx->instance_id, connection_transport, deprioritized_phone_id);
        }
        const auto attempt_now = std::chrono::steady_clock::now();
        auto deadline = !reconnect_phone_id.empty() ? reconnect_deadline
            : std::chrono::steady_clock::time_point::max();
        deadline = std::min(deadline, hold_ends);
        if (phone.has_value()) {
          if (connection_transport == kTransportAuto && fallback_for_phone_id == phone->instance_id) {
            apply_fallback_route(*phone, attempt_now);
          }
          auto retry_at = retries.next_attempt(*phone, attempt_now);
          if (retry_at <= attempt_now) {
            if (fallback_for_phone_id == phone->instance_id) fallback_for_phone_id.clear();
            if (reserve_phone(ctx, *phone)) {
              reservation_acquired = true;
              break;
            }
            if (is_usb_phone(*phone)) fallback_for_phone_id = phone->instance_id;
            const auto delay = std::chrono::milliseconds(reconnect_phone_id.empty() ? 500 : 200);
            retry_at = std::chrono::steady_clock::now() + delay;
            retries.defer(*phone, retry_at);
          }
          // Discovery changes can select a different endpoint before this
          // one can retry. Refreshes of the same endpoint keep its deadline.
          deadline = std::min(deadline, retry_at);
        }
        const char *wait_message = !reconnect_phone_id.empty()
            ? "Waiting for previously connected Android phone"
            : auto_phone_selection ? "Waiting for available Android phone"
                                   : "Waiting for selected Android phone";
        if (last_wait_message != wait_message) {
          blog(LOG_INFO, "[OpenStream] %s", wait_message);
          last_wait_message = wait_message;
        }
        ctx->phone_discovery.wait_for_selection(ctx->stop_requested, selection_generation, deadline);
      }
      if (!reservation_acquired || !phone.has_value()) {
        break;
      }
      if (ctx->stop_requested.load()) {
        queue_release_phone(ctx, *phone);
        break;
      }
      reserved_phone = phone;
      set_active_phone(ctx, phone);
      int configured_latency_ms = 120;
      {
        std::lock_guard<std::mutex> lock(ctx->settings_mutex);
        configured_latency_ms = ctx->latency_ms;
      }
      // FFmpeg's libsrt protocol expects latency in MICROSECONDS, not ms!
      const int effective_latency_ms = std::clamp(
          std::max(phone->latency_ms, configured_latency_ms), kMinLatencyMs, kMaxLatencyMs);
      buffer_ms = effective_latency_ms;
      if (is_usb_adb_phone(*phone)) {
        buffer_ms = 40;
        srt_url = "adb://127.0.0.1:" + std::to_string(phone->port);
        set_slot_status(ctx, "Reserved — waiting for USB (ADB) media on 127.0.0.1:" +
                                 std::to_string(phone->port));
        blog(LOG_INFO,
             "[OpenStream] Connecting source to USB (ADB) phone %s (%s) on 127.0.0.1:%d",
             phone->name.c_str(),
             phone->adb_serial.c_str(),
             phone->port);
      } else {
        srt_url = "srt://" + phone->host + ":" + std::to_string(phone->port) +
                  "?mode=caller&latency=" + std::to_string(static_cast<int64_t>(effective_latency_ms) * 1000LL);
        // Distinguish control-OK vs media-blocked: reserve can succeed on TCP
        // 9101 while SRT 9100 is firewalled/isolated. Surface the media target
        // so "Reserved" is diagnosable instead of stuck.
        set_slot_status(ctx, "Reserved — waiting for SRT media to " + phone->host + ":" +
                                 std::to_string(phone->port));
        blog(LOG_INFO,
             "[OpenStream] Connecting source to phone %s at %s (control OK; waiting for media)",
             phone->name.c_str(),
             srt_url.c_str());
      }
    } else {
      set_active_phone(ctx, std::nullopt);
      set_slot_status(ctx, "Waiting for manual phone connection");
      // Manual URL stores user-facing milliseconds in ctx->srt_url; convert to
      // microseconds for FFmpeg's libsrt protocol right before opening.
      const size_t lat_pos = srt_url.find("latency=");
      if (lat_pos != std::string::npos) {
        int manual_ms = 120;
        const size_t val_start = lat_pos + 8;
        const size_t val_end = srt_url.find('&', val_start);
        const std::string raw = srt_url.substr(val_start, val_end == std::string::npos ? std::string::npos : val_end - val_start);
        const auto parsed = std::from_chars(raw.data(), raw.data() + raw.size(), manual_ms);
        if (parsed.ec == std::errc{} && manual_ms > 0 && manual_ms <= kMaxLatencyMs) {
          buffer_ms = manual_ms;
          srt_url.replace(val_start, raw.size(), std::to_string(static_cast<int64_t>(manual_ms) * 1000LL));
        }
      }
    }

    // FFmpeg ownership contract: avformat_open_input() takes ownership of
    // *ps. On failure it may already have freed *ps and set it to nullptr, so
    // the caller must NOT call avformat_free_context() on the same pointer
    // (double-free). Use the null-safe avformat_close_input(&ptr) guard which
    // no-ops on nullptr and nulls out on success. raw_format_ctx starts as
    // nullptr so every exit path is defined even if alloc fails.
    AVFormatContext *raw_format_ctx = nullptr;
    raw_format_ctx = avformat_alloc_context();
    if (!raw_format_ctx) {
      blog(LOG_WARNING, "[OpenStream] Could not allocate FFmpeg format context");
      break;
    }
    raw_format_ctx->interrupt_callback.callback = ffmpeg_interrupt_callback;
    raw_format_ctx->interrupt_callback.opaque = ctx;

    AVDictionary *options = nullptr;
    // Keep the first IDR read by the bounded stream-info probe. On a
    // non-seekable input it cannot be replayed if the control path is down.
    av_dict_set(&options, "flags", "low_delay", 0);
    // Compact probesize (64 KB) + 250 ms analyzeduration locks onto low-bandwidth
    // streams 4x faster than 256 KB while reliably detecting both video and AAC audio.
    av_dict_set(&options, "probesize", "65536", 0);
    av_dict_set(&options, "analyzeduration", "250000", 0);
    av_dict_set(&options, "fpsprobesize", "0", 0);
    av_dict_set(&options, "max_delay", "0", 0);
    av_dict_set(&options, "flush_packets", "1", 0);
    av_dict_set_int(&options, "timeout", kSrtIoTimeoutUs, 0);
    av_dict_set_int(&options, "connect_timeout", kSrtConnectTimeoutMs, 0);
    // Wireless & low-signal SRT receiver tuning: periodic NAKs, reorder
    // tolerance, late-packet drop, retransmit headroom, WMM VI priority, and
    // generous receive buffers for 4K USB bursts.
    av_dict_set(&options, "tlpktdrop", "1", 0);
    av_dict_set(&options, "nakreport", "1", 0);
    av_dict_set_int(&options, "oheadbw", 30, 0);
    av_dict_set_int(&options, "lossmaxttl", 10, 0);
    av_dict_set_int(&options, "iptos", 0x88, 0);
    av_dict_set_int(&options, "rcvbuf", 4 * 1024 * 1024, 0);

    ctx->renegotiate_requested = false;
    openstream::adb::AdbMediaInput adb_input;  // Outlives format_ctx when using USB (ADB).
#ifdef __linux__
    LiveInput live_input;  // Outlives format_ctx.
#endif
    blog(LOG_INFO,
         "[OpenStream] Opening Android stream at %s",
         srt_url.c_str());
    const AVInputFormat *mpegts_input = av_find_input_format("mpegts");
    int result = 0;
    if (reserved_phone.has_value() && is_usb_adb_phone(*reserved_phone)) {
      std::string adb_err;
      result = adb_input.open(raw_format_ctx, reserved_phone->port,
                              reserved_phone->reservation_token,
                              &ctx->stop_requested, &ctx->renegotiate_requested, &adb_err);
      if (result < 0) {
        blog(LOG_WARNING, "[OpenStream] USB (ADB) media open failed: %s",
             adb_err.empty() ? "unknown error" : adb_err.c_str());
      } else {
        result = avformat_open_input(&raw_format_ctx, nullptr, mpegts_input, &options);
      }
    } else {
#ifdef __linux__
      // Other senders may put several frames into one packet, which FFmpeg has to split.
      const bool from_app = reserved_phone.has_value();
      result = from_app ? live_input.open(raw_format_ctx, srt_url.c_str(), &options) : 0;
      if (result >= 0)
        result = avformat_open_input(&raw_format_ctx, from_app ? nullptr : srt_url.c_str(), mpegts_input, &options);
#else
      result = avformat_open_input(&raw_format_ctx, srt_url.c_str(), mpegts_input, &options);
#endif
    }
    av_dict_free(&options);
    if (result < 0) {
      if (!ctx->stop_requested.load()) {
        const bool renegotiating = ctx->renegotiate_requested.exchange(false);
        blog(LOG_WARNING,
             "[OpenStream] Could not open SRT input: %s",
             av_error(result).c_str());
        avformat_close_input(&raw_format_ctx);
        if (reserved_phone.has_value()) {
          if (!renegotiating && is_usb_phone(*reserved_phone)) {
            fallback_for_phone_id = reserved_phone->instance_id;
          }
          hold_phone_for_reconnect(reserved_phone);
          if (renegotiating) {
            set_slot_status(ctx, "Switching stream profile");
          } else {
            set_slot_status(ctx, "Reconnecting");
          }
          set_active_phone(ctx, reserved_phone);
        } else {
          set_active_phone(ctx, std::nullopt);
        }
        ctx->phone_discovery.wait_for_retry(ctx->stop_requested, std::chrono::milliseconds(renegotiating ? 150 : 250));
        continue;
      }
      avformat_close_input(&raw_format_ctx);
      break;
    }

    FormatContextPtr format_ctx(raw_format_ctx);
    raw_format_ctx = nullptr;
    ctx->phone_connected = true;
    bool expect_audio_only = false;
    {
      std::lock_guard<std::mutex> lock(ctx->settings_mutex);
      expect_audio_only = ctx->audio_only;
    }
    set_slot_status(ctx, expect_audio_only ? "Receiving audio" : "Receiving video");
    ctx->stale_video_frames = 0;
    ctx->stale_audio_frames = 0;

    const int stream_info_result = avformat_find_stream_info(format_ctx.get(), nullptr);
    int video_stream_index = -1;
    // Declare VideoDecoderHwState BEFORE video_decoder_ctx so codec_ctx->opaque
    // outlives avcodec_free_context() on every scope exit.
    VideoDecoderHwState video_hw_state;
    CodecContextPtr video_decoder_ctx;
    int audio_stream_index = -1;
    CodecContextPtr audio_decoder_ctx;
    ctx->last_keyframe_request_at = std::chrono::steady_clock::time_point{};
    if (stream_info_result >= 0) {
      open_video_decoder(format_ctx.get(), &video_stream_index, &video_decoder_ctx,
                         ctx->active_hardware_decode ? &video_hw_state : nullptr,
                         /*stream_info_ready=*/true, expect_audio_only);
      open_audio_decoder(format_ctx.get(), &audio_stream_index, &audio_decoder_ctx,
                         video_stream_index);
    } else {
      blog(LOG_WARNING,
           "[OpenStream] Could not read stream info: %s",
           av_error(stream_info_result).c_str());
    }

    const bool has_video = video_stream_index >= 0 && video_decoder_ctx != nullptr;
    const bool has_audio = audio_stream_index >= 0 && audio_decoder_ctx != nullptr;
    const bool has_pending_audio = audio_stream_index >= 0 && audio_decoder_ctx == nullptr;
    if (!has_video && !has_audio && !has_pending_audio) {
      ctx->phone_connected = false;
      const bool renegotiating = ctx->renegotiate_requested.exchange(false);
      {
        std::lock_guard<std::mutex> lock(ctx->settings_mutex);
        ctx->reservation_token_expires_at =
            std::chrono::steady_clock::now() + kReconnectReservationWindow;
      }
      if (reserved_phone.has_value()) {
        hold_phone_for_reconnect(reserved_phone);
        if (renegotiating) {
          set_slot_status(ctx, "Switching stream profile");
        } else {
          set_slot_status(ctx, "Reconnecting");
        }
        set_active_phone(ctx, reserved_phone);
      } else {
        set_active_phone(ctx, std::nullopt);
      }
      if (!ctx->stop_requested.load()) {
        ctx->phone_discovery.wait_for_retry(ctx->stop_requested, std::chrono::milliseconds(renegotiating ? 150 : 250));
        continue;
      }
      break;
    }

    if (has_video) {
      // Request an immediate IDR frame on stream open/reconnect so OBS locks onto
      // clean video right away without waiting up to 2-4 seconds for the next GOP.
      maybe_request_keyframe(ctx, "decoder opened", true);
      const AVCodecParameters *codecpar =
          format_ctx->streams[video_stream_index]->codecpar;
      blog(LOG_INFO,
           "[OpenStream] Receiving %dx%d video stream codec=%s%s",
           codecpar->width,
           codecpar->height,
           avcodec_get_name(codecpar->codec_id),
           has_audio ? " + audio" : (has_pending_audio ? " + pending audio" : ""));
    } else {
      clear_picture(ctx);
      set_slot_status(ctx, "Receiving audio");
      const AVCodecParameters *audio_par =
          format_ctx->streams[audio_stream_index]->codecpar;
      blog(LOG_INFO,
           "[OpenStream] Receiving audio-only stream codec=%s, %d Hz, %d ch",
           avcodec_get_name(audio_par->codec_id),
           audio_par->sample_rate,
           audio_par->ch_layout.nb_channels);
    }

    {
      std::lock_guard<std::mutex> lock(ctx->tally_mutex);
      ctx->tally_phone = reserved_phone;
      ctx->tally = std::make_shared<TallyState>();
      flush_tally_locked(ctx);
    }
    uint64_t reconnect_attempt_audio_frames = 0;
    const uint64_t reconnect_attempt_video_frames =
        decode_packets(ctx, format_ctx.get(), video_stream_index, &video_decoder_ctx,
                       &video_hw_state, audio_stream_index, &audio_decoder_ctx,
                       buffer_ms, &reconnect_attempt_audio_frames);
    {
      std::lock_guard<std::mutex> lock(ctx->tally_mutex);
      // A reconnect holds its reservation. Normal stop resets in the urgent release.
      if (!ctx->stop_requested.load() && ctx->tally_phone) {
        ctx->camera_controls->post([phone = *ctx->tally_phone] {
          send_tally(phone, Tally::Off);
        });
      }
      ctx->tally.reset();
      ctx->tally_phone.reset();
    }
    ctx->phone_connected = false;
    const bool renegotiating = ctx->renegotiate_requested.exchange(false);
    {
      std::lock_guard<std::mutex> lock(ctx->settings_mutex);
      ctx->reservation_token_expires_at =
          std::chrono::steady_clock::now() + kReconnectReservationWindow;
    }
    if (reconnect_attempt_video_frames >= kReconnectRecoveryVideoFrames) {
      reset_reconnect_episode();
    } else if (!has_video && reconnect_attempt_audio_frames >= kReconnectRecoveryVideoFrames) {
      reset_reconnect_episode();
    }
    if (!ctx->stop_requested.load()) {
      hold_phone_for_reconnect(reserved_phone);
      if (renegotiating) {
        set_slot_status(ctx, "Switching stream profile");
      } else {
        set_slot_status(ctx, "Reconnecting");
      }
      blog(LOG_INFO, "[OpenStream] Holding %s for %s",
           ctx->slot_label.c_str(),
           renegotiating ? "profile switch" : "reconnect");
      ctx->phone_discovery.wait_for_retry(ctx->stop_requested, std::chrono::milliseconds(renegotiating ? 150 : 250));
      continue;
    }
    if (reserved_phone.has_value()) {
      queue_release_phone(ctx, *reserved_phone);
    }
    set_active_phone(ctx, std::nullopt);
  }
  ctx->listener_running = false;
  ctx->phone_connected = false;
  set_slot_status(ctx, "Offline");
  // Release-before-clear: the phone must see /release while we still hold its
  // token. queue_release_phone is bounded/non-blocking (urgent capacity 4,
  // drop-newest), so worker exit never stalls on an unreachable phone.
  // Destroy order guarantees the executor is still running here:
  // openstream_destroy joins this worker via openstream_stop_worker before
  // camera_controls->stop(), so the release is queued, not lost.
  std::optional<PhoneDevice> final_phone_to_release;
  {
    std::lock_guard<std::mutex> lock(ctx->settings_mutex);
    final_phone_to_release = ctx->active_phone;
  }
  if (final_phone_to_release.has_value()) {
    queue_release_phone(ctx, *final_phone_to_release);
  }
  set_active_phone(ctx, std::nullopt);
  blog(LOG_INFO, "[OpenStream] Listener worker exited");
}

