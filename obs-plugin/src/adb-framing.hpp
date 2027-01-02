#pragma once

#include <array>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <optional>
#include <string>
#include <string_view>
#include <vector>

namespace openstream::adb {

// Framed, authenticated MPEG-TS over loopback TCP (OSADB1).
// Both Android (sender) and OBS (receiver) enforce identical bounds and framing.
inline constexpr std::array<uint8_t, 6> kHandshakeMagic = {'O', 'S', 'A', 'D', 'B', '1'};
inline constexpr uint8_t kProtocolVersion = 1;
inline constexpr size_t kHandshakeHeaderBytes = 10;  // 6 magic + 1 ver + 1 flags + 2 tokenLen
inline constexpr size_t kAuthReplyBytes = 4;         // 'O','K',ver,0 or 'E','R',ver,code
inline constexpr size_t kFrameHeaderBytes = 8;       // 1 type + 1 flags + 2 reserved + 4 length

inline constexpr size_t kMinTokenBytes = 32;
inline constexpr size_t kMaxTokenBytes = 256;
inline constexpr size_t kMaxFrameBytes = 4 * 1024 * 1024;  // 4 MiB hard cap per frame
inline constexpr size_t kMpegTsPacketSize = 188;

inline constexpr uint8_t kFrameTypeMedia = 0x01;
inline constexpr uint8_t kFrameTypeHeartbeat = 0x02;

inline constexpr uint8_t kFrameFlagKeyframe = 0x01;
inline constexpr uint8_t kFrameFlagAudio = 0x02;

inline constexpr uint8_t kAuthStatusOk = 0x00;
inline constexpr uint8_t kAuthStatusUnauthorized = 0x01;

inline constexpr int kDefaultAdbControlPort = 9101;
inline constexpr int kDefaultAdbMediaPort = 9102;

inline uint16_t read_be16(const uint8_t *p) {
  return static_cast<uint16_t>((static_cast<uint16_t>(p[0]) << 8u) | p[1]);
}

inline uint32_t read_be32(const uint8_t *p) {
  return (static_cast<uint32_t>(p[0]) << 24u) |
         (static_cast<uint32_t>(p[1]) << 16u) |
         (static_cast<uint32_t>(p[2]) << 8u) |
         static_cast<uint32_t>(p[3]);
}

inline void write_be16(uint8_t *p, uint16_t v) {
  p[0] = static_cast<uint8_t>((v >> 8u) & 0xffu);
  p[1] = static_cast<uint8_t>(v & 0xffu);
}

inline void write_be32(uint8_t *p, uint32_t v) {
  p[0] = static_cast<uint8_t>((v >> 24u) & 0xffu);
  p[1] = static_cast<uint8_t>((v >> 16u) & 0xffu);
  p[2] = static_cast<uint8_t>((v >> 8u) & 0xffu);
  p[3] = static_cast<uint8_t>(v & 0xffu);
}

inline bool constant_time_equals(std::string_view a, std::string_view b) {
  if (a.size() != b.size()) return false;
  uint8_t diff = 0;
  for (size_t i = 0; i < a.size(); ++i) {
    diff |= static_cast<uint8_t>(a[i]) ^ static_cast<uint8_t>(b[i]);
  }
  return diff == 0;
}

inline bool build_auth_handshake(std::string_view token, std::vector<uint8_t> &out) {
  if (token.size() < kMinTokenBytes || token.size() > kMaxTokenBytes) {
    return false;
  }
  out.resize(kHandshakeHeaderBytes + token.size());
  std::memcpy(out.data(), kHandshakeMagic.data(), kHandshakeMagic.size());
  out[6] = kProtocolVersion;
  out[7] = 0x00;
  write_be16(out.data() + 8, static_cast<uint16_t>(token.size()));
  std::memcpy(out.data() + kHandshakeHeaderBytes, token.data(), token.size());
  return true;
}

enum class AuthReplyStatus {
  Ok,
  Unauthorized,
  Malformed,
};

inline AuthReplyStatus parse_auth_reply(const uint8_t *data, size_t size) {
  if (!data || size != kAuthReplyBytes) return AuthReplyStatus::Malformed;
  if (data[0] == 'O' && data[1] == 'K' && data[2] == kProtocolVersion &&
      data[3] == kAuthStatusOk) {
    return AuthReplyStatus::Ok;
  }
  if (data[0] == 'E' && data[1] == 'R' && data[2] == kProtocolVersion) {
    return AuthReplyStatus::Unauthorized;
  }
  return AuthReplyStatus::Malformed;
}

inline std::array<uint8_t, kAuthReplyBytes> build_auth_reply(bool ok) {
  if (ok) {
    return {'O', 'K', kProtocolVersion, kAuthStatusOk};
  }
  return {'E', 'R', kProtocolVersion, kAuthStatusUnauthorized};
}

struct FrameHeader {
  uint8_t type = 0;
  uint8_t flags = 0;
  uint32_t length = 0;
};

inline bool validate_frame_header(const FrameHeader &header) {
  if (header.type == kFrameTypeHeartbeat) {
    return header.length == 0;
  }
  if (header.type == kFrameTypeMedia) {
    return header.length > 0 &&
           header.length <= kMaxFrameBytes &&
           (header.length % kMpegTsPacketSize) == 0;
  }
  return false;
}

inline bool encode_frame(uint8_t type, uint8_t flags, const uint8_t *payload, size_t length,
                         std::vector<uint8_t> &out) {
  FrameHeader header{type, flags, static_cast<uint32_t>(length)};
  if (length > kMaxFrameBytes || !validate_frame_header(header)) {
    return false;
  }
  if (length > 0 && !payload) return false;
  const size_t base = out.size();
  out.resize(base + kFrameHeaderBytes + length);
  out[base + 0] = type;
  out[base + 1] = flags;
  out[base + 2] = 0;
  out[base + 3] = 0;
  write_be32(out.data() + base + 4, static_cast<uint32_t>(length));
  if (length > 0) {
    std::memcpy(out.data() + base + kFrameHeaderBytes, payload, length);
  }
  return true;
}

enum class ParseResult {
  NeedMore,
  FrameReady,
  ProtocolError,
};

// Streaming, bounded frame parser that handles arbitrary partial reads without
// unbounded memory growth.
class FrameParser {
 public:
  void reset() {
    header_filled_ = 0;
    in_payload_ = false;
    current_header_ = {};
    payload_.clear();
  }

  // Feeds up to [size] bytes from [data]. On FrameReady, [consumed] holds the
  // exact number of bytes consumed from [data], and [out_header]/[out_payload]
  // contain the decoded frame. Call again with remaining bytes.
  ParseResult feed(const uint8_t *data, size_t size, size_t &consumed,
                   FrameHeader &out_header, std::vector<uint8_t> &out_payload) {
    consumed = 0;
    if (size == 0) return ParseResult::NeedMore;
    if (!data) return ParseResult::ProtocolError;

    while (consumed < size) {
      if (!in_payload_) {
        const size_t need = kFrameHeaderBytes - header_filled_;
        const size_t take = (size - consumed < need) ? (size - consumed) : need;
        std::memcpy(header_buf_.data() + header_filled_, data + consumed, take);
        header_filled_ += take;
        consumed += take;
        if (header_filled_ < kFrameHeaderBytes) {
          return ParseResult::NeedMore;
        }
        current_header_.type = header_buf_[0];
        current_header_.flags = header_buf_[1];
        // Bytes 2..3 are reserved and must be zero.
        if (header_buf_[2] != 0 || header_buf_[3] != 0) {
          reset();
          return ParseResult::ProtocolError;
        }
        current_header_.length = read_be32(header_buf_.data() + 4);
        if (!validate_frame_header(current_header_)) {
          reset();
          return ParseResult::ProtocolError;
        }
        header_filled_ = 0;
        if (current_header_.length == 0) {
          out_header = current_header_;
          out_payload.clear();
          return ParseResult::FrameReady;
        }
        payload_.clear();
        payload_.reserve(current_header_.length);
        in_payload_ = true;
      }

      const size_t need = current_header_.length - payload_.size();
      const size_t take = (size - consumed < need) ? (size - consumed) : need;
      payload_.insert(payload_.end(), data + consumed, data + consumed + take);
      consumed += take;
      if (payload_.size() == current_header_.length) {
        out_header = current_header_;
        out_payload.swap(payload_);
        payload_.clear();
        in_payload_ = false;
        return ParseResult::FrameReady;
      }
    }
    return ParseResult::NeedMore;
  }

 private:
  std::array<uint8_t, kFrameHeaderBytes> header_buf_{};
  size_t header_filled_ = 0;
  bool in_payload_ = false;
  FrameHeader current_header_{};
  std::vector<uint8_t> payload_;
};

}  // namespace openstream::adb
