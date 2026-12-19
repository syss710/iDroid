// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include "avc_client.h"
#include "gpu.h"
#include "iosurface.h"
#include "log.h"
#include "vm.h"
#include <algorithm>
#include <atomic>
#include <limits>

namespace idroid {
extern char g_exe_path[1024];
}

namespace idroid::vt {
// How fast frames arrive and how long each one took to become a packet. CarPlay's smoothness is
// this line: few frames a second means the guest is not drawing them, a long time per frame
// means the encoder (or the copy into it) is what the display waits for.
inline uint64_t micros_now() {
  timespec ts{};
  clock_gettime(CLOCK_MONOTONIC, &ts);
  return static_cast<uint64_t>(ts.tv_sec) * 1000000ull + static_cast<uint64_t>(ts.tv_nsec) / 1000;
}

inline void frame_done(uint64_t micros) {
  static uint64_t count = 0, since = 0, total = 0, worst = 0;
  // The cadence the car is handed, not just the rate: a second that holds thirty frames can still
  // hold a hole in them, and a hole is what a picture that stops and catches up is made of.
  static uint64_t last = 0, gap_worst = 0, gaps_over = 0;
  if (!log_on(Log::kFrames)) return;
  const uint64_t now = micros_now();
  // The car's last contact and the frame that carries it: the part of the delay the guest owns,
  // which the head unit's own touch-to-frame cannot separate from the link.
  {
    const uint64_t touch = iosurface::last_touch();
    static uint64_t shown = 0;
    // The first frame after each contact, not the newest one repeatedly: what a finger feels is
    // the wait for the picture that shows it.
    if (touch && touch != shown && now * 1000 > touch && now * 1000 - touch < 1000000000ull) {
      shown = touch;
      logf("vt: contact to frame %llu ms", (unsigned long long)((now * 1000 - touch) / 1000000));
    }
  }
  if (!since) since = now;
  ++count;
  total += micros;
  worst = std::max(worst, micros);
  if (last) {
    const uint64_t gap = now - last;
    gap_worst = std::max(gap_worst, gap);
    if (gap >= 50000) ++gaps_over;
  }
  last = now;
  if (now - since < 1000000) return;
  logf("vt: %llu frames in %llu ms, %llu us each, worst %llu us, gap max %llu ms, %llu over 50 ms",
       (unsigned long long)count, (unsigned long long)((now - since) / 1000),
       (unsigned long long)(total / count), (unsigned long long)worst,
       (unsigned long long)(gap_worst / 1000), (unsigned long long)gaps_over);
  count = total = worst = gap_worst = gaps_over = 0;
  since = now;
}

struct FrameClock {
  uint64_t start = micros_now();
  ~FrameClock() { frame_done(micros_now() - start); }
};

// Private ABI shared with guest/vt_bridge.c. The guest retains and locks
// both planes through the synchronous first call.
struct Frame {
  uint64_t session, width, height, y_stride, uv_stride, y, uv;
  int64_t pts_us;
  uint32_t force, idr;
  uint64_t bytes, sps_len, pps_len;
  uint8_t sps[1024], pps[1024];
};
static_assert(sizeof(Frame) == 2144);

struct Stream {
  // A failed request closes the channel. Allow one fresh encoder per
  // established session before handing persistent failures to software.
  bool retried = false;
  template <class Encode>
  bool submit(bool first, bool force, Encode encode) {
    if (first) retried = false;
    if (encode(first || force)) return true;
    if (first || retried) return false;
    retried = true;
    return encode(true);
  }

  uint64_t session = 0, width = 0, height = 0;
  int64_t last_pts = 0;
  bool disabled = false;
  std::vector<uint8_t> sps, pps;

  // H.264 Annex B -> four-byte AVC lengths. Parameter sets live in
  // CMVideoFormatDescription; the sample contains the actual access unit.
  bool convert(std::span<const uint8_t> annex, Frame& f, std::vector<uint8_t>& packet) {
    packet.clear();
    f.idr = 0;
    const auto* data = annex.data();
    size_t n = annex.size();
    auto start = [&](size_t i) {
      // Search for the final byte of 00 00 01. A libc bulk scan skips
      // runs of slice data while preserving mixed 3- and 4-byte prefixes.
      for (i += 2; i < n; ++i) {
        auto* one = static_cast<const uint8_t*>(memchr(data + i, 1, n - i));
        if (!one) break;
        if (!one[-1] && !one[-2]) return size_t(one - data - 2);
        i = one - data;
      }
      return n;
    };
    bool picture = false;
    for (size_t i = start(0); i < n;) {
      size_t first = i + 3;
      i = start(first);
      size_t end = i;
      while (end > first && !data[end-1]) --end;
      if (end <= first || (data[first] & 0x80)) return false;
      unsigned type = data[first] & 31;
      uint32_t size = static_cast<uint32_t>(end - first);
      if (type == 7 || type == 8) {
        if (size > sizeof(f.sps)) return false;
        (type == 7 ? sps : pps).assign(data + first, data + end);
      } else {
        picture |= type == 1 || type == 5;
        f.idr |= type == 5;
        if (packet.size() + 4 + size > avc::kOutput) return false;
        for (int shift = 24; shift >= 0; shift -= 8)
          packet.push_back(static_cast<uint8_t>(size >> shift));
        packet.insert(packet.end(), data + first, data + end);
      }
    }
    if (!picture || sps.empty() || pps.empty()) return false;
    f.bytes = packet.size();
    f.sps_len = sps.size();
    f.pps_len = pps.size();
    memcpy(f.sps, sps.data(), sps.size());
    memcpy(f.pps, pps.data(), pps.size());
    return true;
  }
};

inline int64_t bridge(const uint64_t* a) {
  if (strcmp(g_exe_path, "/usr/libexec/backboardd") && strcmp(g_exe_path, "/usr/libexec/airplayd") &&
      strcmp(g_exe_path, "/usr/sbin/airplayd")) return 1;
  static std::mutex lock;
  static Stream stream;
  // Never combine parameter sets from two different encoders.
  static Stream surface_stream;
  static bool last_surface = false;
  static std::vector<uint8_t> annex;
  // The second syscall is on the same thread, even if another frame
  // arrives on a different thread during CoreMedia allocation.
  static thread_local std::vector<uint8_t> packet;
  if (a[0] == 3) return iosurface::carplay_scope(a[2]) ? 0 : 1;
  if (a[0] == 1) {
    if (packet.empty() || a[2] != packet.size() || !vm::range_in_guest(a[1], a[2])) return 1;
    memcpy(reinterpret_cast<void*>(a[1]), packet.data(), packet.size());
    packet.clear();
    return 0;
  }
  std::lock_guard guard(lock);
  if (a[0] == 2) {
    if (a[1] == stream.session && !stream.disabled) {
      logf("vt: CoreMedia assembly failed at stage %llu", (unsigned long long)a[2]);
      stream.disabled = true;
    }
    packet.clear();
    return 0;
  }
  if (a[0] || a[2] != sizeof(Frame) || !vm::range_in_guest(a[1], sizeof(Frame))) return 1;
  FrameClock clock;  // reported when this frame becomes a packet, or fails to
  Frame f{};
  auto* guest = reinterpret_cast<Frame*>(a[1]);
  memcpy(&f, guest, offsetof(Frame, idr));
  if (!f.session || f.width > 4096 || f.height > 2160 || !avc::valid(f.width, f.height) ||
      f.y_stride < f.width || f.uv_stride < f.width || f.y_stride > 65536 || f.uv_stride > 65536 ||
      !vm::range_in_guest(f.y, f.y_stride * f.height) ||
      !vm::range_in_guest(f.uv, f.uv_stride * (f.height / 2))) return 1;
  bool first = stream.session != f.session || stream.width != f.width || stream.height != f.height;
  if (first) {
    logf("vt: %s requesting AVC %ux%u", g_exe_path, unsigned(f.width), unsigned(f.height));
    iosurface::screen_width.store(static_cast<uint32_t>(f.width), std::memory_order_relaxed);
    iosurface::screen_height.store(static_cast<uint32_t>(f.height), std::memory_order_relaxed);
    stream.session = f.session;
    stream.width = f.width;
    stream.height = f.height;
    stream.disabled = false;
    stream.sps.clear();
    stream.pps.clear();
    last_surface = false;
  }
  if (stream.disabled) return 1;
  auto fail = [&](const char* stage) {
    logf("vt: %s failed, using software for this session", stage);
    stream.disabled = true;
    packet.clear();
    return 1;
  };
  if (stream.last_pts == std::numeric_limits<int64_t>::max()) return fail("timestamp");
  stream.last_pts = std::max(f.pts_us, stream.last_pts + 1);
  const uint64_t token = f.width == 1920 && f.height == 1080 && gpu::carplay_enabled()
      ? iosurface::carplay_token(f.y, f.uv, f.y_stride, f.uv_stride) : 0;
  if (token) {
    const bool sync = !last_surface || f.force;
    if (!last_surface) {
      surface_stream.sps.clear();
      surface_stream.pps.clear();
    }
    if (gpu::carplay_encode(token, stream.last_pts, sync, f.session, avc::kOutput, annex) &&
        surface_stream.convert(annex, f, packet) && (!sync || f.idr)) {
      if (!last_surface) logf("vt: GPU surface IDR %u bytes", unsigned(f.bytes));
      iosurface::carplay_encoded(token);
      last_surface = true;
      memcpy(guest, &f, sizeof(f));
      return 0;
    }
    packet.clear();
    static unsigned failures = 0;
    if (++failures <= 3) logf("vt: GPU surface encode failed, retrying same frame as NV12");
  }
  const bool switching = last_surface;
  last_surface = false;
  if (!iosurface::carplay_fallback(f.y)) return fail("snapshot readback");
  bool converted = false;
  bool require_idr = false;
  avc::PlaneSource planes;
  if (!iosurface::ram_planes(f.y, (f.height - 1) * f.y_stride + f.width,
                             f.uv, (f.height / 2 - 1) * f.uv_stride + f.width,
                             &planes.fd, &planes.y_at, &planes.uv_at))
    planes.fd = -1;
  // Only a delivered Surface picture breaks the NV12 reference chain.
  // A rejected snapshot alone is not a reason to request another IDR.
  // A frame whose surface is drawn over while it is copied holds half of each picture: that is
  // what a tear is from the inside. This seed only moves on a *CPU* write of the surface, so a
  // count of zero here says nothing about the device drawing into it - which is what the screen's
  // own surfaces get (they are worked on in place). Kept as the cheap half of the question; the
  // wait in carplay_fallback is the half that names the device.
  uint64_t seed_before = 0, seed_after = 0;
  const bool seedable = iosurface::frame_seed(f.y, &seed_before);
  // The copy the encoder takes is the window a tear lives in, and the wait before it only says
  // the device was done when the read started. Hold the picture before the copy and look again
  // after it (--log frames only; nothing about the frame is changed by watching it).
  const bool watched = log_on(Log::kFrames);
  if (watched) iosurface::frame_shadow(f.y, f.y_stride, f.height);
  if (!stream.submit(first, switching || f.force, [&](bool sync) {
        require_idr = sync;
        return avc::with_encoded(f.width, f.height, reinterpret_cast<const uint8_t*>(f.y), f.y_stride,
                                 reinterpret_cast<const uint8_t*>(f.uv), f.uv_stride, stream.last_pts,
                                 sync, [&](std::span<const uint8_t> annex) {
                                   converted = stream.convert(annex, f, packet);
                                 }, planes);
      })) return fail("MediaCodec");
  if (watched) iosurface::frame_moved(f.y, f.y_stride, f.height);
  if (watched) iosurface::frame_dump(f.y, f.y_stride, f.height);
  if (seedable && iosurface::frame_seed(f.y, &seed_after) && seed_after != seed_before) {
    static uint64_t torn = 0, told = 0;
    ++torn;
    if (told < 5 && log_on(Log::kFrames)) {
      ++told;
      logf("vt: frame %llu changed while it was copied (seed %llx -> %llx)",
           (unsigned long long)torn, (unsigned long long)seed_before, (unsigned long long)seed_after);
    }
  }
  if (!converted || (require_idr && !f.idr)) return fail("access unit");
  // A screen that changes all at once needs a key frame, and a key frame is the one picture the
  // bitrate cannot pay for: what the encoder does instead is spend quality on it, and the frames
  // after it are where the picture comes back. Sizes rather than a verdict, so the shape of it
  // shows: a key frame much smaller than its content, then a run of ordinary frames.
  {
    static unsigned trail = 0;
    const bool key = require_idr || f.force || f.idr;
    if (key) trail = 12;
    if (trail && log_on(Log::kFrames)) {
      logf("vt: %s %zu bytes", key ? "key frame" : "after key frame", packet.size());
      if (!key) --trail;
    } else if (trail) {
      --trail;
    }
  }
  memcpy(guest, &f, sizeof(f));
  if (first) logf("vt: initial AVC IDR %u bytes, SPS %u PPS %u",
                  unsigned(f.bytes), unsigned(f.sps_len), unsigned(f.pps_len));
  return 0;
}
}  // namespace idroid::vt
