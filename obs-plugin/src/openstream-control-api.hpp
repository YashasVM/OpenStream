#pragma once

#include <obs.h>
#include <stddef.h>
#include <string>

// UI-safe bridge used by the frontend dock. The source reference is used only
// during the call; queued work copies its network target and JSON body.
bool openstream_is_camera_source(obs_source_t *source);
bool openstream_post_camera_command(obs_source_t *source, const char *path,
                                    const char *json_body);
bool openstream_request_camera_status(obs_source_t *source);
size_t openstream_camera_lens_count(obs_source_t *source);
const char *openstream_camera_lens_label(obs_source_t *source, size_t index);
const char *openstream_camera_current_lens(obs_source_t *source);
void openstream_camera_zoom_state(obs_source_t *source, double *zoom,
                                  double *zoom_min, double *zoom_max);
void openstream_camera_torch_state(obs_source_t *source, bool *available,
                                  bool *enabled);
bool openstream_start_camera_source(obs_source_t *source);
bool openstream_stop_camera_source(obs_source_t *source);
size_t openstream_camera_phone_count(obs_source_t *source);
const char *openstream_camera_phone_id(obs_source_t *source, size_t index);
const char *openstream_camera_phone_name(obs_source_t *source, size_t index);
bool openstream_select_camera_phone(obs_source_t *source, const char *phone_id);
bool openstream_set_camera_label(obs_source_t *source, const char *label);

// One consistent snapshot of discovered phones as a JSON array of
// {"id","name","usb","wifi","busy","match"} objects, where
// "match" means the phone is reachable over the source's chosen transport.
const char *openstream_camera_phones_json(obs_source_t *source);
// Connection transport: "auto" (USB first, Wi-Fi backup), "usb" or "wifi".
bool openstream_set_camera_transport(obs_source_t *source, const char *transport);
struct OpenStreamConnectionStatus {
  bool enabled = false;
  bool receiving = false;
  bool manual = false;
  std::string message;
  std::string phone;
  std::string transport;
  std::string phone_transport;
};

OpenStreamConnectionStatus openstream_camera_connection_status(obs_source_t *source);

void openstream_register_dock();
void openstream_unregister_dock();

const char *openstream_camera_pro_state(obs_source_t *source);

double openstream_camera_temperature(obs_source_t *source);

// 1-Click Optical-Acoustic External Mic Auto-Sync + NTP/SEI latency status.
// Measures exact video-vs-external-mic offset and applies obs_source_set_sync_offset().
bool openstream_calibrate_external_mic_sync(obs_source_t *source,
                                            const char *audio_source_name);
const char *openstream_camera_sync_status(obs_source_t *source);
