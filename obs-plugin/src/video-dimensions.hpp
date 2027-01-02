#pragma once

#include <algorithm>
#include <cstdint>

namespace openstream {

// Validates negotiated session dimensions and frame rate for both landscape
// (e.g. 1920x1080, 3840x2160) and native portrait (e.g. 1080x1920, 2160x3840).
inline bool is_valid_session_dimensions(int width, int height, int fps, bool sdr) {
  if (width <= 0 || height <= 0 || fps <= 0 || fps > 60) return false;
  const int long_edge = std::max(width, height);
  const int short_edge = std::min(width, height);
  if (long_edge > 3840 || short_edge > 2160) return false;
  if ((long_edge > 1920 || short_edge > 1080 || !sdr) && fps > 30) return false;
  return true;
}

// High mode (USB 4K or HDR) is determined by long/short edge, not orientation,
// so native portrait 1080x1920 SDR is treated the same as 1920x1080 SDR.
inline bool is_high_mode_session(int width, int height, bool sdr) {
  return std::max(width, height) > 1920 || std::min(width, height) > 1080 || !sdr;
}

// High-mode frames must match the negotiated size or its 90/270-degree swap.
inline bool decoded_dimensions_match_high_mode(int decoded_w,
                                               int decoded_h,
                                               int session_w,
                                               int session_h) {
  return (decoded_w == session_w && decoded_h == session_h) ||
         (decoded_w == session_h && decoded_h == session_w);
}

struct PreviewThumbSize {
  int width = 0;
  int height = 0;
};

inline PreviewThumbSize compute_preview_thumbnail_size(int src_w,
                                                       int src_h,
                                                       int max_w = 320,
                                                       int max_h = 180) {
  if (src_w <= 0 || src_h <= 0 || max_w < 16 || max_h < 16) return {};
  int dst_w = src_w;
  int dst_h = src_h;
  if (dst_w > max_w) {
    dst_h = static_cast<int>(static_cast<int64_t>(dst_h) * max_w / dst_w);
    dst_w = max_w;
  }
  if (dst_h > max_h) {
    dst_w = static_cast<int>(static_cast<int64_t>(dst_w) * max_h / dst_h);
    dst_h = max_h;
  }
  dst_w = std::max(16, dst_w & ~1);
  dst_h = std::max(16, dst_h & ~1);
  return {dst_w, dst_h};
}

}  // namespace openstream
