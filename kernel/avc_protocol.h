// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

// Private host protocol between ikernel and the Android application.
// SOCK_SEQPACKET orders access to a single shared frame. The client owns
// the mapping until send(), the codec until its reply. Never reuse on timeout.
namespace idroid::avc {
constexpr size_t kInput = 4096 * 2160 * 3 / 2;
constexpr size_t kOutput = 4 * 1024 * 1024;
constexpr size_t kSize = kInput + kOutput;
struct Frame {
  int64_t pts;
  uint32_t width, height, idr, sequence;
};
struct Reply { uint32_t bytes, sequence; };
// A v1 service advertises this optional extension in the initially unused
// output region before offering the fd. A v1-only client ignores that region
// until the first reply. A v1-only server offers zero-filled shared memory.
constexpr uint32_t kPlaneSupport = 0x504c4e31;
constexpr uint32_t kCopyInstead = UINT32_MAX;
struct PlaneFrame {
  Frame frame;
  uint64_t y_at, uv_at;
  uint32_t y_stride, uv_stride;
};
inline bool plane_fits(uint64_t length, uint64_t offset, uint32_t stride,
                       uint32_t width, uint32_t rows) {
  return rows && stride >= width && stride <= 65536 && offset <= length &&
         uint64_t(rows - 1) * stride + width <= length - offset;
}
inline bool valid(uint32_t w, uint32_t h) {
  return w >= 16 && h >= 16 && !(w & 1) && !(h & 1) && w <= 4096 && h <= 2160;
}
inline socklen_t address(sockaddr_un& a, const char* name) {
  if (!name || !*name || strlen(name) >= sizeof(a.sun_path)) return 0;
  a.sun_family = AF_UNIX;
  a.sun_path[0] = 0;
  memcpy(a.sun_path + 1, name, strlen(name));
  return offsetof(sockaddr_un, sun_path) + 1 + strlen(name);
}
inline bool same_uid(int fd) {
  ucred peer{};
  socklen_t len = sizeof(peer);
  return !getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &peer, &len) && peer.uid == getuid();
}
}  // namespace idroid::avc
