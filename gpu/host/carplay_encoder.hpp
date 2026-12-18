// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include "../../app/surface_avc.h"
#include "../../kernel/avc_protocol.h"

#include <android/hardware_buffer.h>
#include <GLES2/gl2.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <linux/memfd.h>
#include <media/NdkImage.h>
#include <poll.h>
#include <pthread.h>
#include <sys/syscall.h>
#include <unistd.h>

#include <cerrno>
#include <chrono>
#include <condition_variable>
#include <cstdint>
#include <cstdio>
#include <mutex>
#include <thread>
#include <vector>

// GPU requests can arrive on different client threads. Keep the Surface
// encoder and its EGL context on one thread for their whole lifetime.
class CarplayEncoder {
 public:
  CarplayEncoder() = default;
  CarplayEncoder(const CarplayEncoder&) = delete;
  CarplayEncoder& operator=(const CarplayEncoder&) = delete;
  ~CarplayEncoder() {
    {
      std::lock_guard<std::mutex> lock(mutex_);
      stopping_ = true;
      changed_.notify_one();
    }
    if (worker_.joinable()) worker_.join();
  }

  // Borrow a ready, full-frame image until this call returns. The caller
  // retains the image and owns the sealed packet fd returned on success.
  // The caller must finish all requests before destroying the encoder.
  int encode(AImage* image, int64_t pts, bool idr, uint64_t session, uint32_t* bytes) {
    if (!bytes) return -1;
    *bytes = 0;
    Request request{};
    if (!image || pts < 0 ||
        AImage_getHardwareBuffer(image, &request.buffer) != AMEDIA_OK || !request.buffer ||
        AImage_getWidth(image, &request.width) != AMEDIA_OK ||
        AImage_getHeight(image, &request.height) != AMEDIA_OK ||
        !idroid::avc::valid(request.width, request.height)) return -1;
    request.pts = pts;
    request.idr = idr;
    request.session = session;
    std::lock_guard<std::mutex> serial(serial_);
    std::unique_lock<std::mutex> lock(mutex_);
    if (!worker_.joinable()) worker_ = std::thread(&CarplayEncoder::run, this);
    pending_ = &request;
    changed_.notify_one();
    // The receive deadline is enforced by the worker. Never abandon a
    // borrowed image while EGL may still be sampling it.
    changed_.wait(lock, [&] { return !pending_; });
    *bytes = request.bytes;
    return request.fd;
  }

 private:
  using Clock = std::chrono::steady_clock;
  struct Timing {
    Clock::time_point start{}, last{};
    Clock::duration submit{}, receive{}, maxGap{}, maxSubmit{}, maxReceive{};
    unsigned frames = 0, intervals = 0, gaps = 0;

    void record(Clock::time_point begin, Clock::time_point queued,
                Clock::time_point received) {
      const auto now = Clock::now();
      if (last == Clock::time_point{}) {
        start = now;
      } else {
        const auto gap = now - last;
        if (gap > maxGap) maxGap = gap;
        if (gap > std::chrono::milliseconds(25)) ++gaps;
        ++intervals;
      }
      last = now;
      const auto in = queued - begin, out = received - queued;
      submit += in;
      receive += out;
      if (in > maxSubmit) maxSubmit = in;
      if (out > maxReceive) maxReceive = out;
      if (++frames != 120) return;
      auto us = [](Clock::duration d) { return std::chrono::duration<double, std::micro>(d).count(); };
      // Completion-to-completion rate includes upstream idle time. The first
      // window has 119 intervals; subsequent windows include the boundary.
      fprintf(stderr, "gpu-host: CarPlay Surface 120 frames fps=%.2f maxGap=%.0fus gaps>25ms=%u "
              "submit=%.0fus receive=%.0fus maxSubmit=%.0fus maxReceive=%.0fus\n",
              intervals * 1e6 / us(now - start), us(maxGap), gaps, us(submit) / frames,
              us(receive) / frames, us(maxSubmit), us(maxReceive));
      *this = {};
      start = last = now;
    }
  };

  struct Request {
    AHardwareBuffer* buffer;
    int32_t width, height;
    int64_t pts;
    bool idr;
    uint64_t session;
    uint32_t bytes;
    int fd = -1;
  };

  // gpu-host is a native executable. Unlike the panel's JNI service, it
  // has no Java runtime starting binder threads for MediaCodec callbacks.
  static bool startBinder() {
    static const bool ready = [] {
      void* binder = dlopen("libbinder_ndk.so", RTLD_NOW);
      if (!binder) return false;
      auto start = reinterpret_cast<void (*)()>(dlsym(binder, "ABinderProcess_startThreadPool"));
      if (!start) {
        dlclose(binder);
        return false;
      }
      start();  // The process-wide pool keeps this module loaded.
      return true;
    }();
    return ready;
  }

  static int packet(const std::vector<uint8_t>& data) {
    if (data.empty() || data.size() > idroid::avc::kOutput) return -1;
    int fd = static_cast<int>(syscall(SYS_memfd_create, "idroid-carplay-avc",
                                      MFD_CLOEXEC | MFD_ALLOW_SEALING));
    if (fd < 0) return -1;
    // pwrite keeps the shared file offset at zero for the receiver.
    for (size_t at = 0; at < data.size();) {
      ssize_t n = pwrite(fd, data.data() + at, data.size() - at, at);
      if (n < 0 && errno == EINTR) continue;
      if (n <= 0) {
        close(fd);
        return -1;
      }
      at += static_cast<size_t>(n);
    }
    if (fcntl(fd, F_ADD_SEALS, F_SEAL_SEAL | F_SEAL_GROW | F_SEAL_SHRINK | F_SEAL_WRITE) < 0) {
      close(fd);
      return -1;
    }
    return fd;
  }

  void run() {
    pthread_setname_np(pthread_self(), "carplay-avc");
    const bool binder = startBinder();
    SurfaceAvc codec;
    std::vector<uint8_t> data;
    int width = 0, height = 0;
    uint64_t session = 0;
    uint32_t sequence = 0;
    Timing timing;
    std::unique_lock<std::mutex> lock(mutex_);
    for (;;) {
      changed_.wait(lock, [&] { return stopping_ || pending_; });
      if (stopping_) return;
      Request& r = *pending_;
      lock.unlock();
      const bool reset = r.session != session || r.width != width || r.height != height;
      if (binder && (!reset || codec.open(r.width, r.height))) {
        if (reset) {
          timing = {};
          session = r.session;
          width = r.width;
          height = r.height;
          fprintf(stderr, "gpu-host: CarPlay Surface encoder %s %dx%d\n",
                  codec.name(), width, height);
        }
        ++sequence;
        int fence = -1;
        const auto begin = Clock::now();
        if (codec.submit(r.buffer, r.pts, reset || r.idr, sequence, &fence)) {
          const auto queued = Clock::now();
          const bool ok = codec.receive(sequence, data, reset ? 500 : 160);
          const auto received = Clock::now();
          // The encoded frame normally implies a signalled sampling fence.
          // Never give back a borrowed image still in use, even on timeout.
          if (fence >= 0) {
            pollfd p{fence, POLLIN, 0};
            if (poll(&p, 1, 0) != 1 || p.revents != POLLIN) glFinish();
            close(fence);
          }
          if (ok) {
            r.fd = packet(data);
            if (r.fd >= 0) {
              r.bytes = static_cast<uint32_t>(data.size());
              timing.record(begin, queued, received);
            }
          }
        }
      }
      if (r.fd < 0) {
        // A late reply or a missing reference picture cannot be reused in
        // the next call. Reopen and start the next stream with an IDR.
        fprintf(stderr, "gpu-host: CarPlay Surface encoder failed, binder=%d seq=%u\n",
                binder, sequence);
        codec.close();
        width = height = 0;
      }
      lock.lock();
      pending_ = nullptr;
      changed_.notify_one();
    }
  }

  std::mutex serial_, mutex_;
  std::condition_variable changed_;
  std::thread worker_;
  Request* pending_ = nullptr;
  bool stopping_ = false;
};
