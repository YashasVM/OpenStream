#pragma once

// Draws the camera on Linux. Included by openstream-source.cpp after libobs and FFmpeg.
//
// A decoded frame is already in GPU memory. Copying it out and handing it to OBS,
// which uploads it again, is slower than decoding it. So OBS draws the decoder's
// own surface, shared as a DMA-BUF. What cannot be shared (software decoding,
// HDR, some GPUs) and what a "Video Delay (Async)" filter needs to see goes
// through OBS's async video as on other systems.
//
// libobs calls video_render of an async source instead of drawing its async
// video. So the source keeps its type, and with it all filters and settings. Its
// async frames, after the filters, are drawn by a private helper source.

#ifdef __linux__

#include <dlfcn.h>

#include <atomic>
#include <cstdint>
#include <filesystem>
#include <memory>
#include <optional>
#include <string>
#include <vector>

#include "frame-queue.hpp"

extern "C" {
#include <libavutil/frame.h>
#include <libavutil/hwcontext.h>
#include <libavutil/hwcontext_drm.h>
}

namespace openstream {

class CameraPicture {
 public:
  struct FreeFrame {
    void operator()(AVFrame *frame) const { av_frame_free(&frame); }
  };
  // A decoded frame shared as DMA-BUF. Keeps the decoder from reusing the surface.
  struct Frame {
    std::unique_ptr<AVFrame, FreeFrame> surface;
    float matrix[16] = {};
    float range_min[3] = {};
    float range_max[3] = {};
  };
  // Surfaces held here: waiting frames, the next one, the shown one and those the GPU still reads.
  static constexpr int kHeldSurfaces = FrameQueue<Frame>::kMaxFrames + 2 + 2;
  static constexpr const char *kHelperId = "openstream_copied_picture";

  // Decoder thread: whether frames should come here instead of to OBS's async video.
  bool available() const { return ticking_ && !broken_ && !async_filter_; }

  std::optional<Frame> share(const AVFrame *decoded, video_colorspace space, video_range_type range) {
    if (!decoded->hw_frames_ctx || decoded->format != AV_PIX_FMT_VAAPI) return std::nullopt;
    const auto *pool = reinterpret_cast<const AVHWFramesContext *>(decoded->hw_frames_ctx->data);
    if (pool->sw_format != AV_PIX_FMT_NV12) return std::nullopt;
    Frame frame;
    frame.surface.reset(av_frame_alloc());
    if (!frame.surface) return std::nullopt;
    frame.surface->format = AV_PIX_FMT_DRM_PRIME;
    // Also waits until the surface is completely decoded.
    if (av_hwframe_map(frame.surface.get(), decoded, AV_HWFRAME_MAP_READ) < 0 ||
        !supported(*descriptor(frame)) ||
        !video_format_get_parameters_for_format(space, range, VIDEO_FORMAT_NV12, frame.matrix,
                                                frame.range_min, frame.range_max)) {
      give_up("the decoder cannot share its pictures");
      return std::nullopt;
    }
    return frame;
  }

  void show(Frame frame, uint64_t time_ns) { waiting_.push(std::move(frame), time_ns); }
  uint64_t excess_ns(uint64_t time_ns, uint64_t now_ns) { return waiting_.excess_ns(time_ns, now_ns); }

  // Any thread: removes the picture until the next frame.
  void clear() {
    waiting_.clear();
    size_ = 0;
    clear_ = true;
  }

  // Graphics thread, once per OBS frame.
  void tick(obs_source_t *source) {
    ticking_ = true;
    bool async_filter = false;
    if (obs_source_filter_count(source) > 0) {
      obs_source_enum_filters(source, [](obs_source_t *, obs_source_t *filter, void *found) {
        constexpr uint32_t kAsync = OBS_SOURCE_ASYNC_VIDEO;
        if ((obs_source_get_output_flags(filter) & kAsync) == kAsync) *static_cast<bool *>(found) = true;
      }, &async_filter);
    }
    async_filter_ = async_filter;
    if (clear_.exchange(false)) {
      size_ = 0;
      drop();
      if (helper_) obs_source_output_video(helper_, nullptr);
    }
    if (obs_source_frame *copied = obs_source_get_frame(source)) {
      if (!helper_) {
        // Created after the camera source, so that it ticks after it and shows the frame at once.
        obs_source_t *helper = obs_source_create_private(kHelperId, "OpenStream picture", nullptr);
        obs_source_set_async_unbuffered(helper, true);
        helper_ = helper;
      }
      obs_source_output_video(helper_, copied);
      obs_source_release_frame(source, copied);
      waiting_.clear();
      size_ = 0;
      drop();
    } else if (auto frame = waiting_.take(obs_get_video_frame_time(), obs_get_frame_interval_ns())) {
      size_ = static_cast<uint64_t>(frame->surface->width) << 32 | static_cast<uint32_t>(frame->surface->height);
      next_ = std::move(frame);
    }
  }

  // Graphics thread, for each place where the camera is visible.
  void draw() {
    if (next_ && size_) {
      Shown shown;
      if (import(*next_, shown)) {
        retire();
        shown_ = std::move(shown);
      } else {
        give_up("OBS cannot draw the decoder's pictures");
        size_ = 0;
      }
      next_.reset();
    }
    release_retired();
    if (!size_) {
      if (helper_) obs_source_video_render(helper_);
    } else if (shown_.luma) {
      draw_shown();
    }
  }

  uint32_t width() const {
    const uint64_t size = size_;
    return size ? static_cast<uint32_t>(size >> 32) : helper_ ? obs_source_get_base_width(helper_) : 0;
  }
  uint32_t height() const {
    const uint64_t size = size_;
    return size ? static_cast<uint32_t>(size) : helper_ ? obs_source_get_base_height(helper_) : 0;
  }

  // When the source is destroyed. Nothing else may run any more.
  void destroy() {
    waiting_.clear();
    drop();
    if (effect_) {
      obs_enter_graphics();
      gs_effect_destroy(effect_);
      obs_leave_graphics();
      effect_ = nullptr;
    }
    if (obs_source_t *helper = helper_.exchange(nullptr)) obs_source_release(helper);
  }

 private:
  static constexpr uint32_t kFormatR8 = MKTAG('R', '8', ' ', ' ');
  static constexpr uint32_t kFormatGR88 = MKTAG('G', 'R', '8', '8');
  static constexpr uint64_t kUnknownModifier = 0x00ffffffffffffffULL;

  struct Shown {
    Frame frame;
    gs_texture_t *luma = nullptr;
    gs_texture_t *chroma = nullptr;
  };
  struct Retired {
    std::unique_ptr<AVFrame, FreeFrame> surface;
    void *fence;
  };

  // libobs has no public way to ask whether the GPU has finished drawing.
  struct Fences {
    void *(*create)(unsigned, unsigned) = nullptr;
    unsigned (*wait)(void *, unsigned, uint64_t) = nullptr;
    void (*destroy)(void *) = nullptr;
    void (*finish)() = nullptr;
    Fences() {
      void *egl = dlopen("libEGL.so.1", RTLD_LAZY | RTLD_LOCAL);
      if (!egl) return;
      const auto find = reinterpret_cast<void *(*)(const char *)>(dlsym(egl, "eglGetProcAddress"));
      if (!find) return;
      create = reinterpret_cast<decltype(create)>(find("glFenceSync"));
      wait = reinterpret_cast<decltype(wait)>(find("glClientWaitSync"));
      destroy = reinterpret_cast<decltype(destroy)>(find("glDeleteSync"));
      finish = reinterpret_cast<decltype(finish)>(find("glFinish"));
    }
    explicit operator bool() const { return create && wait && destroy && finish; }
  };
  static const Fences &fences() {
    static const Fences instance;
    return instance;
  }

  static const AVDRMFrameDescriptor *descriptor(const Frame &frame) {
    return reinterpret_cast<const AVDRMFrameDescriptor *>(frame.surface->data[0]);
  }

  static bool supported(const AVDRMFrameDescriptor &desc) {
    if (desc.nb_layers != 2 || desc.layers[0].format != kFormatR8 || desc.layers[1].format != kFormatGR88 ||
        desc.layers[0].nb_planes != 1 || desc.layers[1].nb_planes != 1) return false;
    for (int i = 0; i < 2; ++i) {
      // Without a modifier only the GPU that made the surface knows its layout.
      if (desc.objects[desc.layers[i].planes[0].object_index].format_modifier == kUnknownModifier && !single_gpu())
        return false;
    }
    return true;
  }

  static bool single_gpu() {
    static const bool single = [] {
      int count = 0;
      std::error_code error;
      for (const auto &entry : std::filesystem::directory_iterator("/dev/dri", error))
        count += entry.path().filename().string().rfind("renderD", 0) == 0;
      return count == 1;
    }();
    return single;
  }

  void give_up(const char *reason) {
    if (!broken_.exchange(true))
      blog(LOG_INFO, "[OpenStream] Copying camera pictures through memory: %s", reason);
  }

  static gs_texture_t *import_plane(const AVDRMFrameDescriptor &desc, int layer, uint32_t width, uint32_t height,
                                    gs_color_format format) {
    const auto &plane = desc.layers[layer].planes[0];
    const auto &object = desc.objects[plane.object_index];
    const auto stride = static_cast<uint32_t>(plane.pitch);
    const auto offset = static_cast<uint32_t>(plane.offset);
    const uint64_t modifier = object.format_modifier;
    return gs_texture_create_from_dmabuf(width, height, desc.layers[layer].format, format, 1, &object.fd, &stride,
                                         &offset, modifier == kUnknownModifier ? nullptr : &modifier);
  }

  static bool import(Frame &frame, Shown &shown) {
    if (!fences()) return false;
    const auto &desc = *descriptor(frame);
    const auto width = static_cast<uint32_t>(frame.surface->width);
    const auto height = static_cast<uint32_t>(frame.surface->height);
    shown.luma = import_plane(desc, 0, width, height, GS_R8);
    shown.chroma = shown.luma ? import_plane(desc, 1, (width + 1) / 2, (height + 1) / 2, GS_R8G8) : nullptr;
    if (!shown.chroma) {
      gs_texture_destroy(shown.luma);
      return false;
    }
    shown.frame = std::move(frame);
    return true;
  }

  // The GPU may still be drawing the shown frame. Its surface goes back to the decoder afterwards.
  void retire() {
    if (!shown_.luma) return;
    gs_texture_destroy(shown_.luma);
    gs_texture_destroy(shown_.chroma);
    retired_.push_back({std::move(shown_.frame.surface), fences().create(0x9117 /* GL_SYNC_GPU_COMMANDS_COMPLETE */, 0)});
    shown_ = {};
  }

  // Gives surfaces back that the GPU has finished with. Only waits for all of
  // them, or when the GPU is several frames behind.
  void release_retired(bool all = false) {
    while (!retired_.empty()) {
      const bool wait = all || retired_.size() > 2;
      void *fence = retired_.front().fence;
      const unsigned result = fence ? fences().wait(fence, wait ? 1 /* flush */ : 0, wait ? 100'000'000 : 0) : 0;
      if (result == 0x911B /* GL_TIMEOUT_EXPIRED */ && !wait) return;
      if (result != 0x911A /* GL_ALREADY_SIGNALED */ && result != 0x911C /* GL_CONDITION_SATISFIED */) fences().finish();
      if (fence) fences().destroy(fence);
      retired_.erase(retired_.begin());
    }
  }

  void drop() {
    next_.reset();
    if (!shown_.luma && retired_.empty()) return;
    obs_enter_graphics();
    retire();
    release_retired(true);
    obs_leave_graphics();
  }

  void draw_shown() {
    if (!effect_) {
      char *error = nullptr;
      effect_ = gs_effect_create(kEffect, "openstream-camera-picture", &error);
      if (!effect_) blog(LOG_ERROR, "[OpenStream] Camera shader: %s", error ? error : "unknown error");
      bfree(error);
      if (!effect_) {
        give_up("the shader does not work");
        size_ = 0;
        return;
      }
    }
    // The same choice as libobs makes for async video.
    const bool linear = gs_get_linear_srgb() || gs_get_color_space() != GS_CS_SRGB;
    const auto param = [&](const char *name) { return gs_effect_get_param_by_name(effect_, name); };
    const Frame &frame = shown_.frame;
    gs_effect_set_texture(param("luma"), shown_.luma);
    gs_effect_set_texture(param("chroma"), shown_.chroma);
    gs_effect_set_val(param("to_r"), &frame.matrix[0], 4 * sizeof(float));
    gs_effect_set_val(param("to_g"), &frame.matrix[4], 4 * sizeof(float));
    gs_effect_set_val(param("to_b"), &frame.matrix[8], 4 * sizeof(float));
    gs_effect_set_val(param("range_min"), frame.range_min, 3 * sizeof(float));
    gs_effect_set_val(param("range_max"), frame.range_max, 3 * sizeof(float));
    gs_effect_set_float(param("chroma_shift"), 0.5f / static_cast<float>(gs_texture_get_width(shown_.luma)));
    const bool previous = gs_framebuffer_srgb_enabled();
    gs_enable_framebuffer_srgb(linear);
    while (gs_effect_loop(effect_, linear ? "DrawLinear" : "Draw")) gs_draw_sprite(shown_.luma, 0, 0, 0);
    gs_enable_framebuffer_srgb(previous);
  }

  // chroma_shift: chroma samples sit on the left of each pair of pixels.
  static constexpr const char *kEffect = R"(
uniform float4x4 ViewProj;
uniform texture2d luma;
uniform texture2d chroma;
uniform float4 to_r;
uniform float4 to_g;
uniform float4 to_b;
uniform float3 range_min;
uniform float3 range_max;
uniform float chroma_shift;
sampler_state smooth_sampler {
	Filter   = Linear;
	AddressU = Clamp;
	AddressV = Clamp;
};
struct VertData {
	float4 pos : POSITION;
	float2 uv  : TEXCOORD0;
};
VertData VSDraw(VertData v)
{
	VertData o;
	o.pos = mul(float4(v.pos.xyz, 1.0), ViewProj);
	o.uv = v.uv;
	return o;
}
float3 Rgb(float2 uv)
{
	float3 yuv = float3(luma.Sample(smooth_sampler, uv).x,
	                    chroma.Sample(smooth_sampler, float2(uv.x + chroma_shift, uv.y)).xy);
	yuv = clamp(yuv, range_min, range_max);
	return saturate(float3(dot(to_r.xyz, yuv) + to_r.w, dot(to_g.xyz, yuv) + to_g.w, dot(to_b.xyz, yuv) + to_b.w));
}
float ToLinear(float u)
{
	return (u <= 0.04045) ? (u / 12.92) : pow((u + 0.055) / 1.055, 2.4);
}
float4 PSDraw(VertData v) : TARGET
{
	return float4(Rgb(v.uv), 1.0);
}
float4 PSDrawLinear(VertData v) : TARGET
{
	float3 rgb = Rgb(v.uv);
	return float4(ToLinear(rgb.x), ToLinear(rgb.y), ToLinear(rgb.z), 1.0);
}
technique Draw
{
	pass
	{
		vertex_shader = VSDraw(v);
		pixel_shader  = PSDraw(v);
	}
}
technique DrawLinear
{
	pass
	{
		vertex_shader = VSDraw(v);
		pixel_shader  = PSDrawLinear(v);
	}
}
)";

  std::atomic<bool> ticking_ = false;
  std::atomic<bool> broken_ = false;
  std::atomic<bool> async_filter_ = false;
  std::atomic<bool> clear_ = false;
  std::atomic<uint64_t> size_ = 0;  // Width << 32 | height, or 0 while the helper shows the picture.
  std::atomic<obs_source_t *> helper_ = nullptr;
  FrameQueue<Frame> waiting_;
  std::optional<Frame> next_;
  Shown shown_;
  std::vector<Retired> retired_;
  gs_effect_t *effect_ = nullptr;
};

}  // namespace openstream

#else

namespace openstream {
// Elsewhere OBS's async video draws the camera.
struct CameraPicture {
  struct Frame {};
  bool available() const { return false; }
  std::optional<Frame> share(const AVFrame *, video_colorspace, video_range_type) { return std::nullopt; }
  void show(Frame, uint64_t) {}
  uint64_t excess_ns(uint64_t, uint64_t) { return 0; }
  void clear() {}
  void destroy() {}
};
}  // namespace openstream

#endif
