// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include <cstdint>
#include <memory>
#include <vector>

struct AHardwareBuffer;

// Dedicated EGL producer thread. Open, submit, close and destroy on that
// thread. One consumer may receive concurrently, but must exit before close.
// A failed submit/receive ends the session: close it before trying again.
class SurfaceAvc {
 public:
  SurfaceAvc();
  ~SurfaceAvc();
  SurfaceAvc(const SurfaceAvc&) = delete;
  SurfaceAvc& operator=(const SurfaceAvc&) = delete;

  bool open(int width, int height, int fps = 60, int bitrate = 0, const char* codecName = nullptr);
  void close();
  const char* name() const;

  // Supply a ready, sampleable buffer. Up to three submitted pictures may
  // await receipt. If requested, the caller owns the returned sync fd and
  // must wait on it before writing the source again. -1 means already safe.
  bool submit(AHardwareBuffer* src, int64_t ptsUs, bool forceIdr, uint32_t sequence,
              int* releaseFenceFd = nullptr);
  // Returns one Annex B access unit, with parameter sets before every IDR.
  bool receive(uint32_t sequence, std::vector<uint8_t>& annexB, int timeoutMs = 160);

 private:
  struct Impl;
  std::unique_ptr<Impl> impl_;
};
