#pragma once

extern "C" {
#include <libavutil/pixfmt.h>
}

namespace openstream {
constexpr AVPixelFormat choose_transfer_format(const AVPixelFormat *formats, int depth,
                                                AVColorTransferCharacteristic trc) {
  if (!formats) return AV_PIX_FMT_NONE;
  const bool hdr = trc == AVCOL_TRC_ARIB_STD_B67 || trc == AVCOL_TRC_SMPTE2084;
  // Converting an eight-bit surface to P010 cannot restore lost HDR precision.
  if ((hdr && depth != 10) || (depth != 8 && depth != 10)) return AV_PIX_FMT_NONE;
  const auto preferred = depth == 10 ? AV_PIX_FMT_P010LE : AV_PIX_FMT_NV12;
  const auto planar = depth == 10 ? AV_PIX_FMT_YUV420P10LE : AV_PIX_FMT_YUV420P;
  AVPixelFormat fallback = AV_PIX_FMT_NONE;
  for (auto p = formats; *p != AV_PIX_FMT_NONE; ++p) {
    if (*p == preferred) return preferred;
    if (*p == planar) fallback = planar;
  }
  return fallback;
}
}  // namespace openstream
