#include "hw-transfer.hpp"

int main() {
  using openstream::choose_transfer_format;
  constexpr AVPixelFormat mixed[] = {AV_PIX_FMT_YUV420P, AV_PIX_FMT_NV12,
                                     AV_PIX_FMT_YUV420P10LE, AV_PIX_FMT_P010LE, AV_PIX_FMT_NONE};
  constexpr AVPixelFormat planar[] = {AV_PIX_FMT_YUV420P, AV_PIX_FMT_YUV420P10LE, AV_PIX_FMT_NONE};
  constexpr AVPixelFormat eight[] = {AV_PIX_FMT_NV12, AV_PIX_FMT_NONE};
  constexpr AVPixelFormat unsupported[] = {AV_PIX_FMT_BGRA, AV_PIX_FMT_NONE};
  static_assert(choose_transfer_format(mixed, 8, AVCOL_TRC_BT709) == AV_PIX_FMT_NV12);
  static_assert(choose_transfer_format(planar, 8, AVCOL_TRC_BT709) == AV_PIX_FMT_YUV420P);
  static_assert(choose_transfer_format(mixed, 10, AVCOL_TRC_UNSPECIFIED) == AV_PIX_FMT_P010LE);
  static_assert(choose_transfer_format(mixed, 10, AVCOL_TRC_ARIB_STD_B67) == AV_PIX_FMT_P010LE);
  static_assert(choose_transfer_format(planar, 10, AVCOL_TRC_SMPTE2084) == AV_PIX_FMT_YUV420P10LE);
  static_assert(choose_transfer_format(eight, 10, AVCOL_TRC_ARIB_STD_B67) == AV_PIX_FMT_NONE);
  static_assert(choose_transfer_format(mixed, 8, AVCOL_TRC_ARIB_STD_B67) == AV_PIX_FMT_NONE);
  static_assert(choose_transfer_format(unsupported, 8, AVCOL_TRC_BT709) == AV_PIX_FMT_NONE);
  static_assert(choose_transfer_format(nullptr, 10, AVCOL_TRC_ARIB_STD_B67) == AV_PIX_FMT_NONE);
}
