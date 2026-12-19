// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include <cstddef>
#include <cstdint>
#include <memory>
#include <vector>

struct AMediaCodec;

// Single owner, called serially. A false return leaves the encoder closed.
// Use a hardware component name from MediaCodecList, or the system AVC default.
class HwAvc {
 public:
  HwAvc();
  ~HwAvc();
  HwAvc(const HwAvc&) = delete;
  HwAvc& operator=(const HwAvc&) = delete;
  bool open(int width, int height, int fps = 60, int bitrate = 0, const char* codecName = nullptr);
  struct Timing {
    int64_t acquireUs, copyUs, queueUs, outputUs;
  };
  // Full-range NV12. The result is one Annex B access unit with SPS/PPS on IDRs.
  // Supply monotonically increasing microsecond timestamps, starting at >= 0.
  bool encode(const uint8_t* y, int yStride, const uint8_t* uv, int uvStride,
              int64_t ptsUs, bool forceIdr, std::vector<uint8_t>& annexB, int timeoutMs = 80,
              Timing* timing = nullptr);
  // Spread a refresh of the whole picture over this many frames instead of spending one key
  // frame. A key frame is the one picture a bitrate cannot pay for in time: three hundred
  // kilobytes on a three-and-a-half megabit link is three quarters of a second in which the
  // car shows nothing new. Zero keeps key frames.
  void setIntraRefresh(int frames) { intraRefresh_ = frames > 0 ? frames : 0; }
  // How many frames after a requested key frame run at a fraction of the bitrate, and by what:
  // the refresh of a changed screen is where this encoder spends more than the link can pace.
  void setTransition(int frames, int divisor) {
    transitionFrames_ = frames > 0 ? frames : 0;
    transitionDiv_ = divisor > 0 ? divisor : 1;
  }
  // Optional nonblocking reservation after a successful encode and reply.
  void prefetchInput();
  void close();
  const char* name() const { return name_; }

 private:
  bool fail(const char* stage, int code = 0);
  bool configure(int fps, int bitrate, const char* codecName, bool hints, bool async);
  struct Events;
  std::unique_ptr<Events> events_;
  AMediaCodec* codec_ = nullptr;
  int intraRefresh_ = 0;
  int bitrate_ = 0, transitionBitrate_ = 0, transitionFrames_ = 0, transitionLeft_ = 0;
  int transitionDiv_ = 1;
  void setBitrate(int bitrate);
  int64_t nextInput_ = -1;
  uint8_t* nextData_ = nullptr;
  std::size_t nextCapacity_ = 0;
  bool started_ = false, first_ = true;
  char name_[128]{};
  int width_ = 0, height_ = 0, stride_ = 0, slice_ = 0;
  std::vector<uint8_t> sps_, pps_;
};
