// SPDX-License-Identifier: GPL-3.0-or-later
#include "surface_avc.h"

#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES2/gl2.h>
#include <GLES2/gl2ext.h>
#include <android/hardware_buffer.h>
#include <android/log.h>
#include <android/native_window.h>
#include <media/NdkMediaCodec.h>
#include <media/NdkMediaFormat.h>
#include <unistd.h>

#include <algorithm>
#include <chrono>
#include <climits>
#include <condition_variable>
#include <cstdio>
#include <cstring>
#include <deque>
#include <mutex>
#include <thread>

namespace {
using Format = std::unique_ptr<AMediaFormat, decltype(&AMediaFormat_delete)>;
using Bytes = std::vector<uint8_t>;

bool error(const char* stage, int code = 0) {
  __android_log_print(ANDROID_LOG_WARN, "SurfaceAvc", "%s (%d)", stage, code);
  return false;
}

template <typename T>
T extension(const char* name) {
  return reinterpret_cast<T>(eglGetProcAddress(name));
}

// MediaCodec may publish SPS/PPS via output format metadata, codec-config
// buffers, or in band. Keep the first VCL unit and subsequent slices intact.
struct AccessUnit {
  Bytes sps, pps;
  static size_t start(const uint8_t* p, size_t n, size_t from) {
    for (size_t i = from + 2; i < n; ++i)
      if (p[i] == 1 && !p[i-1] && !p[i-2]) return i-2;
    return n;
  }

  bool parse(const uint8_t* p, size_t n, Bytes& out, bool& idr) {
    size_t pos = start(p, n, 0);
    if (pos == n || pos > 1 || (pos && p[0])) return false;
    while (pos < n) {
      const size_t begin = pos + 3;
      if (begin >= n) return false;
      const int type = p[begin] & 31;
      if (type == 1 || type == 5) {
        idr = type == 5;
        if (idr) {
          if (sps.empty() || pps.empty()) return false;
          out.insert(out.end(), sps.begin(), sps.end());
          out.insert(out.end(), pps.begin(), pps.end());
        }
        out.insert(out.end(), {0, 0, 0, 1});
        out.insert(out.end(), p + begin, p + n);
        return true;
      }
      pos = start(p, n, begin);
      if (type != 7 && type != 8) continue;
      size_t end = pos;
      while (end > begin && !p[end-1]) --end;
      Bytes& param = type == 7 ? sps : pps;
      param.assign({0, 0, 0, 1});
      param.insert(param.end(), p + begin, p + end);
    }
    return true;
  }
};

GLuint shader(GLenum type, const char* src) {
  GLuint id = glCreateShader(type);
  glShaderSource(id, 1, &src, nullptr);
  glCompileShader(id);
  GLint ok = GL_FALSE;
  glGetShaderiv(id, GL_COMPILE_STATUS, &ok);
  if (ok) return id;
  glDeleteShader(id);
  return 0;
}
}  // namespace

struct SurfaceAvc::Impl {
  AMediaCodec* codec = nullptr;
  bool started = false, first = true;
  ANativeWindow* window = nullptr;
  char component[128]{};
  EGLDisplay display = EGL_NO_DISPLAY;
  EGLSurface surface = EGL_NO_SURFACE;
  EGLContext context = EGL_NO_CONTEXT;
  PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC nativeBuffer = nullptr;
  PFNEGLCREATEIMAGEKHRPROC createImage = nullptr;
  PFNEGLDESTROYIMAGEKHRPROC destroyImage = nullptr;
  PFNGLEGLIMAGETARGETTEXTURE2DOESPROC attach = nullptr;
  PFNEGLPRESENTATIONTIMEANDROIDPROC timestamp = nullptr;
  PFNEGLCREATESYNCKHRPROC createSync = nullptr;
  PFNEGLDESTROYSYNCKHRPROC destroySync = nullptr;
  PFNEGLDUPNATIVEFENCEFDANDROIDPROC dupFence = nullptr;
  struct Job {
    uint32_t seq;
    int64_t pts;
    bool needIdr;
    Bytes result;
  };
  std::mutex mutex;
  std::condition_variable changed;
  std::deque<Job> jobs;
  Bytes spare;
  bool stop = false;
  std::thread worker;

  ~Impl() {
    {
      std::lock_guard<std::mutex> lock(mutex);
      stop = true;
      changed.notify_all();
    }
    if (worker.joinable()) worker.join();
    if (display != EGL_NO_DISPLAY) {
      if (context != EGL_NO_CONTEXT && eglGetCurrentContext() == context)
        eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
      if (surface != EGL_NO_SURFACE) eglDestroySurface(display, surface);
      if (context != EGL_NO_CONTEXT) eglDestroyContext(display, context);
      eglTerminate(display);
    }
    if (window) ANativeWindow_release(window);
    if (started) AMediaCodec_stop(codec);
    if (codec) AMediaCodec_delete(codec);
  }

  bool init(int width, int height, int fps, int bitrate, const char* name) {
    if (eglGetCurrentContext() != EGL_NO_CONTEXT) return error("producer already has EGL context");
    codec = name && *name ? AMediaCodec_createCodecByName(name)
                          : AMediaCodec_createEncoderByType("video/avc");
    if (!codec) return error("create");
    char* selected = nullptr;
    if (AMediaCodec_getName(codec, &selected) != AMEDIA_OK || !selected) return error("name");
    snprintf(component, sizeof(component), "%s", selected);
    AMediaCodec_releaseName(codec, selected);
    if (!strncmp(component, "c2.android.", 11) || !strncmp(component, "OMX.google.", 11))
      return error("software codec");
    Format f(AMediaFormat_new(), AMediaFormat_delete);
    if (!f) return error("format");
    auto set = [&](const char* key, int value) { AMediaFormat_setInt32(f.get(), key, value); };
    AMediaFormat_setString(f.get(), "mime", "video/avc");
    set("width", width);
    set("height", height);
    set("frame-rate", fps);
    set("bitrate", bitrate);
    set("color-format", 0x7f000789);  // MediaCodecInfo.COLOR_FormatSurface
    set("i-frame-interval", 2);
    set("max-bframes", 0);
    set("profile", 1);  // AVC Baseline
    set("priority", 0);
    set("operating-rate", INT_MAX);
    set("latency", 0);
    set("bitrate-mode", 2);
    set("allow-frame-drop", 0);
    auto status = AMediaCodec_configure(codec, f.get(), nullptr, nullptr,
                                        AMEDIACODEC_CONFIGURE_FLAG_ENCODE);
    if (status != AMEDIA_OK) return error("configure", status);
    status = AMediaCodec_createInputSurface(codec, &window);
    if (status != AMEDIA_OK || !window) return error("input surface", status);
    status = AMediaCodec_start(codec);
    if (status != AMEDIA_OK) return error("start", status);
    started = true;
    if (!setupEgl(width, height)) return false;
    worker = std::thread([this] {
      if (!drain()) {
        std::lock_guard<std::mutex> lock(mutex);
        stop = true;
        changed.notify_all();
      }
    });
    return true;
  }

  bool setupEgl(int width, int height) {
    display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    if (display == EGL_NO_DISPLAY || !eglInitialize(display, nullptr, nullptr))
      return error("display", eglGetError());
    const EGLint cfg[] = {EGL_SURFACE_TYPE, EGL_WINDOW_BIT, EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
                          EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8,
                          EGL_RECORDABLE_ANDROID, EGL_TRUE, EGL_NONE};
    EGLConfig config;
    EGLint count = 0;
    if (!eglChooseConfig(display, cfg, &config, 1, &count) || count != 1)
      return error("recordable EGL config", eglGetError());
    const EGLint attrs[] = {EGL_CONTEXT_CLIENT_VERSION, 2, EGL_NONE};
    context = eglCreateContext(display, config, EGL_NO_CONTEXT, attrs);
    surface = eglCreateWindowSurface(display, config, window, nullptr);
    if (context == EGL_NO_CONTEXT || surface == EGL_NO_SURFACE ||
        !eglMakeCurrent(display, surface, surface, context)) return error("EGL surface", eglGetError());
    nativeBuffer = extension<decltype(nativeBuffer)>("eglGetNativeClientBufferANDROID");
    createImage = extension<decltype(createImage)>("eglCreateImageKHR");
    destroyImage = extension<decltype(destroyImage)>("eglDestroyImageKHR");
    attach = extension<decltype(attach)>("glEGLImageTargetTexture2DOES");
    timestamp = extension<decltype(timestamp)>("eglPresentationTimeANDROID");
    createSync = extension<decltype(createSync)>("eglCreateSyncKHR");
    destroySync = extension<decltype(destroySync)>("eglDestroySyncKHR");
    dupFence = extension<decltype(dupFence)>("eglDupNativeFenceFDANDROID");
    if (!nativeBuffer || !createImage || !destroyImage || !attach || !timestamp)
      return error("EGL image extensions");
    const GLuint v = shader(GL_VERTEX_SHADER,
        "attribute vec2 pos; varying highp vec2 uv;"
        "void main(){gl_Position=vec4(pos,0.,1.);uv=vec2(pos.x,-pos.y)*.5+.5;}");
    const GLuint f = shader(GL_FRAGMENT_SHADER,
        "precision highp float; varying highp vec2 uv; uniform sampler2D image;"
        "void main(){gl_FragColor=vec4(texture2D(image,uv).rgb,1.);}");
    if (!v || !f) return error("shader");
    const GLuint program = glCreateProgram();
    glAttachShader(program, v);
    glAttachShader(program, f);
    glDeleteShader(v);
    glDeleteShader(f);
    glBindAttribLocation(program, 0, "pos");
    glLinkProgram(program);
    GLint ok = 0;
    glGetProgramiv(program, GL_LINK_STATUS, &ok);
    if (!ok) return error("link");
    glUseProgram(program);
    glUniform1i(glGetUniformLocation(program, "image"), 0);
    static const GLfloat corners[] = {-1, -1, 3, -1, -1, 3};
    glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 0, corners);
    glEnableVertexAttribArray(0);
    glViewport(0, 0, width, height);
    glDisable(GL_DITHER);
    return glGetError() == GL_NO_ERROR || error("GL setup");
  }

  bool draw(AHardwareBuffer* src, int64_t pts, int* releaseFd) {
    AHardwareBuffer_Desc desc{};
    AHardwareBuffer_describe(src, &desc);
    // Format 5 is Android HAL_PIXEL_FORMAT_BGRA_8888 on devices exporting it.
    if (desc.layers != 1 || !(desc.usage & AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE) ||
        (desc.format != AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM &&
         desc.format != AHARDWAREBUFFER_FORMAT_R8G8B8X8_UNORM && desc.format != 5))
      return error("unsupported hardware buffer", desc.format);
    const EGLint attrs[] = {EGL_IMAGE_PRESERVED_KHR, EGL_TRUE, EGL_NONE};
    EGLImageKHR image = createImage(display, EGL_NO_CONTEXT, EGL_NATIVE_BUFFER_ANDROID,
                                    nativeBuffer(src), attrs);
    if (image == EGL_NO_IMAGE_KHR) return error("EGL import", eglGetError());
    GLuint texture = 0;
    glGenTextures(1, &texture);
    glBindTexture(GL_TEXTURE_2D, texture);
    attach(GL_TEXTURE_2D, image);
    destroyImage(display, image);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    glDrawArrays(GL_TRIANGLES, 0, 3);
    glDeleteTextures(1, &texture);
    EGLSyncKHR sync = EGL_NO_SYNC_KHR;
    if (releaseFd && createSync && destroySync && dupFence)
      sync = createSync(display, EGL_SYNC_NATIVE_FENCE_ANDROID, nullptr);
    if (glGetError() != GL_NO_ERROR || !timestamp(display, surface, pts * 1000) ||
        !eglSwapBuffers(display, surface)) {
      const EGLint status = eglGetError();
      if (sync != EGL_NO_SYNC_KHR) destroySync(display, sync);
      glFinish();
      return error("draw", status);
    }
    // eglSwapBuffers implicitly flushes the draw and fence. Let the encoder
    // consume the submitted frame before doing any CPU-side synchronization.
    int fd = -1;
    if (sync != EGL_NO_SYNC_KHR) {
      fd = dupFence(display, sync);
      destroySync(display, sync);
    }
    if (fd < 0) glFinish();
    if (releaseFd) *releaseFd = fd;
    return true;
  }

  bool drain() {
    AccessUnit units;
    Bytes result;
    for (;;) {
      {
        std::unique_lock<std::mutex> lock(mutex);
        changed.wait(lock, [&] { return stop || (!jobs.empty() && jobs.back().result.empty()); });
        if (stop) return true;
        if (spare.capacity() > result.capacity()) result.swap(spare);
      }
      AMediaCodecBufferInfo info{};
      const auto index = AMediaCodec_dequeueOutputBuffer(codec, &info, 20000);
      if (index == AMEDIACODEC_INFO_TRY_AGAIN_LATER ||
          index == AMEDIACODEC_INFO_OUTPUT_BUFFERS_CHANGED) continue;
      result.clear();
      bool idr = false;
      if (index == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED) {
        Format fmt(AMediaCodec_getOutputFormat(codec), AMediaFormat_delete);
        if (!fmt) return error("output format");
        for (auto key : {"csd-0", "csd-1"}) {
          void* data = nullptr;
          size_t length = 0;
          if (AMediaFormat_getBuffer(fmt.get(), key, &data, &length) && data && length)
            units.parse(static_cast<const uint8_t*>(data), length, result, idr);
        }
        continue;
      }
      if (index < 0) return error("dequeue", index);
      size_t capacity = 0;
      auto* data = AMediaCodec_getOutputBuffer(codec, index, &capacity);
      const bool valid = info.size == 0 ||
          (data && info.offset >= 0 && info.size > 0 && size_t(info.offset) + info.size <= capacity &&
           units.parse(data + info.offset, info.size, result, idr));
      if (AMediaCodec_releaseOutputBuffer(codec, index, false) != AMEDIA_OK || !valid ||
          (info.flags & (AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM | AMEDIACODEC_BUFFER_FLAG_PARTIAL_FRAME)))
        return error("invalid output");
      if (result.empty()) continue;
      std::lock_guard<std::mutex> lock(mutex);
      auto job = std::find_if(jobs.begin(), jobs.end(), [](const Job& j){ return j.result.empty(); });
      if (job == jobs.end() || job->pts != info.presentationTimeUs || (job->needIdr && !idr))
        return error("unexpected PTS or IDR", static_cast<int>(info.presentationTimeUs));
      job->result = std::move(result);
      changed.notify_all();
    }
  }
};

SurfaceAvc::SurfaceAvc() = default;
SurfaceAvc::~SurfaceAvc() = default;
void SurfaceAvc::close() { impl_.reset(); }
const char* SurfaceAvc::name() const { return impl_ ? impl_->component : ""; }

bool SurfaceAvc::open(int width, int height, int fps, int bitrate, const char* codecName) {
  close();
  if (width < 16 || height < 16 || width > 4096 || height > 2160 || (width | height) & 1 ||
      fps < 1 || fps > 120 || bitrate < 0) return false;
  if (!bitrate) bitrate = std::clamp(width * height * fps / 8, 2000000, 40000000);
  auto state = std::make_unique<Impl>();
  if (!state->init(width, height, fps, bitrate, codecName)) return false;
  impl_ = std::move(state);
  return true;
}

bool SurfaceAvc::submit(AHardwareBuffer* src, int64_t pts, bool forceIdr, uint32_t seq,
                        int* releaseFd) {
  if (releaseFd) *releaseFd = -1;
  if (!impl_ || !src || pts < 0 || pts > INT64_MAX / 1000) return false;
  auto& s = *impl_;
  {
    std::lock_guard<std::mutex> lock(s.mutex);
    if (s.stop || s.jobs.size() >= 3) return false;
  }
  if (forceIdr && !s.first) {
    Format f(AMediaFormat_new(), AMediaFormat_delete);
    if (!f) return false;
    AMediaFormat_setInt32(f.get(), "request-sync", 0);
    if (AMediaCodec_setParameters(s.codec, f.get()) != AMEDIA_OK) return error("sync request");
  }
  {
    std::lock_guard<std::mutex> lock(s.mutex);
    s.jobs.push_back({seq, pts, forceIdr || s.first, {}});
    s.changed.notify_all();
  }
  if (!s.draw(src, pts, releaseFd)) {
    std::lock_guard<std::mutex> lock(s.mutex);
    s.stop = true;
    s.changed.notify_all();
    return false;
  }
  s.first = false;
  return true;
}

bool SurfaceAvc::receive(uint32_t sequence, Bytes& annexB, int timeoutMs) {
  annexB.clear();
  if (!impl_ || timeoutMs < 0) return false;
  auto& s = *impl_;
  std::unique_lock<std::mutex> lock(s.mutex);
  if (!s.changed.wait_for(lock, std::chrono::milliseconds(timeoutMs), [&] {
        return s.stop || (!s.jobs.empty() && !s.jobs.front().result.empty());
      })) return error("timeout");
  if (s.stop || s.jobs.front().seq != sequence) return error("unexpected sequence");
  annexB.swap(s.jobs.front().result);
  // Recycle the consumer's prior output allocation on the dequeue thread.
  if (s.jobs.front().result.capacity() > s.spare.capacity())
    s.spare.swap(s.jobs.front().result);
  s.jobs.pop_front();
  return true;
}
