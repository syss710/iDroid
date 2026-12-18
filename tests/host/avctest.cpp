// SPDX-License-Identifier: GPL-3.0-or-later

// The screen encoder's channel to the Android application: the shared-memory handshake,
// MediaCodec's Annex B output, and the AVCC conversion VideoToolbox's bridge applies to it
// before CoreMedia assembles a sample. The encoder lives in the app process, so this test
// needs a running app and skips without one.

#include <cstdarg>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <vector>

#include "../../kernel/avc_client.h"
#include "../../kernel/vt_bridge.h"

namespace idroid {
char g_exe_path[1024] = "/usr/libexec/airplayd";  // the bridge only serves these programs
void vlogf(const char* fmt, va_list ap) { vfprintf(stderr, fmt, ap); }
void logf(const char* fmt, ...) {
  va_list ap;
  va_start(ap, fmt);
  vlogf(fmt, ap);
  va_end(ap);
  fputc('\n', stderr);
}
// This tree carries no GPU export or encode calls: nothing is on the surface path.
namespace iosurface {
uint64_t carplay_token(uint64_t, uint64_t, uint64_t, uint64_t) { return 0; }
void carplay_encoded(uint64_t) {}
bool carplay_fallback(uint64_t) { return false; }
bool carplay_scope(uint64_t) { return false; }
bool ram_planes(uint64_t, uint64_t, uint64_t, uint64_t, int*, uint64_t*, uint64_t*) {
  return false;
}
}  // namespace iosurface
namespace gpu {
bool carplay_enabled() { return false; }
bool carplay_encode(uint64_t, int64_t, bool, uint64_t, uint64_t, std::vector<uint8_t>&) {
  return false;
}
}  // namespace gpu
}  // namespace idroid

using namespace idroid;

namespace {
void expect(bool ok, const char* what) {
  if (!ok) {
    std::fprintf(stderr, "FAIL avc: %s\n", what);
    std::exit(1);
  }
}

struct Nal {
  unsigned type;
  size_t begin, size;
};

// Annex B: a 3- or 4-byte start code before each unit, whose trailing zeros belong to it.
std::vector<Nal> split(const std::vector<uint8_t>& b) {
  std::vector<size_t> starts;
  for (size_t i = 2; i < b.size(); ++i)
    if (b[i] == 1 && !b[i - 1] && !b[i - 2]) starts.push_back(i - 2);
  std::vector<Nal> nals;
  for (size_t k = 0; k < starts.size(); ++k) {
    const size_t begin = starts[k] + 3, next = k + 1 < starts.size() ? starts[k + 1] : b.size();
    size_t end = next;
    while (end > begin && !b[end - 1]) --end;
    if (end > begin) nals.push_back({b[begin] & 31u, begin, end - begin});
  }
  return nals;
}

// A lit, moving edge keeps the encoder from coding a flat picture at almost no cost.
void paint(std::vector<uint8_t>& y, std::vector<uint8_t>& uv, int w, int h, int step) {
  for (int row = 0; row < h; ++row)
    for (int col = 0; col < w; ++col) {
      const int edge = (col + step * 8) % 128 < 64;
      y[size_t(row) * w + col] = static_cast<uint8_t>(edge ? 235 : 16 + row % 32);
    }
  std::memset(uv.data(), 128, uv.size());
}

// The app hands its endpoint to the kernel process it starts. A test run beside that kernel
// inherits nothing, so it reads the endpoint back from the newest kernel's environment: the
// boot that owns the encoder is among the most recently created processes.
std::string endpoint() {
  if (const char* e = std::getenv("IDROID_AVC"); e && *e) return e;
#if defined(__linux__)
  long max = 32768;
  if (FILE* f = std::fopen("/proc/sys/kernel/pid_max", "r")) {
    if (std::fscanf(f, "%ld", &max) != 1 || max < 1) max = 32768;
    std::fclose(f);
  }
  for (long pid = max - 1; pid > 0; --pid) {
    char path[64];
    std::snprintf(path, sizeof path, "/proc/%ld/environ", pid);
    FILE* env = std::fopen(path, "rb");
    if (!env) continue;
    std::string all;
    char buf[4096];
    size_t n;
    while ((n = std::fread(buf, 1, sizeof buf, env)) > 0) all.append(buf, n);
    std::fclose(env);
    for (size_t at = 0; at < all.size();) {
      size_t end = all.find('\0', at);
      if (end == std::string::npos) end = all.size();
      const std::string entry = all.substr(at, end - at);
      at = end + 1;
      static const char kName[] = "IDROID_AVC=";
      if (entry.rfind(kName, 0) == 0) return entry.substr(sizeof(kName) - 1);
    }
  }
#endif
  return {};
}

// The first unit of a stream carries the parameter sets and a keyframe; later ones build on
// the reference chain the encoder keeps, which only a delivered picture may break.
void check_first(const std::vector<uint8_t>& annex) {
  const auto nals = split(annex);
  bool sps = false, pps = false, idr = false;
  for (const auto& nal : nals) {
    sps |= nal.type == 7;
    pps |= nal.type == 8;
    idr |= nal.type == 5;
  }
  expect(sps, "the first access unit has no SPS");
  expect(pps, "the first access unit has no PPS");
  expect(idr, "the first access unit has no IDR slice");
}

uint32_t prefixed(const std::vector<uint8_t>& packet) {
  expect(packet.size() >= 4, "an AVCC unit is shorter than its length prefix");
  return uint32_t(packet[0]) << 24 | uint32_t(packet[1]) << 16 | uint32_t(packet[2]) << 8 |
         packet[3];
}
}  // namespace

int main() {
  const std::string ep = endpoint();
  if (ep.empty()) {
    std::puts("SKIP avc: no running app encoder (start the app, or set IDROID_AVC)");
    return 0;
  }
  setenv("IDROID_AVC", ep.c_str(), 1);
  // The screen stream's own size: the encoder must accept the largest frame it is given.
  const int w = 1920, h = 1080;
  std::vector<uint8_t> y(size_t(w) * h), uv(size_t(w) * (h / 2));
  std::vector<uint8_t> first, second;
  paint(y, uv, w, h, 0);
  expect(avc::encode(w, h, y.data(), w, uv.data(), w, 0, true, first),
         "the encoder channel did not answer the first frame");
  check_first(first);

  vt::Stream stream;
  vt::Frame frame{};
  std::vector<uint8_t> packet;
  expect(stream.convert(first, frame, packet), "the first unit did not convert to AVCC");
  expect(frame.idr == 1, "the converted first unit is not an IDR");
  expect(frame.sps_len && frame.pps_len, "the conversion dropped a parameter set");
  expect(frame.bytes == packet.size(), "the conversion reported the wrong access unit size");
  const uint32_t length = prefixed(packet);
  expect(length && length + 4 <= packet.size(), "the first AVCC unit is not length-prefixed");

  paint(y, uv, w, h, 5);
  expect(avc::encode(w, h, y.data(), w, uv.data(), w, 20000, false, second),
         "the encoder channel did not answer the second frame");
  expect(!packet.empty(), "the second request reused a retained view");
  expect(stream.convert(second, frame, packet), "the second unit did not convert to AVCC");
  expect(!packet.empty(), "the second access unit carries no slice");
  expect(prefixed(packet) && prefixed(packet) + 4 <= packet.size(),
         "the second AVCC unit is not length-prefixed");

  // A new session must start from a keyframe whatever the previous one left behind.
  expect(avc::encode(w, h, y.data(), w, uv.data(), w, 40000, true, first),
         "the encoder channel did not answer a new session");
  check_first(first);
  std::puts("PASS avc encoder channel");
  return 0;
}
