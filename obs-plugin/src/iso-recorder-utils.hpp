#pragma once

#include <algorithm>
#include <cctype>
#include <cstdint>
#include <iomanip>
#include <set>
#include <sstream>
#include <string>
#include <vector>

namespace openstream::iso {

constexpr const char *kIsoFilenamePrefix = "OpenStream_ISO_";
constexpr int64_t kNoPts = INT64_MIN;

inline bool is_windows_reserved_stem(const std::string &name) {
  std::string upper;
  upper.reserve(name.size());
  for (unsigned char ch : name) {
    upper.push_back(static_cast<char>(std::toupper(ch)));
  }
  if (upper == "CON" || upper == "PRN" || upper == "AUX" || upper == "NUL") {
    return true;
  }
  if (upper.size() == 4 &&
      (upper.rfind("COM", 0) == 0 || upper.rfind("LPT", 0) == 0) &&
      upper[3] >= '1' && upper[3] <= '9') {
    return true;
  }
  return false;
}

inline std::string sanitize_filename_component(const std::string &raw) {
  std::string out;
  out.reserve(std::min<size_t>(raw.size(), 64));
  bool last_was_sep = false;
  for (unsigned char ch : raw) {
    const bool invalid =
        ch < 0x20 || ch == '<' || ch == '>' || ch == ':' || ch == '"' ||
        ch == '/' || ch == '\\' || ch == '|' || ch == '?' || ch == '*';
    if (invalid || std::isspace(ch)) {
      if (!out.empty() && !last_was_sep) {
        out.push_back('_');
        last_was_sep = true;
      }
      continue;
    }
    out.push_back(static_cast<char>(ch));
    last_was_sep = (ch == '_');
    if (out.size() >= 64) {
      break;
    }
  }
  while (!out.empty() && (out.back() == '_' || out.back() == '.')) {
    out.pop_back();
  }
  while (!out.empty() && (out.front() == '_' || out.front() == '.')) {
    out.erase(out.begin());
  }
  if (out.empty()) {
    return "Camera";
  }
  if (is_windows_reserved_stem(out)) {
    out = "Cam_" + out;
  }
  return out;
}

inline std::string normalize_container(const std::string &container) {
  std::string lower;
  lower.reserve(container.size());
  for (unsigned char ch : container) {
    lower.push_back(static_cast<char>(std::tolower(ch)));
  }
  if (lower == "mp4") {
    return "mp4";
  }
  return "mkv";
}

inline std::string format_iso_filename(const std::string &camera_label,
                                       const std::string &session_stamp,
                                       const std::string &container,
                                       int segment_index = 0) {
  const std::string safe_label = sanitize_filename_component(camera_label);
  const std::string safe_stamp = sanitize_filename_component(
      session_stamp.empty() ? "session" : session_stamp);
  const std::string ext = normalize_container(container);
  std::ostringstream oss;
  oss << kIsoFilenamePrefix << safe_stamp << "_" << safe_label;
  if (segment_index > 0) {
    oss << "_part" << std::setw(2) << std::setfill('0') << (segment_index + 1);
  }
  oss << "." << ext;
  return oss.str();
}

inline bool is_openstream_iso_filename(const std::string &filename) {
  if (filename.rfind(kIsoFilenamePrefix, 0) != 0) {
    return false;
  }
  const auto ends_with = [&](const char *suffix) {
    const size_t len = std::char_traits<char>::length(suffix);
    return filename.size() > len &&
           filename.compare(filename.size() - len, len, suffix) == 0;
  };
  return ends_with(".mkv") || ends_with(".mp4");
}

struct IsoStorageEntry {
  std::string path;
  uint64_t size_bytes = 0;
  int64_t mtime_epoch_sec = 0;
};

// Returns paths (oldest first) that should be removed to keep total stored
// bytes at or below max_bytes, never touching protected (currently open) files.
inline std::vector<std::string> plan_storage_pruning(
    std::vector<IsoStorageEntry> entries,
    uint64_t max_bytes,
    const std::set<std::string> &protected_paths) {
  std::vector<std::string> to_delete;
  if (max_bytes == 0 || entries.empty()) {
    return to_delete;
  }
  uint64_t total_bytes = 0;
  for (const auto &entry : entries) {
    total_bytes += entry.size_bytes;
  }
  if (total_bytes <= max_bytes) {
    return to_delete;
  }
  std::sort(entries.begin(), entries.end(),
            [](const IsoStorageEntry &lhs, const IsoStorageEntry &rhs) {
              if (lhs.mtime_epoch_sec != rhs.mtime_epoch_sec) {
                return lhs.mtime_epoch_sec < rhs.mtime_epoch_sec;
              }
              return lhs.path < rhs.path;
            });
  for (const auto &entry : entries) {
    if (total_bytes <= max_bytes) {
      break;
    }
    if (protected_paths.count(entry.path) > 0) {
      continue;
    }
    to_delete.push_back(entry.path);
    if (entry.size_bytes >= total_bytes) {
      total_bytes = 0;
    } else {
      total_bytes -= entry.size_bytes;
    }
  }
  return to_delete;
}

// Rebase video/audio timestamps cleanly to 0 starting at the first video
// keyframe, enforcing monotonic non-decreasing DTS per stream so FFmpeg's
// av_interleaved_write_frame() never fails on jittery MPEG-TS input.
class IsoTimestampRebaser {
 public:
  struct Result {
    bool accept = false;
    int64_t pts_us = 0;
    int64_t dts_us = 0;
  };

  void reset() {
    anchored_ = false;
    anchor_us_ = 0;
    last_video_dts_us_ = kNoPts;
    last_audio_dts_us_ = kNoPts;
    max_pts_us_ = 0;
  }

  bool is_anchored() const { return anchored_; }

  uint64_t duration_ms() const {
    return max_pts_us_ > 0 ? static_cast<uint64_t>(max_pts_us_ / 1000) : 0;
  }

  Result rebase_video(int64_t pts_us, int64_t dts_us, bool is_keyframe) {
    const int64_t effective_dts = (dts_us != kNoPts) ? dts_us : pts_us;
    const int64_t effective_pts = (pts_us != kNoPts) ? pts_us : effective_dts;
    if (effective_dts == kNoPts) {
      return {};
    }
    if (!anchored_) {
      if (!is_keyframe) {
        return {};
      }
      anchored_ = true;
      anchor_us_ = effective_dts;
    }
    int64_t out_dts = effective_dts - anchor_us_;
    int64_t out_pts = effective_pts - anchor_us_;
    if (out_dts < 0) out_dts = 0;
    if (last_video_dts_us_ != kNoPts && out_dts <= last_video_dts_us_) {
      out_dts = last_video_dts_us_ + 1;
    }
    if (out_pts < out_dts) {
      out_pts = out_dts;
    }
    last_video_dts_us_ = out_dts;
    if (out_pts > max_pts_us_) {
      max_pts_us_ = out_pts;
    }
    return {true, out_pts, out_dts};
  }

  Result rebase_audio(int64_t pts_us, int64_t dts_us) {
    if (!anchored_) {
      return {};
    }
    const int64_t effective_dts = (dts_us != kNoPts) ? dts_us : pts_us;
    const int64_t effective_pts = (pts_us != kNoPts) ? pts_us : effective_dts;
    if (effective_dts == kNoPts) {
      return {};
    }
    int64_t out_dts = effective_dts - anchor_us_;
    int64_t out_pts = effective_pts - anchor_us_;
    // Drop audio packets that belong strictly before the initial video keyframe.
    if (out_dts < -50'000 && last_audio_dts_us_ == kNoPts) {
      return {};
    }
    if (out_dts < 0) out_dts = 0;
    if (last_audio_dts_us_ != kNoPts && out_dts <= last_audio_dts_us_) {
      out_dts = last_audio_dts_us_ + 1;
    }
    if (out_pts < out_dts) {
      out_pts = out_dts;
    }
    last_audio_dts_us_ = out_dts;
    if (out_pts > max_pts_us_) {
      max_pts_us_ = out_pts;
    }
    return {true, out_pts, out_dts};
  }

 private:
  bool anchored_ = false;
  int64_t anchor_us_ = 0;
  int64_t last_video_dts_us_ = kNoPts;
  int64_t last_audio_dts_us_ = kNoPts;
  int64_t max_pts_us_ = 0;
};

}  // namespace openstream::iso
