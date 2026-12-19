// SPDX-License-Identifier: GPL-3.0-or-later
#include "hw_avc.h"

#include <android/log.h>
#include <media/NdkMediaCodec.h>
#include <media/NdkMediaFormat.h>

#include <algorithm>
#include <chrono>
#include <condition_variable>
#include <deque>
#include <mutex>
#include <climits>
#include <cstdio>
#include <cstring>
#include <memory>

namespace {
using Clock = std::chrono::steady_clock;
using Format = std::unique_ptr<AMediaFormat, decltype(&AMediaFormat_delete)>;
using Bytes = std::vector<uint8_t>;
constexpr int kNV12 = 21;  // MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar

// MediaCodec AVC buffers use Annex B, including csd-0 and csd-1. Save the
// parameter sets even if the codec supplies both in one codec-config buffer.
size_t startCode(const uint8_t* p, size_t n, size_t from) {
  for (size_t i = from + 2; i < n; ++i)
    if (p[i] == 1 && !p[i - 1] && !p[i - 2]) return i - 2;
  return n;
}

bool unpack(const uint8_t* p, size_t n, Bytes& sps, Bytes& pps, Bytes& out, bool& idr, bool& frame) {
  size_t i = startCode(p, n, 0);
  if (i == n || i > 1 || (i && p[0])) return false;
  while (i < n) {
    size_t begin = i + 3;
    if (begin >= n) return false;
    int type = p[begin] & 31;
    if (type == 1 || type == 5) {
      // Keep subsequent slices together without scanning the encoded picture.
      idr = type == 5;
      frame = true;
      out.insert(out.end(), {0, 0, 0, 1});
      out.insert(out.end(), p + begin, p + n);
      break;
    }
    i = startCode(p, n, begin);
    size_t end = i;
    while (end > begin && !p[end - 1]) --end;
    auto& dst = type == 7 ? sps : type == 8 ? pps : out;
    if (type == 7 || type == 8) dst.clear();
    dst.insert(dst.end(), {0, 0, 0, 1});
    dst.insert(dst.end(), p + begin, p + end);
  }
  return true;
}

void copyPlane(uint8_t* dst, int pitch, int lines, const uint8_t* src, int stride,
               int width, int height, int pad) {
  if (pitch == width && stride == width) {
    memcpy(dst, src, size_t(width) * height);
  } else {
    for (int i = 0; i < height; ++i) {
      memcpy(dst + size_t(pitch) * i, src + size_t(stride) * i, width);
      if (pitch > width) memset(dst + size_t(pitch) * i + width, pad, pitch - width);
    }
  }
  if (lines > height) memset(dst + size_t(pitch) * height, pad, size_t(pitch) * (lines - height));
}
}  // namespace

// Callbacks only transfer ownership of indices. Keep codec calls and all
// guest-visible replies on the stream owner, preserving the VT source lifetime.
struct HwAvc::Events {
  struct Event { int32_t index; AMediaCodecBufferInfo info; };
  std::mutex lock;
  std::condition_variable ready;
  std::deque<Event> inputs, outputs;
  bool failed = false;
  void push(bool input, int32_t index, AMediaCodecBufferInfo info = {}) {
    std::lock_guard guard(lock);
    auto& q = input ? inputs : outputs;
    if (q.size() >= 128) failed = true;
    else q.push_back({index, info});
    ready.notify_one();
  }
  int take(int64_t us, AMediaCodecBufferInfo* info = nullptr) {
    std::unique_lock guard(lock);
    auto& q = info ? outputs : inputs;
    if (!failed && q.empty() && us > 0)
      ready.wait_for(guard, std::chrono::microseconds(us), [&]{ return failed || !q.empty(); });
    if (failed) return AMEDIA_ERROR_UNKNOWN;
    if (q.empty()) return AMEDIACODEC_INFO_TRY_AGAIN_LATER;
    auto event = q.front();
    q.pop_front();
    if (info) *info = event.info;
    return event.index;
  }
  bool attach(AMediaCodec* codec) {
    AMediaCodecOnAsyncNotifyCallback cb{};
    cb.onAsyncInputAvailable = [](AMediaCodec*, void* ctx, int32_t i) {
      static_cast<Events*>(ctx)->push(true, i);
    };
    cb.onAsyncOutputAvailable = [](AMediaCodec*, void* ctx, int32_t i, AMediaCodecBufferInfo* info) {
      static_cast<Events*>(ctx)->push(false, i, *info);
    };
    cb.onAsyncFormatChanged = [](AMediaCodec*, void* ctx, AMediaFormat*) {
      static_cast<Events*>(ctx)->push(false, AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED);
    };
    cb.onAsyncError = [](AMediaCodec*, void* ctx, media_status_t, int32_t, const char*) {
      auto& e = *static_cast<Events*>(ctx);
      std::lock_guard guard(e.lock);
      e.failed = true;
      e.ready.notify_one();
    };
    return AMediaCodec_setAsyncNotifyCallback(codec, cb, this) == AMEDIA_OK;
  }
};

HwAvc::HwAvc() = default;
HwAvc::~HwAvc() { close(); }

void HwAvc::close() {
  // Stopping the codec reclaims all client-owned indices, including any
  // unused reservation from the final frame of this session.
  nextInput_ = -1;
  nextData_ = nullptr;
  nextCapacity_ = 0;
  if (started_) AMediaCodec_stop(codec_);
  if (codec_) AMediaCodec_delete(codec_);
  events_.reset();
  started_ = false;
  codec_ = nullptr;
  first_ = true;
  name_[0] = 0;
  sps_.clear();
  pps_.clear();
}

// The bitrate is one of the few things a running encoder takes: the requested refresh and the
// frames after it are coded to a smaller budget, then the frame after them to the full one.
void HwAvc::setBitrate(int bitrate) {
  if (!codec_ || bitrate <= 0) return;
  Format params(AMediaFormat_new(), AMediaFormat_delete);
  if (!params) return;
  AMediaFormat_setInt32(params.get(), "video-bitrate", bitrate);
  AMediaCodec_setParameters(codec_, params.get());
}

bool HwAvc::fail(const char* stage, int code) {
  __android_log_print(ANDROID_LOG_WARN, "HwAvc", "%s: %s (%d)", name_, stage, code);
  close();
  return false;
}

bool HwAvc::open(int width, int height, int fps, int bitrate, const char* codecName) {
  close();
  if (width < 16 || height < 16 || width > 4096 || height > 4096 || (width | height) & 1 ||
      fps < 1 || fps > 120 || bitrate < 0) return false;
  width_ = width;
  height_ = height;
  if (!bitrate) bitrate = std::clamp(width * height * fps / 8, 2000000, 40000000);
  bitrate_ = bitrate;
  transitionBitrate_ = transitionFrames_ ? bitrate_ / transitionDiv_ : 0;
  return configure(fps, bitrate, codecName, true, true) ||
         configure(fps, bitrate, codecName, true, false) ||
         configure(fps, bitrate, codecName, false, false);
}

bool HwAvc::configure(int fps, int bitrate, const char* codecName, bool hints, bool async) {
  codec_ = codecName && *codecName ? AMediaCodec_createCodecByName(codecName)
                                   : AMediaCodec_createEncoderByType("video/avc");
  if (!codec_) return fail("create");
  char* component = nullptr;
  if (AMediaCodec_getName(codec_, &component) != AMEDIA_OK || !component) return fail("name");
  snprintf(name_, sizeof(name_), "%s", component);
  AMediaCodec_releaseName(codec_, component);
  if (!strncmp(name_, "c2.android.", 11) || !strncmp(name_, "OMX.google.", 11))
    return fail("software component");

  Format config(AMediaFormat_new(), AMediaFormat_delete);
  if (!config) return fail("format");
  auto set = [&](const char* key, int value) { AMediaFormat_setInt32(config.get(), key, value); };
  AMediaFormat_setString(config.get(), "mime", "video/avc");
  set("width", width_);
  set("height", height_);
  set("bitrate", bitrate);
  set("frame-rate", fps);
  // A key frame is the one frame the encoder cannot reuse: at 1080p it costs several times a
  // predicted frame, and a receiver that waits for one sees a stutter. Four seconds is still
  // quick recovery for a lost packet.
  set("i-frame-interval", 4);
  set("color-format", kNV12);
  set("color-standard", 4);  // COLOR_STANDARD_BT601_NTSC
  set("color-range", 1);     // COLOR_RANGE_FULL
  set("max-bframes", 0);
  if (hints) {
    set("priority", 0);
    // MediaFormat.KEY_OPERATING_RATE: allow the encoder to finish each frame
    // at peak speed so the compositor and transport share the 16.7 ms budget.
    // The frame-rate hint and submitted presentation times remain unchanged.
    set("operating-rate", INT_MAX);
    set("latency", 0);
    set("bitrate-mode", 2); // CBR
    if (intraRefresh_ > 0) set("intra-refresh-period", intraRefresh_);
    set("profile", 1);      // AVCProfileBaseline, no frame reordering
  }
  if (async) {
    events_ = std::make_unique<Events>();
    if (!events_->attach(codec_)) return fail("callbacks");
  }
  auto status = AMediaCodec_configure(codec_, config.get(), nullptr, nullptr,
                                      AMEDIACODEC_CONFIGURE_FLAG_ENCODE);
  if (status != AMEDIA_OK) return fail("configure", status);
  status = AMediaCodec_start(codec_);
  if (status != AMEDIA_OK) return fail("start", status);
  started_ = true;
  Format input(AMediaCodec_getInputFormat(codec_), AMediaFormat_delete);
  if (!input) return fail("input format");
  int32_t color = kNV12;
  AMediaFormat_getInt32(input.get(), "color-format", &color);
  stride_ = slice_ = 0;
  AMediaFormat_getInt32(input.get(), "stride", &stride_);
  AMediaFormat_getInt32(input.get(), "slice-height", &slice_);
  if (!stride_) stride_ = width_;
  if (!slice_) slice_ = height_;
  if (color != kNV12 || stride_ < width_ || slice_ < height_ || stride_ > 8192 ||
      slice_ > 8192 || slice_ % 2) return fail("unsupported input layout", color);
  __android_log_print(ANDROID_LOG_INFO, "HwAvc", "%s %dx%d @%d %d bps stride=%d slice=%d hints=%d async=%d",
                      name_, width_, height_, fps, bitrate, stride_, slice_, hints, async);
  return true;
}

void HwAvc::prefetchInput() {
  // The synchronous producer has no outstanding frames after its reply.
  // Reserve at most one existing slot, never wait or queue a dummy frame.
  if (!started_ || first_ || nextInput_ >= 0) return;
  const auto index = events_ ? events_->take(0) : AMediaCodec_dequeueInputBuffer(codec_, 0);
  if (index < 0) return;
  nextInput_ = index;
  // The mapping belongs to this dequeued index until queue or stop.
  nextData_ = AMediaCodec_getInputBuffer(codec_, index, &nextCapacity_);
}

bool HwAvc::encode(const uint8_t* y, int yStride, const uint8_t* uv, int uvStride, int64_t ptsUs,
                   bool forceIdr, Bytes& annexB, int timeoutMs, Timing* timing) {
  annexB.clear();
  if (!codec_ || !y || !uv || yStride < width_ || uvStride < width_ || ptsUs < 0 || timeoutMs <= 0)
    return fail("arguments");
  // A screen that changes all at once is the one place this encoder overspends: the refresh it
  // needs costs several times a frame's budget, and the link is paced, so what it overspends is
  // delivered late - the car sits on the old picture while the queue drains, and touching again
  // before it has drained adds to it. So for the refresh and the frames right after it, half the
  // bitrate: the picture settles a little softer and arrives on time, and the whole screen is
  // refreshed again a second later, which is where the detail comes back.
  if (transitionFrames_ > 0 && transitionBitrate_ > 0) {
    if (forceIdr && !first_) {
      setBitrate(transitionBitrate_);
      transitionLeft_ = transitionFrames_;
    } else if (transitionLeft_ > 0 && --transitionLeft_ == 0) {
      setBitrate(bitrate_);
    }
  }
  const auto begin = Clock::now();
  const auto deadline = begin + std::chrono::milliseconds(timeoutMs);
  auto remaining = [&] {
    return std::max<int64_t>(0, std::chrono::duration_cast<std::chrono::microseconds>(
                                    deadline - Clock::now()).count());
  };
  if (forceIdr && !first_) {
    Format params(AMediaFormat_new(), AMediaFormat_delete);
    if (!params) return fail("sync format");
    AMediaFormat_setInt32(params.get(), "request-sync", 0);
    auto status = AMediaCodec_setParameters(codec_, params.get());
    if (status != AMEDIA_OK) return fail("sync request", status);
  }
  ssize_t index = nextInput_;
  nextInput_ = -1;
  if (index < 0) index = events_ ? events_->take(remaining()) : AMediaCodec_dequeueInputBuffer(codec_, remaining());
  if (index < 0) return fail("dequeue input", index);
  size_t capacity = nextCapacity_;
  auto* dst = nextData_;
  nextData_ = nullptr;
  nextCapacity_ = 0;
  if (!dst) dst = AMediaCodec_getInputBuffer(codec_, index, &capacity);
  size_t ySize = size_t(stride_) * slice_;
  size_t size = ySize + ySize / 2;
  if (!dst || size > capacity) return fail("short input buffer", capacity);
  const auto acquired = timing ? Clock::now() : Clock::time_point{};
  copyPlane(dst, stride_, slice_, y, yStride, width_, height_, 0);
  copyPlane(dst + ySize, stride_, slice_ / 2, uv, uvStride, width_, height_ / 2, 128);
  const auto copied = timing ? Clock::now() : Clock::time_point{};
  auto status = AMediaCodec_queueInputBuffer(codec_, index, 0, size, ptsUs, 0);
  if (status != AMEDIA_OK) return fail("queue input", status);
  const auto queued = timing ? Clock::now() : Clock::time_point{};

  bool idr = false, frame = false;
  // Borrow the caller's previous allocation. A P-frame swaps it back without
  // another allocation or copy. Keep partial pictures private on failure.
  Bytes picture;
  picture.swap(annexB);
  while (remaining()) {
    AMediaCodecBufferInfo info{};
    index = events_ ? events_->take(remaining(), &info) : AMediaCodec_dequeueOutputBuffer(codec_, &info, remaining());
    // TRY_AGAIN_LATER is not a codec failure. Keep waiting for this PTS
    // within the original deadline, without submitting the input twice.
    if (index == AMEDIACODEC_INFO_TRY_AGAIN_LATER) continue;
    if (index == AMEDIACODEC_INFO_OUTPUT_BUFFERS_CHANGED) continue;
    if (index == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED) {
      Format output(AMediaCodec_getOutputFormat(codec_), AMediaFormat_delete);
      if (!output) return fail("output format");
      for (auto key : {"csd-0", "csd-1"}) {
        void* data = nullptr;
        size_t n = 0;
        if (AMediaFormat_getBuffer(output.get(), key, &data, &n) && data && n) {
          Bytes extra;
          bool keyframe = false, vcl = false;
          unpack(static_cast<uint8_t*>(data), n, sps_, pps_, extra, keyframe, vcl);
        }
      }
      continue;
    }
    if (index < 0) return fail("dequeue output", index);
    auto* src = AMediaCodec_getOutputBuffer(codec_, index, &capacity);
    bool ok = info.size == 0 ||
              (src && info.offset >= 0 && info.size > 0 &&
               size_t(info.offset) + info.size <= capacity &&
               unpack(src + info.offset, info.size, sps_, pps_, picture, idr, frame));
    status = AMediaCodec_releaseOutputBuffer(codec_, index, false);
    if (!ok || status != AMEDIA_OK ||
        (info.flags & (AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM | AMEDIACODEC_BUFFER_FLAG_PARTIAL_FRAME)))
      return fail("invalid output", status);
    if (!frame) continue;
    if (info.presentationTimeUs != ptsUs || ((forceIdr || first_) && !idr)) return fail("out of sync");
    if (idr) {
      if (sps_.empty() || pps_.empty()) return fail("missing SPS/PPS");
      annexB.reserve(sps_.size() + pps_.size() + picture.size());
      annexB.insert(annexB.end(), sps_.begin(), sps_.end());
      annexB.insert(annexB.end(), pps_.begin(), pps_.end());
      annexB.insert(annexB.end(), picture.begin(), picture.end());
    } else {
      annexB.swap(picture);
    }
    if (timing) {
      auto us = [](Clock::duration d) { return std::chrono::duration_cast<std::chrono::microseconds>(d).count(); };
      *timing = {us(acquired - begin), us(copied - acquired), us(queued - copied), us(Clock::now() - queued)};
    }
    first_ = false;
    return true;
  }
  return fail("timeout");
}
