#pragma once

#include <algorithm>
#include <chrono>
#include <cstdint>
#include <map>
#include <mutex>
#include <numeric>
#include <sstream>
#include <string>
#include <vector>

namespace openstream::iso {

using SessionClock = std::chrono::steady_clock;

struct IsoClip {
  std::string camera;
  std::string path;
  int64_t offset_us = 0;
  int64_t duration_us = 0;
  bool audio = false;
  int width = 0;
  int height = 0;
  int fps_num = 0;
  int fps_den = 0;
};

struct SceneCut {
  int64_t offset_us;
  std::string scene;
  std::string cameras;
};

struct TimelineFormat {
  int width = 1920;
  int height = 1080;
  int fps_num = 30;
  int fps_den = 1;

  int64_t frames(int64_t us) const {
    const int64_t scale = 1'000'000LL * fps_den;
    return (us * fps_num + scale / 2) / scale;
  }

  std::string time(int64_t frames) const {
    return std::to_string(frames * fps_den) + "/" + std::to_string(fps_num) + "s";
  }
};

// The dock owns the session while recording. Each writer retains it through
// trailer close, including when a new session starts before the old one drains.
struct IsoTimeline {
  const SessionClock::time_point origin = SessionClock::now();
  TimelineFormat format;
  std::vector<SceneCut> cuts;  // frontend thread only
  std::vector<IsoClip> clips;
  int failed_finalizations = 0;
  std::mutex clips_mutex;

  int64_t elapsed(SessionClock::time_point at) const {
    return std::chrono::duration_cast<std::chrono::microseconds>(at - origin).count();
  }

  void finish_clip(IsoClip clip, int trailer_result, int close_result) {
    std::lock_guard<std::mutex> lock(clips_mutex);
    if (trailer_result < 0 || close_result < 0)
      ++failed_finalizations;
    else if (clip.duration_us > 0)
      clips.push_back(std::move(clip));
  }
};

inline std::string xml_attribute(const std::string &value) {
  std::string out;
  for (unsigned char c : value) {
    switch (c) {
      case '&': out += "&amp;"; break;
      case '<': out += "&lt;"; break;
      case '>': out += "&gt;"; break;
      case '"': out += "&quot;"; break;
      case 39: out += "&apos;"; break;
      default: if (c >= 32) out += static_cast<char>(c);
    }
  }
  return out;
}

// Paths have been converted to absolute, percent-encoded file URLs by Qt.
// Anchor all camera lanes and program markers to a single zero-based gap.
inline std::string make_fcpxml(TimelineFormat fmt, std::vector<IsoClip> clips,
                               const std::vector<SceneCut> &cuts) {
  if (clips.empty()) return {};
  std::stable_sort(clips.begin(), clips.end(), [](const auto &a, const auto &b) {
    return a.offset_us < b.offset_us;
  });
  std::ostringstream resources, story;
  auto write_format = [&](const std::string &id, TimelineFormat f) {
    resources << "<format id=\"" << id << "\" width=\"" << f.width
              << "\" height=\"" << f.height << "\" frameDuration=\""
              << f.time(1) << "\"/>\n";
  };
  write_format("f0", fmt);
  struct Lane { size_t number; int64_t end; };
  std::map<std::string, Lane> lanes;
  int64_t end = 0;
  size_t index = 0;
  for (const auto &clip : clips) {
    const auto id = std::to_string(++index);
    const auto name = xml_attribute(clip.camera);
    auto &lane = lanes[clip.camera];
    if (!lane.number) lane.number = lanes.size();
    // Arrival jitter at a segment boundary must not overlap the preceding part.
    const auto offset = std::max(lane.end, fmt.frames(clip.offset_us));
    TimelineFormat source = fmt;
    if (clip.width > 0 && clip.height > 0) {
      source.width = clip.width;
      source.height = clip.height;
    }
    if (clip.fps_num > 0 && clip.fps_den > 0) {
      source.fps_num = clip.fps_num;
      source.fps_den = clip.fps_den;
    }
    const auto asset_frames = std::max<int64_t>(1, source.frames(clip.duration_us));
    // Floor the declared media length in sequence frames before trimming.
    const int64_t num = int64_t(source.fps_den) * fmt.fps_num;
    const int64_t den = int64_t(source.fps_num) * fmt.fps_den;
    const auto divisor = std::gcd(num, den);
    const auto available = asset_frames * (num / divisor) / (den / divisor);
    const auto duration = std::min(available, std::max<int64_t>(1, fmt.frames(clip.duration_us)));
    // Preserve sub-frame media at its exact length and reserve its whole lane frame.
    const auto asset_time = source.time(asset_frames);
    lane.end = offset + std::max<int64_t>(1, duration);
    end = std::max(end, lane.end);
    write_format("f" + id, source);
    resources << "<asset id=\"a" << id << "\" name=\"" << name
              << "\" start=\"0s\" duration=\""
              << asset_time
              << "\" format=\"f" << id << "\" hasVideo=\"1\" hasAudio=\""
              << (clip.audio ? 1 : 0) << "\"><media-rep kind=\"original-media\" src=\""
              << xml_attribute(clip.path) << "\"/></asset>\n";
    story << "<asset-clip ref=\"a" << id << "\" name=\"" << name
          << "\" lane=\"" << lane.number << "\" start=\"0s\" offset=\""
          << fmt.time(offset) << "\" duration=\""
          << (duration ? fmt.time(duration) : asset_time) << "\"/>\n";
  }
  for (const auto &cut : cuts) {
    const auto frame = fmt.frames(cut.offset_us);
    end = std::max(end, frame + 1);
    story << "<marker start=\"" << fmt.time(frame) << "\" duration=\""
          << fmt.time(1) << "\" value=\"" << xml_attribute(cut.scene)
          << "\" note=\"" << xml_attribute(cut.cameras) << "\"/>\n";
  }
  return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<!DOCTYPE fcpxml>\n"
         "<fcpxml version=\"1.10\"><resources>\n" + resources.str() +
         "</resources><library><event name=\"OpenStream\"><project name=\"OpenStream ISO\">"
         "<sequence format=\"f0\" duration=\"" + fmt.time(end) +
         "\" tcStart=\"0s\"><spine><gap start=\"0s\" offset=\"0s\" duration=\"" +
         fmt.time(end) + "\">\n" + story.str() +
         "</gap></spine></sequence></project></event></library></fcpxml>\n";
}

}  // namespace openstream::iso
