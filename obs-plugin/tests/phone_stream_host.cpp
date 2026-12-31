// Runs the real camera source without OBS, for phone_stream.py. Prints what OBS
// would have received every 200 ms and stops when stdin closes.
#define OPENSTREAM_RECONNECT_HOLD_S 6
#include "../src/openstream-source.cpp"

#include <cstdio>
#include <poll.h>

void openstream_register_dock() {}
void openstream_unregister_dock() {}

namespace {
std::atomic<int> video_frames{0};
std::atomic<int> video_width{0};
std::atomic<int> audio_frames{0};
std::atomic<bool> cleared{false};
}  // namespace

void obs_source_output_video(obs_source_t *, const obs_source_frame *frame) {
  cleared = !frame;
  if (frame) ++video_frames, video_width = static_cast<int>(frame->width);
}
void obs_source_output_video2(obs_source_t *, const obs_source_frame2 *frame) {
  cleared = !frame;
  if (frame) ++video_frames, video_width = static_cast<int>(frame->width);
}
void obs_source_output_audio(obs_source_t *, const obs_source_audio *audio) {
  if (audio) audio_frames += static_cast<int>(audio->frames);
}

// Pass "auto" to leave the choice of the source to the phone.
int main(int argc, char **argv) {
  obs_data_t *settings = obs_data_create();
  openstream_defaults(settings);
  obs_data_set_bool(settings, "enabled", true);
  obs_data_set_string(settings, "selected_phone_id", argc > 1 ? argv[1] : "synthetic-phone");
  auto *source = static_cast<OpenStreamSource *>(openstream_create(settings, nullptr));
  source->bitrate_limit_kbps = 6000;

  pollfd input{0, POLLIN, 0};
  while (poll(&input, 1, 200) == 0) {
    const auto owned = lookup_source_context_by_raw(source);
    if (source->phone_connected) queue_camera_status_request(owned);
    std::lock_guard<std::mutex> lock(source->settings_mutex);
    const auto &link = source->link_meter.link;
    std::printf("{\"video\":%d,\"width\":%d,\"audio\":%d,\"connected\":%s,\"mbps\":%.2f,\"rtt\":%.1f,"
                "\"cleared\":%s,\"held\":%s,\"source\":\"%s\",\"status\":\"%s\"}\n",
                video_frames.load(), video_width.load(), audio_frames.load(),
                source->phone_connected ? "true" : "false", link.mbps.value_or(-1), link.rtt_ms.value_or(-1),
                cleared ? "true" : "false", source->slot_busy ? "true" : "false",
                source->instance_id.c_str(), source->slot_status.c_str());
    std::fflush(stdout);
  }
  openstream_destroy(source);
  obs_data_release(settings);
}
