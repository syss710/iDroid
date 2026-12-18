// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include <android/hardware_buffer.h>
#include <android/native_window.h>
#include <media/NdkImageReader.h>
#include <poll.h>
#include <unistd.h>

#include <algorithm>
#include <cerrno>
#include <chrono>
#include <condition_variable>
#include <cstddef>
#include <cstdint>
#include <mutex>

// Separate from the phone's DisplayOut. A single presenter submits a frame
// and acquires that exact frame before submitting another. Stop the producer
// and return all images before destroying the reader.
class CarplayReader {
 public:
  static constexpr int kWidth = 1920, kHeight = 1080;
  CarplayReader() = default;
  CarplayReader(const CarplayReader&) = delete;
  CarplayReader& operator=(const CarplayReader&) = delete;
  ~CarplayReader() {
    if (reader_) {
      AImageReader_setImageListener(reader_, nullptr);
      AImageReader_delete(reader_);
    }
  }

  // Some gralloc implementations disallow simultaneous CPU and GPU usage
  // or select an uncompressed layout. Only opt in for a CPU fallback.
  bool open(bool cpuReadable = false) {
    if (reader_) return false;
    uint64_t usage = AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE;
    if (cpuReadable) usage |= AHARDWAREBUFFER_USAGE_CPU_READ_RARELY;
    AImageReader* reader = nullptr;
    if (AImageReader_newWithUsage(kWidth, kHeight, AIMAGE_FORMAT_RGBA_8888, usage, 6, &reader)
            != AMEDIA_OK || !reader) return false;
    ANativeWindow* window = nullptr;
    AImageReader_ImageListener listener{this, [](void* ctx, AImageReader*) {
      auto& self = *static_cast<CarplayReader*>(ctx);
      std::lock_guard<std::mutex> lock(self.mutex_);
      ++self.notifications_;
      self.changed_.notify_one();
    }};
    if (AImageReader_getWindow(reader, &window) != AMEDIA_OK || !window ||
        AImageReader_setImageListener(reader, &listener) != AMEDIA_OK) {
      AImageReader_delete(reader);
      return false;
    }
    reader_ = reader;
    window_ = window;  // borrowed from the reader
    return true;
  }

  ANativeWindow* window() const { return window_; }

  // The secondary window can draw a black scanout when it opens. Only
  // discard buffers before a present, while no request is outstanding.
  int drainPending() {
    int n = 0;
    while (reader_ && n < 6) {
      AImage* image = nullptr;
      int fence = -1;
      if (AImageReader_acquireNextImageAsync(reader_, &image, &fence) != AMEDIA_OK || !image) break;
      AImage_deleteAsync(image, fence);
      ++n;
    }
    return n;
  }

  // Caller returns the image with AImage_delete after sampling completes,
  // or AImage_deleteAsync with the consumer's release fence. A timeout is
  // terminal: a late buffer must never be attributed to a newer request.
  AImage* acquire(int timeoutMs) {
    if (!reader_ || failed_ || timeoutMs < 0) return nullptr;
    auto deadline = Clock::now() + std::chrono::milliseconds(timeoutMs);
    failed_ = true;
    AImage* image = nullptr;
    int fence = -1;
    for (;;) {
      uint64_t before;
      {
        std::lock_guard<std::mutex> lock(mutex_);
        before = notifications_;
      }
      // Never hold the callback's mutex while calling into the reader.
      auto status = AImageReader_acquireNextImageAsync(reader_, &image, &fence);
      if (status == AMEDIA_OK && image) break;
      if (status != AMEDIA_IMGREADER_NO_BUFFER_AVAILABLE || Clock::now() >= deadline)
        return nullptr;
      std::unique_lock<std::mutex> lock(mutex_);
      if (!changed_.wait_until(lock, deadline, [&] { return before != notifications_; }))
        return nullptr;
    }
    if (fence >= 0) {
      pollfd fd{fence, POLLIN, 0};
      for (;;) {
        auto left = std::chrono::ceil<std::chrono::milliseconds>(deadline - Clock::now()).count();
        int status = poll(&fd, 1, left > 0 ? static_cast<int>(left) : 0);
        if (status > 0 && fd.revents == POLLIN) break;
        if (status < 0 && errno == EINTR && Clock::now() < deadline) continue;
        // Transfer ownership of the still outstanding producer fence.
        AImage_deleteAsync(image, fence);
        return nullptr;
      }
      close(fence);
    }
    int32_t width = 0, height = 0, format = 0;
    AImageCropRect crop{};
    if (AImage_getWidth(image, &width) != AMEDIA_OK || width != kWidth ||
        AImage_getHeight(image, &height) != AMEDIA_OK || height != kHeight ||
        AImage_getFormat(image, &format) != AMEDIA_OK || format != AIMAGE_FORMAT_RGBA_8888 ||
        AImage_getCropRect(image, &crop) != AMEDIA_OK || crop.left || crop.top ||
        crop.right != kWidth || crop.bottom != kHeight) {
      AImage_delete(image);
      return nullptr;
    }
    failed_ = false;
    return image;
  }

  // Fallback only for a completed image from open(true), with no GPU reader
  // still using it. Match kernel/display_scale.h's full-range BT.601 420f.
  // Capacities start at each visible plane; padding is left untouched.
  static bool materialize(AImage* image, uint8_t* y, size_t yBytes, size_t yStride,
                          uint8_t* uv, size_t uvBytes, size_t uvStride) {
    auto fits = [](size_t bytes, size_t pitch, size_t rows) {
      return bytes >= kWidth && pitch >= kWidth && pitch <= (bytes - kWidth) / (rows - 1);
    };
    if (!image || !y || !uv || !fits(yBytes, yStride, kHeight) ||
        !fits(uvBytes, uvStride, kHeight / 2)) return false;
    AHardwareBuffer* buffer = nullptr;
    if (AImage_getHardwareBuffer(image, &buffer) != AMEDIA_OK || !buffer) return false;
    AHardwareBuffer_Desc desc{};
    AHardwareBuffer_describe(buffer, &desc);
    if (desc.width != kWidth || desc.height != kHeight || desc.layers != 1 ||
        desc.format != AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM || desc.stride < kWidth ||
        !(desc.usage & AHARDWAREBUFFER_USAGE_CPU_READ_MASK)) return false;
    void* pixels = nullptr;
    if (AHardwareBuffer_lock(buffer, AHARDWAREBUFFER_USAGE_CPU_READ_RARELY, -1,
                             nullptr, &pixels) != 0) return false;
    if (!pixels) {
      AHardwareBuffer_unlock(buffer, nullptr);
      return false;
    }
    const auto* rgba = static_cast<const uint8_t*>(pixels);
    for (int row = 0; row < kHeight; row += 2) {
      auto* chroma = uv + (row / 2) * uvStride;
      for (int x = 0; x < kWidth; x += 2) {
        int r = 0, g = 0, b = 0;
        for (int dy = 0; dy < 2; ++dy) {
          auto* dst = y + (row + dy) * yStride + x;
          const auto* src = rgba + 4 * (size_t(row + dy) * desc.stride + x);
          for (int dx = 0; dx < 2; ++dx, src += 4) {
            dst[dx] = (77 * src[0] + 150 * src[1] + 29 * src[2] + 128) >> 8;
            r += src[0];
            g += src[1];
            b += src[2];
          }
        }
        chroma[x] = std::clamp(128 + ((-43 * r - 85 * g + 128 * b + 512) >> 10), 0, 255);
        chroma[x + 1] = std::clamp(128 + ((128 * r - 107 * g - 21 * b + 512) >> 10), 0, 255);
      }
    }
    return AHardwareBuffer_unlock(buffer, nullptr) == 0;
  }

 private:
  using Clock = std::chrono::steady_clock;
  AImageReader* reader_ = nullptr;
  ANativeWindow* window_ = nullptr;
  bool failed_ = false;
  std::mutex mutex_;
  std::condition_variable changed_;
  uint64_t notifications_ = 0;
};
