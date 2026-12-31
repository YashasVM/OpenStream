#pragma once

#include <algorithm>
#include <array>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <vector>

namespace openstream::iso {

struct VideoDimensions {
  int width = 0;
  int height = 0;

  bool valid() const {
    return width > 0 && height > 0 && width <= 16384 && height <= 16384;
  }

  bool operator==(const VideoDimensions &other) const = default;
  bool operator!=(const VideoDimensions &other) const = default;
};

namespace detail {

inline std::vector<uint8_t> strip_emulation_prevention(const uint8_t *data,
                                                       size_t size) {
  std::vector<uint8_t> rbsp;
  rbsp.reserve(size);
  int zeros = 0;
  for (size_t i = 0; i < size; ++i) {
    const uint8_t b = data[i];
    if (zeros >= 2 && b == 0x03) {
      zeros = 0;
      continue;
    }
    rbsp.push_back(b);
    zeros = (b == 0x00) ? (zeros + 1) : 0;
  }
  return rbsp;
}

class BitReader {
 public:
  BitReader(const uint8_t *data, size_t size)
      : data_(data), bit_count_(size * 8) {}

  bool ok() const { return ok_; }

  uint32_t read_bit() {
    if (!ok_ || pos_ >= bit_count_) {
      ok_ = false;
      return 0;
    }
    const uint8_t byte = data_[pos_ >> 3];
    const uint32_t bit = (byte >> (7u - (pos_ & 7u))) & 1u;
    ++pos_;
    return bit;
  }

  uint32_t read_bits(unsigned count) {
    if (count == 0) return 0;
    if (!ok_ || count > 32 || pos_ + count > bit_count_) {
      ok_ = false;
      return 0;
    }
    uint32_t value = 0;
    for (unsigned i = 0; i < count; ++i) {
      value = (value << 1u) | read_bit();
    }
    return value;
  }

  void skip_bits(size_t count) {
    if (!ok_ || count > bit_count_ - pos_) {
      ok_ = false;
      return;
    }
    pos_ += count;
  }

  uint32_t read_ue() {
    if (!ok_) return 0;
    unsigned leading_zeros = 0;
    while (pos_ < bit_count_ && read_bit() == 0) {
      ++leading_zeros;
      if (leading_zeros > 31) {
        ok_ = false;
        return 0;
      }
    }
    if (!ok_) return 0;
    if (leading_zeros == 0) return 0;
    const uint32_t suffix = read_bits(leading_zeros);
    if (!ok_) return 0;
    return ((1u << leading_zeros) - 1u) + suffix;
  }

  int32_t read_se() {
    const uint32_t code = read_ue();
    if (!ok_) return 0;
    const int32_t magnitude = static_cast<int32_t>((code + 1u) >> 1u);
    return (code & 1u) ? magnitude : -magnitude;
  }

 private:
  const uint8_t *data_ = nullptr;
  size_t bit_count_ = 0;
  size_t pos_ = 0;
  bool ok_ = true;
};

inline void skip_h264_scaling_list(BitReader &br, int size) {
  int last_scale = 8;
  int next_scale = 8;
  for (int j = 0; j < size && br.ok(); ++j) {
    if (next_scale != 0) {
      const int delta = br.read_se();
      next_scale = (last_scale + delta + 256) % 256;
    }
    last_scale = (next_scale == 0) ? last_scale : next_scale;
  }
}

inline bool is_h264_high_profile(uint32_t profile_idc) {
  switch (profile_idc) {
    case 44:
    case 83:
    case 86:
    case 100:
    case 110:
    case 118:
    case 122:
    case 128:
    case 134:
    case 135:
    case 138:
    case 139:
    case 244:
      return true;
    default:
      return false;
  }
}

}  // namespace detail

// Parses an H.264 SPS NAL unit (including the 1-byte NAL header, without
// start code) and returns its cropped display dimensions.
inline VideoDimensions parse_h264_sps_dimensions(const uint8_t *nal,
                                                 size_t size) {
  if (!nal || size < 4) return {};
  if ((nal[0] & 0x1Fu) != 7u) return {};

  const auto rbsp = detail::strip_emulation_prevention(nal + 1, size - 1);
  detail::BitReader br(rbsp.data(), rbsp.size());

  const uint32_t profile_idc = br.read_bits(8);
  br.skip_bits(8);  // constraint_set flags + reserved_zero_2bits
  br.skip_bits(8);  // level_idc
  (void)br.read_ue();  // seq_parameter_set_id

  uint32_t chroma_format_idc = 1;
  uint32_t separate_colour_plane_flag = 0;
  if (detail::is_h264_high_profile(profile_idc)) {
    chroma_format_idc = br.read_ue();
    if (chroma_format_idc > 3) return {};
    if (chroma_format_idc == 3) {
      separate_colour_plane_flag = br.read_bit();
    }
    (void)br.read_ue();  // bit_depth_luma_minus8
    (void)br.read_ue();  // bit_depth_chroma_minus8
    br.skip_bits(1);     // qpprime_y_zero_transform_bypass_flag
    if (br.read_bit()) {
      const int list_count = (chroma_format_idc != 3) ? 8 : 12;
      for (int i = 0; i < list_count && br.ok(); ++i) {
        if (br.read_bit()) {
          detail::skip_h264_scaling_list(br, i < 6 ? 16 : 64);
        }
      }
    }
  }

  (void)br.read_ue();  // log2_max_frame_num_minus4
  const uint32_t poc_type = br.read_ue();
  if (poc_type == 0) {
    (void)br.read_ue();  // log2_max_pic_order_cnt_lsb_minus4
  } else if (poc_type == 1) {
    br.skip_bits(1);     // delta_pic_order_always_zero_flag
    (void)br.read_se();  // offset_for_non_ref_pic
    (void)br.read_se();  // offset_for_top_to_bottom_field
    const uint32_t num_ref_frames_in_poc = br.read_ue();
    if (num_ref_frames_in_poc > 256) return {};
    for (uint32_t i = 0; i < num_ref_frames_in_poc && br.ok(); ++i) {
      (void)br.read_se();
    }
  } else if (poc_type > 2) {
    return {};
  }

  (void)br.read_ue();  // max_num_ref_frames
  br.skip_bits(1);     // gaps_in_frame_num_value_allowed_flag

  const uint32_t pic_width_in_mbs_minus1 = br.read_ue();
  const uint32_t pic_height_in_map_units_minus1 = br.read_ue();
  const uint32_t frame_mbs_only_flag = br.read_bit();
  if (!frame_mbs_only_flag) {
    br.skip_bits(1);  // mb_adaptive_frame_field_flag
  }
  br.skip_bits(1);  // direct_8x8_inference_flag

  uint32_t crop_left = 0;
  uint32_t crop_right = 0;
  uint32_t crop_top = 0;
  uint32_t crop_bottom = 0;
  if (br.read_bit()) {
    crop_left = br.read_ue();
    crop_right = br.read_ue();
    crop_top = br.read_ue();
    crop_bottom = br.read_ue();
  }
  if (!br.ok()) return {};
  if (pic_width_in_mbs_minus1 > 1024 || pic_height_in_map_units_minus1 > 1024) {
    return {};
  }

  const uint32_t chroma_array_type =
      separate_colour_plane_flag ? 0u : chroma_format_idc;
  const int sub_width_c =
      (chroma_array_type == 1u || chroma_array_type == 2u) ? 2 : 1;
  const int sub_height_c = (chroma_array_type == 1u) ? 2 : 1;
  const int crop_unit_x = (chroma_array_type == 0u) ? 1 : sub_width_c;
  const int crop_unit_y =
      (chroma_array_type == 0u)
          ? static_cast<int>(2u - frame_mbs_only_flag)
          : sub_height_c * static_cast<int>(2u - frame_mbs_only_flag);

  const int64_t coded_w =
      static_cast<int64_t>(pic_width_in_mbs_minus1 + 1u) * 16;
  const int64_t coded_h =
      static_cast<int64_t>(2u - frame_mbs_only_flag) *
      static_cast<int64_t>(pic_height_in_map_units_minus1 + 1u) * 16;
  const int64_t crop_x =
      (static_cast<int64_t>(crop_left) + static_cast<int64_t>(crop_right)) *
      crop_unit_x;
  const int64_t crop_y =
      (static_cast<int64_t>(crop_top) + static_cast<int64_t>(crop_bottom)) *
      crop_unit_y;
  if (crop_x >= coded_w || crop_y >= coded_h) return {};

  VideoDimensions dims{static_cast<int>(coded_w - crop_x),
                       static_cast<int>(coded_h - crop_y)};
  return dims.valid() ? dims : VideoDimensions{};
}

// Parses an HEVC SPS NAL unit (including the 2-byte NAL header, without
// start code) and returns its conformance-cropped display dimensions.
inline VideoDimensions parse_hevc_sps_dimensions(const uint8_t *nal,
                                                 size_t size) {
  if (!nal || size < 15) return {};
  if (((nal[0] >> 1u) & 0x3Fu) != 33u) return {};

  const auto rbsp = detail::strip_emulation_prevention(nal + 2, size - 2);
  detail::BitReader br(rbsp.data(), rbsp.size());

  br.skip_bits(4);  // sps_video_parameter_set_id
  const uint32_t max_sub_layers_minus1 = br.read_bits(3);
  br.skip_bits(1);  // sps_temporal_id_nesting_flag
  if (!br.ok() || max_sub_layers_minus1 > 6) return {};

  // profile_tier_level(1, max_sub_layers_minus1)
  br.skip_bits(2 + 1 + 5 + 32 + 48 + 8);  // general profile/tier/compat/constraints/level
  std::array<bool, 7> sub_layer_profile_present{};
  std::array<bool, 7> sub_layer_level_present{};
  for (uint32_t i = 0; i < max_sub_layers_minus1 && br.ok(); ++i) {
    sub_layer_profile_present[i] = br.read_bit() != 0;
    sub_layer_level_present[i] = br.read_bit() != 0;
  }
  if (max_sub_layers_minus1 > 0) {
    for (uint32_t i = max_sub_layers_minus1; i < 8 && br.ok(); ++i) {
      br.skip_bits(2);
    }
  }
  for (uint32_t i = 0; i < max_sub_layers_minus1 && br.ok(); ++i) {
    if (sub_layer_profile_present[i]) {
      br.skip_bits(2 + 1 + 5 + 32 + 48);
    }
    if (sub_layer_level_present[i]) {
      br.skip_bits(8);
    }
  }

  (void)br.read_ue();  // sps_seq_parameter_set_id
  const uint32_t chroma_format_idc = br.read_ue();
  if (chroma_format_idc > 3) return {};
  if (chroma_format_idc == 3) {
    br.skip_bits(1);  // separate_colour_plane_flag
  }

  const uint32_t pic_w = br.read_ue();
  const uint32_t pic_h = br.read_ue();
  uint32_t conf_left = 0;
  uint32_t conf_right = 0;
  uint32_t conf_top = 0;
  uint32_t conf_bottom = 0;
  if (br.read_bit()) {
    conf_left = br.read_ue();
    conf_right = br.read_ue();
    conf_top = br.read_ue();
    conf_bottom = br.read_ue();
  }
  if (!br.ok() || pic_w == 0 || pic_h == 0 || pic_w > 16384 || pic_h > 16384) {
    return {};
  }

  const int sub_width_c =
      (chroma_format_idc == 1u || chroma_format_idc == 2u) ? 2 : 1;
  const int sub_height_c = (chroma_format_idc == 1u) ? 2 : 1;
  const int64_t crop_x =
      (static_cast<int64_t>(conf_left) + static_cast<int64_t>(conf_right)) *
      sub_width_c;
  const int64_t crop_y =
      (static_cast<int64_t>(conf_top) + static_cast<int64_t>(conf_bottom)) *
      sub_height_c;
  if (crop_x >= static_cast<int64_t>(pic_w) ||
      crop_y >= static_cast<int64_t>(pic_h)) {
    return {};
  }

  VideoDimensions dims{static_cast<int>(static_cast<int64_t>(pic_w) - crop_x),
                       static_cast<int>(static_cast<int64_t>(pic_h) - crop_y)};
  return dims.valid() ? dims : VideoDimensions{};
}

// Visits each NAL unit in an Annex-B byte stream (without start codes).
// Returns true if at least one Annex-B start code was found.
template <typename Fn>
bool for_each_annexb_nalu(const uint8_t *data, size_t size, Fn &&fn) {
  if (!data || size < 4) return false;
  auto find_start_code = [&](size_t from, size_t *prefix_len) -> size_t {
    for (size_t s = from + 2; s < size; ) {
      const auto *hit = static_cast<const uint8_t *>(
          std::memchr(data + s, 0x01, size - s));
      if (!hit) return size;
      const size_t k = static_cast<size_t>(hit - data);
      if (data[k - 1] == 0x00 && data[k - 2] == 0x00) {
        if (k >= from + 3 && data[k - 3] == 0x00) {
          *prefix_len = 4;
          return k - 3;
        }
        *prefix_len = 3;
        return k - 2;
      }
      s = k + 1;
    }
    return size;
  };

  size_t prefix_len = 0;
  size_t pos = find_start_code(0, &prefix_len);
  if (pos >= size) return false;

  bool found_any = false;
  while (pos < size) {
    const size_t nal_start = pos + prefix_len;
    size_t next_prefix = 0;
    size_t next_pos = find_start_code(nal_start, &next_prefix);
    size_t nal_end = next_pos;
    // Trim trailing zero bytes before a 3-byte start code (zero_byte).
    while (nal_end > nal_start && data[nal_end - 1] == 0x00 &&
           next_pos < size) {
      --nal_end;
    }
    if (nal_end > nal_start) {
      found_any = true;
      fn(data + nal_start, nal_end - nal_start);
    }
    pos = next_pos;
    prefix_len = next_prefix;
  }
  return found_any;
}

enum class VideoCodecKind { Unknown, H264, Hevc, Other };

// Tracks video dimensions and parameter-set extradata across both codecpar
// initialization (Annex-B, avcC, hvcC) and in-band MPEG-TS packets.
class VideoStreamParams {
 public:
  struct PacketScan {
    bool is_annexb = false;
    bool has_vcl = false;
    bool is_idr = false;
    bool params_changed = false;
    bool dimensions_changed = false;
  };

  void reset(VideoCodecKind codec = VideoCodecKind::Unknown) {
    codec_ = codec;
    sps_dims_ = {};
    fallback_dims_ = {};
    vps_.clear();
    sps_.clear();
    pps_.clear();
    inband_params_seen_ = false;
  }

  VideoCodecKind codec() const { return codec_; }
  bool has_inband_params() const { return inband_params_seen_; }

  void set_fallback_dimensions(int width, int height) {
    VideoDimensions d{width, height};
    if (d.valid()) {
      fallback_dims_ = d;
    }
  }

  VideoDimensions dimensions() const {
    return sps_dims_.valid() ? sps_dims_ : fallback_dims_;
  }

  bool has_dimensions() const { return dimensions().valid(); }

  bool has_complete_extradata() const {
    switch (codec_) {
      case VideoCodecKind::H264:
        return !sps_.empty() && !pps_.empty();
      case VideoCodecKind::Hevc:
        return !vps_.empty() && !sps_.empty() && !pps_.empty();
      case VideoCodecKind::Other:
      case VideoCodecKind::Unknown:
        return true;
    }
    return false;
  }

  bool is_ready_to_open() const {
    return has_dimensions() && has_complete_extradata();
  }

  // Returns Annex-B extradata ([00 00 00 01] prefixed VPS/SPS/PPS) suitable
  // for FFmpeg's matroska and mp4 muxers.
  std::vector<uint8_t> build_annexb_extradata() const {
    std::vector<uint8_t> out;
    auto append_nal = [&](const std::vector<uint8_t> &nal) {
      if (nal.empty()) return;
      out.push_back(0x00);
      out.push_back(0x00);
      out.push_back(0x00);
      out.push_back(0x01);
      out.insert(out.end(), nal.begin(), nal.end());
    };
    if (codec_ == VideoCodecKind::H264) {
      append_nal(sps_);
      append_nal(pps_);
    } else if (codec_ == VideoCodecKind::Hevc) {
      append_nal(vps_);
      append_nal(sps_);
      append_nal(pps_);
    }
    return out;
  }

  bool ingest_extradata(const uint8_t *data, size_t size) {
    if (!data || size == 0) return false;
    bool changed = false;
    if (codec_ == VideoCodecKind::H264) {
      if (size >= 7 && data[0] == 0x01 && !starts_with_annexb(data, size)) {
        // ISO/IEC 14496-15 avcC record.
        size_t pos = 5;
        const unsigned num_sps = data[pos++] & 0x1Fu;
        for (unsigned i = 0; i < num_sps && pos + 2 <= size; ++i) {
          const size_t len = (static_cast<size_t>(data[pos]) << 8u) | data[pos + 1];
          pos += 2;
          if (pos + len > size) break;
          changed |= ingest_nalu(data + pos, len, nullptr);
          pos += len;
        }
        if (pos < size) {
          const unsigned num_pps = data[pos++];
          for (unsigned i = 0; i < num_pps && pos + 2 <= size; ++i) {
            const size_t len = (static_cast<size_t>(data[pos]) << 8u) | data[pos + 1];
            pos += 2;
            if (pos + len > size) break;
            changed |= ingest_nalu(data + pos, len, nullptr);
            pos += len;
          }
        }
        return changed;
      }
    } else if (codec_ == VideoCodecKind::Hevc) {
      if (size >= 23 && data[0] == 0x01 && !starts_with_annexb(data, size)) {
        // ISO/IEC 14496-15 hvcC record.
        size_t pos = 22;
        const unsigned num_arrays = data[pos++];
        for (unsigned a = 0; a < num_arrays && pos + 3 <= size; ++a) {
          pos += 1;  // array_completeness + NAL_unit_type
          const unsigned num_nalus =
              (static_cast<unsigned>(data[pos]) << 8u) | data[pos + 1];
          pos += 2;
          for (unsigned i = 0; i < num_nalus && pos + 2 <= size; ++i) {
            const size_t len =
                (static_cast<size_t>(data[pos]) << 8u) | data[pos + 1];
            pos += 2;
            if (pos + len > size) break;
            changed |= ingest_nalu(data + pos, len, nullptr);
            pos += len;
          }
        }
        return changed;
      }
    }
    for_each_annexb_nalu(data, size, [&](const uint8_t *nal, size_t len) {
      changed |= ingest_nalu(nal, len, nullptr);
    });
    return changed;
  }

  PacketScan ingest_packet(const uint8_t *data, size_t size) {
    PacketScan scan;
    if (!data || size == 0) return scan;
    if (codec_ != VideoCodecKind::H264 && codec_ != VideoCodecKind::Hevc) {
      return scan;
    }
    const VideoDimensions before_dims = dimensions();
    scan.is_annexb = for_each_annexb_nalu(
        data, size, [&](const uint8_t *nal, size_t len) {
          if (ingest_nalu(nal, len, &scan)) {
            scan.params_changed = true;
            inband_params_seen_ = true;
          }
        });
    const VideoDimensions after_dims = dimensions();
    if (after_dims.valid() && before_dims != after_dims) {
      scan.dimensions_changed = true;
    }
    return scan;
  }

 private:
  static bool starts_with_annexb(const uint8_t *data, size_t size) {
    if (size >= 4 && data[0] == 0x00 && data[1] == 0x00 && data[2] == 0x00 &&
        data[3] == 0x01) {
      return true;
    }
    return size >= 3 && data[0] == 0x00 && data[1] == 0x00 && data[2] == 0x01;
  }

  static bool replace_if_different(std::vector<uint8_t> &dst,
                                   const uint8_t *nal, size_t len) {
    if (dst.size() == len &&
        (len == 0 || std::equal(dst.begin(), dst.end(), nal))) {
      return false;
    }
    dst.assign(nal, nal + len);
    return true;
  }

  bool ingest_nalu(const uint8_t *nal, size_t len, PacketScan *scan) {
    if (!nal || len == 0) return false;
    if (codec_ == VideoCodecKind::H264) {
      const uint8_t nal_type = nal[0] & 0x1Fu;
      if (nal_type == 7u) {
        const VideoDimensions parsed = parse_h264_sps_dimensions(nal, len);
        if (parsed.valid()) {
          sps_dims_ = parsed;
        }
        return replace_if_different(sps_, nal, len);
      }
      if (nal_type == 8u) {
        return replace_if_different(pps_, nal, len);
      }
      if (scan) {
        if (nal_type == 5u) {
          scan->has_vcl = true;
          scan->is_idr = true;
        } else if (nal_type >= 1u && nal_type <= 4u) {
          scan->has_vcl = true;
        }
      }
      return false;
    }
    if (codec_ == VideoCodecKind::Hevc) {
      if (len < 2) return false;
      const uint8_t nal_type = (nal[0] >> 1u) & 0x3Fu;
      if (nal_type == 32u) {
        return replace_if_different(vps_, nal, len);
      }
      if (nal_type == 33u) {
        const VideoDimensions parsed = parse_hevc_sps_dimensions(nal, len);
        if (parsed.valid()) {
          sps_dims_ = parsed;
        }
        return replace_if_different(sps_, nal, len);
      }
      if (nal_type == 34u) {
        return replace_if_different(pps_, nal, len);
      }
      if (scan) {
        if (nal_type == 19u || nal_type == 20u || nal_type == 21u) {
          scan->has_vcl = true;
          scan->is_idr = true;
        } else if (nal_type <= 31u) {
          scan->has_vcl = true;
        }
      }
      return false;
    }
    return false;
  }

  VideoCodecKind codec_ = VideoCodecKind::Unknown;
  VideoDimensions sps_dims_;
  VideoDimensions fallback_dims_;
  std::vector<uint8_t> vps_;
  std::vector<uint8_t> sps_;
  std::vector<uint8_t> pps_;
  bool inband_params_seen_ = false;
};

struct AdtsAudioParams {
  int sample_rate = 0;
  int channels = 0;
  std::array<uint8_t, 2> asc{};
  bool valid = false;
};

// Parses a 7-byte MPEG-4 ADTS header into sample rate, channel count, and
// 2-byte AudioSpecificConfig (ASC) extradata.
inline AdtsAudioParams parse_adts_header(const uint8_t *data, size_t size) {
  static constexpr int kSampleRates[13] = {
      96000, 88200, 64000, 48000, 44100, 32000, 24000,
      22050, 16000, 12000, 11025, 8000,  7350};
  if (!data || size < 7 || data[0] != 0xFF || (data[1] & 0xF0) != 0xF0) {
    return {};
  }
  const unsigned profile = (data[2] >> 6u) & 0x03u;  // object_type - 1
  const unsigned freq_index = (data[2] >> 2u) & 0x0Fu;
  const unsigned chan_cfg =
      ((data[2] & 0x01u) << 2u) | ((data[3] >> 6u) & 0x03u);
  if (freq_index >= 13u || chan_cfg == 0u || chan_cfg > 7u) {
    return {};
  }
  const int channels = (chan_cfg == 7u) ? 8 : static_cast<int>(chan_cfg);
  const unsigned object_type = profile + 1u;
  AdtsAudioParams out;
  out.sample_rate = kSampleRates[freq_index];
  out.channels = channels;
  out.asc[0] = static_cast<uint8_t>(((object_type & 0x1Fu) << 3u) |
                                    ((freq_index >> 1u) & 0x07u));
  out.asc[1] = static_cast<uint8_t>(((freq_index & 0x01u) << 7u) |
                                    ((chan_cfg & 0x0Fu) << 3u));
  out.valid = true;
  return out;
}

// Exponential backoff for ISO container open/write failures so a bad header
// or unwritable disk never retries per packet or leaves empty files behind.
class IsoOpenBackoff {
 public:
  static constexpr int64_t kInitialDelayNs = 2'000'000'000LL;  // 2 s
  static constexpr int64_t kMaxDelayNs = 30'000'000'000LL;     // 30 s

  void reset() {
    failures_ = 0;
    next_retry_ns_ = 0;
  }

  bool can_attempt(int64_t now_ns) const {
    return failures_ == 0 || now_ns >= next_retry_ns_;
  }

  int64_t record_failure(int64_t now_ns) {
    ++failures_;
    const unsigned shift = static_cast<unsigned>(std::min(failures_ - 1, 4));
    const int64_t delay = std::min(kInitialDelayNs << shift, kMaxDelayNs);
    next_retry_ns_ = now_ns + delay;
    return delay;
  }

  int failures() const { return failures_; }

 private:
  int failures_ = 0;
  int64_t next_retry_ns_ = 0;
};

}  // namespace openstream::iso
