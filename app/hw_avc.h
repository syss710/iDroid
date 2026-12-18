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
  int64_t nextInput_ = -1;
  uint8_t* nextData_ = nullptr;
  std::size_t nextCapacity_ = 0;
  bool started_ = false, first_ = true;
  char name_[128]{};
  int width_ = 0, height_ = 0, stride_ = 0, slice_ = 0;
  std::vector<uint8_t> sps_, pps_;
};
