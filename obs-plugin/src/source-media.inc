// Part of openstream-source.cpp, included inside its unnamed namespace.
// Decoding video and audio, and handing them to OBS.
std::string av_error(int error) {
  char buffer[AV_ERROR_MAX_STRING_SIZE] = {};
  av_strerror(error, buffer, sizeof(buffer));
  return buffer;
}

video_colorspace obs_colorspace_for_frame(const AVFrame *frame) {
  switch (frame->colorspace) {
    case AVCOL_SPC_BT709:
      return VIDEO_CS_709;
    case AVCOL_SPC_BT470BG:
    case AVCOL_SPC_SMPTE170M:
    case AVCOL_SPC_FCC:
      return VIDEO_CS_601;
    case AVCOL_SPC_BT2020_NCL:
    case AVCOL_SPC_BT2020_CL:
      if (frame->color_trc == AVCOL_TRC_SMPTE2084) {
        return VIDEO_CS_2100_PQ;
      }
      if (frame->color_trc == AVCOL_TRC_ARIB_STD_B67) {
        return VIDEO_CS_2100_HLG;
      }
      return VIDEO_CS_709;
    default:
      return std::min(frame->width, frame->height) >= 480 ? VIDEO_CS_709 : VIDEO_CS_601;
  }
}

video_range_type obs_range_for_frame(const AVFrame *frame, AVPixelFormat format) {
  return frame->color_range == AVCOL_RANGE_JPEG || format == AV_PIX_FMT_YUVJ420P
             ? VIDEO_RANGE_FULL
             : VIDEO_RANGE_PARTIAL;
}

video_trc obs_trc_for_frame(const AVFrame *frame) {
  switch (frame->color_trc) {
    case AVCOL_TRC_SMPTE2084:
      return VIDEO_TRC_PQ;
    case AVCOL_TRC_ARIB_STD_B67:
      return VIDEO_TRC_HLG;
    case AVCOL_TRC_IEC61966_2_1:
      return VIDEO_TRC_SRGB;
    default:
      return VIDEO_TRC_DEFAULT;
  }
}

int ffmpeg_interrupt_callback(void *opaque) {
  auto *ctx = static_cast<OpenStreamSource *>(opaque);
  return (ctx->stop_requested.load() || ctx->renegotiate_requested.load()) ? 1 : 0;
}

const char *openstream_get_name(void *) {
  return kOpenStreamSourceName;
}

void openstream_stop_worker(OpenStreamSource *ctx) {
  if (!ctx) return;
  // Serialize start/stop (AGENTS.md: no UI network work, no torn worker
  // assign/join). Recursive mutex: start() calls stop() for restarts.
  std::lock_guard<std::recursive_mutex> lock(ctx->start_stop_mutex);
  ctx->phone_discovery.request_stop(ctx->stop_requested);
  ctx->cancel_playback();
  ctx->listener_running = false;
  ctx->phone_connected = false;
  ctx->discovery.stop();
  if (ctx->worker.joinable()) {
    ctx->worker.join();
  }
  std::optional<PhoneDevice> reserved_phone;
  {
    std::lock_guard<std::mutex> lock(ctx->settings_mutex);
    reserved_phone = ctx->active_phone;
  }
  if (reserved_phone.has_value()) {
    queue_release_phone(ctx, *reserved_phone);
  }
  {
    std::lock_guard<std::mutex> settings_lock(ctx->settings_mutex);
    ctx->reservation_token.clear();
    ctx->reservation_token_phone_id.clear();
    ctx->reservation_token_host.clear();
    ctx->reservation_rebind_pending = false;
    ctx->reservation_token_expires_at = std::chrono::steady_clock::time_point{};
  }
  set_active_phone(ctx, std::nullopt);
  set_slot_status(ctx, "Offline");
}

struct CachedHwDecodeDevice {
  std::mutex mutex;
  bool probed = false;
  AVHWDeviceType hw_device_type = AV_HWDEVICE_TYPE_NONE;
  AVBufferRef *hw_device_ctx = nullptr;
  const char *hw_device_name = nullptr;

  ~CachedHwDecodeDevice() {
    if (hw_device_ctx) {
      av_buffer_unref(&hw_device_ctx);
    }
  }
};

struct VideoDecoderHwState {
  AVPixelFormat hw_pix_fmt = AV_PIX_FMT_NONE;
  AVHWDeviceType hw_device_type = AV_HWDEVICE_TYPE_NONE;
  std::string hw_device_name;
  bool hw_active = false;
  bool hw_negotiated = false;
};

CachedHwDecodeDevice &shared_hw_decode_device() {
  static CachedHwDecodeDevice cache;
  return cache;
}

bool acquire_cached_hw_device(AVHWDeviceType *out_hw_type,
                              AVBufferRef **out_device_ref,
                              const char **out_name) {
  auto &cache = shared_hw_decode_device();
  std::lock_guard<std::mutex> lock(cache.mutex);
  if (!cache.probed) {
    cache.probed = true;
#ifdef _WIN32
    constexpr AVHWDeviceType kCandidates[] = {AV_HWDEVICE_TYPE_D3D11VA, AV_HWDEVICE_TYPE_CUDA};
#elif defined(__APPLE__)
    constexpr AVHWDeviceType kCandidates[] = {AV_HWDEVICE_TYPE_VIDEOTOOLBOX};
#else
    constexpr AVHWDeviceType kCandidates[] = {AV_HWDEVICE_TYPE_VAAPI, AV_HWDEVICE_TYPE_CUDA};
#endif
    for (const auto candidate_hw : kCandidates) {
      const char *hw_name = av_hwdevice_get_type_name(candidate_hw);
      if (!hw_name) continue;
      AVBufferRef *created = nullptr;
      if (av_hwdevice_ctx_create(&created, candidate_hw, nullptr, nullptr, 0) == 0 && created) {
        cache.hw_device_type = candidate_hw;
        cache.hw_device_ctx = created;
        cache.hw_device_name = hw_name;
        blog(LOG_INFO, "[OpenStream] Cached hardware decode device %s", hw_name);
        break;
      }
    }
  }
  if (!cache.hw_device_ctx) return false;
  AVBufferRef *ref = av_buffer_ref(cache.hw_device_ctx);
  if (!ref) return false;
  *out_hw_type = cache.hw_device_type;
  *out_device_ref = ref;
  *out_name = cache.hw_device_name;
  return true;
}

AVPixelFormat select_video_hw_format(AVCodecContext *ctx, const AVPixelFormat *pix_fmts) {
  auto *hw_state = static_cast<VideoDecoderHwState *>(ctx->opaque);
  if (hw_state && hw_state->hw_pix_fmt != AV_PIX_FMT_NONE) {
    for (const AVPixelFormat *p = pix_fmts; *p != AV_PIX_FMT_NONE; ++p) {
      if (*p == hw_state->hw_pix_fmt) {
        hw_state->hw_negotiated = true;
        return *p;
      }
    }
  }
  if (hw_state) {
    // FFmpeg may retry get_format after a device rejects the codec profile.
    if (hw_state->hw_pix_fmt != AV_PIX_FMT_NONE) {
      blog(LOG_INFO, "[OpenStream] Hardware format unavailable, using software decode");
      hw_state->hw_pix_fmt = AV_PIX_FMT_NONE;
    }
    hw_state->hw_active = false;
    hw_state->hw_negotiated = false;
  }
  for (const AVPixelFormat *p = pix_fmts; *p != AV_PIX_FMT_NONE; ++p) {
    const AVPixFmtDescriptor *desc = av_pix_fmt_desc_get(*p);
    if (desc && !(desc->flags & AV_PIX_FMT_FLAG_HWACCEL)) return *p;
  }
  return AV_PIX_FMT_NONE;
}

bool open_sw_video_decoder_ctx(const AVCodec *decoder,
                               const AVCodecParameters *codecpar,
                               CodecContextPtr *out_ctx) {
  CodecContextPtr codec_ctx(avcodec_alloc_context3(decoder));
  if (!codec_ctx) {
    blog(LOG_WARNING, "[OpenStream] Could not allocate decoder context");
    return false;
  }
  int result = avcodec_parameters_to_context(codec_ctx.get(), codecpar);
  if (result < 0) {
    blog(LOG_WARNING,
         "[OpenStream] Could not copy decoder parameters: %s",
         av_error(result).c_str());
    return false;
  }
  codec_ctx->flags |= AV_CODEC_FLAG_LOW_DELAY;
  codec_ctx->flags2 |= AV_CODEC_FLAG2_FAST;
  // Slice-only threading avoids frame-threading's multi-frame latency penalty
  // while still utilizing multiple CPU cores when slices are present.
  codec_ctx->thread_type = FF_THREAD_SLICE;
  codec_ctx->err_recognition |= AV_EF_CAREFUL | AV_EF_BITSTREAM | AV_EF_BUFFER;
  codec_ctx->error_concealment = FF_EC_GUESS_MVS | FF_EC_DEBLOCK;
  result = avcodec_open2(codec_ctx.get(), decoder, nullptr);
  if (result < 0) {
    blog(LOG_WARNING,
         "[OpenStream] Could not open decoder: %s",
         av_error(result).c_str());
    return false;
  }
  *out_ctx = std::move(codec_ctx);
  return true;
}

bool maybe_request_keyframe(OpenStreamSource *ctx,
                            const char *reason,
                            bool bypass_rate_limit = false) {
  if (!ctx) return false;
  const auto now = std::chrono::steady_clock::now();
  if (!bypass_rate_limit &&
      ctx->last_keyframe_request_at != std::chrono::steady_clock::time_point{} &&
      (now - ctx->last_keyframe_request_at) < kKeyframeRequestMinInterval) {
    return false;
  }
  if (!queue_control_command(ctx, "/keyframe", "{}")) {
    return false;
  }
  ctx->last_keyframe_request_at = now;
  blog(LOG_INFO, "[OpenStream] Requested keyframe from phone (%s)", reason ? reason : "recovery");
  return true;
}

struct OpenStreamCaptureSei {
  uint64_t capture_time_us = 0;
  uint32_t sequence = 0;
  uint32_t flags = 0;
};

// Scans an Annex-B H.264/HEVC access unit for OpenStream's user_data_unregistered
// SEI payload ("OPENSTREAMTSV1\x00\x01") carrying the exact Camera2 capture time.
std::optional<OpenStreamCaptureSei> parse_openstream_capture_sei(const uint8_t *data,
                                                                 size_t size) {
  if (!data || size < 40) return std::nullopt;
  static constexpr uint8_t kUuid[16] = {
      'O', 'P', 'E', 'N', 'S', 'T', 'R', 'E',
      'A', 'M', 'T', 'S', 'V', '1', 0x00, 0x01,
  };
  size_t pos = 0;
  while (pos + 5 < size) {
    size_t start_len = 0;
    if (pos + 4 <= size && data[pos] == 0x00 && data[pos + 1] == 0x00 &&
        data[pos + 2] == 0x00 && data[pos + 3] == 0x01) {
      start_len = 4;
    } else if (data[pos] == 0x00 && data[pos + 1] == 0x00 && data[pos + 2] == 0x01) {
      start_len = 3;
    } else {
      ++pos;
      continue;
    }
    const size_t nal_start = pos + start_len;
    if (nal_start + 2 >= size) break;
    size_t nal_end = nal_start;
    while (nal_end + 3 <= size) {
      if (data[nal_end] == 0x00 && data[nal_end + 1] == 0x00 &&
          (data[nal_end + 2] == 0x01 ||
           (nal_end + 3 < size && data[nal_end + 2] == 0x00 && data[nal_end + 3] == 0x01))) {
        break;
      }
      ++nal_end;
    }
    if (nal_end + 3 > size) nal_end = size;

    const uint8_t h0 = data[nal_start];
    const bool is_h264_sei = (h0 & 0x1fu) == 6u;
    const bool is_hevc_prefix_sei = ((h0 >> 1u) & 0x3fu) == 39u;
    if (is_h264_sei || is_hevc_prefix_sei) {
      const size_t rbsp_offset = nal_start + (is_hevc_prefix_sei ? 2u : 1u);
      if (rbsp_offset < nal_end) {
        std::array<uint8_t, 64> rbsp{};
        size_t r = 0;
        int zeros = 0;
        for (size_t i = rbsp_offset; i < nal_end && r < rbsp.size(); ++i) {
          const uint8_t b = data[i];
          if (zeros >= 2 && b == 0x03) {
            zeros = 0;
            continue;
          }
          rbsp[r++] = b;
          zeros = (b == 0x00) ? (zeros + 1) : 0;
        }
        if (r >= 34 && rbsp[0] == 0x05 && rbsp[1] == 32 &&
            std::memcmp(&rbsp[2], kUuid, 16) == 0) {
          OpenStreamCaptureSei sei{};
          for (int i = 0; i < 8; ++i) {
            sei.capture_time_us = (sei.capture_time_us << 8u) | rbsp[18 + i];
          }
          for (int i = 0; i < 4; ++i) {
            sei.sequence = (sei.sequence << 8u) | rbsp[26 + i];
          }
          for (int i = 0; i < 4; ++i) {
            sei.flags = (sei.flags << 8u) | rbsp[30 + i];
          }
          return sei;
        }
      }
    }
    pos = nal_end;
  }
  return std::nullopt;
}

// Runs a 5-sample NTP-style RTT/offset sync over POST /clock-sync on the phone's
// control channel using the isolated sync_controls worker (never blocks /keyframe).
// Results are scoped to clock_sync_generation so late replies after switching
// phones are discarded cleanly.
bool queue_clock_sync(OpenStreamSource *ctx, bool force = false) {
  if (!ctx || ctx->destroying.load()) return false;
  std::optional<PhoneDevice> phone;
  const auto now = std::chrono::steady_clock::now();
  uint64_t sync_gen = 0;
  {
    std::lock_guard<std::mutex> lock(ctx->settings_mutex);
    if (!force && ctx->last_clock_sync_at != std::chrono::steady_clock::time_point{} &&
        now - ctx->last_clock_sync_at < std::chrono::seconds(10)) {
      return false;
    }
    phone = ctx->active_phone;
    if (!phone.has_value()) return false;
    ctx->last_clock_sync_at = now;
    sync_gen = ctx->clock_sync_generation.load(std::memory_order_acquire);
  }
  const auto owned = lookup_source_context(ctx->source);
  if (!owned) return false;
  const std::string host = phone->host;
  const int port = phone->control_port;
  return owned->sync_controls->post([owned, host, port, sync_gen] {
    int64_t best_rtt_us = INT64_MAX;
    int64_t best_offset_us = 0;
    double transport_ms = 0;
    for (int i = 0; i < 5 && !owned->destroying.load(); ++i) {
      if (owned->clock_sync_generation.load(std::memory_order_acquire) != sync_gen) {
        return;
      }
      const int64_t t1_us = static_cast<int64_t>(os_gettime_ns() / 1000ULL);
      std::ostringstream req;
      req << "{\"t1Us\":" << t1_us << "}";
      QJsonObject response;
      if (!send_control_request(host, port, "POST", "/clock-sync", req.str(), &response)) {
        continue;
      }
      const int64_t t4_us = static_cast<int64_t>(os_gettime_ns() / 1000ULL);
      const auto t2_val = response.value("t2Us");
      const auto t3_val = response.value("t3Us");
      if (!t2_val.isDouble() || !t3_val.isDouble()) continue;
      const int64_t t2_us = static_cast<int64_t>(t2_val.toDouble());
      const int64_t t3_us = static_cast<int64_t>(t3_val.toDouble());
      const int64_t rtt_us = (t4_us - t1_us) - (t3_us - t2_us);
      if (rtt_us >= 0 && rtt_us < best_rtt_us) {
        best_rtt_us = rtt_us;
        const double rtt = response.value("srtRttMs").toDouble();
        const double queued = response.value("srtSendBufferMs").toDouble();
        transport_ms = std::clamp(rtt / 2 + queued, 0.0, 2000.0);
        best_offset_us = ((t2_us - t1_us) + (t3_us - t4_us)) / 2;
      }
    }
    if (best_rtt_us != INT64_MAX) {
      std::lock_guard<std::mutex> lock(owned->settings_mutex);
      if (owned->clock_sync_generation.load(std::memory_order_acquire) == sync_gen) {
        owned->srt_transport_ms.store(transport_ms);
        owned->clock_offset_ns.store(best_offset_us * 1000LL, std::memory_order_release);
        owned->clock_rtt_ms.store(static_cast<double>(best_rtt_us) / 1000.0,
                                  std::memory_order_release);
        owned->clock_synced.store(true, std::memory_order_release);
        blog(LOG_INFO,
             "[OpenStream] NTP clock sync locked (min RTT=%.2f ms, offset=%.2f ms)",
             static_cast<double>(best_rtt_us) / 1000.0,
             static_cast<double>(best_offset_us) / 1000.0);
      }
    }
  });
}

// Fast 16x16 strided Y-plane mean luma sample (<1 us) used ONLY while 1-click
// external mic optical-acoustic sync calibration is active. Correctly normalizes
// both P010LE (MSB-aligned, >> 8) and YUV420P10LE/I010 (LSB-aligned, >> 2).
double sample_frame_mean_luma(const AVFrame *frame) {
  if (!frame || !frame->data[0] || frame->width <= 0 || frame->height <= 0 ||
      frame->linesize[0] <= 0) {
    return -1.0;
  }
  const int step_x = std::max(1, frame->width / 16);
  const int step_y = std::max(1, frame->height / 16);
  const bool is_p010 = frame->format == AV_PIX_FMT_P010LE;
  const bool is_i010 = frame->format == AV_PIX_FMT_YUV420P10LE;
  double sum = 0.0;
  int count = 0;
  for (int y = step_y / 2; y < frame->height; y += step_y) {
    const uint8_t *row = frame->data[0] + y * frame->linesize[0];
    for (int x = step_x / 2; x < frame->width; x += step_x) {
      if (is_p010) {
        uint16_t px = 0;
        std::memcpy(&px, row + x * 2, 2);
        sum += static_cast<double>(px >> 8u);
      } else if (is_i010) {
        uint16_t px = 0;
        std::memcpy(&px, row + x * 2, 2);
        sum += static_cast<double>((px >> 2u) & 0xffu);
      } else {
        sum += static_cast<double>(row[x]);
      }
      ++count;
    }
  }
  return count > 0 ? sum / static_cast<double>(count) : -1.0;
}

// Matched 1 kHz Goertzel narrowband detector across all active planar float32
// audio channels. Rejects arbitrary voice/desk bumps and latches OBS's exact
// audio sample timestamp (audio_data->timestamp) rather than callback wake time.
void external_mic_audio_capture_cb(void *param,
                                   obs_source_t *,
                                   const struct audio_data *audio_data,
                                   bool muted) {
  auto *ctx = static_cast<OpenStreamSource *>(param);
  if (!ctx || muted || !audio_data || !audio_data->data[0] || audio_data->frames == 0) return;
  if (!ctx->mic_sync_active.load(std::memory_order_acquire)) return;

  int active_channels = 0;
  for (int ch = 0; ch < MAX_AV_PLANES; ++ch) {
    if (audio_data->data[ch]) ++active_channels;
  }
  if (active_channels <= 0) return;

  const uint32_t count = std::min<uint32_t>(audio_data->frames, 1024u);
  const double sr = static_cast<double>(
      std::max<uint32_t>(8000u, ctx->mic_sync_sample_rate.load(std::memory_order_relaxed)));
  const double omega = 2.0 * 3.14159265358979323846 * 1000.0 / sr;
  const double coeff = 2.0 * std::cos(omega);
  double s1 = 0.0, s2 = 0.0, total_energy = 0.0;
  const double inv_ch = 1.0 / static_cast<double>(active_channels);

  for (uint32_t i = 0; i < count; ++i) {
    double mono = 0.0;
    for (int ch = 0; ch < MAX_AV_PLANES; ++ch) {
      if (audio_data->data[ch]) {
        mono += static_cast<double>(reinterpret_cast<const float *>(audio_data->data[ch])[i]);
      }
    }
    mono *= inv_ch;
    total_energy += mono * mono;
    const double s0 = mono + coeff * s1 - s2;
    s2 = s1;
    s1 = s0;
  }
  const double tone_power = std::max(0.0, s1 * s1 + s2 * s2 - coeff * s1 * s2);
  const double tone_rms = std::sqrt(tone_power) / static_cast<double>(count);
  const double broadband_rms = std::sqrt(total_energy / static_cast<double>(count));
  const float metric = static_cast<float>(tone_rms);

  if (!ctx->mic_sync_armed.load(std::memory_order_acquire)) {
    const float prev = ctx->mic_sync_audio_baseline.load(std::memory_order_relaxed);
    const float next = prev <= 0.0f ? metric : (prev * 0.8f + metric * 0.2f);
    ctx->mic_sync_audio_baseline.store(next, std::memory_order_relaxed);
    return;
  }
  if (ctx->mic_sync_audio_ns.load(std::memory_order_acquire) != 0) return;
  const float base = ctx->mic_sync_audio_baseline.load(std::memory_order_relaxed);
  // Require both strong 1 kHz tone above baseline AND tonal purity (>35% of broadband RMS).
  if (tone_rms > std::max(0.025, static_cast<double>(base) * 5.0) &&
      broadband_rms > 0.01 &&
      (tone_rms / broadband_rms) > 0.35) {
    const uint64_t sample_ts = audio_data->timestamp != 0 ? audio_data->timestamp : os_gettime_ns();
    uint64_t expected = 0;
    ctx->mic_sync_audio_ns.compare_exchange_strong(
        expected, sample_ts, std::memory_order_acq_rel);
  }
}

#ifdef __linux__
// Reads the phone's stream so that each frame is passed on as soon as it is
// complete. FFmpeg alone holds it back for two frames: the demuxer until the next
// one starts, and the parser until it has seen that one too. The parser would
// join and split frames, but the phone puts exactly one into each PES packet.
class LiveInput {
 public:
  ~LiveInput() {
    if (outer_) av_freep(&outer_->buffer);
    avio_context_free(&outer_);
    avio_closep(&inner_);
  }

  int open(AVFormatContext *format_ctx, const char *url, AVDictionary **options) {
    const int result = avio_open2(&inner_, url, AVIO_FLAG_READ, &format_ctx->interrupt_callback, options);
    if (result < 0) return result;
    constexpr int kBufferSize = 32 * 1024;
    auto *buffer = static_cast<uint8_t *>(av_malloc(kBufferSize));
    outer_ = buffer ? avio_alloc_context(buffer, kBufferSize, 0, this, read, nullptr, nullptr) : nullptr;
    if (!outer_) {
      av_free(buffer);
      return AVERROR(ENOMEM);
    }
    format_ctx->pb = outer_;
    format_ctx->flags |= AVFMT_FLAG_NOPARSE;
    // The demuxer cuts longer frames in two and leaves joining them to the parser.
    av_dict_set_int(options, "max_packet_size", 4 * 1024 * 1024, 0);
    return 0;
  }

 private:
  static int read(void *opaque, uint8_t *buffer, int size) {
    auto &self = *static_cast<LiveInput *>(opaque);
    while (self.taken_ == self.ready_.size()) {
      self.ready_.clear();
      self.taken_ = 0;
      uint8_t received[2048];
      const int result = avio_read_partial(self.inner_, received, sizeof received);
      if (result <= 0) return result ? result : AVERROR_EOF;
      self.frame_ends_.process(received, static_cast<size_t>(result), self.ready_);
    }
    const size_t count = std::min(static_cast<size_t>(size), self.ready_.size() - self.taken_);
    std::memcpy(buffer, self.ready_.data() + self.taken_, count);
    self.taken_ += count;
    return static_cast<int>(count);
  }

  AVIOContext *inner_ = nullptr;
  AVIOContext *outer_ = nullptr;
  openstream::TsFrameEnds frame_ends_;
  std::vector<uint8_t> ready_;
  size_t taken_ = 0;
};
#endif

// Sets the keyframe flag of whole frames, which FFmpeg's parser does otherwise.
class KeyframeMarker {
 public:
  explicit KeyframeMarker(const AVCodecParameters *params)
      : parser_(av_parser_init(params->codec_id)), codec_(avcodec_alloc_context3(nullptr)) {
    if (!parser_ || !codec_ || avcodec_parameters_to_context(codec_.get(), params) < 0) {
      av_parser_close(parser_);
      parser_ = nullptr;
    } else {
      parser_->flags |= PARSER_FLAG_COMPLETE_FRAMES;
    }
  }
  ~KeyframeMarker() { av_parser_close(parser_); }

  void mark(AVPacket *packet) {
    if (!parser_) return;
    uint8_t *data = nullptr;
    int size = 0;
    av_parser_parse2(parser_, codec_.get(), &data, &size, packet->data, packet->size, packet->pts, packet->dts, 0);
    if (parser_->key_frame == 1 || (parser_->key_frame < 0 && parser_->pict_type == AV_PICTURE_TYPE_I))
      packet->flags |= AV_PKT_FLAG_KEY;
  }

 private:
  AVCodecParserContext *parser_;
  CodecContextPtr codec_;
};

bool open_video_decoder(AVFormatContext *format_ctx,
                        int *video_stream_index,
                        CodecContextPtr *decoder_ctx,
                        VideoDecoderHwState *hw_state = nullptr,
                        bool stream_info_ready = false,
                        bool audio_only_expected = false) {
  if (!stream_info_ready) {
    const int stream_result = avformat_find_stream_info(format_ctx, nullptr);
    if (stream_result < 0) {
      blog(LOG_WARNING,
           "[OpenStream] Could not read stream info: %s",
           av_error(stream_result).c_str());
      return false;
    }
  }

  const int best_stream = av_find_best_stream(
      format_ctx, AVMEDIA_TYPE_VIDEO, -1, -1, nullptr, 0);
  if (best_stream < 0) {
    if (!audio_only_expected) {
      blog(LOG_INFO,
           "[OpenStream] No video stream found in SRT input: %s",
           av_error(best_stream).c_str());
    }
    *video_stream_index = -1;
    return false;
  }

  AVStream *stream = format_ctx->streams[best_stream];
  const AVCodec *decoder = avcodec_find_decoder(stream->codecpar->codec_id);
  if (!decoder) {
    blog(LOG_WARNING,
         "[OpenStream] No FFmpeg decoder found for codec id %d",
         stream->codecpar->codec_id);
    return false;
  }

  const char *codec_name = avcodec_get_name(stream->codecpar->codec_id);
  if (hw_state) {
    *hw_state = VideoDecoderHwState{};
    AVHWDeviceType hw_dev_kind = AV_HWDEVICE_TYPE_NONE;
    AVBufferRef *hw_dev_ref = nullptr;
    const char *hw_dev_name = nullptr;
    if (acquire_cached_hw_device(&hw_dev_kind, &hw_dev_ref, &hw_dev_name)) {
      AVPixelFormat matched_hw_fmt = AV_PIX_FMT_NONE;
      for (int i = 0;; ++i) {
        const AVCodecHWConfig *config = avcodec_get_hw_config(decoder, i);
        if (!config) break;
        if ((config->methods & AV_CODEC_HW_CONFIG_METHOD_HW_DEVICE_CTX) &&
            config->device_type == hw_dev_kind) {
          matched_hw_fmt = config->pix_fmt;
          break;
        }
      }
      if (matched_hw_fmt != AV_PIX_FMT_NONE) {
        CodecContextPtr codec_ctx(avcodec_alloc_context3(decoder));
        if (codec_ctx &&
            avcodec_parameters_to_context(codec_ctx.get(), stream->codecpar) >= 0) {
          hw_state->hw_pix_fmt = matched_hw_fmt;
          hw_state->hw_device_type = hw_dev_kind;
          hw_state->hw_device_name = hw_dev_name ? hw_dev_name : "";
          codec_ctx->hw_device_ctx = hw_dev_ref;
          hw_dev_ref = nullptr;
          codec_ctx->opaque = hw_state;
          codec_ctx->get_format = select_video_hw_format;
          codec_ctx->flags |= AV_CODEC_FLAG_LOW_DELAY;
          codec_ctx->flags2 |= AV_CODEC_FLAG2_FAST;
          codec_ctx->thread_type = FF_THREAD_SLICE;
          codec_ctx->err_recognition |= AV_EF_CAREFUL | AV_EF_BITSTREAM | AV_EF_BUFFER;
          codec_ctx->error_concealment = FF_EC_GUESS_MVS | FF_EC_DEBLOCK;
#ifdef __linux__
          codec_ctx->extra_hw_frames = openstream::CameraPicture::kHeldSurfaces;
#endif
          if (avcodec_open2(codec_ctx.get(), decoder, nullptr) == 0) {
            hw_state->hw_active = true;
            blog(LOG_INFO,
                 "[OpenStream] Opened hardware video decoder %s for codec %s",
                 hw_state->hw_device_name.c_str(),
                 codec_name ? codec_name : "unknown");
            *video_stream_index = best_stream;
            *decoder_ctx = std::move(codec_ctx);
            return true;
          }
          *hw_state = VideoDecoderHwState{};
        }
      }
      if (hw_dev_ref) {
        av_buffer_unref(&hw_dev_ref);
      }
    }
  }

  blog(LOG_INFO,
       "[OpenStream] Hardware decode %s; using software FF_THREAD_SLICE decode (codec=%s)",
       hw_state ? "unavailable" : "disabled",
       codec_name ? codec_name : "unknown");
  CodecContextPtr codec_ctx;
  if (!open_sw_video_decoder_ctx(decoder, stream->codecpar, &codec_ctx)) {
    return false;
  }

  *video_stream_index = best_stream;
  *decoder_ctx = std::move(codec_ctx);
  return true;
}

bool open_audio_decoder(AVFormatContext *format_ctx,
                        int *audio_stream_index,
                        CodecContextPtr *decoder_ctx,
                        int video_stream_index = -1) {
  bool needs_deferred_open = false;
  const int best_stream = openstream::find_audio_stream_index(
      format_ctx, video_stream_index, &needs_deferred_open);
  if (best_stream < 0) {
    blog(LOG_INFO, "[OpenStream] No audio stream found (video-only mode)");
    *audio_stream_index = -1;
    return false;
  }

  AVStream *stream = format_ctx->streams[best_stream];
  if (needs_deferred_open) {
    *audio_stream_index = best_stream;
    decoder_ctx->reset();
    blog(LOG_INFO,
         "[OpenStream] Audio stream %d (%s) pending first packet parameters",
         best_stream,
         avcodec_get_name(stream->codecpar->codec_id));
    return true;
  }

  int err = 0;
  CodecContextPtr codec_ctx(
      openstream::open_audio_decoder_from_params(stream->codecpar, nullptr, &err));
  if (!codec_ctx) {
    blog(LOG_WARNING,
         "[OpenStream] Could not open audio decoder (%s): %s",
         avcodec_get_name(stream->codecpar->codec_id),
         av_error(err).c_str());
    *audio_stream_index = -1;
    return false;
  }

  *audio_stream_index = best_stream;
  *decoder_ctx = std::move(codec_ctx);
  blog(LOG_INFO,
       "[OpenStream] Opened audio decoder: %s, %d Hz, %d channels",
       avcodec_get_name(stream->codecpar->codec_id),
       stream->codecpar->sample_rate,
       stream->codecpar->ch_layout.nb_channels);
  return true;
}

std::optional<int64_t> source_timestamp_ns(const AVFrame *frame,
                                           AVRational time_base) {
  if (!frame || !time_base.den) return std::nullopt;
  const int64_t timestamp = frame->best_effort_timestamp != AV_NOPTS_VALUE
                                ? frame->best_effort_timestamp
                                : frame->pts;
  if (timestamp == AV_NOPTS_VALUE) return std::nullopt;
  return av_rescale_q(timestamp, time_base, AVRational{1, 1'000'000'000});
}

// Checks a frame before it is shown at shown_ns. Its pixels may still be on the GPU.
bool accept_decoded_frame(OpenStreamSource *ctx,
                          AVCodecContext *decoder_ctx,
                          const AVFrame *decoded_frame,
                          uint64_t shown_ns) {
  if (decoded_frame->width <= 0 || decoded_frame->height <= 0) {
    return false;
  }

  const int width = decoded_frame->width;
  const int height = decoded_frame->height;

  if (ctx->last_decoded_width != width || ctx->last_decoded_height != height) {
    if (ctx->last_decoded_width > 0 && ctx->last_decoded_height > 0) {
      blog(LOG_INFO,
           "[OpenStream] Seamless mid-stream resolution transition: %dx%d -> %dx%d",
           ctx->last_decoded_width,
           ctx->last_decoded_height,
           width,
           height);
    }
    ctx->last_decoded_width = width;
    ctx->last_decoded_height = height;
    ctx->iso_recorder.on_video_dimensions(width, height);
  }

  // Feature #1: Optical flash detector (runs ONLY during active 1-click mic sync).
  if (ctx->mic_sync_active.load(std::memory_order_acquire)) {
    const double mean_y = sample_frame_mean_luma(decoded_frame);
    if (mean_y >= 0.0) {
      if (!ctx->mic_sync_armed.load(std::memory_order_acquire)) {
        const double prev = ctx->mic_sync_luma_baseline.load(std::memory_order_relaxed);
        const double next = prev < 0.0 ? mean_y : (prev * 0.8 + mean_y * 0.2);
        ctx->mic_sync_luma_baseline.store(next, std::memory_order_relaxed);
      } else if (ctx->mic_sync_video_ns.load(std::memory_order_acquire) == 0) {
        const double base = ctx->mic_sync_luma_baseline.load(std::memory_order_relaxed);
        // Require a crisp optical flash: either a +30 luma jump over baseline, or
        // hitting solid white (>= 235) from a non-saturated baseline (< 220).
        if (base >= 0.0 && ((mean_y - base) >= 30.0 || (base < 220.0 && mean_y >= 235.0))) {
          uint64_t expected = 0;
          ctx->mic_sync_video_ns.compare_exchange_strong(
              expected, shown_ns, std::memory_order_acq_rel);
        }
      }
    }
  }

  {
    std::lock_guard<std::mutex> lock(ctx->settings_mutex);
    if (ctx->active_phone && !ctx->active_phone->session_codec.empty()) {
      const auto &phone = *ctx->active_phone;
      const bool high_mode = openstream::is_high_mode_session(
          phone.width, phone.height, phone.session_dynamic_range == "sdr");
      if (high_mode &&
          (!openstream::decoded_dimensions_match_high_mode(width, height, phone.width, phone.height) ||
           decoder_ctx->codec_id != (phone.session_codec == "video/hevc" ? AV_CODEC_ID_HEVC : AV_CODEC_ID_H264) ||
           (phone.session_dynamic_range == "hlg10" && decoded_frame->color_trc != AVCOL_TRC_ARIB_STD_B67))) {
        blog(LOG_WARNING, "[OpenStream] Frame differs from negotiated USB high mode");
        return false;
      }
    }
  }
  return true;
}

bool output_decoded_frame(OpenStreamSource *ctx,
                          AVCodecContext *decoder_ctx,
                          AVFrame *decoded_frame,
                          uint64_t timestamp_ns,
                          SwsContextPtr *sws_ctx,
                          std::vector<uint8_t> *bgra_buffer) {
  if (!accept_decoded_frame(ctx, decoder_ctx, decoded_frame, os_gettime_ns())) return false;

  const int width = decoded_frame->width;
  const int height = decoded_frame->height;
  const AVPixelFormat source_format =
      static_cast<AVPixelFormat>(decoded_frame->format);

  const bool can_output_i420 =
      (source_format == AV_PIX_FMT_YUV420P || source_format == AV_PIX_FMT_YUVJ420P) &&
      decoded_frame->data[0] && decoded_frame->data[1] && decoded_frame->data[2] &&
      decoded_frame->linesize[0] > 0 && decoded_frame->linesize[1] > 0 && decoded_frame->linesize[2] > 0;
  const bool can_output_nv12 =
      source_format == AV_PIX_FMT_NV12 && decoded_frame->data[0] && decoded_frame->data[1] &&
      decoded_frame->linesize[0] > 0 && decoded_frame->linesize[1] > 0;
  const bool can_output_i010 = source_format == AV_PIX_FMT_YUV420P10LE &&
      decoded_frame->data[0] && decoded_frame->data[1] && decoded_frame->data[2] &&
      decoded_frame->linesize[0] > 0 && decoded_frame->linesize[1] > 0 && decoded_frame->linesize[2] > 0;
  const bool can_output_p010 = source_format == AV_PIX_FMT_P010LE &&
      decoded_frame->data[0] && decoded_frame->data[1] &&
      decoded_frame->linesize[0] > 0 && decoded_frame->linesize[1] > 0;
  const bool hdr = decoded_frame->color_trc == AVCOL_TRC_ARIB_STD_B67 ||
                   decoded_frame->color_trc == AVCOL_TRC_SMPTE2084;
  // HDR must reach OBS at ten bits with BT.2020 metadata, never via BGRA8.
  if (hdr && ((!can_output_i010 && !can_output_p010) ||
              decoded_frame->color_primaries != AVCOL_PRI_BT2020 ||
              (decoded_frame->colorspace != AVCOL_SPC_BT2020_NCL &&
               decoded_frame->colorspace != AVCOL_SPC_BT2020_CL))) return false;
  if (can_output_i420 || can_output_nv12 || can_output_i010 || can_output_p010) {
    struct obs_source_frame2 yuv_frame = {};
    yuv_frame.format = can_output_i010 ? VIDEO_FORMAT_I010 :
                       can_output_p010 ? VIDEO_FORMAT_P010 :
                       can_output_i420 ? VIDEO_FORMAT_I420 : VIDEO_FORMAT_NV12;
    yuv_frame.width = static_cast<uint32_t>(width);
    yuv_frame.height = static_cast<uint32_t>(height);
    yuv_frame.timestamp = timestamp_ns;
    yuv_frame.range = obs_range_for_frame(decoded_frame, source_format);
    yuv_frame.trc = static_cast<uint8_t>(obs_trc_for_frame(decoded_frame));
    yuv_frame.flip = false;
    yuv_frame.data[0] = decoded_frame->data[0];
    yuv_frame.data[1] = decoded_frame->data[1];
    yuv_frame.linesize[0] = static_cast<uint32_t>(decoded_frame->linesize[0]);
    yuv_frame.linesize[1] = static_cast<uint32_t>(decoded_frame->linesize[1]);
    if (can_output_i420 || can_output_i010) {
      yuv_frame.data[2] = decoded_frame->data[2];
      yuv_frame.linesize[2] = static_cast<uint32_t>(decoded_frame->linesize[2]);
    }

    const video_colorspace colorspace = obs_colorspace_for_frame(decoded_frame);
    if (!video_format_get_parameters_for_format(colorspace,
                                                yuv_frame.range,
                                                yuv_frame.format,
                                                yuv_frame.color_matrix,
                                                yuv_frame.color_range_min,
                                                yuv_frame.color_range_max)) {
      blog(LOG_WARNING, "[OpenStream] Could not calculate OBS YUV color parameters");
      return false;
    }

    obs_source_output_video2(ctx->source, &yuv_frame);
    const uint64_t frames_output = ++ctx->frames_output;
    if (frames_output == 1 || frames_output % 300 == 0) {
      const char *format_name = av_get_pix_fmt_name(source_format);
      blog(LOG_INFO,
           "[OpenStream] Output %" PRIu64 " decoded YUV frame(s) to OBS (%dx%d, source format=%s)",
           frames_output,
           width,
           height,
           format_name ? format_name : "unknown");
    }
    return true;
  }

  // sws_getCachedContext frees an incompatible old context, including on failure.
  // Transfer ownership before calling it so the smart pointer cannot free it again.
  SwsContext *current_sws = sws_ctx->release();
  SwsContext *scaled = sws_getCachedContext(
      current_sws,
      width,
      height,
      source_format,
      width,
      height,
      AV_PIX_FMT_BGRA,
      SWS_FAST_BILINEAR,
      nullptr,
      nullptr,
      nullptr);
  sws_ctx->reset(scaled);
  if (!scaled) {
    blog(LOG_WARNING, "[OpenStream] Could not create BGRA converter");
    return false;
  }

  const int linesize = width * 4;
  const size_t buffer_size = static_cast<size_t>(linesize) * height;
  if (bgra_buffer->size() != buffer_size) {
    bgra_buffer->assign(buffer_size, 0);
  }

  uint8_t *dst_data[4] = {bgra_buffer->data(), nullptr, nullptr, nullptr};
  int dst_linesize[4] = {linesize, 0, 0, 0};
  const int scaled_rows = sws_scale(scaled,
                                   decoded_frame->data,
                                   decoded_frame->linesize,
                                   0,
                                   height,
                                   dst_data,
                                   dst_linesize);
  if (scaled_rows != height) {
    blog(LOG_WARNING, "[OpenStream] Incomplete frame conversion");
    return false;
  }

  struct obs_source_frame obs_frame = {};
  obs_frame.format = VIDEO_FORMAT_BGRA;
  obs_frame.width = static_cast<uint32_t>(width);
  obs_frame.height = static_cast<uint32_t>(height);
  obs_frame.timestamp = timestamp_ns;
  obs_frame.data[0] = bgra_buffer->data();
  obs_frame.linesize[0] = static_cast<uint32_t>(linesize);
  obs_frame.flip = false;
  obs_frame.full_range = false;

  if (decoder_ctx->color_range == AVCOL_RANGE_JPEG) {
    obs_frame.full_range = true;
  }

  obs_source_output_video(ctx->source, &obs_frame);
  const uint64_t frames_output = ++ctx->frames_output;
  if (frames_output == 1 || frames_output % 300 == 0) {
    const char *format_name = av_get_pix_fmt_name(source_format);
    blog(LOG_INFO,
         "[OpenStream] Output %" PRIu64 " decoded BGRA frame(s) to OBS (%dx%d, source format=%s)",
         frames_output,
         width,
         height,
         format_name ? format_name : "unknown");
  }
  return true;
}

bool preview_thumbnail_due(const OpenStreamSource *ctx, uint64_t now_ns) {
  if (now_ns > ctx->preview_requested_until_ns.load(std::memory_order_relaxed)) {
    return false;
  }
  constexpr uint64_t kPreviewMinIntervalNs = 200'000'000ULL;  // ~5 FPS max
  return ctx->last_preview_capture_ns == 0 ||
         now_ns - ctx->last_preview_capture_ns >= kPreviewMinIntervalNs;
}

void maybe_capture_preview_thumbnail(OpenStreamSource *ctx,
                                     const AVFrame *decoded_frame,
                                     SwsContextPtr *preview_sws_ctx) {
  if (!ctx || !decoded_frame || !preview_sws_ctx) return;
  const uint64_t now_ns = os_gettime_ns();
  if (!preview_thumbnail_due(ctx, now_ns)) return;
  const int src_w = decoded_frame->width;
  const int src_h = decoded_frame->height;
  const AVPixelFormat src_fmt = static_cast<AVPixelFormat>(decoded_frame->format);
  if (src_w <= 0 || src_h <= 0 || src_fmt == AV_PIX_FMT_NONE) return;

  const auto thumb = openstream::compute_preview_thumbnail_size(src_w, src_h);
  if (thumb.width <= 0 || thumb.height <= 0) return;
  const int dst_w = thumb.width;
  const int dst_h = thumb.height;

  SwsContext *prev_sws = preview_sws_ctx->release();
  SwsContext *sws = sws_getCachedContext(
      prev_sws, src_w, src_h, src_fmt, dst_w, dst_h, AV_PIX_FMT_RGBA,
      SWS_FAST_BILINEAR, nullptr, nullptr, nullptr);
  preview_sws_ctx->reset(sws);
  if (!sws) return;

  const int dst_stride = dst_w * 4;
  std::vector<uint8_t> rgba(static_cast<size_t>(dst_stride) * static_cast<size_t>(dst_h));
  uint8_t *dst_data[4] = {rgba.data(), nullptr, nullptr, nullptr};
  int dst_linesize[4] = {dst_stride, 0, 0, 0};
  const int scaled = sws_scale(
      sws, decoded_frame->data, decoded_frame->linesize, 0, src_h, dst_data, dst_linesize);
  if (scaled != dst_h) return;

  ctx->last_preview_capture_ns = now_ns;
  std::lock_guard<std::mutex> lock(ctx->preview_mutex);
  ctx->preview_rgba = std::move(rgba);
  ctx->preview_width = dst_w;
  ctx->preview_height = dst_h;
  ++ctx->preview_generation;
}

audio_format obs_audio_format_for_sample_format(AVSampleFormat sample_format) {
  switch (sample_format) {
    case AV_SAMPLE_FMT_U8:
      return AUDIO_FORMAT_U8BIT;
    case AV_SAMPLE_FMT_S16:
      return AUDIO_FORMAT_16BIT;
    case AV_SAMPLE_FMT_S32:
      return AUDIO_FORMAT_32BIT;
    case AV_SAMPLE_FMT_FLT:
      return AUDIO_FORMAT_FLOAT;
    case AV_SAMPLE_FMT_U8P:
      return AUDIO_FORMAT_U8BIT_PLANAR;
    case AV_SAMPLE_FMT_S16P:
      return AUDIO_FORMAT_16BIT_PLANAR;
    case AV_SAMPLE_FMT_S32P:
      return AUDIO_FORMAT_32BIT_PLANAR;
    case AV_SAMPLE_FMT_FLTP:
      return AUDIO_FORMAT_FLOAT_PLANAR;
    default:
      return AUDIO_FORMAT_UNKNOWN;
  }
}

speaker_layout obs_speaker_layout_for_channels(int channels) {
  switch (channels) {
    case 1:
      return SPEAKERS_MONO;
    case 2:
      return SPEAKERS_STEREO;
    default:
      return SPEAKERS_UNKNOWN;
  }
}

const char *live_decode_status(AVHWDeviceType type) {
  switch (type) {
    case AV_HWDEVICE_TYPE_D3D11VA: return "Live - HW (D3D11VA)";
    case AV_HWDEVICE_TYPE_VAAPI: return "Live - HW (VA-API)";
    case AV_HWDEVICE_TYPE_CUDA: return "Live - HW (CUDA)";
    case AV_HWDEVICE_TYPE_VIDEOTOOLBOX: return "Live - HW (VideoToolbox)";
    default: return "Live - SW";
  }
}

constexpr uint64_t kLoadReportIntervalNs = 10'000'000'000ULL;

uint64_t decode_packets(OpenStreamSource *ctx,
                        AVFormatContext *format_ctx,
                        int video_stream_index,
                        CodecContextPtr *video_decoder_ctx_ptr,
                        VideoDecoderHwState *video_hw_state,
                        int audio_stream_index,
                        CodecContextPtr *audio_decoder_ctx_ptr,
                        int buffer_ms, uint64_t *audio_frames_out = nullptr) {
  PacketPtr packet(av_packet_alloc());
  FramePtr frame(av_frame_alloc());
  FramePtr sw_frame(av_frame_alloc());
  FramePtr audio_frame(av_frame_alloc());
  if (!packet || !frame || !sw_frame || !audio_frame ||
      ((!video_decoder_ctx_ptr || !*video_decoder_ctx_ptr) &&
       audio_stream_index < 0)) {
    blog(LOG_WARNING, "[OpenStream] Could not allocate decode packet/frame");
    return 0;
  }

  AVCodecContext *video_decoder_ctx = video_decoder_ctx_ptr ? video_decoder_ctx_ptr->get() : nullptr;
  AVCodecContext *audio_decoder_ctx = audio_decoder_ctx_ptr ? audio_decoder_ctx_ptr->get() : nullptr;
  SwsContextPtr sws_ctx(nullptr);
  SwsContextPtr preview_sws_ctx(nullptr);
  std::vector<uint8_t> bgra_buffer;
  AVStream *video_stream = video_stream_index >= 0
                               ? format_ctx->streams[video_stream_index]
                               : nullptr;
  AVStream *audio_stream = audio_stream_index >= 0
                               ? format_ctx->streams[audio_stream_index]
                               : nullptr;
  ctx->iso_recorder.on_stream_opened(video_stream, audio_stream);
  struct IsoStreamGuard {
    openstream::iso::IsoRecorder &recorder;
    ~IsoStreamGuard() { recorder.on_stream_closed(); }
  } iso_stream_guard{ctx->iso_recorder};
  bool skipped_hidden_video_decode = false;
  // One clock preserves the shared MPEG-TS A/V epoch. Gap observations are
  // tracked per stream inside MediaClock so interleaved audio/video frames do
  // not look like timestamp rewinds.
  MediaClock media_clock;
  SmoothPlayout smooth_playout;
  openstream::VideoLoad video_load;
  uint64_t last_load_report_ns = 0;
  uint64_t video_frames_output = 0;
  uint64_t audio_frames_output = 0;
  struct Session {
    OpenStreamSource *source;
    ~Session() {
      camera_sync.remove(source);
      source->applied_delay_ns = 0;
    }
  } session{ctx};
  // av_read_frame owns the demuxer's mutable stream data during playback.
  const AVRational video_time_base = video_stream ? video_stream->time_base : AVRational{};
  const AVRational audio_time_base = audio_stream ? audio_stream->time_base : AVRational{};
  std::unique_ptr<AVCodecParameters, AvDeleter> video_params;
  if (video_stream) {
    video_params.reset(avcodec_parameters_alloc());
    if (!video_params || avcodec_parameters_copy(video_params.get(), video_stream->codecpar) < 0) {
      blog(LOG_ERROR, "[OpenStream] Cannot copy video parameters");
      return 0;
    }
  }
  std::unique_ptr<AVCodecParameters, AvDeleter> audio_params;
  if (audio_stream) {
    audio_params.reset(avcodec_parameters_alloc());
    if (!audio_params || avcodec_parameters_copy(audio_params.get(), audio_stream->codecpar) < 0) {
      audio_params.reset();
    }
  }
  uint64_t arrival_ns = 0, delay_ns = 0;
  // Pictures that OBS draws straight from the decoder are decoded this long before
  // they are due, so that a late packet or a slow moment does not make them late.
  constexpr uint64_t kCushionNs = 100'000'000ULL;
  uint64_t cushion_ns = 0;
  std::atomic<uint64_t> reported_cushion_ns{0};
  uint64_t audio_clock_ns = 0;
  uint64_t audio_resume_ns = 0;
  const auto set_cushion = [&](uint64_t value) {
    cushion_ns = value;
    reported_cushion_ns = value;
    // OBS joins sound that moves by less than 70 ms to the sound before it, which
    // would leave it out of step with the picture. A gap makes it follow.
    if (audio_clock_ns) audio_resume_ns = audio_clock_ns + 75'000'000ULL;
  };
  bool opening = false;  // Still working through what piled up before decoding started.
  std::optional<openstream::LiveLatency> live_latency;
  // Ten bits per sample means HDR, which OBS's async video handles.
  bool can_share = video_params && (video_params->format == AV_PIX_FMT_NONE ||
                                    av_pix_fmt_desc_get(static_cast<AVPixelFormat>(video_params->format))->comp[0].depth == 8);
  // How far decoding is behind the packet being played.
  uint64_t deadline_ns = 0;
  const auto playback_lag_ns = [&] {
    const uint64_t now_ns = os_gettime_ns();
    return now_ns > deadline_ns ? now_ns - deadline_ns : 0;
  };
  ctx->srt_transport_ms = 0;
  ctx->measured_video_latency_ns = 0;
  const auto presentation = [&](const AVFrame *decoded, AVRational time_base,
                                MediaClock::Stream kind,
                                std::optional<uint64_t> fallback) -> std::optional<uint64_t> {
    const auto pts = source_timestamp_ns(decoded, time_base);
    if (!pts || *pts < 0) return fallback;
    const uint64_t now_ns = os_gettime_ns();
    // If decoding fell behind the PlaybackQueue deadline, advance arrival_ns
    // to match the actual pre-delay output clock so MediaClock never emits
    // timestamps further behind OBS's real clock than its lateness bound.
    if (now_ns > delay_ns && now_ns - delay_ns > arrival_ns) {
      arrival_ns = now_ns - delay_ns;
    }
    if (live_latency) {
      // The first packets waited while the stream was opened. Starting the clock
      // at their arrival would keep that wait for the whole session.
      if (!media_clock.start(*pts, live_latency->video(), live_latency->audio()))
        blog(LOG_WARNING, "[OpenStream] Camera timestamps do not fit together; starting from the first frame");
      live_latency.reset();
    }
    // Of what piled up, use only what can still be on time. The clock would take
    // the rest for a stream that is running late.
    if (opening && media_clock.late_ns(*pts, arrival_ns, kind) > cushion_ns) return std::nullopt;
    bool gap = false;
    const auto mapped = media_clock.map(*pts, arrival_ns, &gap, kind);
    if (gap) blog(LOG_WARNING, "[OpenStream] Media timestamp discontinuity");
    if (!mapped) return std::nullopt;
    return MediaClock::present(*mapped, delay_ns + cushion_ns);
  };
  BufferRefPtr cached_hw_frames_ctx(nullptr);
  std::unique_ptr<AVPixelFormat, decltype(&av_free)> cached_formats(nullptr, av_free);
  int transfer_width = 0;
  int transfer_height = 0;
  openstream::iso::VideoStreamParams packet_video_params;
  if (video_params) {
    const auto kind = video_params->codec_id == AV_CODEC_ID_H264
                          ? openstream::iso::VideoCodecKind::H264
                      : video_params->codec_id == AV_CODEC_ID_HEVC
                          ? openstream::iso::VideoCodecKind::Hevc
                          : openstream::iso::VideoCodecKind::Other;
    packet_video_params.reset(kind);
    if (video_params->width > 0 && video_params->height > 0) {
      packet_video_params.set_fallback_dimensions(video_params->width, video_params->height);
    }
    if (video_params->extradata && video_params->extradata_size > 0) {
      packet_video_params.ingest_extradata(
          video_params->extradata, static_cast<size_t>(video_params->extradata_size));
    }
  }
  AVHWDeviceType reported_device = AV_HWDEVICE_TYPE_NONE;
  int consecutive_hw_errors = 0;
  constexpr int kHwFallbackErrorThreshold = 3;
  // Zero-tear / zero-glitch reference-chain gate:
  // Start waiting for a clean IDR; on ANY packet corruption or decode error,
  // flush decoder buffers, quarantine the immediately following video packet
  // (FFmpeg's MPEG-TS parser can propagate corruption flags one buffered access
  // unit early), hold OBS's last crisp frame, and fire an immediate PLI keyframe.
  bool awaiting_clean_keyframe = true;
  bool keyframe_candidate_pending = false;
  bool quarantine_next_video_packet = false;
  uint64_t decoder_epoch = 0;
  uint64_t last_video_out_ns = 0;
  uint64_t last_audio_out_ns = 0;
  int64_t keyframe_candidate_pts = AV_NOPTS_VALUE;

  const auto select_hw_transfer_format = [&](const AVFrame *hw_frame) -> AVPixelFormat {
    if (!hw_frame || !hw_frame->hw_frames_ctx) return AV_PIX_FMT_NONE;
    // Cache capabilities per pool, but check precision and HDR on every frame.
    if (!cached_hw_frames_ctx || hw_frame->hw_frames_ctx->data != cached_hw_frames_ctx->data) {
      AVPixelFormat *formats = nullptr;
      if (av_hwframe_transfer_get_formats(hw_frame->hw_frames_ctx,
                                          AV_HWFRAME_TRANSFER_DIRECTION_FROM,
                                          &formats, 0) < 0) return AV_PIX_FMT_NONE;
      cached_formats.reset(formats);
      cached_hw_frames_ctx.reset(av_buffer_ref(hw_frame->hw_frames_ctx));
    }
    const auto *pool = reinterpret_cast<const AVHWFramesContext *>(hw_frame->hw_frames_ctx->data);
    const auto *desc = av_pix_fmt_desc_get(pool->sw_format);
    return openstream::choose_transfer_format(cached_formats.get(), desc ? desc->comp[0].depth : 0,
                                              hw_frame->color_trc);
  };

  const auto invalidate_video_chain = [&](const char *reason, bool immediate_pli = false) {
    av_frame_unref(frame.get());
    av_frame_unref(sw_frame.get());
    const bool newly_invalidated = !awaiting_clean_keyframe || keyframe_candidate_pending;
    if (newly_invalidated && video_decoder_ctx) {
      avcodec_flush_buffers(video_decoder_ctx);
      ++decoder_epoch;
    }
    awaiting_clean_keyframe = true;
    keyframe_candidate_pending = false;
    keyframe_candidate_pts = AV_NOPTS_VALUE;
    maybe_request_keyframe(ctx, reason, immediate_pli || newly_invalidated);
  };

  const auto fallback_to_sw_decoder = [&](const char *reason, bool force = false) -> bool {
    if (!video_hw_state || !video_hw_state->hw_active) return false;
    if (!force && ++consecutive_hw_errors < kHwFallbackErrorThreshold) {
      return false;
    }
    blog(LOG_WARNING,
         "[OpenStream] Hardware decode failed (%s); switching live to software FF_THREAD_SLICE decode",
         reason ? reason : "unknown");
    const AVCodec *sw_codec = avcodec_find_decoder(video_params->codec_id);
    if (!sw_codec) return false;
    CodecContextPtr sw_ctx;
    if (!open_sw_video_decoder_ctx(sw_codec, video_params.get(), &sw_ctx)) {
      return false;
    }
    av_frame_unref(frame.get());
    av_frame_unref(sw_frame.get());
    *video_decoder_ctx_ptr = std::move(sw_ctx);
    video_decoder_ctx = video_decoder_ctx_ptr->get();
    video_hw_state->hw_active = false;
    video_hw_state->hw_negotiated = false;
    video_hw_state->hw_pix_fmt = AV_PIX_FMT_NONE;
    cached_hw_frames_ctx.reset();
    cached_formats.reset();
    keyframe_candidate_pts = AV_NOPTS_VALUE;
    consecutive_hw_errors = 0;
    awaiting_clean_keyframe = true;
    keyframe_candidate_pending = false;
    ++decoder_epoch;
    maybe_request_keyframe(ctx, "hw-to-sw fallback", true);
    return true;
  };

  const auto drain_video = [&]() -> int {
    if (!video_decoder_ctx) return 0;
    while (!ctx->stop_requested.load() && !ctx->renegotiate_requested.load()) {
      const int result = avcodec_receive_frame(video_decoder_ctx, frame.get());
      if (result == AVERROR(EAGAIN) || result == AVERROR_EOF) {
        return 0;
      }
      if (result < 0) {
        blog(LOG_WARNING,
             "[OpenStream] Could not decode frame: %s",
             av_error(result).c_str());
        if (fallback_to_sw_decoder("receive_frame error")) {
          return 0;
        }
        invalidate_video_chain("receive_frame error");
        return 0;
      }
      if ((frame->flags & AV_FRAME_FLAG_CORRUPT) != 0 || frame->decode_error_flags != 0) {
        invalidate_video_chain("corrupt decoded frame");
        return 0;
      }

      if (keyframe_candidate_pending) {
        const bool verified_keyframe =
            (frame->flags & AV_FRAME_FLAG_KEY) != 0 ||
            frame->pict_type == AV_PICTURE_TYPE_I ||
            (keyframe_candidate_pts != AV_NOPTS_VALUE &&
             frame->pts == keyframe_candidate_pts);
        if (!verified_keyframe) {
          av_frame_unref(frame.get());
          continue;
        }
        awaiting_clean_keyframe = false;
        keyframe_candidate_pending = false;
        keyframe_candidate_pts = AV_NOPTS_VALUE;
      }

      const uint64_t lag_ns = playback_lag_ns();
      std::optional<openstream::CameraPicture::Frame> shared;
      if (cushion_ns) {
        shared = ctx->picture.share(frame.get(), obs_colorspace_for_frame(frame.get()),
                                    obs_range_for_frame(frame.get(), AV_PIX_FMT_NV12));
        can_share = shared.has_value();
      }
      // Microphone calibration looks for a flash that may last only one frame.
      if (!shared &&
          !video_load.show_frame(source_timestamp_ns(frame.get(), video_time_base).value_or(-1),
                                 os_gettime_ns(), lag_ns, canvas_frame_period_ns.load()) &&
          !ctx->mic_sync_active.load(std::memory_order_acquire)) {
        av_frame_unref(frame.get());
        continue;
      }

      AVFrame *frame_to_output = frame.get();
      const bool pixels_needed = !shared || preview_thumbnail_due(ctx, os_gettime_ns()) ||
                                 ctx->mic_sync_active.load(std::memory_order_acquire);
      if (pixels_needed &&
          (frame->hw_frames_ctx != nullptr ||
           (video_hw_state && video_hw_state->hw_active && video_hw_state->hw_negotiated &&
            frame->format == video_hw_state->hw_pix_fmt))) {
        const AVPixelFormat transfer_fmt = select_hw_transfer_format(frame.get());
        int transfer_res = AVERROR(EINVAL);
        if (transfer_fmt != AV_PIX_FMT_NONE) {
          const auto *pool = reinterpret_cast<const AVHWFramesContext *>(frame->hw_frames_ctx->data);
          transfer_res = 0;
          if (sw_frame->format != transfer_fmt || transfer_width != pool->width ||
              transfer_height != pool->height || !av_frame_is_writable(sw_frame.get())) {
            av_frame_unref(sw_frame.get());
            sw_frame->format = transfer_fmt;
            transfer_width = pool->width;
            transfer_height = pool->height;
            sw_frame->width = transfer_width;
            sw_frame->height = transfer_height;
            transfer_res = av_frame_get_buffer(sw_frame.get(), 0);
          }
          if (transfer_res >= 0) {
            // Transfer into the full hardware surface, then expose the visible
            // dimensions just as FFmpeg does for an unallocated destination.
            sw_frame->width = transfer_width;
            sw_frame->height = transfer_height;
            transfer_res = av_hwframe_transfer_data(sw_frame.get(), frame.get(), 0);
            sw_frame->width = frame->width;
            sw_frame->height = frame->height;
            // Copy this frame's properties without accumulating side data or
            // tags from previous frames on the retained pixel buffer.
            while (sw_frame->nb_side_data > 0)
              av_frame_remove_side_data(sw_frame.get(), sw_frame->side_data[0]->type);
            av_dict_free(&sw_frame->metadata);
          }
        }
        if (transfer_res < 0 || av_frame_copy_props(sw_frame.get(), frame.get()) < 0) {
          av_frame_unref(sw_frame.get());
          av_frame_unref(frame.get());
          if (fallback_to_sw_decoder("hwframe transfer error", true)) {
            return 0;
          }
          invalidate_video_chain("hwframe transfer error");
          return 0;
        }
        frame_to_output = sw_frame.get();
      }
      consecutive_hw_errors = 0;
      const uint64_t now_ns = os_gettime_ns();
      auto timestamp = presentation(frame.get(), video_time_base,
                                    MediaClock::Stream::Video, now_ns);
      if (!timestamp && opening) {
        av_frame_unref(frame.get());
        continue;
      }
      if (!timestamp) {
        // Late video is still the newest picture: show it at once so a stall
        // catches up visibly instead of freezing until the backlog is gone.
        smooth_playout.restart();
        timestamp = now_ns;
      }
      uint64_t out_timestamp_ns = *timestamp;
      if (last_video_out_ns != 0 && out_timestamp_ns <= last_video_out_ns) {
        const uint64_t nudged = last_video_out_ns + 1'000'000ULL;
        if (nudged > now_ns + 40'000'000ULL) {
          av_frame_unref(frame.get());
          continue;
        }
        out_timestamp_ns = nudged;
      }
      bool output = false;
      if (shared) {
        output = accept_decoded_frame(ctx, video_decoder_ctx, frame_to_output, out_timestamp_ns);
        if (output) {
          if (const uint64_t excess_ns = ctx->picture.excess_ns(out_timestamp_ns, now_ns)) {
            // Sound that is slower than the picture already gives time enough.
            set_cushion(cushion_ns - std::min(cushion_ns - 1, excess_ns + canvas_frame_period_ns.load()));
          }
          ctx->picture.show(std::move(*shared), out_timestamp_ns);
          if (ctx->frames_output++ == 0)
            blog(LOG_INFO, "[OpenStream] OBS draws the decoder's pictures without copying them");
        }
      } else {
        obs_source_set_async_unbuffered(
            ctx->source, !smooth_playout.on_frame(now_ns, out_timestamp_ns));
        output = output_decoded_frame(ctx,
                                      video_decoder_ctx,
                                      frame_to_output,
                                      out_timestamp_ns,
                                      &sws_ctx,
                                      &bgra_buffer);
      }
      if (output) {
        if (pixels_needed) maybe_capture_preview_thumbnail(ctx, frame_to_output, &preview_sws_ctx);
        last_video_out_ns = out_timestamp_ns;
        ++video_frames_output;
        const auto device = (shared || frame_to_output == sw_frame.get()) && video_hw_state
                                ? video_hw_state->hw_device_type : AV_HWDEVICE_TYPE_NONE;
        if (video_frames_output == 1 || device != reported_device) {
          reported_device = device;
          set_slot_status(ctx, live_decode_status(device));
        }
        if (video_frames_output == 1) {
          queue_clock_sync(ctx, true);
        } else if (video_frames_output % 300 == 0) {
          queue_clock_sync(ctx, false);
        }
      }
      av_frame_unref(frame.get());
    }
    return AVERROR_EXIT;
  };

  const auto drain_audio = [&]() -> int {
    if (!audio_decoder_ctx) return 0;
    while (!ctx->stop_requested.load() && !ctx->renegotiate_requested.load()) {
      const int result = avcodec_receive_frame(audio_decoder_ctx, audio_frame.get());
      if (result == AVERROR(EAGAIN) || result == AVERROR_EOF) {
        return 0;
      }
      if (result < 0) {
        return result;
      }

      const AVSampleFormat sample_format =
          static_cast<AVSampleFormat>(audio_frame->format);
      const audio_format obs_format = obs_audio_format_for_sample_format(sample_format);
      const int sample_rate =
          audio_frame->sample_rate > 0 ? audio_frame->sample_rate : audio_decoder_ctx->sample_rate;
      const int channels =
          audio_frame->ch_layout.nb_channels > 0
              ? audio_frame->ch_layout.nb_channels
              : audio_decoder_ctx->ch_layout.nb_channels;
      const speaker_layout speakers = obs_speaker_layout_for_channels(channels);
      if (obs_format == AUDIO_FORMAT_UNKNOWN || speakers == SPEAKERS_UNKNOWN ||
          sample_rate <= 0 || audio_frame->nb_samples <= 0) {
        av_frame_unref(audio_frame.get());
        return AVERROR(EINVAL);
      }

      // Missing AAC timestamps continue from the preceding sample boundary,
      // snapped forward after stalls and capped so draining a backlog never
      // runs untimed audio far ahead of real time.
      const uint64_t now_ns = os_gettime_ns();
      const uint64_t frame_duration_ns =
          static_cast<uint64_t>(audio_frame->nb_samples) * 1'000'000'000ULL /
          static_cast<uint64_t>(sample_rate);
      const auto fallback_ns = MediaClock::next_untimed_audio_ns(
          audio_clock_ns, now_ns + cushion_ns, arrival_ns + delay_ns + cushion_ns);
      const auto timestamp = presentation(audio_frame.get(), audio_time_base,
                                          MediaClock::Stream::Audio, fallback_ns);
      if (!timestamp) {
        av_frame_unref(audio_frame.get());
        continue;
      }
      const uint64_t out_audio_ns = *timestamp;
      if ((last_audio_out_ns != 0 && out_audio_ns <= last_audio_out_ns) || out_audio_ns < audio_resume_ns) {
        av_frame_unref(audio_frame.get());
        continue;
      }
      last_audio_out_ns = out_audio_ns;

      struct obs_source_audio obs_audio = {};
      obs_audio.samples_per_sec = sample_rate;
      obs_audio.frames = static_cast<uint32_t>(audio_frame->nb_samples);
      obs_audio.timestamp = out_audio_ns;
      audio_clock_ns = out_audio_ns + frame_duration_ns;
      obs_audio.format = obs_format;
      obs_audio.speakers = speakers;
      for (int i = 0; i < MAX_AV_PLANES && audio_frame->data[i]; i++) {
        obs_audio.data[i] = audio_frame->data[i];
      }

      obs_source_output_audio(ctx->source, &obs_audio);
      ++audio_frames_output;
      if (audio_frames_output == 1) {
        ctx->iso_recorder.on_audio_format(sample_rate, channels);
      }
      if (!video_decoder_ctx && audio_frames_output == 1) {
        set_slot_status(ctx, "Live (Audio Only)");
      }
      if (audio_frames_output == 1 || audio_frames_output % 1000 == 0) {
        blog(LOG_INFO,
             "[OpenStream] Output %" PRIu64 " decoded audio frame(s) (%d Hz, %d ch)",
             audio_frames_output,
             sample_rate,
             channels);
      }
      av_frame_unref(audio_frame.get());
    }
    return AVERROR_EXIT;
  };

  const auto wants_cushion = [&] {
    return can_share && ctx->picture.available() && video_hw_state && video_hw_state->hw_active &&
           video_hw_state->hw_device_type == AV_HWDEVICE_TYPE_VAAPI;
  };
  const auto stopped = [&] {
    return ctx->stop_requested.load() || ctx->renegotiate_requested.load();
  };
  openstream::PlaybackQueue<PacketPtr> pending;
  struct ActivePlayback {
    OpenStreamSource *source;
    ~ActivePlayback() {
      std::lock_guard<std::mutex> lock(source->playback_mutex);
      source->active_playback = nullptr;
    }
  } active_playback{ctx};
  {
    std::lock_guard<std::mutex> lock(ctx->playback_mutex);
    ctx->active_playback = &pending;
    if (stopped()) pending.cancel();
  }
  // Only ingress may block in FFmpeg. Keep ISO and capture measurements at
  // arrival while the decoder independently waits for the next A/V deadline.
  std::promise<std::optional<openstream::LiveLatency>> startup_result;
  auto startup_ready = startup_result.get_future();
  const bool measure_startup = wants_cushion();
  std::thread ingress([&, packet = std::move(packet)]() mutable {
    std::optional<KeyframeMarker> keyframes;
    if (video_params && (format_ctx->flags & AVFMT_FLAG_NOPARSE)) keyframes.emplace(video_params.get());
    openstream::LiveLatency startup;
    bool startup_done = !measure_startup;
    uint64_t last_measurement_ns = 0;
    double measured_ms = 0;
    while (!stopped()) {
      const int read_result = av_read_frame(format_ctx, packet.get());
      if (read_result == AVERROR(EAGAIN)) {
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
        continue;
      }
      if (read_result < 0) {
        if (read_result != AVERROR_EXIT)
          blog(LOG_INFO, "[OpenStream] SRT input ended or disconnected: %s", av_error(read_result).c_str());
        break;
      }
      const uint64_t received_ns = os_gettime_ns();
      const bool video = packet->stream_index == video_stream_index;
      if (!video && packet->stream_index != audio_stream_index) {
        av_packet_unref(packet.get());
        continue;
      }
      if (video && keyframes) keyframes->mark(packet.get());
      if (!startup_done && packet->pts != AV_NOPTS_VALUE) {
        const int64_t pts_ns = av_rescale_q(packet->pts, video ? video_time_base : audio_time_base,
                                            AVRational{1, 1'000'000'000});
        startup_done = startup.add(video, static_cast<int64_t>(received_ns) - pts_ns);
        if (startup_done) startup_result.set_value(std::move(startup));
      }
      if (video) ctx->iso_recorder.push_packet(packet.get(), true);
      else ctx->iso_recorder.push_packet(packet.get(), false);
      if ((packet->flags & AV_PKT_FLAG_CORRUPT) == 0) {
        if (video && ctx->clock_synced.load()) {
          const auto sei = parse_openstream_capture_sei(packet->data, static_cast<size_t>(packet->size));
          if (sei && sei->capture_time_us > 0 && sei->capture_time_us <= INT64_MAX / 1000) {
            const auto latency = double(received_ns) + double(ctx->clock_offset_ns.load()) -
                                 double(sei->capture_time_us) * 1000;
            if (latency >= 10'000'000 && latency <= 2'000'000'000) {
              measured_ms = latency / 1'000'000;
              last_measurement_ns = received_ns;
            }
          }
        }
      }
      const bool measured = last_measurement_ns && received_ns - last_measurement_ns < 1'500'000'000;
      const double cushion_ms = double(reported_cushion_ns.load()) / 1'000'000;
      const double transport = ctx->srt_transport_ms.load();
      const double estimate = buffer_ms + (transport > 0 ? transport : ctx->clock_rtt_ms.load() / 2);
      const auto timing = camera_sync.update(ctx, received_ns, (measured ? measured_ms : estimate) + cushion_ms,
                                             measured, ctx->auto_sync.load(), ctx->manual_sync_ms.load());
      ctx->measured_video_latency_ns = measured ? int64_t(timing.latency_ms * 1'000'000) : 0;
      const auto bytes = static_cast<size_t>(packet->size);
      if (!pending.push({std::move(packet), received_ns, timing.delay_ns, bytes})) break;
      packet.reset(av_packet_alloc());
      if (!packet) {
        blog(LOG_ERROR, "[OpenStream] Cannot allocate sync packet");
        break;
      }
    }
    if (!startup_done) startup_result.set_value(std::nullopt);
    pending.close();
  });
  if (measure_startup) {
    if (startup_ready.wait_for(std::chrono::milliseconds(1500)) == std::future_status::ready)
      live_latency = startup_ready.get();
    opening = true;
  }
  const uint64_t opening_until_ns = os_gettime_ns() + 2'000'000'000ULL;

  while (auto ready = pending.take(os_gettime_ns)) {
    packet = std::move(ready->packet);
    arrival_ns = ready->arrival_ns;
    delay_ns = ready->delay_ns;
    deadline_ns = arrival_ns + delay_ns;
    if (opening) {
      const uint64_t now_ns = os_gettime_ns();
      opening = now_ns > deadline_ns + 30'000'000ULL && now_ns < opening_until_ns;
      // That does not mean that this computer is too slow.
      if (opening) deadline_ns = now_ns;
    }
    ctx->applied_delay_ns = delay_ns;
    if (wants_cushion() != (cushion_ns != 0)) set_cushion(cushion_ns ? 0 : kCushionNs);
    if (video_decoder_ctx && packet->stream_index == video_stream_index) {
      const bool preview_wanted =
          os_gettime_ns() <=
          ctx->preview_requested_until_ns.load(std::memory_order_relaxed);
      const bool skip_hidden_decode =
          ctx->source && ctx->iso_recorder.should_skip_hidden_decode() &&
          !obs_source_showing(ctx->source) && !preview_wanted;
      if (skip_hidden_decode) {
        skipped_hidden_video_decode = true;
        av_packet_unref(packet.get());
        continue;
      }
      const uint64_t lag_ns = playback_lag_ns();
      if (video_load.drop_packet(lag_ns)) {
        if (!awaiting_clean_keyframe || keyframe_candidate_pending) {
          blog(LOG_WARNING,
               "[OpenStream] Video is %" PRIu64 " ms behind; skipping to a new keyframe",
               static_cast<uint64_t>(lag_ns / 1'000'000));
          invalidate_video_chain("video fell behind");
        }
        av_packet_unref(packet.get());
        continue;
      }
      if (skipped_hidden_video_decode) {
        skipped_hidden_video_decode = false;
        invalidate_video_chain("source became visible", true);
      }
      if ((packet->flags & AV_PKT_FLAG_CORRUPT) != 0) {
        quarantine_next_video_packet = true;
        invalidate_video_chain("corrupt video packet");
        av_packet_unref(packet.get());
        continue;
      }
      if (quarantine_next_video_packet) {
        quarantine_next_video_packet = false;
        // Allow a clean recovery IDR arriving right after a corrupt packet to
        // pass immediately instead of waiting for another GOP.
        if ((packet->flags & AV_PKT_FLAG_KEY) == 0) {
          av_packet_unref(packet.get());
          continue;
        }
      }
      if (awaiting_clean_keyframe && !keyframe_candidate_pending) {
        if ((packet->flags & AV_PKT_FLAG_KEY) == 0) {
          maybe_request_keyframe(ctx, "waiting for clean keyframe");
          av_packet_unref(packet.get());
          continue;
        }
        keyframe_candidate_pending = true;
        keyframe_candidate_pts = packet->pts;
      }
      const auto pkt_scan = packet_video_params.ingest_packet(
          packet->data, packet->size > 0 ? static_cast<size_t>(packet->size) : 0);
      const bool resolution_boundary = pkt_scan.dimensions_changed && ctx->last_decoded_width > 0 &&
                                       ctx->last_decoded_height > 0;
      if (resolution_boundary) {
        // Drain any old-resolution frames and flush DPB/hwaccel caches before
        // decoding the new-resolution SPS+IDR (e.g. 1920x1080 <-> 1080x1920).
        drain_video();
        avcodec_flush_buffers(video_decoder_ctx);
        cached_hw_frames_ctx.reset();
        cached_formats.reset();
        transfer_width = 0;
        transfer_height = 0;
        ++decoder_epoch;
        if (pkt_scan.is_idr || (packet->flags & AV_PKT_FLAG_KEY) != 0) {
          keyframe_candidate_pending = true;
          keyframe_candidate_pts = packet->pts;
        }
      }
      const uint64_t epoch_before = decoder_epoch;
      int result = avcodec_send_packet(video_decoder_ctx, packet.get());
      if (result == AVERROR(EAGAIN)) {
        const int drain_result = drain_video();
        if (decoder_epoch != epoch_before) {
          // Decoder flushed or fell back during drain: re-evaluate clean-keyframe gate.
          if ((packet->flags & AV_PKT_FLAG_KEY) != 0) {
            keyframe_candidate_pending = true;
            result = avcodec_send_packet(video_decoder_ctx, packet.get());
          } else {
            av_packet_unref(packet.get());
            continue;
          }
        } else if (drain_result >= 0) {
          result = avcodec_send_packet(video_decoder_ctx, packet.get());
        } else {
          result = drain_result;
        }
      }
      if (result < 0 && fallback_to_sw_decoder("send_packet error", resolution_boundary)) {
        if ((packet->flags & AV_PKT_FLAG_KEY) != 0) {
          keyframe_candidate_pending = true;
          result = avcodec_send_packet(video_decoder_ctx, packet.get());
        } else {
          result = 0;
        }
      }
      av_packet_unref(packet.get());
      if (result < 0) {
        blog(LOG_WARNING,
             "[OpenStream] Could not send packet to decoder: %s",
             av_error(result).c_str());
        invalidate_video_chain("send_packet error");
        continue;
      }
      drain_video();
      const uint64_t now_ns = os_gettime_ns();
      if (now_ns - last_load_report_ns >= kLoadReportIntervalNs) {
        last_load_report_ns = now_ns;
        if (const uint64_t late = video_load.take_late_frames()) {
          blog(LOG_INFO,
               "[OpenStream] This computer was too busy to show %" PRIu64
               " phone frame(s); kept the video live instead",
               late);
        }
      }
    } else if (audio_stream_index >= 0 && packet->stream_index == audio_stream_index) {
      if (!audio_decoder_ctx && audio_decoder_ctx_ptr && audio_params) {
        int open_err = 0;
        CodecContextPtr opened(openstream::open_audio_decoder_from_params(
            audio_params.get(), packet.get(), &open_err));
        if (opened) {
          blog(LOG_INFO,
               "[OpenStream] Opened deferred audio decoder: %s, %d Hz, %d channels",
               avcodec_get_name(opened->codec_id),
               opened->sample_rate,
               opened->ch_layout.nb_channels);
          *audio_decoder_ctx_ptr = std::move(opened);
          audio_decoder_ctx = audio_decoder_ctx_ptr->get();
        }
      }
      if (!audio_decoder_ctx) {
        av_packet_unref(packet.get());
        continue;
      }
      int result = avcodec_send_packet(audio_decoder_ctx, packet.get());
      if (result == AVERROR(EAGAIN)) {
        const int drain_result = drain_audio();
        if (drain_result >= 0) {
          result = avcodec_send_packet(audio_decoder_ctx, packet.get());
        } else {
          result = drain_result;
        }
      }
      av_packet_unref(packet.get());
      if (result < 0) {
        continue;
      }
      drain_audio();
    } else {
      av_packet_unref(packet.get());
    }
  }
  ingress.join();
  if (audio_frames_out != nullptr) {
    *audio_frames_out = audio_frames_output;
  }
  return video_frames_output;
}

