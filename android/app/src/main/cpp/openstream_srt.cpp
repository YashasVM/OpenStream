#include <jni.h>

#include <android/log.h>
#include <android/multinetwork.h>

#include <algorithm>
#include <array>
#include <atomic>
#include <charconv>
#include <chrono>
#include <condition_variable>
#include <cstdlib>
#include <cstdint>
#include <cstring>
#include <deque>
#include <map>
#include <mutex>
#include <optional>
#include <string>
#include <thread>
#include <utility>
#include <vector>

#if OPENSTREAM_HAVE_LIBSRT
#include <arpa/inet.h>
#include <cerrno>
#include <netdb.h>
#include <net/if.h>
#include <netinet/tcp.h>
#include <sys/socket.h>
#include <unistd.h>

#include <srt/srt.h>
#endif

namespace {

constexpr const char *kTag = "OpenStreamSRT";
constexpr int kMinSrtLatencyMs = 40;
constexpr int kMaxSrtLatencyMs = 1000;
constexpr int kListenerAcceptPollMs = 100;
constexpr int kMediaCodecBufferFlagKeyFrame = 1;
constexpr int kMediaCodecBufferFlagCodecConfig = 2;
constexpr int kAudioSampleRate = 48000;
constexpr int kAudioChannelCount = 1;

void logInfo(const char *message) {
  __android_log_print(ANDROID_LOG_INFO, kTag, "%s", message);
}

void logError(const char *message) {
  __android_log_print(ANDROID_LOG_ERROR, kTag, "%s", message);
}

enum class VideoCodec {
  Avc,
  Hevc,
};

std::optional<VideoCodec> parseCodec(const std::string &mime) {
  if (mime == "video/avc") {
    return VideoCodec::Avc;
  }
  if (mime == "video/hevc") {
    return VideoCodec::Hevc;
  }
  return std::nullopt;
}

uint32_t crc32Mpeg(const uint8_t *data, size_t size) {
  uint32_t crc = 0xffffffffu;
  for (size_t i = 0; i < size; ++i) {
    crc ^= static_cast<uint32_t>(data[i]) << 24u;
    for (int bit = 0; bit < 8; ++bit) {
      crc = (crc & 0x80000000u) ? (crc << 1u) ^ 0x04c11db7u : crc << 1u;
    }
  }
  return crc;
}

void append16(std::vector<uint8_t> &out, uint16_t value) {
  out.push_back(static_cast<uint8_t>((value >> 8u) & 0xffu));
  out.push_back(static_cast<uint8_t>(value & 0xffu));
}

void append32(std::vector<uint8_t> &out, uint32_t value) {
  out.push_back(static_cast<uint8_t>((value >> 24u) & 0xffu));
  out.push_back(static_cast<uint8_t>((value >> 16u) & 0xffu));
  out.push_back(static_cast<uint8_t>((value >> 8u) & 0xffu));
  out.push_back(static_cast<uint8_t>(value & 0xffu));
}

void appendPts(std::vector<uint8_t> &out, uint8_t prefix, uint64_t pts90k) {
  const uint64_t pts = pts90k & ((1ull << 33u) - 1u);
  out.push_back(static_cast<uint8_t>((prefix << 4u) | (((pts >> 30u) & 0x07u) << 1u) | 1u));
  out.push_back(static_cast<uint8_t>((pts >> 22u) & 0xffu));
  out.push_back(static_cast<uint8_t>((((pts >> 15u) & 0x7fu) << 1u) | 1u));
  out.push_back(static_cast<uint8_t>((pts >> 7u) & 0xffu));
  out.push_back(static_cast<uint8_t>(((pts & 0x7fu) << 1u) | 1u));
}

void writePcr(uint8_t *out, uint64_t pts90k) {
  const uint64_t base = pts90k & ((1ull << 33u) - 1u);
  out[0] = static_cast<uint8_t>((base >> 25u) & 0xffu);
  out[1] = static_cast<uint8_t>((base >> 17u) & 0xffu);
  out[2] = static_cast<uint8_t>((base >> 9u) & 0xffu);
  out[3] = static_cast<uint8_t>((base >> 1u) & 0xffu);
  out[4] = static_cast<uint8_t>(((base & 0x01u) << 7u) | 0x7eu);
  out[5] = 0x00;
}

bool hasStartCode(const std::vector<uint8_t> &data, size_t offset) {
  if (offset + 4 <= data.size() && data[offset] == 0x00 && data[offset + 1] == 0x00 &&
      data[offset + 2] == 0x00 && data[offset + 3] == 0x01) {
    return true;
  }
  return offset + 3 <= data.size() && data[offset] == 0x00 && data[offset + 1] == 0x00 &&
         data[offset + 2] == 0x01;
}

std::vector<uint8_t> normalizeAnnexB(std::vector<uint8_t> input) {
  if (input.empty() || hasStartCode(input, 0)) {
    return input;
  }

  // Validate the complete access unit before changing any length prefixes.
  // Invalid input must retain its original bytes for the existing fallback.
  size_t offset = 0;
  while (offset + 4 <= input.size()) {
    const uint32_t nalSize = (static_cast<uint32_t>(input[offset]) << 24u) |
                             (static_cast<uint32_t>(input[offset + 1]) << 16u) |
                             (static_cast<uint32_t>(input[offset + 2]) << 8u) |
                             static_cast<uint32_t>(input[offset + 3]);
    offset += 4;
    if (nalSize == 0 || nalSize > input.size() - offset) {
      return input;
    }
    offset += nalSize;
  }
  if (offset != input.size()) {
    return input;
  }

  // Four-byte NAL lengths and Annex B start codes occupy the same space.
  offset = 0;
  while (offset < input.size()) {
    const uint32_t nalSize = (static_cast<uint32_t>(input[offset]) << 24u) |
                             (static_cast<uint32_t>(input[offset + 1]) << 16u) |
                             (static_cast<uint32_t>(input[offset + 2]) << 8u) |
                             static_cast<uint32_t>(input[offset + 3]);
    input[offset] = 0;
    input[offset + 1] = 0;
    input[offset + 2] = 0;
    input[offset + 3] = 1;
    offset += 4 + nalSize;
  }
  return input;
}

int aacSampleRateIndex(int sampleRate) {
  switch (sampleRate) {
    case 96000: return 0;
    case 88200: return 1;
    case 64000: return 2;
    case 48000: return 3;
    case 44100: return 4;
    case 32000: return 5;
    case 24000: return 6;
    case 22050: return 7;
    case 16000: return 8;
    case 12000: return 9;
    case 11025: return 10;
    case 8000: return 11;
    case 7350: return 12;
    default: return 4;
  }
}

struct AacAdtsConfig {
  int profile = 1;
  int sampleRateIndex = aacSampleRateIndex(kAudioSampleRate);
  int channelConfig = kAudioChannelCount;
};

AacAdtsConfig parseAacConfig(const std::vector<uint8_t> &audioSpecificConfig) {
  AacAdtsConfig config;
  if (audioSpecificConfig.size() < 2) {
    return config;
  }

  const int audioObjectType = (audioSpecificConfig[0] >> 3) & 0x1f;
  const int sampleRateIndex =
      ((audioSpecificConfig[0] & 0x07) << 1) | ((audioSpecificConfig[1] >> 7) & 0x01);
  const int channelConfig = (audioSpecificConfig[1] >> 3) & 0x0f;
  if (audioObjectType > 0) {
    config.profile = std::clamp(audioObjectType - 1, 0, 3);
  }
  if (sampleRateIndex >= 0 && sampleRateIndex <= 12) {
    config.sampleRateIndex = sampleRateIndex;
  }
  if (channelConfig > 0 && channelConfig <= 7) {
    config.channelConfig = channelConfig;
  }
  return config;
}

bool hasAdtsHeader(const std::vector<uint8_t> &accessUnit) {
  return accessUnit.size() >= 2 && accessUnit[0] == 0xff && (accessUnit[1] & 0xf0) == 0xf0;
}

std::vector<uint8_t> makeAdtsFrame(const std::vector<uint8_t> &accessUnit,
                                   const std::vector<uint8_t> &audioSpecificConfig) {
  if (hasAdtsHeader(accessUnit)) {
    return accessUnit;
  }

  const AacAdtsConfig config = parseAacConfig(audioSpecificConfig);
  const size_t frameLength = accessUnit.size() + 7;
  std::vector<uint8_t> frame;
  frame.reserve(frameLength);
  frame.push_back(0xff);
  frame.push_back(0xf1);
  frame.push_back(static_cast<uint8_t>(((config.profile & 0x03) << 6) |
                                       ((config.sampleRateIndex & 0x0f) << 2) |
                                       ((config.channelConfig >> 2) & 0x01)));
  frame.push_back(static_cast<uint8_t>(((config.channelConfig & 0x03) << 6) |
                                       ((frameLength >> 11u) & 0x03u)));
  frame.push_back(static_cast<uint8_t>((frameLength >> 3u) & 0xffu));
  frame.push_back(static_cast<uint8_t>(((frameLength & 0x07u) << 5u) | 0x1fu));
  frame.push_back(0xfc);
  frame.insert(frame.end(), accessUnit.begin(), accessUnit.end());
  return frame;
}

class MpegTsMuxer {
 public:
  explicit MpegTsMuxer(VideoCodec codec, bool audioOnly = false)
      : codec_(codec), audioOnly_(audioOnly) {
    buildStaticTables();
  }

  void setAudioOnly(bool audioOnly) {
    if (audioOnly_ == audioOnly) {
      return;
    }
    audioOnly_ = audioOnly;
    pmtVersion_ = static_cast<uint8_t>((pmtVersion_ + 1u) & 0x1fu);
    forceTables_ = true;
    pmtDirty_ = true;
  }

  bool isAudioOnly() const { return audioOnly_; }

  std::vector<uint8_t> muxAccessUnit(const std::vector<uint8_t> &accessUnit,
                                     int64_t presentationTimeUs,
                                     bool keyFrame,
                                     const std::vector<uint8_t> *prefixConfig = nullptr) {
    if (audioOnly_) {
      setAudioOnly(false);
    }
    const size_t prefixSize = prefixConfig ? prefixConfig->size() : 0;
    std::array<uint8_t, 64> seiBuf{};
    const size_t seiSize =
        presentationTimeUs > 0
            ? buildCaptureTimestampSei(seiBuf.data(),
                                       codec_,
                                       static_cast<uint64_t>(presentationTimeUs),
                                       static_cast<uint32_t>(packetIndex_),
                                       keyFrame ? 1u : 0u)
            : 0;
    const size_t elementarySize = prefixSize + seiSize + accessUnit.size();
    std::array<uint8_t, 14> pesHeader{};
    const uint64_t pts = pts90k(presentationTimeUs);
    const size_t pesPayloadLength = elementarySize + 8;
    const uint16_t packetLength =
        pesPayloadLength > 0xffff ? 0 : static_cast<uint16_t>(pesPayloadLength);
    pesHeader[0] = 0x00;
    pesHeader[1] = 0x00;
    pesHeader[2] = 0x01;
    pesHeader[3] = 0xe0;
    pesHeader[4] = static_cast<uint8_t>((packetLength >> 8u) & 0xffu);
    pesHeader[5] = static_cast<uint8_t>(packetLength & 0xffu);
    pesHeader[6] = 0x80;
    pesHeader[7] = 0x80;
    pesHeader[8] = 0x05;
    writePtsBytes(&pesHeader[9], 0x02, pts);
    std::vector<uint8_t> output;
    output.reserve(estimatePacketizedSize(pesHeader.size() + elementarySize + 8) + kTableBytes);
    if (forceTables_ || keyFrame || packetIndex_ % 30 == 0) {
      writePat(output);
      writePmt(output);
      forceTables_ = false;
    }

    std::array<Segment, 4> segments{};
    size_t segmentCount = 0;
    segments[segmentCount++] = Segment{pesHeader.data(), pesHeader.size()};
    if (prefixSize > 0) {
      segments[segmentCount++] = Segment{prefixConfig->data(), prefixSize};
    }
    if (seiSize > 0) {
      segments[segmentCount++] = Segment{seiBuf.data(), seiSize};
    }
    if (!accessUnit.empty()) {
      segments[segmentCount++] = Segment{accessUnit.data(), accessUnit.size()};
    }
    packetizeSegments(output, kVideoPid, segments.data(), segmentCount, true, pts, keyFrame);
    ++packetIndex_;
    return output;
  }

  void reset() {
    continuity_.clear();
    forceTables_ = true;
    packetIndex_ = 0;
    audioPacketIndex_ = 0;
  }

 private:
  static constexpr uint16_t kProgramNumber = 1;
  static constexpr uint16_t kPmtPid = 0x100;
  static constexpr uint16_t kVideoPid = 0x101;
  static constexpr uint16_t kAudioPid = 0x102;
  static constexpr size_t kTableBytes = 188 * 2;

  // Builds a standards-compliant H.264 (NAL 6) or HEVC (NAL 39 PREFIX_SEI)
  // user_data_unregistered SEI NAL carrying the exact Camera2 CLOCK_BOOTTIME
  // capture timestamp for ±2 ms OBS multi-cam & external-mic phase alignment.
  static size_t buildCaptureTimestampSei(uint8_t *out,
                                         VideoCodec codec,
                                         uint64_t captureTimeUs,
                                         uint32_t sequence,
                                         uint32_t flags) {
    constexpr std::array<uint8_t, 16> kUuid = {
        'O', 'P', 'E', 'N', 'S', 'T', 'R', 'E',
        'A', 'M', 'T', 'S', 'V', '1', 0x00, 0x01,
    };
    std::array<uint8_t, 35> rbsp{};
    size_t r = 0;
    rbsp[r++] = 0x05;  // SEI payloadType: user_data_unregistered
    rbsp[r++] = 32;    // payloadSize: 16-byte UUID + 8-byte ts + 4-byte seq + 4-byte flags
    for (uint8_t b : kUuid) rbsp[r++] = b;
    for (int shift = 56; shift >= 0; shift -= 8) {
      rbsp[r++] = static_cast<uint8_t>((captureTimeUs >> static_cast<unsigned>(shift)) & 0xffu);
    }
    for (int shift = 24; shift >= 0; shift -= 8) {
      rbsp[r++] = static_cast<uint8_t>((sequence >> static_cast<unsigned>(shift)) & 0xffu);
    }
    for (int shift = 24; shift >= 0; shift -= 8) {
      rbsp[r++] = static_cast<uint8_t>((flags >> static_cast<unsigned>(shift)) & 0xffu);
    }
    rbsp[r++] = 0x80;  // RBSP trailing stop bit

    size_t n = 0;
    out[n++] = 0x00;
    out[n++] = 0x00;
    out[n++] = 0x00;
    out[n++] = 0x01;
    if (codec == VideoCodec::Hevc) {
      out[n++] = 0x4e;  // PREFIX_SEI_NUT (39 << 1)
      out[n++] = 0x01;  // nuh_layer_id=0, nuh_temporal_id_plus1=1
    } else {
      out[n++] = 0x06;  // H.264 SEI
    }
    int zeroRun = 0;
    for (size_t i = 0; i < r; ++i) {
      const uint8_t b = rbsp[i];
      if (zeroRun >= 2 && b <= 0x03) {
        out[n++] = 0x03;  // Emulation prevention three byte
        zeroRun = 0;
      }
      out[n++] = b;
      zeroRun = (b == 0x00) ? (zeroRun + 1) : 0;
    }
    return n;
  }

  uint8_t nextContinuity(uint16_t pid) {
    uint8_t &counter = continuity_[pid];
    const uint8_t value = counter & 0x0fu;
    counter = static_cast<uint8_t>((counter + 1u) & 0x0fu);
    return value;
  }

  uint8_t streamType() const {
    return codec_ == VideoCodec::Hevc ? 0x24 : 0x1b;
  }

  static uint64_t pts90k(int64_t presentationTimeUs) {
    return presentationTimeUs <= 0 ? 0 : static_cast<uint64_t>(presentationTimeUs) * 90ull / 1000ull;
  }

  static size_t estimatePacketizedSize(size_t payloadSize) {
    return ((payloadSize + 183) / 184) * 188;
  }

  void buildStaticTables() {
    patPayload_.clear();
    patPayload_.reserve(18);
    patPayload_.push_back(0x00);  // pointer field
    std::vector<uint8_t> patSection;
    patSection.reserve(17);
    patSection.push_back(0x00);
    append16(patSection, 0xb000 | 13);
    append16(patSection, 0x0001);
    patSection.push_back(0xc1);
    patSection.push_back(0x00);
    patSection.push_back(0x00);
    append16(patSection, kProgramNumber);
    append16(patSection, 0xe000 | kPmtPid);
    append32(patSection, crc32Mpeg(patSection.data(), patSection.size()));
    patPayload_.insert(patPayload_.end(), patSection.begin(), patSection.end());
    pmtDirty_ = true;
  }

  void writePat(std::vector<uint8_t> &output) {
    packetizePayload(output, 0x0000, patPayload_, true, std::nullopt);
  }

  void writePmt(std::vector<uint8_t> &output) {
    if (pmtDirty_ || pmtPayload_.empty()) {
      const uint16_t sectionLength = audioOnly_ ? 18 : 23;
      const uint16_t pcrPid = audioOnly_ ? kAudioPid : kVideoPid;
      pmtPayload_.clear();
      pmtPayload_.reserve(static_cast<size_t>(sectionLength) + 4);
      pmtPayload_.push_back(0x00);  // pointer field
      std::vector<uint8_t> pmtSection;
      pmtSection.reserve(static_cast<size_t>(sectionLength) + 3);
      pmtSection.push_back(0x02);
      append16(pmtSection, static_cast<uint16_t>(0xb000u | sectionLength));
      append16(pmtSection, kProgramNumber);
      pmtSection.push_back(static_cast<uint8_t>(0xc1u | ((pmtVersion_ & 0x1fu) << 1u)));
      pmtSection.push_back(0x00);
      pmtSection.push_back(0x00);
      append16(pmtSection, static_cast<uint16_t>(0xe000u | pcrPid));
      append16(pmtSection, 0xf000);
      if (!audioOnly_) {
        pmtSection.push_back(streamType());
        append16(pmtSection, 0xe000 | kVideoPid);
        append16(pmtSection, 0xf000);
      }
      pmtSection.push_back(0x0f);
      append16(pmtSection, 0xe000 | kAudioPid);
      append16(pmtSection, 0xf000);
      append32(pmtSection, crc32Mpeg(pmtSection.data(), pmtSection.size()));
      pmtPayload_.insert(pmtPayload_.end(), pmtSection.begin(), pmtSection.end());
      pmtDirty_ = false;
    }
    packetizePayload(output, kPmtPid, pmtPayload_, true, std::nullopt);
  }

  struct Segment {
    const uint8_t *data;
    size_t size;
  };

  static void writePtsBytes(uint8_t *out, uint8_t prefix, uint64_t pts90k) {
    const uint64_t pts = pts90k & ((1ull << 33u) - 1u);
    out[0] = static_cast<uint8_t>((prefix << 4u) | (((pts >> 30u) & 0x07u) << 1u) | 1u);
    out[1] = static_cast<uint8_t>((pts >> 22u) & 0xffu);
    out[2] = static_cast<uint8_t>((((pts >> 15u) & 0x7fu) << 1u) | 1u);
    out[3] = static_cast<uint8_t>((pts >> 7u) & 0xffu);
    out[4] = static_cast<uint8_t>(((pts & 0x7fu) << 1u) | 1u);
  }

  void packetizeSegments(std::vector<uint8_t> &output,
                         uint16_t pid,
                         const Segment *segments,
                         size_t segmentCount,
                         bool payloadUnitStart,
                         std::optional<uint64_t> pcr90k,
                         bool randomAccess = false) {
    size_t totalSize = 0;
    for (size_t i = 0; i < segmentCount; ++i) {
      totalSize += segments[i].size;
    }
    size_t consumed = 0;
    size_t segIndex = 0;
    size_t segOffset = 0;
    bool first = true;
    while (consumed < totalSize) {
      const size_t packetBase = output.size();
      output.resize(packetBase + 188, 0xff);
      uint8_t *packet = output.data() + packetBase;
      packet[0] = 0x47;
      packet[1] = static_cast<uint8_t>(((payloadUnitStart && first) ? 0x40 : 0x00) | ((pid >> 8u) & 0x1fu));
      packet[2] = static_cast<uint8_t>(pid & 0xffu);

      const bool includePcr = first && pcr90k.has_value();
      const bool includeRai = first && randomAccess;
      const size_t remaining = totalSize - consumed;
      const size_t minAdaptationBody = includePcr ? 7 : (includeRai ? 1 : 0);
      const size_t maxPayloadWithMinAdaptation =
          188 - 4 - (minAdaptationBody == 0 ? 0 : 1 + minAdaptationBody);
      size_t chunk = std::min(remaining, maxPayloadWithMinAdaptation);
      bool hasAdaptation = includePcr || includeRai || chunk < remaining || chunk < 184;
      if (!includePcr && !includeRai && remaining >= 184) {
        hasAdaptation = false;
        chunk = 184;
      }

      packet[3] = static_cast<uint8_t>((hasAdaptation ? 0x30 : 0x10) | nextContinuity(pid));
      size_t payloadOffset = 4;
      if (hasAdaptation) {
        const size_t adaptationLength = 188 - 4 - 1 - chunk;
        packet[payloadOffset++] = static_cast<uint8_t>(adaptationLength);
        if (adaptationLength > 0) {
          uint8_t flags = 0x00;
          if (includePcr) flags |= 0x10;
          if (includeRai) flags |= 0x40;
          packet[payloadOffset++] = flags;
          if (includePcr) {
            writePcr(&packet[payloadOffset], *pcr90k);
            payloadOffset += 6;
          }
          payloadOffset = 188 - chunk;
        }
      }

      size_t toCopy = chunk;
      while (toCopy > 0 && segIndex < segmentCount) {
        const size_t avail = segments[segIndex].size - segOffset;
        const size_t take = std::min(toCopy, avail);
        std::copy_n(segments[segIndex].data + segOffset, take, packet + payloadOffset);
        payloadOffset += take;
        segOffset += take;
        toCopy -= take;
        if (segOffset == segments[segIndex].size) {
          ++segIndex;
          segOffset = 0;
        }
      }
      consumed += chunk;
      first = false;
    }
  }

  void packetizePayload(std::vector<uint8_t> &output,
                        uint16_t pid,
                        const std::vector<uint8_t> &payload,
                        bool payloadUnitStart,
                        std::optional<uint64_t> pcr90k,
                        bool randomAccess = false) {
    const Segment segment{payload.data(), payload.size()};
    packetizeSegments(output, pid, &segment, 1, payloadUnitStart, pcr90k, randomAccess);
  }

  VideoCodec codec_;
  bool audioOnly_ = false;
  uint8_t pmtVersion_ = 0;
  std::vector<uint8_t> patPayload_;
  std::vector<uint8_t> pmtPayload_;
  bool pmtDirty_ = true;
  std::map<uint16_t, uint8_t> continuity_;
  bool forceTables_ = true;
  uint64_t packetIndex_ = 0;
  uint64_t audioPacketIndex_ = 0;

 public:
  std::vector<uint8_t> muxAudioAccessUnit(const std::vector<uint8_t> &accessUnit,
                                           const std::vector<uint8_t> &audioSpecificConfig,
                                           int64_t presentationTimeUs) {
    std::vector<uint8_t> output;
    output.reserve(estimatePacketizedSize(accessUnit.size() + 32) + kTableBytes);
    const uint64_t tableInterval = audioOnly_ ? 25 : 50;
    if (forceTables_ || audioPacketIndex_ % tableInterval == 0) {
      writePat(output);
      writePmt(output);
      forceTables_ = false;
    }

    const std::vector<uint8_t> adtsFrame = makeAdtsFrame(accessUnit, audioSpecificConfig);

    std::vector<uint8_t> pes;
    const uint64_t pts = pts90k(presentationTimeUs);
    const size_t pesPayloadLength = adtsFrame.size() + 8;
    const uint16_t packetLength = pesPayloadLength > 0xffff ? 0 : static_cast<uint16_t>(pesPayloadLength);
    pes.reserve(adtsFrame.size() + 19);
    pes.insert(pes.end(), {0x00, 0x00, 0x01, 0xc0});
    append16(pes, packetLength);
    pes.push_back(0x80);
    pes.push_back(0x80);
    pes.push_back(0x05);
    appendPts(pes, 0x02, pts);
    pes.insert(pes.end(), adtsFrame.begin(), adtsFrame.end());

    const std::optional<uint64_t> pcr = audioOnly_ ? std::optional<uint64_t>(pts) : std::nullopt;
    packetizePayload(output, kAudioPid, pes, true, pcr);
    ++audioPacketIndex_;
    return output;
  }
};

struct SrtUrl {
  std::string host;
  std::string port;
  uint16_t portNumber = 0;
  int latencyMs = 120;
  bool irl = false;
  std::optional<std::string> streamId;
  std::optional<std::string> passphrase;
  int pbkeylen = 16;
  std::string localAddress;
  std::string localInterface;
  std::string requiredPeer;
  // Android network that reaches OBS when it is not the default one.
  uint64_t networkHandle = 0;
  // Feature #4: Native libsrt 1.5.7 multi-path bonding (Wi-Fi + 5G/LTE).
  std::string bondingMode;
  std::string backupAddress;
  std::string backupHost;
  std::string backupPort;
};

std::optional<std::string> percentDecode(const std::string &value) {
  std::string decoded;
  for (size_t i = 0; i < value.size(); ++i) {
    char byte = value[i];
    if (byte == '%') {
      if (i + 2 >= value.size()) return std::nullopt;
      unsigned int hex = 0;
      const auto result = std::from_chars(value.data() + i + 1, value.data() + i + 3, hex, 16);
      if (result.ec != std::errc{} || result.ptr != value.data() + i + 3) return std::nullopt;
      byte = static_cast<char>(hex);
      i += 2;
    }
    if (byte == '\0') return std::nullopt;
    decoded.push_back(byte); // A literal '+' is not a form-encoded space.
  }
  return decoded;
}

std::optional<SrtUrl> parseSrtUrl(const std::string &url) {
  constexpr const char *scheme = "srt://";
  if (url.rfind(scheme, 0) != 0) {
    return std::nullopt;
  }

  const size_t authorityStart = std::strlen(scheme);
  const size_t queryStart = url.find('?', authorityStart);
  const std::string authority = url.substr(authorityStart, queryStart - authorityStart);
  const size_t colon = authority.rfind(':');
  if (colon == std::string::npos || colon == 0 || colon + 1 >= authority.size()) {
    return std::nullopt;
  }

  SrtUrl parsed;
  parsed.host = authority.substr(0, colon);
  parsed.port = authority.substr(colon + 1);
  if (parsed.host.size() >= 2 && parsed.host.front() == '[' && parsed.host.back() == ']') {
    parsed.host = parsed.host.substr(1, parsed.host.size() - 2);
  }
  unsigned int portNumber = 0;
  const auto portResult = std::from_chars(
      parsed.port.data(), parsed.port.data() + parsed.port.size(), portNumber);
  if (portResult.ec != std::errc{} ||
      portResult.ptr != parsed.port.data() + parsed.port.size() ||
      portNumber == 0 || portNumber > 65535) {
    return std::nullopt;
  }
  parsed.portNumber = static_cast<uint16_t>(portNumber);

  if (queryStart != std::string::npos) {
    const std::string query = url.substr(queryStart + 1);
    // Detect the opt-in before applying stricter IRL validation. OBS URLs keep
    // their original permissive parser, defaults, and 80–200 ms latency clamp.
    std::vector<std::pair<std::string, std::string>> options;
    size_t start = 0;
    while (start < query.size()) {
      const size_t end = query.find('&', start);
      const std::string part = query.substr(start, end == std::string::npos ? end : end - start);
      const size_t equals = part.find('=');
      if (!part.empty()) {
        const std::string key = part.substr(0, equals);
        const std::string value = equals == std::string::npos ? "" : part.substr(equals + 1);
        options.emplace_back(key, value);
        if (key == "irl" && percentDecode(value) == std::optional<std::string>("1")) parsed.irl = true;
      }
      if (end == std::string::npos) break;
      start = end + 1;
    }
    if (parsed.irl) {
      parsed.latencyMs = 2000;
      std::map<std::string, std::string> values;
      for (const auto &[key, rawValue] : options) {
        if (key != "irl" && key != "mode" && key != "latency" && key != "streamid" &&
            key != "passphrase" && key != "pbkeylen") return std::nullopt;
        const auto value = percentDecode(rawValue);
        if (!value || !values.emplace(key, *value).second) return std::nullopt;
      }
      if (values["irl"] != "1" ||
          (values.count("mode") && values["mode"] != "caller")) return std::nullopt;
      for (const char *key : {"latency", "pbkeylen"}) {
        const auto entry = values.find(key);
        if (entry == values.end()) continue;
        const std::string &value = entry->second;
        int number = 0;
        const auto result = std::from_chars(value.data(), value.data() + value.size(), number);
        if (result.ec != std::errc{} || result.ptr != value.data() + value.size()) return std::nullopt;
        if (std::strcmp(key, "latency") == 0) parsed.latencyMs = std::clamp(number, 500, 5000);
        else parsed.pbkeylen = number;
      }
      if (parsed.pbkeylen != 16 && parsed.pbkeylen != 24 && parsed.pbkeylen != 32) return std::nullopt;
      if (values.count("streamid")) {
        parsed.streamId = values["streamid"];
        if (parsed.streamId->size() > 512) return std::nullopt;
      }
      if (values.count("passphrase")) {
        parsed.passphrase = values["passphrase"];
        if (parsed.passphrase->size() < 10 || parsed.passphrase->size() > 79) return std::nullopt;
      }
      return parsed;
    }
    size_t offset = 0;
    while (offset < query.size()) {
      const size_t amp = query.find('&', offset);
      const std::string part = query.substr(offset, amp == std::string::npos ? std::string::npos : amp - offset);
      if (part.rfind("localif=", 0) == 0) parsed.localInterface = part.substr(8);
      if (part.rfind("peeraddr=", 0) == 0) parsed.requiredPeer = part.substr(9);
      if (part.rfind("localaddr=", 0) == 0) {
        parsed.localAddress = part.substr(10);
      }
      if (part.rfind("nethandle=", 0) == 0) {
        std::from_chars(part.data() + 10, part.data() + part.size(), parsed.networkHandle);
      }
      if (part.rfind("bonding=", 0) == 0) {
        const std::string mode = part.substr(8);
        if (mode == "backup" || mode == "broadcast") parsed.bondingMode = mode;
      }
      if (part.rfind("backupaddr=", 0) == 0) parsed.backupAddress = part.substr(11);
      if (part.rfind("backuphost=", 0) == 0) parsed.backupHost = part.substr(11);
      if (part.rfind("backupport=", 0) == 0) parsed.backupPort = part.substr(11);
      constexpr const char *latencyKey = "latency=";
      if (part.rfind(latencyKey, 0) == 0) {
        const std::string value = part.substr(std::strlen(latencyKey));
        int latency = 0;
        const auto latencyResult =
            std::from_chars(value.data(), value.data() + value.size(), latency);
        if (latencyResult.ec == std::errc{} &&
            latencyResult.ptr == value.data() + value.size()) {
          parsed.latencyMs = std::clamp(latency, kMinSrtLatencyMs, kMaxSrtLatencyMs);
        }
      }
      if (amp == std::string::npos) {
        break;
      }
      offset = amp + 1;
    }
  }

  return parsed;
}

#if OPENSTREAM_HAVE_LIBSRT
bool configureIrlSocket(SRTSOCKET socket, const SrtUrl &url, std::string &error) {
  const auto set = [&](SRT_SOCKOPT option, const void *value, int size, const char *name) {
    if (srt_setsockopt(socket, 0, option, value, size) == 0) return true;
    error = std::string("CONFIG: Could not set SRT ") + name;
    return false;
  };
  const int yes = 1, type = SRTT_LIVE, payload = 188 * 7, sendTimeout = 120;
  const int connectTimeout = 5000, idleTimeout = 10000;
  if (!set(SRTO_TRANSTYPE, &type, sizeof type, "transport type") ||
      !set(SRTO_SENDER, &yes, sizeof yes, "sender mode") ||
      !set(SRTO_PAYLOADSIZE, &payload, sizeof payload, "payload size") ||
      !set(SRTO_SNDTIMEO, &sendTimeout, sizeof sendTimeout, "send timeout") ||
      !set(SRTO_TLPKTDROP, &yes, sizeof yes, "late packet dropping") ||
      !set(SRTO_CONNTIMEO, &connectTimeout, sizeof connectTimeout, "connect timeout") ||
      !set(SRTO_PEERIDLETIMEO, &idleTimeout, sizeof idleTimeout, "peer idle timeout") ||
      !set(SRTO_LATENCY, &url.latencyMs, sizeof url.latencyMs, "latency") ||
      !set(SRTO_PEERLATENCY, &url.latencyMs, sizeof url.latencyMs, "peer latency")) return false;
  if (url.streamId && !set(SRTO_STREAMID, url.streamId->data(),
                          static_cast<int>(url.streamId->size()), "stream ID")) return false;
  // The parser already bounds pbkeylen and passphrase length, so a failure here
  // means this libsrt build lacks encryption support (SRT_ENABLE_ENCRYPTION).
  if (url.passphrase &&
      (srt_setsockopt(socket, 0, SRTO_PBKEYLEN, &url.pbkeylen, sizeof url.pbkeylen) != 0 ||
       srt_setsockopt(socket, 0, SRTO_PASSPHRASE, url.passphrase->data(),
                      static_cast<int>(url.passphrase->size())) != 0)) {
    error = "CONFIG: SRT passphrase encryption is not supported by this build";
    return false;
  }
  return true;
}

std::string irlConnectFailure(int rejectReason) {
  const std::string suffix = " (reject reason " + std::to_string(rejectReason) + ")";
  if (rejectReason == SRT_REJ_BADSECRET || rejectReason == SRT_REJ_UNSECURE)
    return "AUTH: SRT passphrase rejected" + suffix;
  if (rejectReason == SRT_REJ_PEER || rejectReason == 1401 || rejectReason == 1403 || rejectReason >= 2000)
    return "AUTH: SRT publishing rejected; check stream ID and credentials" + suffix;
  if (rejectReason == SRT_REJ_VERSION || rejectReason == SRT_REJ_MESSAGEAPI ||
      rejectReason == SRT_REJ_CONGESTION || rejectReason == SRT_REJ_FILTER ||
      rejectReason == SRT_REJ_GROUP || (rejectReason >= 1000 && rejectReason < 1500 && rejectReason != 1402))
    return "CONFIG: SRT ingest options rejected" + suffix;
  return "TRANSIENT: SRT connection failed or timed out" + suffix;
}
#endif

class NativeSender {
 public:
  NativeSender() {
    sendWorker_ = std::thread(&NativeSender::runSendWorker, this);
  }

  void initializeRuntime() {
#if OPENSTREAM_HAVE_LIBSRT
    srtStarted_ = srt_startup() == 0;
    if (!srtStarted_) {
      logError("libsrt startup failed");
    }
#endif
  }

  ~NativeSender() {
    stopSendWorker();
    disconnect();
#if OPENSTREAM_HAVE_LIBSRT
    if (srtStarted_) {
      srt_cleanup();
      srtStarted_ = false;
    }
#endif
  }

  void advanceLifecycleGeneration(uint64_t generation) {
#if OPENSTREAM_HAVE_LIBSRT
    std::lock_guard<std::mutex> lock(socketMutex_);
    lifecycleGeneration_ = generation;
#else
    (void)generation;
#endif
  }

#if OPENSTREAM_HAVE_LIBSRT
  struct BondingApi {
    SRTSOCKET (*createGroup)(SRT_GROUP_TYPE) = nullptr;
    int (*connectGroup)(SRTSOCKET, SRT_SOCKGROUPCONFIG *, int) = nullptr;
    SRT_SOCKGROUPCONFIG (*prepareEndpoint)(const sockaddr *, const sockaddr *, int) = nullptr;
    bool available() const {
      return createGroup != nullptr && connectGroup != nullptr && prepareEndpoint != nullptr;
    }
  };

  void setBondingApi(BondingApi api) {
    std::lock_guard<std::mutex> lock(socketMutex_);
    bondingApi_ = api;
  }
#endif

  bool connect(const std::string &url, uint64_t expectedLifecycleGeneration) {
#if OPENSTREAM_HAVE_LIBSRT
    // Every native side effect of this attempt is scoped to its lifecycle and
    // to the socket it publishes. A cancelled attempt can still be running
    // here (blocked in DNS or srt_connect) after a replacement attempt from
    // another client installed its own socket; it must never tear that down.
    if (!disconnectLifecycle(expectedLifecycleGeneration)) {
      return false;
    }
    setConnectErrorForLifecycle(expectedLifecycleGeneration, "TRANSIENT: SRT connection failed");
    const auto parsed = parseSrtUrl(url);
    if (!parsed) {
      setConnectErrorForLifecycle(expectedLifecycleGeneration, "CONFIG: Invalid SRT publish URL");
      logError("Invalid SRT URL");
      return false;
    }
    if (!srtStarted_) {
      setConnectErrorForLifecycle(expectedLifecycleGeneration, "CONFIG: libsrt runtime unavailable");
      logError("libsrt runtime is unavailable");
      return false;
    }

    // Feature #4: Attempt native libsrt 1.5.7 multi-path group bonding
    // (SRT_GTYPE_BACKUP / SRT_GTYPE_BROADCAST) when requested and supported.
    // Falls back gracefully to single-socket caller if peer lacks groupconnect.
    if (!parsed->irl && !parsed->bondingMode.empty() &&
        connectBondedGroup(*parsed, expectedLifecycleGeneration)) {
      return true;
    }

    const SRTSOCKET socket = srt_create_socket();
    if (socket == SRT_INVALID_SOCK) {
      logError("Could not create SRT socket");
      return false;
    }
    // From here on, disconnect() cancels this attempt by taking and closing
    // the published socket, after which the attempt owns nothing.
    const uint64_t attempt = setSocketForLifecycle(socket, expectedLifecycleGeneration);
    if (attempt == 0) {
      srt_close(socket);
      return false;
    }

    if (parsed->irl) {
      std::string error;
      if (!configureIrlSocket(socket, *parsed, error)) {
        setConnectErrorForLifecycle(expectedLifecycleGeneration, error);
        releaseAttemptSocket(socket, attempt);
        return false;
      }
      tuneWirelessSrtSocket(socket, true);
    } else {
    int yes = 1;
    int transportType = SRTT_LIVE;
    int payloadSize = 188 * 7;
    int sendTimeoutMs = 200;
    int tooLatePacketDrop = 1;
    int connectTimeoutMs = 2000;
    int peerIdleTimeoutMs = 4000;
    srt_setsockopt(socket, 0, SRTO_TRANSTYPE, &transportType, sizeof transportType);
    srt_setsockopt(socket, 0, SRTO_SENDER, &yes, sizeof yes);
    srt_setsockopt(socket, 0, SRTO_PAYLOADSIZE, &payloadSize, sizeof payloadSize);
    srt_setsockopt(socket, 0, SRTO_SNDTIMEO, &sendTimeoutMs, sizeof sendTimeoutMs);
    srt_setsockopt(socket, 0, SRTO_TLPKTDROP, &tooLatePacketDrop, sizeof tooLatePacketDrop);
    srt_setsockopt(socket, 0, SRTO_CONNTIMEO, &connectTimeoutMs, sizeof connectTimeoutMs);
    srt_setsockopt(socket, 0, SRTO_PEERIDLETIMEO, &peerIdleTimeoutMs, sizeof peerIdleTimeoutMs);
    const int latency = parsed->latencyMs;
    srt_setsockopt(socket, 0, SRTO_LATENCY, &latency, sizeof latency);
    srt_setsockopt(socket, 0, SRTO_PEERLATENCY, &latency, sizeof latency);
    tuneWirelessSrtSocket(socket, false);
    }

    if (parsed->localAddress.empty() &&
        (!parsed->localInterface.empty() || !parsed->requiredPeer.empty())) {
      releaseAttemptSocket(socket, attempt);
      return false;
    }
    if (!parsed->requiredPeer.empty() && parsed->host != parsed->requiredPeer) {
      releaseAttemptSocket(socket, attempt);
      return false;
    }
    if (!parsed->localAddress.empty()) {
      sockaddr_in local{};
      local.sin_family = AF_INET;
      if (inet_pton(AF_INET, parsed->localAddress.c_str(), &local.sin_addr) != 1 ||
          !bindRouteSocket(socket, *parsed, local)) {
        logError("Could not bind SRT caller to required wired address");
        releaseAttemptSocket(socket, attempt);
        return false;
      }
    } else if (parsed->networkHandle != 0) {
      sockaddr_in local{};
      local.sin_family = AF_INET;
      bindNetworkSocket(socket, *parsed, local);
    }

    addrinfo hints{};
    hints.ai_family = AF_UNSPEC;
    hints.ai_socktype = SOCK_DGRAM;
    addrinfo *result = nullptr;
    if (getaddrinfo(parsed->host.c_str(), parsed->port.c_str(), &hints, &result) != 0) {
      logError("Could not resolve SRT host");
      releaseAttemptSocket(socket, attempt);
      return false;
    }

    // Resolution cannot be interrupted, and a cancelled srt_connect returns
    // quickly once disconnect() closed the socket; stop before the next
    // address instead of retrying on a socket this attempt no longer owns.
    bool connected = false;
    for (addrinfo *candidate = result; candidate != nullptr; candidate = candidate->ai_next) {
      if (!ownsAttemptSocket(socket, attempt)) break;
      if (srt_connect(socket, candidate->ai_addr, static_cast<int>(candidate->ai_addrlen)) == 0) {
        connected = true;
        break;
      }
    }
    freeaddrinfo(result);

    if (!connected) {
      if (parsed->irl) {
        int rejectReason = SRT_REJ_UNKNOWN;
        if (releaseAttemptSocket(socket, attempt, &rejectReason)) {
          setConnectErrorForLifecycle(expectedLifecycleGeneration, irlConnectFailure(rejectReason));
        }
        return false;
      }
      __android_log_print(ANDROID_LOG_ERROR, kTag, "SRT connect failed: %s", srt_getlasterror_str());
      releaseAttemptSocket(socket, attempt);
      return false;
    }

    // A connect that completed just as it was cancelled has already lost its
    // socket to disconnect(), which closed it.
    if (!ownsAttemptSocket(socket, attempt)) {
      return false;
    }
    if (!verifyLocalAddress(parsed->localAddress)) {
      logError("SRT did not retain the required wired source address");
      releaseAttemptSocket(socket, attempt);
      return false;
    }
    // Store hot-standby backup route (e.g. pre-warmed 5G/LTE interface) so if
    // the primary Wi-Fi link dies on a single-socket peer (standard FFmpeg OBS),
    // sendNow() can fail over immediately without waiting for OS route teardown.
    {
      std::lock_guard<std::mutex> lock(socketMutex_);
      if (!ownsAttemptSocketLocked(socket, attempt)) {
        return false;
      }
      if (!parsed->irl && !parsed->bondingMode.empty() &&
          (!parsed->backupAddress.empty() || !parsed->backupHost.empty() || !parsed->backupPort.empty())) {
        hotBackupRoute_ = *parsed;
        hotBackupAttempted_ = false;
      } else {
        hotBackupRoute_.reset();
        hotBackupAttempted_ = false;
      }
    }
    return true;
#else
    (void)url;
    setConnectError("CONFIG: Native SRT library built without libsrt");
    logError("openstream_srt was built without libsrt. Rebuild with OPENSTREAM_ENABLE_LIBSRT=ON.");
    return false;
#endif
  }

  std::string connectError() {
    std::lock_guard<std::mutex> lock(connectErrorMutex_);
    return connectError_;
  }

  std::array<jlong, 5> publisherStats() {
    std::array<jlong, 5> result{};
#if OPENSTREAM_HAVE_LIBSRT
    {
      std::lock_guard<std::mutex> lock(socketMutex_);
      SRT_TRACEBSTATS perf{};
      if (socket_ != SRT_INVALID_SOCK && srt_bistats(socket_, &perf, 0, 1) == 0) {
        result[0] = static_cast<jlong>(perf.byteSentUniqueTotal);
        result[1] = perf.pktSndDropTotal;
        result[2] = perf.pktSndBuf;
        result[3] = perf.msSndBuf;
      }
    }
    std::lock_guard<std::mutex> lock(sendQueueMutex_);
    result[4] = static_cast<jlong>(sendQueue_.size());
#endif
    return result;
  }

  bool listen(const std::string &url, uint64_t expectedLifecycleGeneration) {
#if OPENSTREAM_HAVE_LIBSRT
    if (url.rfind("adb://127.0.0.1:", 0) == 0) {
      const size_t qpos = url.find("?token=");
      if (qpos == std::string::npos) return false;
      const std::string portStr = url.substr(16, qpos - 16);
      const std::string tokenStr = url.substr(qpos + 7);
      int adbPort = 0;
      const auto pr = std::from_chars(portStr.data(), portStr.data() + portStr.size(), adbPort);
      if (pr.ec != std::errc{} || pr.ptr != portStr.data() + portStr.size()) return false;
      return listenTcpLoopback(adbPort, tokenStr, expectedLifecycleGeneration);
    }
    if (!disconnectLifecycle(expectedLifecycleGeneration)) return false;
    const auto parsed = parseSrtUrl(url);
    if (!parsed) {
      logError("Invalid SRT listener URL");
      return false;
    }
    if (!srtStarted_) {
      logError("libsrt runtime is unavailable");
      return false;
    }

    const SRTSOCKET listenerSocket = srt_create_socket();
    if (listenerSocket == SRT_INVALID_SOCK) {
      logError("Could not create SRT listener socket");
      return false;
    }
    if (!setListenerSocketForLifecycle(listenerSocket, expectedLifecycleGeneration)) {
      srt_close(listenerSocket);
      return false;
    }

    int yes = 1;
    int transportType = SRTT_LIVE;
    int payloadSize = 188 * 7;
    int sendTimeoutMs = 200;
    int tooLatePacketDrop = 1;
    int peerIdleTimeoutMs = 4000;
    const int latency = parsed->latencyMs;
    srt_setsockopt(listenerSocket, 0, SRTO_TRANSTYPE, &transportType, sizeof transportType);
    srt_setsockopt(listenerSocket, 0, SRTO_SENDER, &yes, sizeof yes);
    srt_setsockopt(listenerSocket, 0, SRTO_REUSEADDR, &yes, sizeof yes);
    srt_setsockopt(listenerSocket, 0, SRTO_PAYLOADSIZE, &payloadSize, sizeof payloadSize);
    srt_setsockopt(listenerSocket, 0, SRTO_SNDTIMEO, &sendTimeoutMs, sizeof sendTimeoutMs);
    srt_setsockopt(listenerSocket, 0, SRTO_TLPKTDROP, &tooLatePacketDrop, sizeof tooLatePacketDrop);
    srt_setsockopt(listenerSocket, 0, SRTO_PEERIDLETIMEO, &peerIdleTimeoutMs, sizeof peerIdleTimeoutMs);
    srt_setsockopt(listenerSocket, 0, SRTO_LATENCY, &latency, sizeof latency);
    srt_setsockopt(listenerSocket, 0, SRTO_PEERLATENCY, &latency, sizeof latency);
    tuneWirelessSrtSocket(listenerSocket, false);
    // Keep accept nonblocking. Cancellation is observed through a short epoll
    // wait, and the thread that owns this listener closes it after leaving the
    // wait. Closing it from disconnect() while srt_accept() is blocked can
    // race libsrt's internal accept state and crash in CUDTUnited::accept.
    int receiveSync = 0;
    srt_setsockopt(listenerSocket, 0, SRTO_RCVSYN, &receiveSync, sizeof receiveSync);

    sockaddr_in address{};
    address.sin_family = AF_INET;
    address.sin_port = htons(parsed->portNumber);
    address.sin_addr.s_addr = INADDR_ANY;
    if (!parsed->localAddress.empty() &&
        inet_pton(AF_INET, parsed->localAddress.c_str(), &address.sin_addr) != 1) {
      closeListenerSocket(listenerSocket);
      return false;
    }

    // libsrt keeps a closed listener's UDP socket for about a second, and a new
    // bind to the same port silently reuses it. After a network change that
    // would leave the listener answering OBS over the old network for good.
    const std::string route = parsed->localAddress + "|" + parsed->localInterface + "|" +
                              std::to_string(parsed->networkHandle);
    if (route != listenerRoute() && !waitForPortRelease(address, expectedLifecycleGeneration)) {
      closeListenerSocket(listenerSocket);
      return false;
    }
    if (!bindRouteSocket(listenerSocket, *parsed, address)) {
      __android_log_print(ANDROID_LOG_ERROR, kTag, "SRT bind failed: %s", srt_getlasterror_str());
      closeListenerSocket(listenerSocket);
      return false;
    }
    setListenerRoute(route);
    if (srt_listen(listenerSocket, 1) == SRT_ERROR) {
      __android_log_print(ANDROID_LOG_ERROR, kTag, "SRT listen failed: %s", srt_getlasterror_str());
      closeListenerSocket(listenerSocket);
      return false;
    }

    const int epoll = srt_epoll_create();
    if (epoll == SRT_ERROR) {
      logError("Could not create SRT listener poller");
      closeListenerSocket(listenerSocket);
      return false;
    }
    const int listenerEvents = SRT_EPOLL_IN;
    if (srt_epoll_add_usock(epoll, listenerSocket, &listenerEvents) == SRT_ERROR) {
      logError("Could not register SRT listener with poller");
      srt_epoll_release(epoll);
      closeListenerSocket(listenerSocket);
      return false;
    }

    __android_log_print(ANDROID_LOG_INFO, kTag, "Waiting for OBS caller on SRT port %s", parsed->port.c_str());
    SRTSOCKET acceptedSocket = SRT_INVALID_SOCK;
    bool cancelled = false;
    while (isLifecycleCurrent(expectedLifecycleGeneration)) {
      SRT_EPOLL_EVENT event{};
      const int ready = srt_epoll_uwait(epoll, &event, 1, kListenerAcceptPollMs);
      if (ready == 0) continue;
      if (ready == SRT_ERROR) {
        if (isLifecycleCurrent(expectedLifecycleGeneration)) {
          __android_log_print(ANDROID_LOG_ERROR, kTag, "SRT listener poll failed: %s", srt_getlasterror_str());
        } else {
          cancelled = true;
        }
        break;
      }
      if (!isLifecycleCurrent(expectedLifecycleGeneration)) {
        cancelled = true;
        break;
      }

      sockaddr_storage peer{};
      int peer_len = sizeof(peer);
      acceptedSocket = srt_accept(listenerSocket, reinterpret_cast<sockaddr *>(&peer), &peer_len);
      if (acceptedSocket != SRT_INVALID_SOCK) {
        in_addr required{};
        if (!parsed->requiredPeer.empty() &&
            (inet_pton(AF_INET, parsed->requiredPeer.c_str(), &required) != 1 ||
             peer.ss_family != AF_INET ||
             reinterpret_cast<sockaddr_in *>(&peer)->sin_addr.s_addr != required.s_addr)) {
          srt_close(acceptedSocket);
          acceptedSocket = SRT_INVALID_SOCK;
          continue;
        }
        break;
      }

      int systemError = 0;
      const int acceptError = srt_getlasterror(&systemError);
      if (acceptError != SRT_EASYNCRCV) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "SRT accept failed: %s", srt_getlasterror_str());
        break;
      }
    }
    srt_epoll_remove_usock(epoll, listenerSocket);
    srt_epoll_release(epoll);
    closeListenerSocket(listenerSocket);
    if (acceptedSocket == SRT_INVALID_SOCK) {
      if (!cancelled && isLifecycleCurrent(expectedLifecycleGeneration)) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "SRT accept failed: %s", srt_getlasterror_str());
      }
      return false;
    }
    if (!isLifecycleCurrent(expectedLifecycleGeneration)) {
      srt_close(acceptedSocket);
      return false;
    }
    if (!verifySocketLocalAddress(acceptedSocket, parsed->localAddress)) {
      logError("SRT did not retain the required wired source address");
      srt_close(acceptedSocket);
      return false;
    }
    srt_setsockopt(acceptedSocket, 0, SRTO_SNDTIMEO, &sendTimeoutMs, sizeof sendTimeoutMs);
    srt_setsockopt(acceptedSocket, 0, SRTO_TLPKTDROP, &tooLatePacketDrop, sizeof tooLatePacketDrop);
    srt_setsockopt(acceptedSocket, 0, SRTO_PEERIDLETIMEO, &peerIdleTimeoutMs, sizeof peerIdleTimeoutMs);
    tuneWirelessSrtSocket(acceptedSocket, false);
    if (!setSocketForLifecycle(acceptedSocket, expectedLifecycleGeneration)) {
      srt_close(acceptedSocket);
      return false;
    }
    logInfo("OBS connected to Android SRT listener");
    return true;
#else
    (void)url;
    logError("openstream_srt was built without libsrt. Rebuild with OPENSTREAM_ENABLE_LIBSRT=ON.");
    return false;
#endif
  }

  // Framed, authenticated loopback-only TCP listener (OSADB1) for wired USB ADB transport.
  // Binds strictly to 127.0.0.1 and requires constant-time reservation token auth before media.
  bool listenTcpLoopback(int port,
                         const std::string &expectedToken,
                         uint64_t expectedLifecycleGeneration) {
#if OPENSTREAM_HAVE_LIBSRT
    if (!disconnectLifecycle(expectedLifecycleGeneration)) return false;
    if (port < 1 || port > 65535 || expectedToken.size() < 32 || expectedToken.size() > 256) {
      logError("Invalid ADB TCP listener parameters");
      return false;
    }

    const int listener = ::socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
    if (listener < 0) {
      logError("Could not create ADB TCP listener socket");
      return false;
    }
    int yes = 1;
    setsockopt(listener, SOL_SOCKET, SO_REUSEADDR, &yes, sizeof(yes));
    timeval acceptTimeout{};
    acceptTimeout.tv_sec = 0;
    acceptTimeout.tv_usec = kListenerAcceptPollMs * 1000;
    setsockopt(listener, SOL_SOCKET, SO_RCVTIMEO, &acceptTimeout, sizeof(acceptTimeout));

    // Strictly bind 127.0.0.1 only (never INADDR_ANY).
    sockaddr_in bindAddr{};
    bindAddr.sin_family = AF_INET;
    bindAddr.sin_port = htons(static_cast<uint16_t>(port));
    inet_pton(AF_INET, "127.0.0.1", &bindAddr.sin_addr);
    if (::bind(listener, reinterpret_cast<sockaddr *>(&bindAddr), sizeof(bindAddr)) != 0 ||
        ::listen(listener, 2) != 0) {
      logError("Could not bind/listen on ADB loopback TCP port");
      ::close(listener);
      return false;
    }

    int accepted = -1;
    while (isLifecycleCurrent(expectedLifecycleGeneration)) {
      sockaddr_in peer{};
      socklen_t peerLen = sizeof(peer);
      const int client = ::accept(listener, reinterpret_cast<sockaddr *>(&peer), &peerLen);
      if (client < 0) continue;

      if (peer.sin_family != AF_INET || peer.sin_addr.s_addr != htonl(INADDR_LOOPBACK)) {
        ::close(client);
        continue;
      }

      timeval hsSlice{};
      hsSlice.tv_sec = 0;
      hsSlice.tv_usec = 100 * 1000;
      setsockopt(client, SOL_SOCKET, SO_RCVTIMEO, &hsSlice, sizeof(hsSlice));
      timeval hsSendTimeout{};
      hsSendTimeout.tv_sec = 1;
      setsockopt(client, SOL_SOCKET, SO_SNDTIMEO, &hsSendTimeout, sizeof(hsSendTimeout));
#ifdef TCP_NODELAY
      setsockopt(client, IPPROTO_TCP, TCP_NODELAY, &yes, sizeof(yes));
#endif
      if (!verifyAdbHandshake(client, expectedToken, expectedLifecycleGeneration)) {
        static constexpr uint8_t kRejectReply[4] = {'E', 'R', 1, 1};
        sendAllTcp(client, kRejectReply, sizeof(kRejectReply));
        ::close(client);
        continue;
      }
      static constexpr uint8_t kAcceptReply[4] = {'O', 'K', 1, 0};
      if (!sendAllTcp(client, kAcceptReply, sizeof(kAcceptReply))) {
        ::close(client);
        continue;
      }
      accepted = client;
      break;
    }
    ::close(listener);

    if (accepted < 0 || !isLifecycleCurrent(expectedLifecycleGeneration)) {
      if (accepted >= 0) ::close(accepted);
      return false;
    }

    int sndBuf = 512 * 1024;
    setsockopt(accepted, SOL_SOCKET, SO_SNDBUF, &sndBuf, sizeof(sndBuf));
    timeval sendTimeout{};
    sendTimeout.tv_sec = 0;
    sendTimeout.tv_usec = 500 * 1000;
    setsockopt(accepted, SOL_SOCKET, SO_SNDTIMEO, &sendTimeout, sizeof(sendTimeout));

    if (!setTcpSocketForLifecycle(accepted, expectedLifecycleGeneration)) {
      ::close(accepted);
      return false;
    }
    logInfo("OBS connected to Android ADB loopback TCP listener");
    return true;
#else
    (void)port;
    (void)expectedToken;
    (void)expectedLifecycleGeneration;
    return false;
#endif
  }

  std::optional<std::array<double, 12>> telemetry() {
#if OPENSTREAM_HAVE_LIBSRT
    // Keep socket ownership across bstats so teardown cannot close/reuse its ID.
    std::lock_guard<std::mutex> socketLock(socketMutex_);
    if (!healthy_.load(std::memory_order_acquire)) {
      return std::nullopt;
    }
    if (tcpSocket_ >= 0) {
      std::lock_guard<std::mutex> queueLock(sendQueueMutex_);
      return std::array<double, 12>{
          static_cast<double>(tcpSentPackets_.load(std::memory_order_relaxed)),
          0.0,
          0.0,
          1.0,
          0.0,
          static_cast<double>(sendQueueBytes_),
          0.0,
          0.0,
          0.0,
          0.0,
          static_cast<double>(droppedFrames_),
          waitingForKeyframe_ ? 1.0 : 0.0};
    }
    if (socket_ == SRT_INVALID_SOCK) {
      return std::nullopt;
    }
    SRT_TRACEBSTATS stats{};
    if (srt_bstats(socket_, &stats, 0) == SRT_ERROR) return std::nullopt;
    std::lock_guard<std::mutex> queueLock(sendQueueMutex_);
    return std::array<double, 12>{
        static_cast<double>(stats.pktSentTotal),
        static_cast<double>(stats.pktSndLossTotal),
        static_cast<double>(stats.pktRetransTotal),
        stats.msRTT,
        static_cast<double>(stats.msSndBuf),
        static_cast<double>(sendQueueBytes_),
        static_cast<double>(stats.pktSndBuf),
        stats.mbpsBandwidth,
        stats.mbpsSendRate,
        static_cast<double>(stats.pktSndDropTotal),
        static_cast<double>(droppedFrames_),
        waitingForKeyframe_ ? 1.0 : 0.0};
#else
    return std::nullopt;
#endif
  }

#if OPENSTREAM_HAVE_LIBSRT
  std::string listenerRoute() const {
    std::lock_guard<std::mutex> lock(socketMutex_);
    return listenerRoute_;
  }

  void setListenerRoute(const std::string &route) {
    std::lock_guard<std::mutex> lock(socketMutex_);
    listenerRoute_ = route;
  }

  // Returns false when the session was cancelled or the port never came free.
  bool waitForPortRelease(const sockaddr_in &address, uint64_t expectedLifecycleGeneration) {
    const auto deadline = std::chrono::steady_clock::now() +
                          std::chrono::seconds(5);
    while (isLifecycleCurrent(expectedLifecycleGeneration)) {
      const int probe = ::socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, IPPROTO_UDP);
      if (probe < 0) return false;
      const bool free =
          ::bind(probe, reinterpret_cast<const sockaddr *>(&address), sizeof(address)) == 0;
      ::close(probe);
      if (free) return isLifecycleCurrent(expectedLifecycleGeneration);
      if (std::chrono::steady_clock::now() >= deadline) {
        logError("SRT port is still in use after a network change");
        return false;
      }
      std::this_thread::sleep_for(std::chrono::milliseconds(20));
    }
    return false;
  }

  // Hotspots without internet are not the default network. Without this, replies
  // to OBS would leave over mobile data. Failure falls back to normal routing.
  bool bindNetworkSocket(int socket, const SrtUrl &url, const sockaddr_in &address) {
#ifdef __ANDROID__
    static_assert(sizeof(net_handle_t) == sizeof(url.networkHandle));
    if (url.networkHandle == 0) return false;
    const int udp = ::socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, IPPROTO_UDP);
    if (udp < 0) return false;
    if (android_setsocknetwork(url.networkHandle, udp) == 0 &&
        ::bind(udp, reinterpret_cast<const sockaddr *>(&address), sizeof(address)) == 0 &&
        srt_bind_acquire(socket, udp) != SRT_ERROR) return true;
    ::close(udp);
    logInfo("Could not use the selected network; using Android's default route");
#else
    // Host tests compile this file without Android networks.
    (void)socket, (void)url, (void)address;
#endif
    return false;
  }

  bool bindRouteSocket(int socket, const SrtUrl &url, const sockaddr_in &address) {
    if (url.localInterface.empty()) {
      return url.requiredPeer.empty() &&
          (bindNetworkSocket(socket, url, address) ||
           srt_bind(socket, reinterpret_cast<const sockaddr *>(&address), sizeof(address)) != SRT_ERROR);
    }
    if (url.localAddress.empty() || url.requiredPeer.empty() ||
        url.localInterface.size() >= IF_NAMESIZE ||
        url.localInterface.find_first_not_of("abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_.-") != std::string::npos) return false;
    const unsigned index = if_nametoindex(url.localInterface.c_str());
    if (!index) return false;
    const int udp = ::socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, IPPROTO_UDP);
    if (udp < 0) return false;
    // IP_UNICAST_IF constrains every UDP send to this NIC without CAP_NET_RAW.
    // SRT acquires this exact socket; losing the NIC cannot select Wi-Fi.
    const uint32_t networkIndex = htonl(index);
    if (setsockopt(udp, IPPROTO_IP, IP_UNICAST_IF, &networkIndex, sizeof(networkIndex)) != 0 ||
        ::bind(udp, reinterpret_cast<const sockaddr *>(&address), sizeof(address)) != 0) {
      ::close(udp);
      logError("Required USB route socket unavailable; refusing high mode");
      return false;
    }
    if (srt_bind_acquire(socket, udp) == SRT_ERROR) {
      ::close(udp);
      return false;
    }
    return true;
  }

  bool verifySocketLocalAddress(SRTSOCKET sock, const std::string &required) {
    if (required.empty()) return true;
    sockaddr_in actual{};
    int length = sizeof(actual);
    in_addr expected{};
    return sock != SRT_INVALID_SOCK &&
        inet_pton(AF_INET, required.c_str(), &expected) == 1 &&
        srt_getsockname(sock, reinterpret_cast<sockaddr *>(&actual), &length) == 0 &&
        actual.sin_family == AF_INET && actual.sin_addr.s_addr == expected.s_addr;
  }
#endif

  bool verifyLocalAddress(const std::string &required) {
#if OPENSTREAM_HAVE_LIBSRT
    if (required.empty()) return true;
    std::lock_guard<std::mutex> lock(socketMutex_);
    return verifySocketLocalAddress(socket_, required);
#else
    return required.empty();
#endif
  }

  bool sendNow(const std::vector<uint8_t> &inputBytes, uint64_t generation) {
#if OPENSTREAM_HAVE_LIBSRT
    std::lock_guard<std::mutex> ioLock(ioMutex_);
    if (generation != connectionGeneration_.load(std::memory_order_acquire)) {
      return true;
    }
    const int activeTcp = currentTcpSocket();
    if (activeTcp >= 0) {
      if (inputBytes.empty()) return true;
      if (coalesceGeneration_ != generation) {
        coalesceTail_.clear();
        coalesceGeneration_ = generation;
        wireContinuity_.clear();
      }
      sendScratch_ = inputBytes;
      for (size_t pos = 0; pos + 188 <= sendScratch_.size(); pos += 188) {
        if (sendScratch_[pos] == 0x47 && (sendScratch_[pos + 3] & 0x10u) != 0) {
          const uint16_t pid =
              static_cast<uint16_t>(((sendScratch_[pos + 1] & 0x1fu) << 8u) | sendScratch_[pos + 2]);
          uint8_t &cc = wireContinuity_[pid];
          sendScratch_[pos + 3] =
              static_cast<uint8_t>((sendScratch_[pos + 3] & 0xf0u) | (cc & 0x0fu));
          cc = static_cast<uint8_t>((cc + 1u) & 0x0fu);
        }
      }
      const uint32_t frameLen = static_cast<uint32_t>(sendScratch_.size());
      const uint8_t frameHeader[8] = {
          0x01, 0x00, 0x00, 0x00,
          static_cast<uint8_t>((frameLen >> 24u) & 0xffu),
          static_cast<uint8_t>((frameLen >> 16u) & 0xffu),
          static_cast<uint8_t>((frameLen >> 8u) & 0xffu),
          static_cast<uint8_t>(frameLen & 0xffu),
      };
      if (!sendAllTcp(activeTcp, frameHeader, sizeof(frameHeader)) ||
          !sendAllTcp(activeTcp, sendScratch_.data(), sendScratch_.size())) {
        logError("ADB loopback TCP send failed");
        return false;
      }
      tcpSentBytes_.fetch_add(sendScratch_.size(), std::memory_order_relaxed);
      tcpSentPackets_.fetch_add((sendScratch_.size() + 187) / 188, std::memory_order_relaxed);
      return true;
    }
    const SRTSOCKET socket = currentSocket();
    if (socket == SRT_INVALID_SOCK) {
      return false;
    }
    SRTSOCKET activeSocket = socket;
    if (coalesceGeneration_ != generation) {
      coalesceTail_.clear();
      coalesceGeneration_ = generation;
      wireContinuity_.clear();
    }
    // Coalesce partial TS tails (< 1316 B) across consecutive queued packets into
    // a reusable scratch buffer (zero per-frame heap allocation on steady state).
    sendScratch_.clear();
    if (!coalesceTail_.empty()) {
      sendScratch_.insert(sendScratch_.end(), coalesceTail_.begin(), coalesceTail_.end());
      coalesceTail_.clear();
    }
    sendScratch_.insert(sendScratch_.end(), inputBytes.begin(), inputBytes.end());
    std::vector<uint8_t> &bytes = sendScratch_;
    constexpr size_t kChunkSize = 188 * 7;
    constexpr int kMaxConsecutiveSendTimeouts = 4;
    size_t offset = 0;
    int transientTimeouts = 0;
    while (offset < bytes.size()) {
      if (generation != connectionGeneration_.load(std::memory_order_acquire)) {
        return true;
      }
      const size_t remaining = bytes.size() - offset;
      if (transientTimeouts == 0 && remaining < kChunkSize && hasQueuedForGeneration(generation)) {
        coalesceTail_.assign(bytes.begin() + static_cast<std::ptrdiff_t>(offset), bytes.end());
        return true;
      }
      const size_t chunk = std::min(kChunkSize, remaining);
      // Reassign strictly continuous per-PID MPEG-TS continuity counters right
      // at wire transmission (only on first attempt of this chunk) so GOP
      // shedding or coalescing NEVER produces false continuity jumps at FFmpeg.
      if (transientTimeouts == 0) {
        for (size_t pos = offset; pos + 188 <= offset + chunk; pos += 188) {
          if (bytes[pos] == 0x47 && (bytes[pos + 3] & 0x10u) != 0) {
            const uint16_t pid =
                static_cast<uint16_t>(((bytes[pos + 1] & 0x1fu) << 8u) | bytes[pos + 2]);
            uint8_t &cc = wireContinuity_[pid];
            bytes[pos + 3] = static_cast<uint8_t>((bytes[pos + 3] & 0xf0u) | (cc & 0x0fu));
            cc = static_cast<uint8_t>((cc + 1u) & 0x0fu);
          }
        }
      }
      const int sent = srt_sendmsg(activeSocket,
                                   reinterpret_cast<const char *>(bytes.data() + offset),
                                   static_cast<int>(chunk),
                                   -1,
                                   0);
      if (sent == SRT_ERROR) {
        int sysErr = 0;
        const int srtErr = srt_getlasterror(&sysErr);
        const bool transient =
            (srtErr == SRT_EASYNCSND || srtErr == SRT_ETIMEOUT) &&
            srt_getsockstate(activeSocket) == SRTS_CONNECTED &&
            transientTimeouts < kMaxConsecutiveSendTimeouts;
        if (transient) {
          // Don't wait for a whole access unit to finish before the producer
          // learns that the SRT buffer has filled.
          refreshSendPressure(activeSocket);
          ++transientTimeouts;
          continue;
        }
        // Feature #4: Hot-standby multi-path failover (Wi-Fi -> 5G/LTE) for
        // standard single-socket receivers when native SRT groupconnect is absent.
        if (tryHotFailoverOnIoThread(generation)) {
          const SRTSOCKET backupSock = currentSocket();
          if (backupSock != SRT_INVALID_SOCK) {
            // Switch active socket, reset wire continuity & transient timeouts,
            // purge stale queued dependent video P-frames, and re-enter the outer
            // loop at the SAME offset so this chunk gets fresh CC=0..N counters!
            activeSocket = backupSock;
            coalesceTail_.clear();
            wireContinuity_.clear();
            transientTimeouts = 0;
            {
              std::lock_guard<std::mutex> qLock(sendQueueMutex_);
              for (auto it = sendQueue_.begin(); it != sendQueue_.end(); ) {
                if (!it->isAudio && !it->isKeyFrame) {
                  sendQueueBytes_ -= it->bytes.size();
                  it = sendQueue_.erase(it);
                } else {
                  ++it;
                }
              }
              setWaitingForKeyframeLocked(true);
            }
            continue;
          }
        }
        __android_log_print(ANDROID_LOG_ERROR, kTag, "SRT send failed: %s", srt_getlasterror_str());
        coalesceTail_.clear();
        return false;
      }
      if (sent <= 0) {
        logError("SRT send made no progress");
        coalesceTail_.clear();
        return false;
      }
      transientTimeouts = 0;
      offset += static_cast<size_t>(sent);
    }
    refreshSendPressure(activeSocket);
    return true;
#else
    (void)inputBytes;
    (void)generation;
    return false;
#endif
  }

  bool send(std::vector<uint8_t> bytes) {
#if OPENSTREAM_HAVE_LIBSRT
    const size_t byteCount = bytes.size();
    {
      std::lock_guard<std::mutex> lock(sendQueueMutex_);
      const bool accessUnitTooLarge = byteCount > kMaximumAccessUnitBytes;
      const bool oversizedAccessUnit = byteCount > kMaximumSendQueueBytes;
      const bool allowIsolatedOversizedAccessUnit =
          !accessUnitTooLarge && oversizedAccessUnit && sendQueue_.empty() && sendQueueBytes_ == 0;
      const bool wouldExceedQueueLimit =
          accessUnitTooLarge ||
          (!allowIsolatedOversizedAccessUnit &&
           (oversizedAccessUnit || sendQueueBytes_ > kMaximumSendQueueBytes - byteCount));
      if (!healthy_.load(std::memory_order_acquire) ||
          sendWorkerStopping_ ||
          wouldExceedQueueLimit) {
        if (healthy_.load(std::memory_order_relaxed)) {
          healthy_ = false;
          connectionGeneration_.fetch_add(1, std::memory_order_acq_rel);
          sendQueue_.clear();
          sendQueueBytes_ = 0;
          __android_log_print(
              ANDROID_LOG_WARN,
              kTag,
              accessUnitTooLarge
                  ? "SRT access unit exceeds safety limit; dropping the session"
                  : "SRT send queue saturated; dropping the session to avoid latency growth");
        }
        return false;
      }
      const uint64_t generation = connectionGeneration_.load(std::memory_order_acquire);
      sendQueue_.push_back(PendingSend{generation, std::move(bytes)});
      sendQueueBytes_ += byteCount;
    }
    sendQueueWake_.notify_one();
    return true;
#else
    (void)bytes;
    return false;
#endif
  }

  bool isWaitingForKeyframe() const {
    return waitingForKeyframeAtomic_.load(std::memory_order_acquire);
  }

  void recordSkippedFrame() {
    std::lock_guard<std::mutex> lock(sendQueueMutex_);
    ++skippedDependentFrames_;
  }

  // Congestion-aware media enqueue: GOP-clean drop-until-keyframe shedding
  // (never sends undecodable zombie P-frames after a drop), stale video
  // eviction ahead of fresh keyframes, audio preservation, and live input-rate
  // tracking for bitrate-scaled queue backlog bounds.
  bool sendMedia(std::vector<uint8_t> bytes,
                 bool keyFrame,
                 bool isAudio,
                 int64_t presentationTimeUs = -1) {
#if OPENSTREAM_HAVE_LIBSRT
    const size_t byteCount = bytes.size();
    if (byteCount > kMaximumAccessUnitBytes) {
      return send(std::move(bytes));
    }
    {
      std::lock_guard<std::mutex> lock(sendQueueMutex_);
      if (!healthy_.load(std::memory_order_acquire) || sendWorkerStopping_) {
        return false;
      }
      // Dynamically scale queue shedding thresholds to current media rate so
      // 500 kbps Wi-Fi avoids multi-second bufferbloat while 40 Mbps USB 4K
      // never falsely drops a valid IDR.
      const size_t softShedBytes = dynamicSoftShedBytesLocked();
      const size_t keyframeEvictBytes = std::clamp<size_t>(
          softShedBytes / 2, kMinKeyframeEvictBytes, kMaxKeyframeEvictBytes);

      const size_t srtBufBytes = srtSendBufBytes_.load(std::memory_order_acquire);
      const int srtExcessMs = srtExcessBufMs_.load(std::memory_order_acquire);
      const size_t totalBacklogBytes = sendQueueBytes_ + srtBufBytes;

      if (!isAudio && !keyFrame) {
        if (waitingForKeyframe_) {
          // Dependent zombie P-frame while already waiting for IDR: do NOT
          // increment congestionDrops_ again so ABR does not panic-loop.
          ++skippedDependentFrames_;
          return true;
        }
        if (totalBacklogBytes >= softShedBytes ||
            srtExcessMs >= kMaxExcessSrtBufMs ||
            byteCount > kMaximumSendQueueBytes ||
            sendQueueBytes_ > kMaximumSendQueueBytes - byteCount) {
          ++droppedFrames_;
          setWaitingForKeyframeLocked(true);
          return true;
        }
      }
      if (!isAudio && keyFrame &&
          (sendQueueBytes_ >= keyframeEvictBytes ||
           sendQueueBytes_ + byteCount > kMaximumSendQueueBytes)) {
        // Evict all stale queued video frames so the fresh keyframe jumps straight to live.
        bool evictedAny = false;
        for (auto it = sendQueue_.begin(); it != sendQueue_.end(); ) {
          if (!it->isAudio) {
            sendQueueBytes_ -= it->bytes.size();
            evictedAny = true;
            it = sendQueue_.erase(it);
          } else {
            ++it;
          }
        }
        if (evictedAny) {
          ++droppedFrames_;
        }
      }
      const bool oversizedAccessUnit = byteCount > kMaximumSendQueueBytes;
      const bool allowIsolatedOversized =
          oversizedAccessUnit && sendQueue_.empty() && sendQueueBytes_ == 0;
      const bool wouldExceedLimit =
          !allowIsolatedOversized &&
          (oversizedAccessUnit || sendQueueBytes_ > kMaximumSendQueueBytes - byteCount);
      if (wouldExceedLimit) {
        if (!isAudio) {
          if (!waitingForKeyframe_) {
            ++droppedFrames_;
          } else {
            ++skippedDependentFrames_;
          }
          setWaitingForKeyframeLocked(true);
          return true;
        }
        // Evict complete video GOP(s) to preserve uninterrupted audio without
        // ever leaving orphaned dependent P-frames queued.
        bool evictedVideo = false;
        while (!sendQueue_.empty() && sendQueueBytes_ + byteCount > kMaximumSendQueueBytes) {
          const auto firstVid = std::find_if(sendQueue_.begin(), sendQueue_.end(),
                                             [](const PendingSend &item) { return !item.isAudio; });
          if (firstVid == sendQueue_.end()) break;
          const uint64_t victimGop = firstVid->gopId;
          for (auto it = sendQueue_.begin(); it != sendQueue_.end(); ) {
            if (!it->isAudio && it->gopId == victimGop) {
              sendQueueBytes_ -= it->bytes.size();
              evictedVideo = true;
              it = sendQueue_.erase(it);
            } else {
              ++it;
            }
          }
        }
        if (evictedVideo) {
          ++droppedFrames_;
          // Ensure no remaining queued video starts with a dependent P-frame.
          for (auto it = sendQueue_.begin(); it != sendQueue_.end(); ) {
            if (!it->isAudio) {
              if (it->isKeyFrame) break;
              sendQueueBytes_ -= it->bytes.size();
              it = sendQueue_.erase(it);
            } else {
              ++it;
            }
          }
          const bool hasRemainingVideo = std::any_of(
              sendQueue_.begin(), sendQueue_.end(),
              [](const PendingSend &item) { return !item.isAudio; });
          if (!hasRemainingVideo) {
            setWaitingForKeyframeLocked(true);
          }
        }
        if (sendQueueBytes_ + byteCount > kMaximumSendQueueBytes) {
          ++droppedFrames_;
          return true;
        }
      }
      if (!isAudio && keyFrame) {
        ++currentGopId_;
        setWaitingForKeyframeLocked(false);
      }
      if (!isAudio) {
        updateInputRateLocked(byteCount, presentationTimeUs);
      }
      const uint64_t generation = connectionGeneration_.load(std::memory_order_acquire);
      sendQueue_.push_back(PendingSend{generation, std::move(bytes), isAudio, keyFrame, currentGopId_});
      sendQueueBytes_ += byteCount;
    }
    sendQueueWake_.notify_one();
    return true;
#else
    (void)bytes;
    (void)keyFrame;
    (void)isAudio;
    (void)presentationTimeUs;
    return false;
#endif
  }

  void disconnect() {
#if OPENSTREAM_HAVE_LIBSRT
    healthy_ = false;
    connectionGeneration_.fetch_add(1, std::memory_order_acq_rel);
    {
      std::lock_guard<std::mutex> lock(sendQueueMutex_);
      sendQueue_.clear();
      sendQueueBytes_ = 0;
      resetSessionMediaStateLocked();
    }
    std::lock_guard<std::mutex> ioLock(ioMutex_);
    const SRTSOCKET socket = takeSocket();
    if (socket != SRT_INVALID_SOCK) {
      srt_close(socket);
    }
    const int tcp = takeTcpSocket();
    if (tcp >= 0) {
      ::close(tcp);
    }
#endif
  }

 private:
  void setConnectError(const std::string &error) {
    std::lock_guard<std::mutex> lock(connectErrorMutex_);
    connectError_ = error;
  }

  std::mutex connectErrorMutex_;
  std::string connectError_;

  struct PendingSend {
    uint64_t generation;
    std::vector<uint8_t> bytes;
    bool isAudio = false;
    bool isKeyFrame = false;
    uint64_t gopId = 0;
  };

#if OPENSTREAM_HAVE_LIBSRT
  bool connectBondedGroup(const SrtUrl &parsed, uint64_t expectedLifecycleGeneration) {
    BondingApi api{};
    {
      std::lock_guard<std::mutex> lock(socketMutex_);
      api = bondingApi_;
    }
    if (!api.available()) return false;

    const SRT_GROUP_TYPE gtype =
        parsed.bondingMode == "broadcast" ? SRT_GTYPE_BROADCAST : SRT_GTYPE_BACKUP;
    const SRTSOCKET group = api.createGroup(gtype);
    if (group == SRT_INVALID_SOCK) return false;

    int yes = 1;
    int transportType = SRTT_LIVE;
    int payloadSize = 188 * 7;
    int sendTimeoutMs = 200;
    int tooLatePacketDrop = 1;
    int connectTimeoutMs = 2000;
    int peerIdleTimeoutMs = 4000;
    const int latency = parsed.latencyMs;
    srt_setsockopt(group, 0, SRTO_TRANSTYPE, &transportType, sizeof transportType);
    srt_setsockopt(group, 0, SRTO_SENDER, &yes, sizeof yes);
    srt_setsockopt(group, 0, SRTO_PAYLOADSIZE, &payloadSize, sizeof payloadSize);
    srt_setsockopt(group, 0, SRTO_SNDTIMEO, &sendTimeoutMs, sizeof sendTimeoutMs);
    srt_setsockopt(group, 0, SRTO_TLPKTDROP, &tooLatePacketDrop, sizeof tooLatePacketDrop);
    srt_setsockopt(group, 0, SRTO_CONNTIMEO, &connectTimeoutMs, sizeof connectTimeoutMs);
    srt_setsockopt(group, 0, SRTO_PEERIDLETIMEO, &peerIdleTimeoutMs, sizeof peerIdleTimeoutMs);
    srt_setsockopt(group, 0, SRTO_LATENCY, &latency, sizeof latency);
    srt_setsockopt(group, 0, SRTO_PEERLATENCY, &latency, sizeof latency);
    tuneWirelessSrtSocket(group, false);

    const auto resolveOne = [](const std::string &host, const std::string &port,
                               sockaddr_storage &out, int &outLen) -> bool {
      addrinfo hints{};
      hints.ai_family = AF_INET;
      hints.ai_socktype = SOCK_DGRAM;
      addrinfo *res = nullptr;
      if (getaddrinfo(host.c_str(), port.c_str(), &hints, &res) != 0 || !res) return false;
      std::memcpy(&out, res->ai_addr, res->ai_addrlen);
      outLen = static_cast<int>(res->ai_addrlen);
      freeaddrinfo(res);
      return true;
    };

    sockaddr_storage primaryDst{};
    int primaryDstLen = 0;
    if (!resolveOne(parsed.host, parsed.port, primaryDst, primaryDstLen)) {
      srt_close(group);
      return false;
    }

    const std::string backupHost = parsed.backupHost.empty() ? parsed.host : parsed.backupHost;
    const std::string backupPort = parsed.backupPort.empty() ? parsed.port : parsed.backupPort;
    sockaddr_storage backupDst{};
    int backupDstLen = 0;
    const bool hasBackupDst = resolveOne(backupHost, backupPort, backupDst, backupDstLen);

    sockaddr_in primarySrc{};
    const sockaddr *primarySrcPtr = nullptr;
    if (!parsed.localAddress.empty() &&
        inet_pton(AF_INET, parsed.localAddress.c_str(), &primarySrc.sin_addr) == 1) {
      primarySrc.sin_family = AF_INET;
      primarySrcPtr = reinterpret_cast<const sockaddr *>(&primarySrc);
    }

    sockaddr_in backupSrc{};
    const sockaddr *backupSrcPtr = nullptr;
    if (!parsed.backupAddress.empty() &&
        inet_pton(AF_INET, parsed.backupAddress.c_str(), &backupSrc.sin_addr) == 1) {
      backupSrc.sin_family = AF_INET;
      backupSrcPtr = reinterpret_cast<const sockaddr *>(&backupSrc);
    }

    SRT_SOCKGROUPCONFIG targets[2];
    int count = 0;
    targets[count] = api.prepareEndpoint(
        primarySrcPtr, reinterpret_cast<const sockaddr *>(&primaryDst), primaryDstLen);
    targets[count].weight = 100;
    ++count;
    if (hasBackupDst && (backupSrcPtr != nullptr || backupHost != parsed.host || backupPort != parsed.port)) {
      targets[count] = api.prepareEndpoint(
          backupSrcPtr, reinterpret_cast<const sockaddr *>(&backupDst), backupDstLen);
      targets[count].weight = 10;
      ++count;
    }

    const uint64_t attempt = setSocketForLifecycle(group, expectedLifecycleGeneration);
    if (attempt == 0) {
      srt_close(group);
      return false;
    }
    if (api.connectGroup(group, targets, count) == SRT_ERROR || !ownsAttemptSocket(group, attempt)) {
      __android_log_print(
          ANDROID_LOG_INFO,
          kTag,
          "SRT multi-path group connect unavailable (%s); falling back to single-link caller",
          srt_getlasterror_str());
      releaseAttemptSocket(group, attempt);
      return false;
    }
    __android_log_print(
        ANDROID_LOG_INFO,
        kTag,
        "SRT multi-path %s group connected (%d member link(s))",
        parsed.bondingMode.c_str(),
        count);
    return true;
  }

  // Hot-standby multi-path failover (called while holding ioMutex_): replaces a
  // broken primary Wi-Fi SRT socket with the pre-configured backup (5G/LTE) route
  // in-place on the same connectionGeneration_ so streaming never tears down.
  bool tryHotFailoverOnIoThread(uint64_t expectedGeneration) {
    SrtUrl route{};
    {
      std::lock_guard<std::mutex> lock(socketMutex_);
      if (!hotBackupRoute_.has_value() || hotBackupAttempted_ ||
          expectedGeneration != connectionGeneration_.load(std::memory_order_acquire)) {
        return false;
      }
      hotBackupAttempted_ = true;
      route = *hotBackupRoute_;
    }
    const SRTSOCKET backup = srt_create_socket();
    if (backup == SRT_INVALID_SOCK) return false;
    int yes = 1, transportType = SRTT_LIVE, payloadSize = 188 * 7;
    int sendTimeoutMs = 200, tooLatePacketDrop = 1, connectTimeoutMs = 1500, peerIdleTimeoutMs = 4000;
    const int latency = route.latencyMs;
    srt_setsockopt(backup, 0, SRTO_TRANSTYPE, &transportType, sizeof transportType);
    srt_setsockopt(backup, 0, SRTO_SENDER, &yes, sizeof yes);
    srt_setsockopt(backup, 0, SRTO_PAYLOADSIZE, &payloadSize, sizeof payloadSize);
    srt_setsockopt(backup, 0, SRTO_SNDTIMEO, &sendTimeoutMs, sizeof sendTimeoutMs);
    srt_setsockopt(backup, 0, SRTO_TLPKTDROP, &tooLatePacketDrop, sizeof tooLatePacketDrop);
    srt_setsockopt(backup, 0, SRTO_CONNTIMEO, &connectTimeoutMs, sizeof connectTimeoutMs);
    srt_setsockopt(backup, 0, SRTO_PEERIDLETIMEO, &peerIdleTimeoutMs, sizeof peerIdleTimeoutMs);
    srt_setsockopt(backup, 0, SRTO_LATENCY, &latency, sizeof latency);
    srt_setsockopt(backup, 0, SRTO_PEERLATENCY, &latency, sizeof latency);
    tuneWirelessSrtSocket(backup, false);

    if (!route.backupAddress.empty()) {
      sockaddr_in local{};
      local.sin_family = AF_INET;
      if (inet_pton(AF_INET, route.backupAddress.c_str(), &local.sin_addr) != 1 ||
          srt_bind(backup, reinterpret_cast<sockaddr *>(&local), sizeof local) == SRT_ERROR) {
        __android_log_print(
            ANDROID_LOG_WARN,
            kTag,
            "SRT multi-path backup bind to %s failed: %s",
            route.backupAddress.c_str(),
            srt_getlasterror_str());
        srt_close(backup);
        return false;
      }
    }
    const std::string host = route.backupHost.empty() ? route.host : route.backupHost;
    const std::string port = route.backupPort.empty() ? route.port : route.backupPort;
    addrinfo hints{};
    hints.ai_family = AF_UNSPEC;
    hints.ai_socktype = SOCK_DGRAM;
    addrinfo *res = nullptr;
    if (getaddrinfo(host.c_str(), port.c_str(), &hints, &res) != 0 || !res) {
      srt_close(backup);
      return false;
    }
    bool ok = false;
    for (addrinfo *c = res; c != nullptr; c = c->ai_next) {
      if (srt_connect(backup, c->ai_addr, static_cast<int>(c->ai_addrlen)) == 0) {
        ok = true;
        break;
      }
    }
    freeaddrinfo(res);
    if (!ok) {
      srt_close(backup);
      return false;
    }
    SRTSOCKET oldSock = SRT_INVALID_SOCK;
    {
      std::lock_guard<std::mutex> lock(socketMutex_);
      if (expectedGeneration != connectionGeneration_.load(std::memory_order_acquire)) {
        srt_close(backup);
        return false;
      }
      oldSock = socket_;
      socket_ = backup;
    }
    if (oldSock != SRT_INVALID_SOCK) {
      srt_close(oldSock);
    }
    __android_log_print(
        ANDROID_LOG_INFO,
        kTag,
        "SRT multi-path hot failover succeeded onto backup route %s:%s",
        host.c_str(),
        port.c_str());
    return true;
  }

  static void tuneWirelessSrtSocket(SRTSOCKET socket, bool isIrl) {
    // DSCP AF41 (0x88) maps to 802.11e WMM VI (Video) on Wi-Fi routers for lower
    // channel contention delay under congestion. Leave SRTO_MAXBW at SRT's live
    // default (-1) so SRT's pacer never artificially delays IDR keyframes past
    // tight TLPKTDROP deadlines. Leave room in the OBS SRT buffer for both
    // RTT flight bytes and an IDR burst. sendMedia() still bounds excess
    // backlog for GOP-clean video shedding and audio preservation.
    const int ipTos = 0x88;
    const int lossMaxTtl = isIrl ? 20 : 10;
    const int nakReport = 1;
    const int overheadBw = isIrl ? 35 : 30;
    const int udpSndBuf = isIrl ? 1024 * 1024 : 512 * 1024;
    const int srtSndBuf = isIrl ? 2 * 1024 * 1024 : 768 * 1024;
    srt_setsockopt(socket, 0, SRTO_IPTOS, &ipTos, sizeof ipTos);
    srt_setsockopt(socket, 0, SRTO_LOSSMAXTTL, &lossMaxTtl, sizeof lossMaxTtl);
    srt_setsockopt(socket, 0, SRTO_NAKREPORT, &nakReport, sizeof nakReport);
    srt_setsockopt(socket, 0, SRTO_OHEADBW, &overheadBw, sizeof overheadBw);
    srt_setsockopt(socket, 0, SRTO_UDP_SNDBUF, &udpSndBuf, sizeof udpSndBuf);
    srt_setsockopt(socket, 0, SRTO_SNDBUF, &srtSndBuf, sizeof srtSndBuf);
  }
#endif

  size_t dynamicSoftShedBytesLocked() const {
    if (ewmaInputBw_ <= 0) return kSoftShedThresholdBytes;
    // Target ~250 ms max queued video backlog, clamped to [32 KB, 384 KB] to
    // keep glass-to-glass lag tight on low-bandwidth Wi-Fi while preserving 4K IDRs.
    const uint64_t scaled = (static_cast<uint64_t>(ewmaInputBw_) * 25ull) / 100ull;
    return static_cast<size_t>(std::clamp<uint64_t>(
        scaled, kMinSoftShedBytes, kMaxSoftShedBytes));
  }

  void setWaitingForKeyframeLocked(bool waiting) {
    waitingForKeyframe_ = waiting;
    waitingForKeyframeAtomic_.store(waiting, std::memory_order_release);
  }

  void resetSessionMediaStateLocked() {
    droppedFrames_ = 0;
    skippedDependentFrames_ = 0;
    currentGopId_ = 0;
    setWaitingForKeyframeLocked(false);
    rateWindowStartUs_ = -1;
    rateWindowBytes_ = 0;
    ewmaInputBw_ = 0;
    ewmaInputBwAtomic_.store(0, std::memory_order_release);
    srtSendBufBytes_.store(0, std::memory_order_release);
    srtExcessBufMs_.store(0, std::memory_order_release);
  }

  void updateInputRateLocked(size_t byteCount, int64_t presentationTimeUs) {
    if (presentationTimeUs < 0 || waitingForKeyframe_) return;
    if (rateWindowStartUs_ < 0 || presentationTimeUs < rateWindowStartUs_ ||
        presentationTimeUs - rateWindowStartUs_ > 5'000'000) {
      rateWindowStartUs_ = presentationTimeUs;
      rateWindowBytes_ = byteCount;
      return;
    }
    rateWindowBytes_ += byteCount;
    const int64_t deltaUs = presentationTimeUs - rateWindowStartUs_;
    if (deltaUs < 500'000) return;
    // Add 16 KB/s allowance for audio + MPEG-TS overhead on top of video rate.
    const int64_t observedBps =
        static_cast<int64_t>((rateWindowBytes_ * 1'000'000ull) / static_cast<uint64_t>(deltaUs)) +
        16'000;
    if (ewmaInputBw_ == 0) {
      ewmaInputBw_ = observedBps;
    } else if (observedBps < ewmaInputBw_) {
      ewmaInputBw_ = (ewmaInputBw_ + observedBps) / 2;
    } else {
      ewmaInputBw_ = (ewmaInputBw_ * 3 + observedBps) / 4;
    }
    ewmaInputBwAtomic_.store(ewmaInputBw_, std::memory_order_release);
    rateWindowStartUs_ = presentationTimeUs;
    rateWindowBytes_ = 0;
  }

  bool hasQueuedForGeneration(uint64_t generation) {
    std::lock_guard<std::mutex> lock(sendQueueMutex_);
    return !sendQueue_.empty() && sendQueue_.front().generation == generation;
  }

  void markGenerationFailed(uint64_t generation) {
#if OPENSTREAM_HAVE_LIBSRT
    std::lock_guard<std::mutex> socketLock(socketMutex_);
    if (generation != connectionGeneration_.load(std::memory_order_acquire)) {
      return;
    }
#endif
    healthy_ = false;
    std::lock_guard<std::mutex> queueLock(sendQueueMutex_);
    sendQueue_.clear();
    sendQueueBytes_ = 0;
    setWaitingForKeyframeLocked(false);
  }

#if OPENSTREAM_HAVE_LIBSRT
  void refreshSendPressure(SRTSOCKET activeSocket) {
    // Refresh live libsrt excess send-buffer pressure (O(1) in-memory read),
    // subtracting expected healthy RTT flight bytes so clean high-RTT or
    // high-bitrate links never falsely trigger P-frame shedding.
    SRT_TRACEBSTATS liveStats{};
    if (srt_bistats(activeSocket, &liveStats, 0, 1) == 0) {
      const size_t rawBufBytes =
          liveStats.byteSndBuf > 0 ? static_cast<size_t>(liveStats.byteSndBuf) : 0u;
      const double rttMs = liveStats.msRTT > 0.0 ? liveStats.msRTT : 0.0;
      const int64_t rateSnap = ewmaInputBwAtomic_.load(std::memory_order_acquire);
      const int64_t rateBps = rateSnap > 0 ? rateSnap : 500'000;
      const size_t expectedFlightBytes = static_cast<size_t>(
          (static_cast<double>(rateBps) * (rttMs * 1.25)) / 1000.0);
      const size_t excessBytes =
          rawBufBytes > expectedFlightBytes ? (rawBufBytes - expectedFlightBytes) : 0u;
      const double rttGuardMs = rttMs * 1.25;
      const int excessMs =
          liveStats.msSndBuf > rttGuardMs ? static_cast<int>(liveStats.msSndBuf - rttGuardMs) : 0;
      srtSendBufBytes_.store(excessBytes, std::memory_order_release);
      srtExcessBufMs_.store(excessMs, std::memory_order_release);
    }
  }
#endif

  bool flushCoalesceTailIfIdle(uint64_t generation) {
    // Only the send worker touches the coalescing buffers. Reuse the normal
    // generation, continuity, retry and failover handling for a final short
    // datagram. If more work arrived, sendNow can coalesce it again.
    return coalesceTail_.empty() || coalesceGeneration_ != generation ||
           sendNow({}, generation);
  }

  void runSendWorker() {
    for (;;) {
      PendingSend pending{};
      {
        std::unique_lock<std::mutex> lock(sendQueueMutex_);
        sendQueueWake_.wait(lock, [this] {
          return sendWorkerStopping_ || !sendQueue_.empty();
        });
        if (sendWorkerStopping_) return;
        pending = std::move(sendQueue_.front());
        sendQueue_.pop_front();
      }
      const bool sent = sendNow(pending.bytes, pending.generation);
      bool queueNowEmpty = false;
      {
        std::lock_guard<std::mutex> lock(sendQueueMutex_);
        if (pending.generation == connectionGeneration_.load(std::memory_order_acquire)) {
          sendQueueBytes_ -= pending.bytes.size();
        }
        queueNowEmpty = sendQueue_.empty();
      }
      if (!sent || (queueNowEmpty && !flushCoalesceTailIfIdle(pending.generation))) {
        markGenerationFailed(pending.generation);
      }
    }
  }

  void stopSendWorker() {
    {
      std::lock_guard<std::mutex> lock(sendQueueMutex_);
      sendWorkerStopping_ = true;
      sendQueue_.clear();
      sendQueueBytes_ = 0;
    }
    sendQueueWake_.notify_one();
    if (sendWorker_.joinable()) sendWorker_.join();
  }

#if OPENSTREAM_HAVE_LIBSRT
  SRTSOCKET currentSocket() const {
    std::lock_guard<std::mutex> lock(socketMutex_);
    return socket_;
  }

  int currentTcpSocket() const {
    std::lock_guard<std::mutex> lock(socketMutex_);
    return tcpSocket_;
  }

  int takeTcpSocket() {
    std::lock_guard<std::mutex> lock(socketMutex_);
    const int fd = tcpSocket_;
    tcpSocket_ = -1;
    return fd;
  }

  bool setTcpSocketForLifecycle(int fd, uint64_t expectedLifecycleGeneration) {
    std::lock_guard<std::mutex> lock(socketMutex_);
    if (lifecycleGeneration_ != expectedLifecycleGeneration) {
      return false;
    }
    tcpSocket_ = fd;
    tcpSentPackets_.store(0, std::memory_order_relaxed);
    tcpSentBytes_.store(0, std::memory_order_relaxed);
    connectionGeneration_.fetch_add(1, std::memory_order_acq_rel);
    {
      std::lock_guard<std::mutex> queueLock(sendQueueMutex_);
      resetSessionMediaStateLocked();
    }
    healthy_.store(true, std::memory_order_release);
    return true;
  }

  bool recvExactTcp(int fd,
                    uint8_t *buf,
                    size_t size,
                    std::chrono::steady_clock::time_point deadline,
                    uint64_t expectedLifecycleGeneration) {
    size_t got = 0;
    while (got < size) {
      if (!isLifecycleCurrent(expectedLifecycleGeneration)) return false;
      if (std::chrono::steady_clock::now() >= deadline) return false;
      const ssize_t n = ::recv(fd, buf + got, size - got, 0);
      if (n > 0) {
        got += static_cast<size_t>(n);
        continue;
      }
      if (n == 0) return false;
#if defined(EINTR) && defined(EAGAIN)
      if (errno == EINTR || errno == EAGAIN || errno == EWOULDBLOCK) continue;
#endif
      return false;
    }
    return true;
  }

  static bool sendAllTcp(int fd, const uint8_t *buf, size_t size) {
#ifdef MSG_NOSIGNAL
    constexpr int kFlags = MSG_NOSIGNAL;
#else
    constexpr int kFlags = 0;
#endif
    size_t sent = 0;
    while (sent < size) {
      const ssize_t n = ::send(fd, buf + sent, size - sent, kFlags);
      if (n > 0) {
        sent += static_cast<size_t>(n);
        continue;
      }
#ifdef EINTR
      if (n < 0 && errno == EINTR) continue;
#endif
      return false;
    }
    return true;
  }

  bool verifyAdbHandshake(int fd,
                          const std::string &expectedToken,
                          uint64_t expectedLifecycleGeneration) {
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(2);
    uint8_t header[10] = {};
    if (!recvExactTcp(fd, header, sizeof(header), deadline, expectedLifecycleGeneration)) {
      return false;
    }
    static constexpr uint8_t kMagic[6] = {'O', 'S', 'A', 'D', 'B', '1'};
    if (std::memcmp(header, kMagic, sizeof(kMagic)) != 0 || header[6] != 1) return false;
    const uint16_t tokenLen =
        static_cast<uint16_t>((static_cast<uint16_t>(header[8]) << 8u) | header[9]);
    if (tokenLen < 32 || tokenLen > 256) return false;
    std::string token(tokenLen, '\0');
    if (!recvExactTcp(fd, reinterpret_cast<uint8_t *>(token.data()), tokenLen,
                      deadline, expectedLifecycleGeneration)) {
      return false;
    }
    if (token.size() != expectedToken.size()) return false;
    uint8_t diff = 0;
    for (size_t i = 0; i < token.size(); ++i) {
      diff |= static_cast<uint8_t>(token[i]) ^ static_cast<uint8_t>(expectedToken[i]);
    }
    return diff == 0;
  }

  // Returns the token that identifies this publication of socket_, or 0 when
  // the lifecycle has moved on. Tokens are never reused, so a stale attempt
  // cannot mistake a replacement (even one reusing a socket id) for its own.
  uint64_t setSocketForLifecycle(SRTSOCKET socket, uint64_t expectedLifecycleGeneration) {
    std::lock_guard<std::mutex> lock(socketMutex_);
    if (lifecycleGeneration_ != expectedLifecycleGeneration) {
      return 0;
    }
    socket_ = socket;
    socketAttempt_ = ++lastSocketAttempt_;
    connectionGeneration_.fetch_add(1, std::memory_order_acq_rel);
    {
      std::lock_guard<std::mutex> queueLock(sendQueueMutex_);
      resetSessionMediaStateLocked();
    }
    healthy_.store(true, std::memory_order_release);
    return socketAttempt_;
  }

  SRTSOCKET takeSocket() {
    std::lock_guard<std::mutex> lock(socketMutex_);
    return takeSocketLocked();
  }

  SRTSOCKET takeSocketLocked() {
    const SRTSOCKET socket = socket_;
    socket_ = SRT_INVALID_SOCK;
    socketAttempt_ = 0;
    hotBackupRoute_.reset();
    hotBackupAttempted_ = false;
    return socket;
  }

  bool ownsAttemptSocketLocked(SRTSOCKET socket, uint64_t attempt) const {
    return attempt != 0 && socketAttempt_ == attempt && socket_ == socket;
  }

  bool ownsAttemptSocket(SRTSOCKET socket, uint64_t attempt) const {
    std::lock_guard<std::mutex> lock(socketMutex_);
    return ownsAttemptSocketLocked(socket, attempt);
  }

  void retireConnectionLocked() {
    healthy_ = false;
    connectionGeneration_.fetch_add(1, std::memory_order_acq_rel);
    std::lock_guard<std::mutex> queueLock(sendQueueMutex_);
    sendQueue_.clear();
    sendQueueBytes_ = 0;
  }

  // Closes a connect attempt's socket only while that attempt still owns it.
  // Otherwise disconnect() already took and closed it, and socket_ may now
  // belong to a replacement attempt; neither may be touched again. The IRL
  // reject reason is read while ownership guarantees the socket is open.
  bool releaseAttemptSocket(SRTSOCKET socket, uint64_t attempt, int *rejectReason = nullptr) {
    std::lock_guard<std::mutex> ioLock(ioMutex_);
    {
      std::lock_guard<std::mutex> lock(socketMutex_);
      if (!ownsAttemptSocketLocked(socket, attempt)) {
        return false;
      }
      if (rejectReason != nullptr) {
        *rejectReason = srt_getrejectreason(socket);
      }
      takeSocketLocked();
      retireConnectionLocked();
    }
    srt_close(socket);
    return true;
  }

  // disconnect() for one lifecycle only. Returns false, touching nothing, when
  // a newer lifecycle owns the sender.
  bool disconnectLifecycle(uint64_t expectedLifecycleGeneration) {
    std::lock_guard<std::mutex> ioLock(ioMutex_);
    SRTSOCKET socket = SRT_INVALID_SOCK;
    int tcp = -1;
    {
      std::lock_guard<std::mutex> lock(socketMutex_);
      if (lifecycleGeneration_ != expectedLifecycleGeneration) {
        return false;
      }
      socket = takeSocketLocked();
      tcp = tcpSocket_;
      tcpSocket_ = -1;
      retireConnectionLocked();
    }
    if (socket != SRT_INVALID_SOCK) {
      srt_close(socket);
    }
    if (tcp >= 0) {
      ::close(tcp);
    }
    return true;
  }

  void setConnectErrorForLifecycle(uint64_t expectedLifecycleGeneration, const std::string &error) {
    std::lock_guard<std::mutex> lock(socketMutex_);
    if (lifecycleGeneration_ == expectedLifecycleGeneration) {
      setConnectError(error);
    }
  }

  bool setListenerSocketForLifecycle(SRTSOCKET socket, uint64_t expectedLifecycleGeneration) {
    std::lock_guard<std::mutex> lock(socketMutex_);
    if (lifecycleGeneration_ != expectedLifecycleGeneration) {
      return false;
    }
    listener_socket_ = socket;
    return true;
  }

  bool isLifecycleCurrent(uint64_t expectedLifecycleGeneration) const {
    std::lock_guard<std::mutex> lock(socketMutex_);
    return lifecycleGeneration_ == expectedLifecycleGeneration;
  }

  void closeListenerSocket(SRTSOCKET socket) {
    bool ownsSocket = false;
    {
      std::lock_guard<std::mutex> lock(socketMutex_);
      if (listener_socket_ == socket) {
        listener_socket_ = SRT_INVALID_SOCK;
        ownsSocket = true;
      }
    }
    if (ownsSocket) {
      srt_close(socket);
    }
  }

  mutable std::mutex socketMutex_;
  std::mutex ioMutex_;
  SRTSOCKET socket_ = SRT_INVALID_SOCK;
  SRTSOCKET listener_socket_ = SRT_INVALID_SOCK;
  int tcpSocket_ = -1;
  std::atomic<uint64_t> tcpSentPackets_{0};
  std::atomic<uint64_t> tcpSentBytes_{0};
  // Route of the last bound listener.
  std::string listenerRoute_;
  BondingApi bondingApi_{};
  std::optional<SrtUrl> hotBackupRoute_;
  bool hotBackupAttempted_ = false;
  uint64_t socketAttempt_ = 0;
  uint64_t lastSocketAttempt_ = 0;
  uint64_t lifecycleGeneration_ = 0;
  bool srtStarted_ = false;
#endif
  static constexpr size_t kMaximumSendQueueBytes = 768 * 1024;
  static constexpr size_t kSoftShedThresholdBytes = 256 * 1024;
  static constexpr size_t kMinSoftShedBytes = 32 * 1024;
  static constexpr size_t kMaxSoftShedBytes = 384 * 1024;
  static constexpr size_t kMinKeyframeEvictBytes = 24 * 1024;
  static constexpr size_t kMaxKeyframeEvictBytes = 192 * 1024;
  static constexpr int kMaxExcessSrtBufMs = 150;
  static constexpr size_t kMaximumAccessUnitBytes = 2 * 1024 * 1024;
  std::atomic<bool> healthy_{false};
  std::atomic<uint64_t> connectionGeneration_{0};
  std::atomic<size_t> srtSendBufBytes_{0};
  std::atomic<int> srtExcessBufMs_{0};
  std::mutex sendQueueMutex_;
  std::condition_variable sendQueueWake_;
  std::deque<PendingSend> sendQueue_;
  size_t sendQueueBytes_ = 0;
  uint64_t droppedFrames_ = 0;
  uint64_t skippedDependentFrames_ = 0;
  uint64_t currentGopId_ = 0;
  bool waitingForKeyframe_ = false;
  std::atomic<bool> waitingForKeyframeAtomic_{false};
  int64_t rateWindowStartUs_ = -1;
  uint64_t rateWindowBytes_ = 0;
  int64_t ewmaInputBw_ = 0;
  std::atomic<int64_t> ewmaInputBwAtomic_{0};
  std::vector<uint8_t> coalesceTail_;
  std::vector<uint8_t> sendScratch_;
  std::map<uint16_t, uint8_t> wireContinuity_;
  uint64_t coalesceGeneration_ = 0;
  bool sendWorkerStopping_ = false;
  std::thread sendWorker_;
};

struct StreamState {
  NativeSender sender;
  std::optional<MpegTsMuxer> muxer;
  std::vector<uint8_t> codecConfig;
  std::vector<uint8_t> audioCodecConfig;
  std::mutex mediaMutex;
  uint64_t mediaSessionGeneration = 0;
  bool connected = false;
  bool audioOnly = false;
};

StreamState g_state;

}  // namespace

// Android calls JNI_OnLoad only after the shared object's C++ global
// constructors have completed. libsrt's startup uses process-wide static
// registries, so starting it from NativeSender's global constructor can run
// before those registries are initialized and crash in PacketFilter setup.
extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *, void *) {
  g_state.sender.initializeRuntime();
#if OPENSTREAM_HAVE_LIBSRT
  g_state.sender.setBondingApi(NativeSender::BondingApi{
      &srt_create_group,
      &srt_connect_group,
      &srt_prepare_endpoint,
  });
#endif
  return JNI_VERSION_1_6;
}

extern "C" JNIEXPORT void JNICALL
Java_dev_openstream_app_stream_SrtNativeBridge_nativeBeginSession(
    JNIEnv *,
    jobject,
    jlong session_generation) {
  const uint64_t generation = static_cast<uint64_t>(session_generation);
  std::lock_guard<std::mutex> lock(g_state.mediaMutex);
  if (generation < g_state.mediaSessionGeneration) {
    return;
  }
  g_state.mediaSessionGeneration = generation;
  g_state.connected = false;
  g_state.audioOnly = false;
  g_state.muxer.reset();
  g_state.codecConfig.clear();
  g_state.audioCodecConfig.clear();
  g_state.sender.advanceLifecycleGeneration(generation);
  g_state.sender.disconnect();
}

extern "C" JNIEXPORT void JNICALL
Java_dev_openstream_app_stream_SrtNativeBridge_nativeSetAudioOnly(
    JNIEnv *,
    jobject,
    jboolean audio_only,
    jlong session_generation) {
  std::lock_guard<std::mutex> lock(g_state.mediaMutex);
  if (static_cast<uint64_t>(session_generation) != g_state.mediaSessionGeneration) {
    return;
  }
  g_state.audioOnly = (audio_only == JNI_TRUE);
  if (g_state.muxer) {
    g_state.muxer->setAudioOnly(g_state.audioOnly);
  }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_openstream_app_stream_SrtNativeBridge_nativeConnect(
    JNIEnv *env,
    jobject,
    jstring url,
    jstring codec_mime,
    jint,
    jint,
    jint,
    jlong session_generation) {
  const char *rawUrl = env->GetStringUTFChars(url, nullptr);
  const char *rawCodec = env->GetStringUTFChars(codec_mime, nullptr);
  const std::string urlString(rawUrl);
  const std::string codecString(rawCodec);
  env->ReleaseStringUTFChars(url, rawUrl);
  env->ReleaseStringUTFChars(codec_mime, rawCodec);

  const auto codec = parseCodec(codecString);
  if (!codec) {
    logError("Unsupported video codec for SRT bridge");
    return JNI_FALSE;
  }

  {
    std::lock_guard<std::mutex> lock(g_state.mediaMutex);
    if (static_cast<uint64_t>(session_generation) != g_state.mediaSessionGeneration) {
      return JNI_FALSE;
    }
    g_state.muxer.emplace(*codec, g_state.audioOnly);
    g_state.muxer->reset();
    g_state.codecConfig.clear();
    g_state.audioCodecConfig.clear();
    g_state.connected = false;
  }
  // connect() tears down only this generation's previous socket; an
  // unconditional disconnect() here could close a newer client's socket.
  const bool connected =
      g_state.sender.connect(urlString, static_cast<uint64_t>(session_generation));
  bool published = false;
  {
    std::lock_guard<std::mutex> lock(g_state.mediaMutex);
    if (static_cast<uint64_t>(session_generation) == g_state.mediaSessionGeneration) {
      g_state.connected = connected;
      published = connected;
    }
  }
  if (published) {
    if (const auto parsed = parseSrtUrl(urlString); parsed && parsed->irl) {
      logInfo("Connected IRL SRT MPEG-TS publisher");
      return JNI_TRUE;
    }
    __android_log_print(ANDROID_LOG_INFO, kTag, "Connected SRT MPEG-TS sender to %s", urlString.c_str());
  }
  return published ? JNI_TRUE : JNI_FALSE;
}

// OBS and IRL intentionally share one process-global native session. The app
// must stop the current mode before starting the other.
extern "C" JNIEXPORT jstring JNICALL
Java_dev_openstream_app_stream_SrtNativeBridge_nativeConnectError(JNIEnv *env, jobject) {
  return env->NewStringUTF(g_state.sender.connectError().c_str());
}

extern "C" JNIEXPORT jlongArray JNICALL
Java_dev_openstream_app_stream_SrtNativeBridge_nativeStats(
    JNIEnv *env, jobject, jlong session_generation) {
  std::lock_guard<std::mutex> lock(g_state.mediaMutex);
  std::array<jlong, 5> values{};
  if (static_cast<uint64_t>(session_generation) == g_state.mediaSessionGeneration && g_state.connected) {
    values = g_state.sender.publisherStats();
  }
  jlongArray result = env->NewLongArray(values.size());
  if (result) env->SetLongArrayRegion(result, 0, values.size(), values.data());
  return result;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_openstream_app_stream_SrtNativeBridge_nativeListen(
    JNIEnv *env,
    jobject,
    jstring url,
    jstring codec_mime,
    jint,
    jint,
    jint,
    jlong session_generation) {
  const char *rawUrl = env->GetStringUTFChars(url, nullptr);
  const char *rawCodec = env->GetStringUTFChars(codec_mime, nullptr);
  const std::string urlString(rawUrl);
  const std::string codecString(rawCodec);
  env->ReleaseStringUTFChars(url, rawUrl);
  env->ReleaseStringUTFChars(codec_mime, rawCodec);

  const auto codec = parseCodec(codecString);
  if (!codec) {
    logError("Unsupported video codec for SRT bridge");
    return JNI_FALSE;
  }

  {
    std::lock_guard<std::mutex> lock(g_state.mediaMutex);
    if (static_cast<uint64_t>(session_generation) != g_state.mediaSessionGeneration) {
      return JNI_FALSE;
    }
    g_state.muxer.emplace(*codec, g_state.audioOnly);
    g_state.muxer->reset();
    g_state.codecConfig.clear();
    g_state.audioCodecConfig.clear();
    g_state.connected = false;
  }
  g_state.sender.disconnect();
  const bool connected =
      g_state.sender.listen(urlString, static_cast<uint64_t>(session_generation));
  bool published = false;
  {
    std::lock_guard<std::mutex> lock(g_state.mediaMutex);
    if (static_cast<uint64_t>(session_generation) == g_state.mediaSessionGeneration) {
      g_state.connected = connected;
      published = connected;
    }
  }
  if (published) {
    __android_log_print(ANDROID_LOG_INFO, kTag, "Accepted OBS caller");
  }
  return published ? JNI_TRUE : JNI_FALSE;
}

// Keep these return codes in sync with SrtNativeBridge. A shed frame is
// neither a socket failure nor a frame delivered to the transport.
enum VideoSendStatus : jint { kFailed = 0, kAccepted = 1, kNeedsIdr = 2, kSkipped = 3 };

extern "C" JNIEXPORT jint JNICALL
Java_dev_openstream_app_stream_SrtNativeBridge_nativeSendVideo(
    JNIEnv *env,
    jobject,
    jbyteArray data,
    jlong presentation_time_us,
    jint flags,
    jlong session_generation) {
  std::lock_guard<std::mutex> lock(g_state.mediaMutex);
  if (static_cast<uint64_t>(session_generation) != g_state.mediaSessionGeneration ||
      !g_state.connected || !g_state.muxer) {
    return kFailed;
  }

  const bool keyFrame = (flags & kMediaCodecBufferFlagKeyFrame) != 0;
  const bool wasWaiting = g_state.sender.isWaitingForKeyframe();
  if (wasWaiting && !keyFrame && (flags & kMediaCodecBufferFlagCodecConfig) == 0) {
    g_state.sender.recordSkippedFrame();
    return kSkipped;
  }
  const jsize size = env->GetArrayLength(data);
  std::vector<uint8_t> bytes(static_cast<size_t>(size));
  env->GetByteArrayRegion(data, 0, size, reinterpret_cast<jbyte *>(bytes.data()));

  std::vector<uint8_t> annexB = normalizeAnnexB(std::move(bytes));
  if ((flags & kMediaCodecBufferFlagCodecConfig) != 0) {
    g_state.codecConfig = std::move(annexB);
    logInfo("Stored codec config for keyframe pre-roll");
    return kAccepted;
  }

  const std::vector<uint8_t> *prefix =
      (keyFrame && !g_state.codecConfig.empty()) ? &g_state.codecConfig : nullptr;
  std::vector<uint8_t> ts = g_state.muxer->muxAccessUnit(
      annexB, static_cast<int64_t>(presentation_time_us), keyFrame, prefix);
  const bool sent = g_state.sender.sendMedia(
      std::move(ts), keyFrame, false, static_cast<int64_t>(presentation_time_us));
  if (!sent) {
    g_state.connected = false;
    return kFailed;
  }
  if (g_state.sender.isWaitingForKeyframe()) {
    return wasWaiting ? kSkipped : kNeedsIdr;
  }
  return kAccepted;
}

extern "C" JNIEXPORT void JNICALL
Java_dev_openstream_app_stream_SrtNativeBridge_nativeDisconnect(
    JNIEnv *, jobject, jlong session_generation) {
  const uint64_t generation = static_cast<uint64_t>(session_generation);
  std::lock_guard<std::mutex> lock(g_state.mediaMutex);
  if (generation < g_state.mediaSessionGeneration) {
    return;
  }
  g_state.mediaSessionGeneration = generation;
  g_state.sender.advanceLifecycleGeneration(generation);
  g_state.muxer.reset();
  g_state.codecConfig.clear();
  g_state.audioCodecConfig.clear();
  g_state.connected = false;
  g_state.audioOnly = false;
  g_state.sender.disconnect();
  logInfo("SRT bridge disconnected");
}

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_openstream_app_stream_SrtNativeBridge_nativeSendAudio(
    JNIEnv *env,
    jobject,
    jbyteArray data,
    jlong presentation_time_us,
    jint flags,
    jlong session_generation) {
  const jsize size = env->GetArrayLength(data);
  std::vector<uint8_t> bytes(static_cast<size_t>(size));
  env->GetByteArrayRegion(data, 0, size, reinterpret_cast<jbyte *>(bytes.data()));

  std::lock_guard<std::mutex> lock(g_state.mediaMutex);
  if (static_cast<uint64_t>(session_generation) != g_state.mediaSessionGeneration ||
      !g_state.connected || !g_state.muxer) {
    return JNI_FALSE;
  }

  if ((flags & kMediaCodecBufferFlagCodecConfig) != 0) {
    g_state.audioCodecConfig = std::move(bytes);
    logInfo("Stored audio codec config (ASC)");
    return JNI_TRUE;
  }

  std::vector<uint8_t> ts = g_state.muxer->muxAudioAccessUnit(
      bytes, g_state.audioCodecConfig, static_cast<int64_t>(presentation_time_us));
  const bool sent = g_state.sender.sendMedia(
      std::move(ts), false, true, static_cast<int64_t>(presentation_time_us));
  if (!sent) {
    g_state.connected = false;
  }
  return sent ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jdoubleArray JNICALL
Java_dev_openstream_app_stream_SrtNativeBridge_nativeTelemetry(
    JNIEnv *env, jobject, jlong session_generation) {
  std::lock_guard<std::mutex> lock(g_state.mediaMutex);
  if (static_cast<uint64_t>(session_generation) != g_state.mediaSessionGeneration ||
      !g_state.connected) return nullptr;
  const auto values = g_state.sender.telemetry();
  if (!values) return nullptr;
  jdoubleArray result = env->NewDoubleArray(values->size());
  if (result) env->SetDoubleArrayRegion(result, 0, values->size(), values->data());
  return result;
}
