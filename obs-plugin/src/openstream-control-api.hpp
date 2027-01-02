#pragma once

#include "tally.hpp"
#include "camera-presets.hpp"
#include "camera-safety.hpp"
#include "camera-link.hpp"
#include <QFuture>
#include <obs.h>
#include <stddef.h>
#include <cstdint>
#include <optional>
#include <string>
#include <vector>
#include <memory>

namespace openstream::iso { struct IsoTimeline; }

// UI-safe bridge used by the frontend dock. The source reference is used only
// during the call; queued work copies its network target and JSON body.
bool openstream_is_camera_source(obs_source_t *source);
void openstream_set_tally(obs_source_t *source, Tally state);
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
// {"id","name","usb","wifi","hotspot","busy","match"} objects, where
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
  int fps = 0;
};

OpenStreamConnectionStatus openstream_camera_connection_status(obs_source_t *source);

struct OpenStreamSyncStatus {
  bool automatic = true;
  int manual_ms = 0;
  double latency_ms = 0;
  double delay_ms = 0;
  bool measured = false;
};
OpenStreamSyncStatus openstream_camera_alignment(obs_source_t *source);
void openstream_set_camera_alignment(obs_source_t *source, bool automatic, int manual_ms);

void openstream_register_dock();
void openstream_unregister_dock();

QJsonObject openstream_camera_pro_state(obs_source_t *source);

CameraSafety openstream_camera_safety(obs_source_t *source);
CameraLink openstream_camera_link(obs_source_t *source);
// The most video this phone may send, or 0 for no limit. Sent with the next status request.
void openstream_set_bitrate_limit(obs_source_t *source, int kbps);

// 1-Click Optical-Acoustic External Mic Auto-Sync + NTP/SEI latency status.
// Measures exact video-vs-external-mic offset and applies obs_source_set_sync_offset().
bool openstream_calibrate_external_mic_sync(obs_source_t *source,
                                            const char *audio_source_name);
const char *openstream_camera_sync_status(obs_source_t *source);

// Zero-CPU Multi-Cam ISO Recording (direct SRT stream-copy remux).
struct OpenStreamIsoRecordConfig {
  std::string output_dir;
  std::string container = "mkv";   // "mkv" (crash-safe) or "mp4" (fragmented)
  int max_storage_gb = 0;          // 0 = unlimited; >0 auto-prunes oldest ISO files
  int segment_minutes = 0;         // 0 = single file; >0 splits into N-minute chunks
  bool include_audio = true;
  bool skip_hidden_decode = true;  // Skip video decode when source is off-scene in OBS
  std::shared_ptr<openstream::iso::IsoTimeline> timeline;
};

struct OpenStreamIsoRecordStatus {
  bool recording = false;
  bool waiting_for_keyframe = false;
  uint64_t bytes_written = 0;
  uint64_t duration_ms = 0;
  uint64_t dropped_packets = 0;
  std::string current_file;
  std::string last_error;
};

bool openstream_start_iso_recording(obs_source_t *source,
                                    const OpenStreamIsoRecordConfig &config);
bool openstream_stop_iso_recording(obs_source_t *source);
OpenStreamIsoRecordStatus openstream_iso_recording_status(obs_source_t *source);
int openstream_start_all_iso_recordings(const OpenStreamIsoRecordConfig &config);
int openstream_stop_all_iso_recordings();

// On-demand lightweight RGBA thumbnail preview (~5 FPS) for the Recording tab.
// Costs 0% CPU when the Recording tab is not active.
bool openstream_camera_preview_frame(obs_source_t *source,
                                     int *width,
                                     int *height,
                                     std::vector<uint8_t> *rgba_out,
                                     uint64_t *generation_out);

// Read after pending edits and apply each batch as one bounded queue item.
QFuture<QJsonObject> openstream_capture_preset(obs_source_t *source);
std::optional<QFuture<camera_presets::ApplyResult>> openstream_apply_preset(
    obs_source_t *source, const QJsonObject &preset, camera_presets::Scope scope,
    camera_presets::Generation::Ticket ticket = {});
std::optional<QFuture<camera_presets::ApplyReport>> openstream_apply_preset_detailed(
    obs_source_t *source, const QJsonObject &preset, camera_presets::Scope scope,
    camera_presets::Generation::Ticket ticket = {});
