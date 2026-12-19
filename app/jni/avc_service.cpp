// SPDX-License-Identifier: GPL-3.0-or-later
#include "../hw_avc.h"
#include "../../kernel/avc_protocol.h"
#include <android/log.h>
#include <android/sharedmem.h>
#include <algorithm>
#include <cerrno>
#include <ctime>
#include <jni.h>
#include <pthread.h>
#include <sys/system_properties.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <vector>

namespace {
using namespace idroid::avc;
#define AVC_LOG(...) __android_log_print(ANDROID_LOG_INFO, "iDroidAvc", __VA_ARGS__)
bool offer(int sock, int fd) {
  alignas(cmsghdr) char buf[CMSG_SPACE(sizeof(int))]{};
  char version = 1;
  iovec io{&version, 1};
  msghdr msg{};
  msg.msg_iov = &io;
  msg.msg_iovlen = 1;
  msg.msg_control = buf;
  msg.msg_controllen = sizeof(buf);
  auto* c = CMSG_FIRSTHDR(&msg);
  c->cmsg_level = SOL_SOCKET;
  c->cmsg_type = SCM_RIGHTS;
  c->cmsg_len = CMSG_LEN(sizeof(int));
  memcpy(CMSG_DATA(c), &fd, sizeof(fd));
  return sendmsg(sock, &msg, MSG_NOSIGNAL) == 1;
}

int64_t micros() {
  timespec ts{};
  clock_gettime(CLOCK_MONOTONIC, &ts);
  return ts.tv_sec * 1000000LL + ts.tv_nsec / 1000;
}

// What the encoder is asked for, overridable without a build: a wireless CarPlay link carries
// a few megabits a second, and an encoder told to produce more than the link can carry fills
// the sender's queue, which is a stutter rather than a sharper picture.
int setting(const char* key, int fallback) {
  char value[PROP_VALUE_MAX] = {};
  return __system_property_get(key, value) > 0 ? atoi(value) : fallback;
}

struct SurfaceRam {
  uint8_t* data = nullptr;
  size_t length = 0;
  ~SurfaceRam() {
    if (data) munmap(data, length);
  }
  void attach(int fd) {
    struct stat st{};
    if (data || fstat(fd, &st) || !S_ISREG(st.st_mode) || st.st_size <= 0 ||
        uint64_t(st.st_size) > SIZE_MAX) return;
    auto* p = mmap(nullptr, st.st_size, PROT_READ, MAP_SHARED, fd, 0);
    if (p == MAP_FAILED) return;
    data = static_cast<uint8_t*>(p);
    length = st.st_size;
  }
};

void serve(int sock, uint8_t* base) {
  SurfaceRam ram;
  bool noted = false;
  HwAvc codec;
  std::vector<uint8_t> bytes;
  uint32_t width = 0, height = 0;
  int64_t last = 0, start = 0, total = 0, worst = 0, maxGap = 0;
  int64_t beforeAtMax = 0, encodeAtMax = 0;
  HwAvc::Timing sums{};
  int count = 0, gaps = 0, forced = 0;
  for (;;) {
    PlaneFrame request{};
    auto& f = request.frame;
    iovec io{&request, sizeof(request)};
    alignas(cmsghdr) char buf[CMSG_SPACE(sizeof(int))]{};
    msghdr msg{};
    msg.msg_iov = &io;
    msg.msg_iovlen = 1;
    msg.msg_control = buf;
    msg.msg_controllen = sizeof(buf);
    ssize_t n = recvmsg(sock, &msg, MSG_TRUNC | MSG_CMSG_CLOEXEC);
    if (n < 0 && errno == EINTR) continue;
    if (n <= 0) break;
    for (auto* c = CMSG_FIRSTHDR(&msg); c; c = CMSG_NXTHDR(&msg, c)) {
      if (c->cmsg_level != SOL_SOCKET || c->cmsg_type != SCM_RIGHTS) continue;
      for (size_t i = 0; CMSG_LEN(i + sizeof(int)) <= c->cmsg_len; i += sizeof(int)) {
        int fd;
        memcpy(&fd, CMSG_DATA(c) + i, sizeof(fd));
        if (n == sizeof(request) && c->cmsg_len == CMSG_LEN(sizeof(int)) &&
            !(msg.msg_flags & MSG_CTRUNC)) ram.attach(fd);
        close(fd);
      }
    }
    if (!valid(f.width, f.height)) break;
    const uint8_t* y = base;
    const uint8_t* uv = base + f.width * f.height;
    uint32_t ys = f.width, uvs = f.width;
    if (n == sizeof(request)) {
      if (!ram.data ||
          !plane_fits(ram.length, request.y_at, request.y_stride, f.width, f.height) ||
          !plane_fits(ram.length, request.uv_at, request.uv_stride, f.width, f.height / 2)) {
        // Reject before opening or queuing so a packed retry is always safe.
        Reply retry{kCopyInstead, f.sequence};
        if (send(sock, &retry, sizeof(retry), MSG_NOSIGNAL) != sizeof(retry)) break;
        continue;
      }
      y = ram.data + request.y_at;
      uv = ram.data + request.uv_at;
      ys = request.y_stride;
      uvs = request.uv_stride;
      if (!noted) {
        AVC_LOG("direct IOSurface NV12 %ux%u strides %u/%u", f.width, f.height, ys, uvs);
        noted = true;
      }
    } else if (n != sizeof(f)) break;
    bool reset = width != f.width || height != f.height;
    if (reset) {
      codec.close();
      const int fps = setting("debug.idroid.avc_fps", 30);
      const int bitrate = setting("debug.idroid.avc_bitrate", 0);
      codec.setIntraRefresh(setting("debug.idroid.avc_intra_refresh", 30));
      // A quarter bit per pixel per second, and no less than three and a half megabits: what a
      // car's access point carries. Measured on a 2.4 GHz channel-one hotspot, at 2086x948 and
      // thirty frames: two megabits arrived as twenty-seven to twenty-nine frames at sixty to a
      // hundred milliseconds of lag, three and a half as twenty-nine to thirty at thirty-four to
      // a hundred and forty, and five as seventeen at four hundred - so the floor sits below the
      // point where the link starts dropping frames.
      const long long auto_bitrate =
          std::clamp<long long>(static_cast<long long>(f.width) * f.height * fps / 32, 3500000, 8000000);
      const int effective = bitrate ? bitrate : static_cast<int>(auto_bitrate);
      codec.setTransition(setting("debug.idroid.avc_transition_frames", 1),
                          setting("debug.idroid.avc_transition_div", 2));
      if (!codec.open(f.width, f.height, fps, effective)) {
        AVC_LOG("hardware encoder unavailable %ux%u", f.width, f.height);
        break;
      }
      width = f.width;
      height = f.height;
      AVC_LOG("opened %s %ux%u fps=%d bitrate=%d", codec.name(), width, height, fps,
              bitrate ? bitrate : static_cast<int>(auto_bitrate));
    }
    if (reset) {
      last = start = total = worst = maxGap = 0;
      beforeAtMax = encodeAtMax = 0;
      sums = {};
      count = gaps = forced = 0;
    }
    const auto t = micros();
    HwAvc::Timing timing{};
    // A key frame on a busy encoder takes longer than a predicted one; giving up on it costs
    // the channel and a new key frame, which reads as a freeze rather than as a dropped frame.
    if (!codec.encode(y, ys, uv, uvs, f.pts, reset || f.idr,
                      bytes, reset ? 800 : 400, &timing)
        || bytes.empty() || bytes.size() > kOutput) {
      AVC_LOG("failed frame %u", f.sequence);
      break;
    }
    memcpy(base + kInput, bytes.data(), bytes.size());
    Reply r{static_cast<uint32_t>(bytes.size()), f.sequence};
    if (send(sock, &r, sizeof(r), MSG_NOSIGNAL) != sizeof(r)) break;
    const auto now = micros();
    codec.prefetchInput();
    if (!last) {
      AVC_LOG("first frame %u bytes in %lld us", r.bytes, (long long)(now-t));
      start = last = now;
      continue;
    }
    if (now - last > 25000) ++gaps;
    // Attribute both parts of the same longest interval. Waiting for the
    // next request includes upstream pacing (and idle time on still screens).
    if (now - last > maxGap) {
      maxGap = now - last;
      beforeAtMax = t - last;
      encodeAtMax = now - t;
    }
    last = now;
    total += now - t;
    sums.acquireUs += timing.acquireUs;
    sums.copyUs += timing.copyUs;
    sums.queueUs += timing.queueUs;
    sums.outputUs += timing.outputUs;
    if (now - t > worst) worst = now - t;
    if (f.idr) ++forced;
    if (++count == 60) {
      AVC_LOG("60 intervals span=%lldms mean=%lldus max=%lldus gaps>25ms=%d maxGap=%lldus idrRequests=%d"
              " meanUs acquire=%lld nv12=%lld queue=%lld output=%lld"
              " maxGapUs before=%lld encodeReply=%lld",
              (long long)((now-start)/1000), (long long)(total/count), (long long)worst,
              gaps, (long long)maxGap, forced, (long long)(sums.acquireUs/count),
              (long long)(sums.copyUs/count), (long long)(sums.queueUs/count), (long long)(sums.outputUs/count),
              (long long)beforeAtMax, (long long)encodeAtMax);
      start = now;
      sums = {};
      count = gaps = forced = 0;
      total = worst = maxGap = 0;
      beforeAtMax = encodeAtMax = 0;
    }
  }
}

void* accept_loop(void* arg) {
  int listener = static_cast<int>(reinterpret_cast<intptr_t>(arg));
  pthread_setname_np(pthread_self(), "idroid-avc");
  for (;;) {
    int sock = accept4(listener, nullptr, nullptr, SOCK_CLOEXEC);
    if (sock < 0 && errno == EINTR) continue;
    if (sock < 0) break;
    if (same_uid(sock)) {
      int fd = ASharedMemory_create("idroid-avc", kSize);
      if (fd >= 0) {
        void* p = mmap(nullptr, kSize, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
        if (p != MAP_FAILED) {
          memcpy(static_cast<uint8_t*>(p) + kInput, &kPlaneSupport, sizeof(kPlaneSupport));
          if (offer(sock, fd)) serve(sock, static_cast<uint8_t*>(p));
          munmap(p, kSize);
        }
        close(fd);
      }
    }
    close(sock);
  }
  close(listener);
  return nullptr;
}
}  // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_idroid_panel_Kernel_startAvc(JNIEnv* env, jclass, jstring endpoint) {
  sockaddr_un addr{};
  const char* name = env->GetStringUTFChars(endpoint, nullptr);
  if (!name) return JNI_FALSE;
  auto len = idroid::avc::address(addr, name);
  env->ReleaseStringUTFChars(endpoint, name);
  int fd = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0);
  if (fd < 0) return JNI_FALSE;
  pthread_t thread;
  if (!len || bind(fd, reinterpret_cast<sockaddr*>(&addr), len) || listen(fd, 1) ||
      pthread_create(&thread, nullptr, accept_loop, reinterpret_cast<void*>(static_cast<intptr_t>(fd)))) {
    close(fd);
    return JNI_FALSE;
  }
  pthread_detach(thread);
  return JNI_TRUE;
}
