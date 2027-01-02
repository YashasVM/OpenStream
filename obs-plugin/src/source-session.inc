// Part of openstream-source.cpp, included inside its unnamed namespace.
// The camera source state, its reservation and the phone it controls.
struct OpenStreamSource {
  std::atomic<bool> auto_sync{true};
  std::atomic<int> manual_sync_ms{0};
  std::atomic<double> srt_transport_ms{0};
  std::atomic<uint64_t> applied_delay_ns{0};
  obs_source_t *source = nullptr;
  openstream::CameraPicture picture;
  std::string srt_url;
  std::string device_name;
  std::string phone_target_hint;
  std::string pairing_hint;
  std::string instance_id;
  std::string slot_id;
  std::string slot_label = "Phone Camera";
  std::string slot_status = "Waiting for phone";
  std::string selected_phone_id = PhoneDiscoveryReceiver::kAutoPhoneId;
  std::string connection_transport = kTransportAuto;
  std::string adb_path;
  std::string adb_serial;
  bool adb_discovery_acquired = false;
  int listener_port = 0;
  bool hardware_decode = true;
  int latency_ms = 120;
  int bitrate_mbps = kDefaultBitrateMbps;
  bool audio_only = false;
  bool listener_enabled = true;
  bool enabled = false;
  std::atomic<bool> listener_running = false;
  std::atomic<bool> phone_connected = false;
  std::mutex tally_mutex;
  Tally desired_tally = Tally::Off;
  std::shared_ptr<TallyState> tally;
  std::optional<PhoneDevice> tally_phone;
  std::atomic<bool> slot_busy = false;
  std::atomic<bool> stop_requested = false;
  std::atomic<bool> renegotiate_requested = false;
  std::mutex playback_mutex;
  openstream::PlaybackQueue<PacketPtr> *active_playback = nullptr;

  void cancel_playback() {
    std::lock_guard<std::mutex> lock(playback_mutex);
    if (active_playback) active_playback->cancel();
  }

  void request_renegotiation() {
    std::lock_guard<std::mutex> lock(playback_mutex);
    // Queue replacement uses the same lock. An old request cannot cancel the
    // replacement queue after the worker clears the flag and reconnects.
    renegotiate_requested = true;
    if (active_playback) active_playback->cancel();
  }

  DiscoveryAdvertiser discovery;
  PhoneDiscoveryReceiver phone_discovery;
  std::thread worker;
  std::mutex settings_mutex;
  // Serializes openstream_start_worker/stop_worker (worker assign/join and
  // active_* snapshot). Recursive so start() can call stop() for restarts
  // without deadlocking. The lifecycle worker is the sole asynchronous caller;
  // this mutex also protects teardown against an in-flight lifecycle request.
  std::recursive_mutex start_stop_mutex;
  // Lifecycle requests use a single coalescing slot (capacity 1,
  // overwrite-oldest). This keeps OBS callbacks non-blocking without creating
  // unbounded detached threads.
  std::mutex lifecycle_mutex;
  std::condition_variable lifecycle_wake;
  std::optional<bool> lifecycle_request;
  bool lifecycle_shutdown = false;
  std::thread lifecycle_worker;
  std::atomic<bool> destroying = false;
  std::string active_srt_url;
  int active_listener_port = 0;
  bool active_hardware_decode = true;
  int active_latency_ms = 0;
  int active_bitrate_mbps = 0;
  std::string active_device_name;
  std::string active_slot_id;
  std::string active_slot_label;
  std::string active_selected_phone_id = PhoneDiscoveryReceiver::kAutoPhoneId;
  std::string active_connection_transport = kTransportAuto;
  std::string active_adb_path;
  std::string active_adb_serial;
  std::optional<PhoneDevice> active_phone;
  std::vector<std::string> available_camera_lenses;
  std::string current_camera_lens;
  double camera_zoom = 1.0;
  double camera_zoom_min = 1.0;
  double camera_zoom_max = 10.0;
  CameraSafety camera_safety;
  LinkMeter link_meter;
  std::atomic<int> bitrate_limit_kbps = 0;
  QJsonObject camera_pro_state;
  bool camera_torch_available = false;
  bool camera_torch_enabled = false;
  bool camera_status_fetch_pending = false;
  std::string reservation_token;
  std::string reservation_token_phone_id;
  std::string reservation_token_host;
  bool reservation_rebind_pending = false;
  std::chrono::steady_clock::time_point reservation_token_expires_at{};
  uint64_t frames_output = 0;
  uint64_t stale_video_frames = 0;
  uint64_t stale_audio_frames = 0;
  double last_cam_zoom = 1.0;
  std::chrono::steady_clock::time_point last_keyframe_request_at{};
  // Feature #5: NTP control clock sync + per-frame capture-timestamp SEI state.
  std::atomic<uint64_t> clock_sync_generation = 0;
  std::atomic<bool> clock_synced = false;
  std::atomic<int64_t> clock_offset_ns = 0;  // phone_boottime_ns - obs_monotonic_ns
  std::atomic<double> clock_rtt_ms = 0.0;
  std::atomic<int64_t> measured_video_latency_ns = 0;
  std::chrono::steady_clock::time_point last_clock_sync_at{};
  // Feature #1: 1-Click Optical-Acoustic External Mic Auto-Sync state.
  std::atomic<bool> mic_sync_active = false;
  std::atomic<uint64_t> mic_sync_pulse_time_us = 0;
  std::atomic<uint64_t> mic_sync_video_ns = 0;
  std::atomic<uint64_t> mic_sync_audio_ns = 0;
  std::atomic<double> mic_sync_luma_baseline = -1.0;
  std::atomic<float> mic_sync_audio_baseline = 0.0f;
  std::atomic<uint32_t> mic_sync_sample_rate = 48000;
  std::atomic<bool> mic_sync_armed = false;
  std::string mic_sync_audio_source;
  std::string mic_sync_status_msg = "Idle";
  double mic_sync_applied_offset_ms = 0.0;
  // Feature #3: Track active decoded resolution for seamless mid-stream scaling logs.
  int last_decoded_width = 0;
  int last_decoded_height = 0;
  // Dedicated control worker for camera actions & urgent IDR PLI recovery.
  std::shared_ptr<AsyncControlClient> camera_controls =
      std::make_shared<AsyncControlClient>();
  // Separate worker for multi-RTT NTP clock sync & 1.65 s mic calibration so
  // they NEVER starve /keyframe (PLI) or live camera controls.
  std::shared_ptr<AsyncControlClient> sync_controls =
      std::make_shared<AsyncControlClient>();
  // Zero-CPU stream-copy ISO recorder (captures compressed SRT packets directly).
  openstream::iso::IsoRecorder iso_recorder;
  // On-demand low-FPS thumbnail preview for the dock's Recording tab.
  std::atomic<uint64_t> preview_requested_until_ns = 0;
  std::mutex preview_mutex;
  std::vector<uint8_t> preview_rgba;
  int preview_width = 0;
  int preview_height = 0;
  uint64_t preview_generation = 0;
  uint64_t last_preview_capture_ns = 0;
};

void clear_picture(OpenStreamSource *ctx) {
  obs_source_output_video(ctx->source, nullptr);
  ctx->picture.clear();
}

// Context registry with UAF mitigation (see comment at forward declaration).
// The map holds shared ownership so a lookup can keep the source alive across
// the lock boundary.
std::map<obs_source_t *, std::shared_ptr<OpenStreamSource>> g_source_contexts;

// Locked lookup returning shared ownership. Callers hold the returned
// shared_ptr for the duration of start/stop/post work, then re-validate
// (null-check) before dereferencing. Never store the raw pointer beyond the
// call.
std::shared_ptr<OpenStreamSource> lookup_source_context(obs_source_t *source) {
  if (!source) return nullptr;
  std::lock_guard<std::mutex> lock(g_slot_registry_mutex);
  const auto found = g_source_contexts.find(source);
  if (found == g_source_contexts.end() || !found->second) return nullptr;
  return found->second;
}

// Lookup by private data for properties-button callbacks (which receive void*
// data, not obs_source_t*). Returns shared ownership to keep the source alive
// if the callback offloads work to a background thread.
std::shared_ptr<OpenStreamSource> lookup_source_context_by_raw(OpenStreamSource *raw) {
  if (!raw) return nullptr;
  std::lock_guard<std::mutex> lock(g_slot_registry_mutex);
  for (const auto &entry : g_source_contexts) {
    if (entry.second.get() == raw) return entry.second;
  }
  return nullptr;
}

bool queue_lifecycle_request(const std::shared_ptr<OpenStreamSource> &ctx,
                             bool should_start) {
  if (!ctx || ctx->destroying.load()) return false;
  {
    std::lock_guard<std::mutex> lock(ctx->lifecycle_mutex);
    if (ctx->lifecycle_shutdown || ctx->destroying.load()) return false;
    ctx->lifecycle_request = should_start;
  }
  ctx->lifecycle_wake.notify_one();
  return true;
}

void persist_connection_enabled(const std::shared_ptr<OpenStreamSource> &ctx,
                                bool enabled) {
  if (!ctx) return;
  {
    std::lock_guard<std::mutex> lock(ctx->settings_mutex);
    ctx->enabled = enabled;
    ctx->listener_enabled = enabled;
  }
  if (!ctx->source) return;
  obs_data_t *settings = obs_source_get_settings(ctx->source);
  if (!settings) return;
  obs_data_set_bool(settings, "enabled", enabled);
  obs_data_set_bool(settings, "listener_enabled", enabled);
  obs_source_update(ctx->source, settings);
  obs_data_release(settings);
}

void run_lifecycle_worker(OpenStreamSource *ctx) {
  for (;;) {
    std::optional<bool> request;
    {
      std::unique_lock<std::mutex> lock(ctx->lifecycle_mutex);
      ctx->lifecycle_wake.wait(lock, [ctx] {
        return ctx->lifecycle_shutdown || ctx->lifecycle_request.has_value();
      });
      if (ctx->lifecycle_shutdown) return;
      request = ctx->lifecycle_request;
      ctx->lifecycle_request.reset();
    }
    if (ctx->destroying.load()) continue;
    if (*request) {
      openstream_start_worker(ctx);
    } else {
      openstream_stop_worker(ctx);
    }
  }
}

bool send_control_request(const std::string &host, int port,
                          const std::string &method, const std::string &path,
                          const std::string &body,
                          QJsonObject *response_body_out = nullptr,
                          QJsonObject *error_body_out = nullptr,
                          const std::string &auth_token = "");
bool send_control_command(const std::string &host, int port,
                          const std::string &path, const std::string &body,
                          QJsonObject *response_body_out = nullptr,
                          QJsonObject *error_body_out = nullptr,
                          const std::string &auth_token = "");
std::optional<PhoneDevice> control_phone(OpenStreamSource *ctx);

std::string tally_body(Tally state, const std::string &token) {
  return std::string("{\"state\":\"") + tally_name(state) +
         "\",\"reservationToken\":\"" + json_escape(token) + "\"}";
}

bool send_tally(const PhoneDevice &phone, Tally state) {
  const auto &host = phone.host;
  const int port = phone.control_port;
  const auto body = tally_body(state, phone.reservation_token);
  return send_control_command(host, port, "/tally", body);
}

// Caller holds tally_mutex. Never target an unreserved/manual SRT address.
void flush_tally_locked(OpenStreamSource *ctx) {
  if (!ctx->tally_phone) return;
  ctx->tally->desired = ctx->desired_tally;
  ctx->tally->flush([&] {
    // Drop queued updates if the media connection ends before they run.
    std::weak_ptr<TallyState> session = ctx->tally;
    return ctx->camera_controls->post([session, phone = *ctx->tally_phone] {
      if (auto tally = session.lock()) {
        tally->deliver([&](Tally state) { return send_tally(phone, state); });
      }
    });
  });
}

bool queue_control_command(OpenStreamSource *ctx, const std::string &path,
                           const std::string &body) {
  if (!ctx || path.empty() || path.front() != '/' || body.size() > 8192) return false;
  const auto phone = control_phone(ctx);
  if (!phone.has_value()) return false;
  const auto client = ctx->camera_controls;
  const std::string host = phone->host;
  const int port = phone->control_port;
  const std::string token = phone->reservation_token;
  const bool queued = client->post([host, port, path, body, token] {
    if (!send_control_command(host, port, path, body, nullptr, nullptr, token)) {
      blog(LOG_WARNING, "[OpenStream] Camera command %s failed", path.c_str());
    }
  });
  if (!queued) {
    blog(LOG_WARNING,
         "[OpenStream] Camera command %s dropped: control queue is full or stopping",
         path.c_str());
  }
  return queued;
}

void set_slot_status(OpenStreamSource *ctx, std::string status) {
  std::lock_guard<std::mutex> lock(ctx->settings_mutex);
  ctx->slot_status = std::move(status);
}

std::optional<size_t> control_content_length(std::string_view headers) {
  constexpr std::string_view name = "content-length:";
  size_t line_end = headers.find("\r\n");  // Skip the HTTP status line.
  while (line_end != std::string_view::npos) {
    headers.remove_prefix(line_end + 2);
    line_end = headers.find("\r\n");
    const auto line = headers.substr(0, line_end);
    if (line.size() < name.size() ||
        !std::equal(name.begin(), name.end(), line.begin(), [](char expected, unsigned char actual) {
          return expected == std::tolower(actual);
        })) {
      continue;
    }
    const auto value = line.substr(name.size());
    const auto first = value.find_first_not_of(" \t");
    if (first == std::string_view::npos) return std::nullopt;
    const char *end = value.data() + value.find_last_not_of(" \t") + 1;
    size_t length = 0;
    const auto parsed = std::from_chars(value.data() + first, end, length);
    if (parsed.ec == std::errc{} && parsed.ptr == end) return length;
    return std::nullopt;
  }
  return std::nullopt;
}

bool send_control_request(const std::string &host, int port,
                          const std::string &method, const std::string &path,
                          const std::string &body,
                          QJsonObject *response_body_out,
                          QJsonObject *error_body_out,
                          const std::string &auth_token) {
  if (port < 1 || port > 65535 || body.size() > 8192 || path.empty() || path.front() != '/') {
    return false;
  }
  SocketHandle sock = ::socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
  if (sock == kInvalidSocket) return false;

  int nodelay = 1;
  setsockopt(sock,
             IPPROTO_TCP,
             TCP_NODELAY,
             reinterpret_cast<const char *>(&nodelay),
             sizeof(nodelay));

  const int recv_timeout_ms = (path == "/mic-only") ? 3500 : 1000;
#ifdef _WIN32
  DWORD send_timeout = 1000;
  DWORD recv_timeout = static_cast<DWORD>(recv_timeout_ms);
  setsockopt(sock, SOL_SOCKET, SO_RCVTIMEO, reinterpret_cast<const char *>(&recv_timeout), sizeof(recv_timeout));
  setsockopt(sock, SOL_SOCKET, SO_SNDTIMEO, reinterpret_cast<const char *>(&send_timeout), sizeof(send_timeout));
#else
  timeval send_timeout = {};
  send_timeout.tv_sec = 1;
  timeval recv_timeout = {};
  recv_timeout.tv_sec = recv_timeout_ms / 1000;
  recv_timeout.tv_usec = (recv_timeout_ms % 1000) * 1000;
  setsockopt(sock, SOL_SOCKET, SO_RCVTIMEO, &recv_timeout, sizeof(recv_timeout));
  setsockopt(sock, SOL_SOCKET, SO_SNDTIMEO, &send_timeout, sizeof(send_timeout));
#endif

  sockaddr_in addr = {};
  addr.sin_family = AF_INET;
  addr.sin_port = htons(static_cast<uint16_t>(port));
  if (inet_pton(AF_INET, host.c_str(), &addr.sin_addr) != 1) {
    close_socket(sock);
    return false;
  }

  if (!connect_socket_with_timeout(sock,
                                   reinterpret_cast<sockaddr *>(&addr),
                                   static_cast<int>(sizeof(addr)),
                                   kControlConnectTimeout)) {
    close_socket(sock);
    return false;
  }

  std::ostringstream request;
  request << method << " " << path << " HTTP/1.1\r\n"
          << "Host: " << host << ":" << port << "\r\n";
  if (!auth_token.empty()) {
    request << "X-OpenStream-Token: " << auth_token << "\r\n";
  }
  if (!body.empty() || method != "GET") {
    request << "Content-Type: application/json\r\n"
            << "Content-Length: " << body.size() << "\r\n";
  }
  request << "Connection: close\r\n"
          << "\r\n"
          << body;
  const std::string req = request.str();
  // SIGPIPE hardening (AGENTS.md rule 8): a disconnected phone must fail this
  // command with EPIPE, never terminate OBS. MSG_NOSIGNAL suppresses SIGPIPE
  // per send() on Linux; SO_NOSIGPIPE covers platforms without it.
  openstream_suppress_send_sigpipe(sock);
  const int send_flags = openstream_socket_send_flags();
  size_t sent_total = 0;
  while (sent_total < req.size()) {
    const int sent = send(sock,
                          req.data() + sent_total,
                          static_cast<int>(req.size() - sent_total),
                          send_flags);
    if (sent <= 0) {
      close_socket(sock);
      return false;
    }
    sent_total += static_cast<size_t>(sent);
  }

  constexpr size_t kMaxResponseBytes = 8192;
  std::string response;
  response.reserve(1024);
  char response_chunk[512];
  size_t body_start = 0;
  size_t content_length = 0;
  bool complete = false;
  const auto response_deadline = std::chrono::steady_clock::now() + std::chrono::seconds(4);
  while (response.size() < kMaxResponseBytes) {
    if (std::chrono::steady_clock::now() >= response_deadline) break;
    const size_t remaining_capacity = kMaxResponseBytes - response.size();
    const size_t receive_capacity =
        remaining_capacity < sizeof(response_chunk) ? remaining_capacity : sizeof(response_chunk);
    const int received = recv(sock,
                              response_chunk,
                              static_cast<int>(receive_capacity),
                              0);
    if (received <= 0) {
      break;
    }
    response.append(response_chunk, static_cast<size_t>(received));
    if (body_start == 0) {
      const size_t header_end = response.find("\r\n\r\n");
      if (header_end == std::string::npos) continue;
      body_start = header_end + 4;
      const auto length = control_content_length(std::string_view(response).substr(0, header_end + 2));
      if (!length || *length > kMaxResponseBytes - body_start) break;
      content_length = *length;
    }
    // Content-Length frames the reply even when the peer delays TCP close.
    if (response.size() - body_start >= content_length) {
      complete = true;
      break;
    }
  }
  close_socket(sock);

  if (!complete) return false;
  const bool status_ok =
      response.rfind("HTTP/1.1 200 ", 0) == 0 || response.rfind("HTTP/1.0 200 ", 0) == 0;
  if (!status_ok && !error_body_out) return false;
  auto response_body = parse_control_json(std::string_view(response).substr(body_start, content_length));
  if (!status_ok || (method != "GET" && !json_bool_value(response_body, "ok").value_or(false))) {
    if (error_body_out != nullptr) {
      *error_body_out = std::move(response_body);
    }
    return false;
  }
  if (response_body_out != nullptr) {
    *response_body_out = std::move(response_body);
  }
  return true;
}

bool send_control_command(const std::string &host, int port,
                          const std::string &path, const std::string &body,
                          QJsonObject *response_body_out,
                          QJsonObject *error_body_out,
                          const std::string &auth_token) {
  return send_control_request(host, port, "POST", path, body, response_body_out, error_body_out,
                              auth_token);
}

bool apply_mic_only_profile(OpenStreamSource *ctx, const std::string &host, int port,
                            bool audio_only, bool trigger_renegotiate,
                            const std::string &auth_token = "") {
  const std::string body = audio_only ? "{\"enabled\":true}" : "{\"enabled\":false}";
  QJsonObject response_body;
  QJsonObject error_body;
  const bool ok = send_control_command(host, port, "/mic-only", body, &response_body, &error_body,
                                       auth_token);
  const bool applied =
      ok &&
      json_bool_value(response_body, "applied").value_or(true) &&
      json_bool_value(response_body, "micOnly").value_or(audio_only) == audio_only;
  if (applied) {
    if (audio_only && ctx && ctx->source) {
      clear_picture(ctx);
    }
    if (trigger_renegotiate && ctx) {
      ctx->request_renegotiation();
    }
    blog(LOG_INFO, "[OpenStream] Phone confirmed stream profile: %s",
         audio_only ? "Audio Only" : "Camera + Audio");
    return true;
  }
  const auto &diag_body = ok ? response_body : error_body;
  const std::string phone_error = json_string_value(diag_body, "error").value_or("");
  // Older OpenStream Android builds (v1.4.0 and earlier) do not implement /mic-only
  // and always stream Camera + Audio. Accept "not found" when video mode is requested
  // so older phones stay compatible, while failing explicitly for Audio Only.
  if (!audio_only && phone_error == "not found") {
    blog(LOG_INFO, "[OpenStream] Phone does not expose /mic-only; assuming Camera + Audio");
    return true;
  }
  const bool requires_foreground =
      json_bool_value(diag_body, "requiresForeground").value_or(false);
  std::string status_message;
  if (audio_only && phone_error == "not found") {
    status_message = "Update OpenStream on phone to use Audio Only";
  } else if (requires_foreground) {
    status_message = !phone_error.empty()
                         ? phone_error
                         : "Reopen OpenStream on phone to restore camera";
  } else if (!phone_error.empty()) {
    status_message = "Profile switch rejected: " + phone_error;
  } else {
    status_message = audio_only
                         ? "Phone did not switch to Audio Only"
                         : "Phone did not restore Camera + Audio";
  }
  blog(LOG_WARNING, "[OpenStream] %s", status_message.c_str());
  if (ctx) {
    set_slot_status(ctx, status_message);
  }
  return false;
}

void set_active_phone(OpenStreamSource *ctx, std::optional<PhoneDevice> phone) {
  std::lock_guard<std::mutex> lock(ctx->settings_mutex);
  const bool changed = ctx->active_phone.has_value() != phone.has_value() ||
                       (ctx->active_phone.has_value() && phone.has_value() &&
                        (ctx->active_phone->host != phone->host ||
                         ctx->active_phone->control_port != phone->control_port));
  if (changed) {
    ctx->available_camera_lenses.clear();
    ctx->current_camera_lens.clear();
    ctx->camera_pro_state = {};
    ctx->camera_safety = {};
    ctx->link_meter = {};
    ctx->camera_torch_available = false;
    ctx->camera_torch_enabled = false;
    ctx->clock_sync_generation.fetch_add(1, std::memory_order_acq_rel);
    ctx->clock_synced.store(false, std::memory_order_release);
    ctx->clock_offset_ns.store(0, std::memory_order_release);
    ctx->clock_rtt_ms.store(0.0, std::memory_order_release);
    ctx->measured_video_latency_ns.store(0, std::memory_order_release);
    ctx->last_clock_sync_at = std::chrono::steady_clock::time_point{};
    ctx->mic_sync_status_msg = "Idle";
    ctx->last_decoded_width = 0;
    ctx->last_decoded_height = 0;
  }
  ctx->slot_busy = phone.has_value();
  ctx->active_phone = std::move(phone);
}

std::optional<PhoneDevice> control_phone(OpenStreamSource *ctx) {
  {
    std::lock_guard<std::mutex> lock(ctx->settings_mutex);
    if (ctx->active_phone.has_value()) {
      return ctx->active_phone;
    }
    if (!ctx->selected_phone_id.empty() &&
        ctx->selected_phone_id != PhoneDiscoveryReceiver::kAutoPhoneId &&
        ctx->srt_url == "shin:auto") {
      return ctx->phone_discovery.select(ctx->selected_phone_id, ctx->instance_id,
                                         ctx->connection_transport);
    }
  }
  return std::nullopt;
}

bool queue_camera_status_request(const std::shared_ptr<OpenStreamSource> &ctx) {
  if (!ctx) return false;
  std::optional<PhoneDevice> phone;
  {
    std::lock_guard<std::mutex> lock(ctx->settings_mutex);
    phone = ctx->active_phone;
  }
  if (!phone.has_value()) {
    std::lock_guard<std::mutex> lock(ctx->settings_mutex);
    ctx->available_camera_lenses.clear();
    ctx->current_camera_lens.clear();
    ctx->camera_pro_state = {};
    ctx->camera_safety = {};
    ctx->link_meter = {};
    ctx->camera_torch_available = false;
    ctx->camera_torch_enabled = false;
    return false;
  }
  const auto client = ctx->camera_controls;
  const std::string host = phone->host;
  const int port = phone->control_port;
  const std::string token = phone->reservation_token;
  {
    std::lock_guard<std::mutex> lock(ctx->settings_mutex);
    if (ctx->camera_status_fetch_pending) return true;
    ctx->camera_status_fetch_pending = true;
  }
  const bool queued = client->post([ctx, host, port, token] {
    QJsonObject response;
    const bool received =
        send_control_request(host, port, "GET", "/status", "", &response, nullptr, token);
    const QJsonValue lenses_value = response.value("availableLenses");
    std::vector<std::string> labels;
    if (lenses_value.isArray()) {
      const QJsonArray lenses = lenses_value.toArray();
      labels.reserve(std::min(static_cast<size_t>(lenses.size()), size_t{16}));
      for (const QJsonValue &lens : lenses) {
        if (!lens.isString()) continue;
        const std::string label = lens.toString().toUtf8().toStdString();
        if (!label.empty() && label.size() <= 64 &&
            std::find(labels.begin(), labels.end(), label) == labels.end()) {
          labels.push_back(label);
          if (labels.size() == 16) break;
        }
      }
    }
    const std::string current = json_string_value(response, "currentLens").value_or("");
    const auto zoom_value = response.value("zoom");
    const auto zoom_min_value = response.value("zoomMin");
    const auto zoom_max_value = response.value("zoomMax");
    const double zoom = zoom_value.isDouble() ? zoom_value.toDouble() : 1.0;
    const double zoom_min = zoom_min_value.isDouble() ? zoom_min_value.toDouble() : 1.0;
    const double zoom_max = zoom_max_value.isDouble() ? zoom_max_value.toDouble() : 10.0;
    const auto torch_available_value = response.value("torchAvailable");
    const auto torch_enabled_value = response.value("torchEnabled");
    {
      std::lock_guard<std::mutex> lock(ctx->settings_mutex);
      ctx->camera_status_fetch_pending = false;
      // Discard a late response if the selected reservation changed while the
      // HTTP request was in flight; status is scoped to the active phone.
      if (!ctx->active_phone.has_value() || ctx->active_phone->host != host ||
          ctx->active_phone->control_port != port) return;
      ctx->available_camera_lenses = received ? std::move(labels) : std::vector<std::string>{};
      ctx->current_camera_lens = received ? current : std::string{};
      ctx->camera_pro_state = response.value("cameraControls").toObject();
      ctx->camera_safety = received ? parse_camera_safety(response) : CameraSafety{};
      ctx->link_meter.add(received ? parse_link_sample(response) : std::nullopt);
      if (received && torch_available_value.isBool()) {
        ctx->camera_torch_available = torch_available_value.toBool();
      } else if (!received) {
        ctx->camera_torch_available = false;
        ctx->camera_torch_enabled = false;
      }
      if (received && torch_enabled_value.isBool()) {
        ctx->camera_torch_enabled = torch_enabled_value.toBool();
      }
      if (received && std::isfinite(zoom) && std::isfinite(zoom_min) &&
          std::isfinite(zoom_max) && zoom_min > 0.0 && zoom_max >= zoom_min &&
          zoom_max <= 100.0) {
        ctx->camera_zoom_min = zoom_min;
        ctx->camera_zoom_max = zoom_max;
        ctx->camera_zoom = std::clamp(zoom, zoom_min, zoom_max);
      }
    }
    if (!received) {
      blog(LOG_WARNING, "[OpenStream] Could not fetch camera lens status from active phone");
    }
    // The phone reports the limit it holds, so a reconnect or a lost request
    // corrects itself. Older apps do not report one and are left alone.
    const int limit = ctx->bitrate_limit_kbps.load();
    if (const auto held = json_int_value(response, "bitrateLimitKbps"); held && *held != limit)
      send_control_command(host, port, "/bitrate-limit", "{\"limitKbps\":" + std::to_string(limit) + "}",
                           nullptr, nullptr, token);
  });
  if (!queued) {
    std::lock_guard<std::mutex> lock(ctx->settings_mutex);
    ctx->camera_status_fetch_pending = false;
  }
  return queued;
}

std::string phone_label(const PhoneDevice &phone) {
  std::ostringstream label;
  label << phone.name;
  if (is_usb_adb_phone(phone)) {
    label << " [USB ADB]";
  } else if (is_usb_phone(phone)) {
    label << " [USB]";
  }
  label << "  "
        << phone.width << "x" << phone.height << "@" << phone.fps;
  if (phone.busy) {
    label << "  Busy";
  } else {
    label << "  Available";
  }
  return label.str();
}

std::string generate_reservation_token() {
  static constexpr char kHex[] = "0123456789abcdef";
  std::random_device rd;
  std::string token;
  token.reserve(32);
  for (int i = 0; i < 4; ++i) {
    const uint32_t value = rd();
    for (int shift = 28; shift >= 0; shift -= 4) {
      token.push_back(kHex[(value >> shift) & 0x0fu]);
    }
  }
  return token;
}

std::string ensure_reservation_token_locked(OpenStreamSource *ctx,
                                            const std::string &phone_id) {
  if (ctx->reservation_token.empty() || ctx->reservation_token_phone_id != phone_id) {
    ctx->reservation_token = generate_reservation_token();
    ctx->reservation_token_phone_id = phone_id;
    ctx->reservation_token_host.clear();
  }
  return ctx->reservation_token;
}

std::string compute_rebind_proof(const std::string &active_token,
                                 const std::string &target_host,
                                 const std::string &next_token) {
  const std::string material = active_token + "|" + target_host + "|" + next_token;
  return QCryptographicHash::hash(QByteArray::fromStdString(material),
                                  QCryptographicHash::Sha256)
      .toHex()
      .toStdString();
}

std::string compute_rebind_ack(const std::string &active_token,
                               const std::string &target_host,
                               const std::string &next_token) {
  const std::string material = active_token + "|ack|" + target_host + "|" + next_token;
  return QCryptographicHash::hash(QByteArray::fromStdString(material),
                                  QCryptographicHash::Sha256)
      .toHex()
      .toStdString();
}

void queue_release_phone(OpenStreamSource *ctx, const PhoneDevice &phone);

bool reserve_phone(OpenStreamSource *ctx, PhoneDevice &phone) {
  std::string candidate_token;
  std::string rebind_proof;
  std::string expected_rebind_ack;
  std::ostringstream body;
  const auto now = std::chrono::steady_clock::now();
  {
    std::lock_guard<std::mutex> lock(ctx->settings_mutex);
    if (!ctx->phone_connected.load() &&
        ctx->reservation_token_expires_at != std::chrono::steady_clock::time_point{} &&
        now >= ctx->reservation_token_expires_at) {
      ctx->reservation_token.clear();
      ctx->reservation_token_phone_id.clear();
      ctx->reservation_token_host.clear();
      ctx->reservation_rebind_pending = false;
      ctx->reservation_token_expires_at = std::chrono::steady_clock::time_point{};
    }
    const bool has_bound_token_for_phone =
        !ctx->reservation_token.empty() &&
        ctx->reservation_token_phone_id == phone.instance_id &&
        !ctx->reservation_token_host.empty();
    if (has_bound_token_for_phone &&
        ctx->reservation_token_host == phone.host &&
        !ctx->reservation_rebind_pending) {
      candidate_token = ctx->reservation_token;
    } else if (has_bound_token_for_phone) {
      // Never send the active reservation token to an unverified new IP; prove
      // ownership with a SHA-256 digest bound to the target IP and require the
      // phone to authenticate its reply with rebindAck before rotating state.
      // Mark rebind pending so if a reply is lost and OBS returns to the prior
      // route, it still proves ownership instead of sending an unauthenticated reserve.
      ctx->reservation_rebind_pending = true;
      candidate_token = generate_reservation_token();
      rebind_proof = compute_rebind_proof(ctx->reservation_token, phone.host, candidate_token);
      expected_rebind_ack = compute_rebind_ack(ctx->reservation_token, phone.host, candidate_token);
    } else {
      candidate_token = generate_reservation_token();
    }
    body << "{\"sourceInstanceId\":\"" << json_escape(ctx->instance_id) << "\","
         << "\"reservationToken\":\"" << json_escape(candidate_token) << "\",";
    if (!rebind_proof.empty()) {
      body << "\"rebindProof\":\"" << json_escape(rebind_proof) << "\",";
    }
    body << "\"slotId\":\"" << json_escape(ctx->slot_id) << "\","
         << "\"slotLabel\":\"" << json_escape(ctx->slot_label) << "\","
         << "\"bitrateMbps\":" << ctx->bitrate_mbps
         << (is_usb_adb_phone(phone) ? ",\"transport\":\"usb_adb\"" : "")
         << ",\"receiverCapabilities\":" << receiver_capabilities_json() << "}";
  }
  QJsonObject response_body;
  if (!send_control_command(phone.host, phone.control_port, "/reserve", body.str(), &response_body)) {
    return false;
  }
  if (!expected_rebind_ack.empty()) {
    const auto actual_ack = json_string_value(response_body, "rebindAck");
    if (!actual_ack.has_value() || *actual_ack != expected_rebind_ack) {
      return false;
    }
  }
  phone.reservation_token = candidate_token;
  if (!accept_receiver_session(response_body, phone)) {
    queue_release_phone(ctx, phone);
    phone.reservation_token.clear();
    return false;
  }
  bool send_audio_only = false;
  {
    std::lock_guard<std::mutex> lock(ctx->settings_mutex);
    ctx->reservation_token = candidate_token;
    ctx->reservation_token_phone_id = phone.instance_id;
    ctx->reservation_token_host = phone.host;
    ctx->reservation_rebind_pending = false;
    ctx->reservation_token_expires_at = std::chrono::steady_clock::now() + kReconnectReservationWindow;
    send_audio_only = ctx->audio_only;
  }
  // Always synchronize the desired profile (both true and false) so a phone
  // with persisted Mic-Only mode restores Camera + Audio when connecting to a
  // video source. If the phone rejects the switch (e.g., backgrounded or missing
  // mic permission), release the reservation and preserve the phone's diagnostic
  // status message instead of starting a mismatched stream.
  if (!apply_mic_only_profile(ctx, phone.host, phone.control_port, send_audio_only,
                              /*trigger_renegotiate=*/false, phone.reservation_token)) {
    queue_release_phone(ctx, phone);
    phone.reservation_token.clear();
    {
      std::lock_guard<std::mutex> lock(ctx->settings_mutex);
      ctx->reservation_token.clear();
      ctx->reservation_token_phone_id.clear();
      ctx->reservation_token_host.clear();
      ctx->reservation_rebind_pending = false;
      ctx->reservation_token_expires_at = std::chrono::steady_clock::time_point{};
    }
    return false;
  }
  return true;
}

void queue_release_phone(OpenStreamSource *ctx, const PhoneDevice &phone) {
  if (phone.reservation_token.empty()) return;
  const auto client = ctx->camera_controls;
  const std::string host = phone.host;
  const int port = phone.control_port;
  const std::string source_instance_id = ctx->instance_id;
  const std::string reservation_token = phone.reservation_token;
  const bool queued = client->post_urgent(
      [host, port, source_instance_id, reservation_token, reset = true]() mutable {
        if (reset) {
          reset = false;
          send_control_command(host, port, "/tally", tally_body(Tally::Off, reservation_token),
                               nullptr, nullptr, reservation_token);
        }
        const std::string body =
            "{\"sourceInstanceId\":\"" + json_escape(source_instance_id) +
            "\",\"reservationToken\":\"" + json_escape(reservation_token) + "\"}";
        if (send_control_command(host, port, "/release", body, nullptr, nullptr, reservation_token)) {
          return true;
        }
        blog(LOG_WARNING, "[OpenStream] Camera reservation release failed; retrying");
        return false;
      });
  if (!queued) {
    blog(LOG_WARNING,
         "[OpenStream] Camera reservation release could not be queued: control executor stopped");
  }
}

