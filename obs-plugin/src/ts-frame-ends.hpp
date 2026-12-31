#pragma once

#include <algorithm>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <vector>

namespace openstream {

// Marks where each video frame of an MPEG-TS ends.
//
// A video frame does not carry its length, so FFmpeg only passes it on when the
// next one starts: a whole frame later. But a frame rarely fills its last TS
// packet, and the padding there gives the end away. An empty start packet after
// it makes FFmpeg pass the frame on at once. A frame that happens to fill its
// last packet waits for the next one, as before.
class TsFrameEnds {
 public:
  static constexpr std::size_t kPacket = 188;

  // Appends the stream to out. Input may be cut anywhere.
  void process(const uint8_t *data, std::size_t size, std::vector<uint8_t> &out) {
    while (size > 0) {
      const std::size_t take = std::min(size, kPacket - held_);
      std::memcpy(packet_ + held_, data, take);
      held_ += take;
      data += take;
      size -= take;
      if (packet_[0] != 0x47) {  // Not aligned; leave that to FFmpeg.
        out.insert(out.end(), packet_, packet_ + held_);
        held_ = 0;
      } else if (held_ == kPacket) {
        held_ = 0;
        packet(out);
      }
    }
  }

 private:
  void packet(std::vector<uint8_t> &out) {
    const int pid = (packet_[1] & 0x1f) << 8 | packet_[2];
    if (packet_[1] & 0x80) {  // Damaged, so nothing in it can be trusted.
      out.insert(out.end(), packet_, packet_ + kPacket);
      return;
    }
    const bool adaptation = packet_[3] & 0x20, payload = packet_[3] & 0x10, start = packet_[1] & 0x40;
    const std::size_t at = 4 + (adaptation ? 1 + packet_[4] : 0);
    if (start && payload && at < kPacket) find_video(packet_ + at, kPacket - at);
    if (pid == video_pid_) packet_[3] = static_cast<uint8_t>((packet_[3] & 0xf0) | ((packet_[3] + added_) & 0x0f));
    out.insert(out.end(), packet_, packet_ + kPacket);
    if (pid != video_pid_ || !payload || !adaptation || !padded()) return;
    ++added_;
    static constexpr uint8_t kEmptyPes[] = {0, 0, 1, 0xe0, 0, 0, 0x80, 0, 0};
    uint8_t end[kPacket];
    std::memset(end, 0xff, sizeof end);
    end[0] = 0x47;
    end[1] = static_cast<uint8_t>(0x40 | pid >> 8);
    end[2] = static_cast<uint8_t>(pid);
    end[3] = static_cast<uint8_t>(0x30 | ((packet_[3] + 1) & 0x0f));
    end[4] = kPacket - 5 - sizeof kEmptyPes;
    end[5] = 0;
    std::memcpy(end + kPacket - sizeof kEmptyPes, kEmptyPes, sizeof kEmptyPes);
    out.insert(out.end(), end, end + kPacket);
  }

  bool padded() const {
    const std::size_t length = packet_[4];
    if (length == 0) return true;
    if (length >= kPacket - 5) return false;  // No payload left.
    const uint8_t flags = packet_[5];
    if (flags & 0x03) return false;  // Private data or an extension, which may be any length.
    return length > 1u + (flags & 0x10 ? 6u : 0u) + (flags & 0x08 ? 6u : 0u) + (flags & 0x04 ? 1u : 0u);
  }

  // Learns the video PID from its first frame.
  void find_video(const uint8_t *data, std::size_t size) {
    if (size >= 4 && data[0] == 0 && data[1] == 0 && data[2] == 1 && (data[3] & 0xf0) == 0xe0)
      video_pid_ = (packet_[1] & 0x1f) << 8 | packet_[2];
  }

  uint8_t packet_[kPacket];
  std::size_t held_ = 0;
  int video_pid_ = -1;
  int added_ = 0;
};

}  // namespace openstream
