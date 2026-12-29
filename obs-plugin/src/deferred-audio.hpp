#pragma once

#include "iso-video-params.hpp"

extern "C" {
#include <libavcodec/avcodec.h>
#include <libavformat/avformat.h>
#include <libavutil/channel_layout.h>
}

namespace openstream {

// Finds the best audio stream in format_ctx, falling back to an unprobed
// programme audio stream (sample_rate == 0 or nb_channels == 0) when a small
// probesize finished inside a large initial video keyframe before any audio
// packet arrived. Returns -1 only when the programme truly lists no audio.
inline int find_audio_stream_index(AVFormatContext *format_ctx,
                                   int video_stream_index = -1,
                                   bool *needs_deferred_open = nullptr) {
  if (needs_deferred_open) *needs_deferred_open = false;
  if (!format_ctx) return -1;

  const int best = av_find_best_stream(format_ctx, AVMEDIA_TYPE_AUDIO, -1,
                                       video_stream_index, nullptr, 0);
  if (best >= 0 && format_ctx->streams[best] &&
      format_ctx->streams[best]->codecpar) {
    const AVCodecParameters *par = format_ctx->streams[best]->codecpar;
    if (par->sample_rate > 0 && par->ch_layout.nb_channels > 0) {
      return best;
    }
    if (avcodec_find_decoder(par->codec_id) != nullptr) {
      if (needs_deferred_open) *needs_deferred_open = true;
      return best;
    }
  }

  auto pick_from_list = [&](const unsigned *indices, unsigned count) -> int {
    for (unsigned i = 0; i < count; ++i) {
      const unsigned idx = indices ? indices[i] : i;
      if (idx >= format_ctx->nb_streams) continue;
      const AVStream *st = format_ctx->streams[idx];
      if (!st || !st->codecpar ||
          st->codecpar->codec_type != AVMEDIA_TYPE_AUDIO) {
        continue;
      }
      if (!avcodec_find_decoder(st->codecpar->codec_id)) continue;
      if (needs_deferred_open) {
        *needs_deferred_open = (st->codecpar->sample_rate <= 0 ||
                                st->codecpar->ch_layout.nb_channels <= 0);
      }
      return static_cast<int>(idx);
    }
    return -1;
  };

  if (video_stream_index >= 0) {
    AVProgram *prog =
        av_find_program_from_stream(format_ctx, nullptr, video_stream_index);
    if (prog && prog->nb_stream_indexes > 0) {
      const int found =
          pick_from_list(prog->stream_index, prog->nb_stream_indexes);
      if (found >= 0) return found;
    }
  }
  return pick_from_list(nullptr, format_ctx->nb_streams);
}

// Opens an audio decoder from codecpar, filling missing AAC sample_rate and
// channel layout from the first ADTS packet when the stream opened unprobed.
// Returns an owning AVCodecContext* (caller frees with avcodec_free_context)
// or nullptr on failure; optional err_out receives the FFmpeg error code.
inline AVCodecContext *open_audio_decoder_from_params(
    const AVCodecParameters *codecpar,
    const AVPacket *first_packet = nullptr,
    int *err_out = nullptr) {
  if (err_out) *err_out = 0;
  if (!codecpar) {
    if (err_out) *err_out = AVERROR(EINVAL);
    return nullptr;
  }
  const AVCodec *decoder = avcodec_find_decoder(codecpar->codec_id);
  if (!decoder) {
    if (err_out) *err_out = AVERROR_DECODER_NOT_FOUND;
    return nullptr;
  }

  AVCodecContext *codec_ctx = avcodec_alloc_context3(decoder);
  if (!codec_ctx) {
    if (err_out) *err_out = AVERROR(ENOMEM);
    return nullptr;
  }

  int result = avcodec_parameters_to_context(codec_ctx, codecpar);
  if (result < 0) {
    if (err_out) *err_out = result;
    avcodec_free_context(&codec_ctx);
    return nullptr;
  }

  if ((codec_ctx->sample_rate <= 0 || codec_ctx->ch_layout.nb_channels <= 0) &&
      first_packet && first_packet->data && first_packet->size >= 7 &&
      codecpar->codec_id == AV_CODEC_ID_AAC) {
    const auto adts = openstream::iso::parse_adts_header(
        first_packet->data, static_cast<size_t>(first_packet->size));
    if (adts.valid) {
      if (codec_ctx->sample_rate <= 0) {
        codec_ctx->sample_rate = adts.sample_rate;
      }
      if (codec_ctx->ch_layout.nb_channels <= 0) {
        av_channel_layout_default(&codec_ctx->ch_layout, adts.channels);
      }
    }
  }

  if (codec_ctx->sample_rate <= 0 || codec_ctx->ch_layout.nb_channels <= 0) {
    if (err_out) *err_out = AVERROR(EAGAIN);
    avcodec_free_context(&codec_ctx);
    return nullptr;
  }

  result = avcodec_open2(codec_ctx, decoder, nullptr);
  if (result < 0) {
    if (err_out) *err_out = result;
    avcodec_free_context(&codec_ctx);
    return nullptr;
  }
  return codec_ctx;
}

}  // namespace openstream
