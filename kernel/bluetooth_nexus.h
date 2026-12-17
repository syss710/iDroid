// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include <sys/eventfd.h>
#include <sys/mman.h>
#include <sys/random.h>
#include <unistd.h>

#include <array>
#include <atomic>
#include <cerrno>
#include <cstring>
#include <map>
#include <mutex>
#include <vector>

namespace idroid::bluetooth {
// Controller and provider lifetime for bluetoothd's audio endpoint.
// Argument layouts: XNU bsd/kern/syscalls.master, entries 503-507.
// Only control-plane objects live here. The mapped rings describe an idle endpoint. Cross-process packet
// exchange is not implemented.
class AudioNexus {
  using Id = std::array<unsigned char, 16>;
  struct Controller {
    std::map<Id, Id> objects;  // providers have no parent, instances reference a provider
    pid_t owner = getpid();
  };
  // Layout sources: XNU bsd/skywalk/{channel/os_channel_private.h,
  // nexus/os_nexus_private.h}. A process-local user pipe for the audio
  // provider; clients in other processes cannot access its mapping.
  static constexpr size_t kMap = 65536;
  struct Channel {
    unsigned char* map = nullptr;
    Id instance{}, id{};
    uint32_t port = 0, mode = 0, ring = 0;
    pid_t owner = getpid();
    ~Channel() {
      if (map && map != MAP_FAILED) munmap(map, kMap);
    }
  };
  struct Binding {
    std::vector<unsigned char> key;
    int fd;
  };
  std::map<std::pair<Id, uint32_t>, Binding> bindings;
  std::map<int, Channel> channels;
  static uint32_t word(const unsigned char* p) {
    uint32_t n;
    memcpy(&n, p, 4);
    return n;
  }
  static void put(unsigned char* p, uint32_t n) { memcpy(p, &n, 4); }
  static void wide(unsigned char* p, uint64_t n) { memcpy(p, &n, 8); }
  static void initMap(unsigned char* m) {
    put(m, 19);
    put(m + 4, 0x80000000);
    memcpy(m + 8, "ikernel", 8);
    put(m + 296, 1);
    put(m + 300, 1);
    put(m + 336, 2);
    put(m + 340, 2);
    for (unsigned i = 0; i < 2; i++) {
      unsigned base = 4096 + i * 4096, sd = base + 512;
      wide(m + 368 + i * 16, base);
      wide(m + 376 + i * 16, sd);
      auto* r = m + base;
      put(r + 12, 8);
      put(r + 16, 2048);
      put(r + 24, 256);
      put(r + 28, (1 - i) << 16);
      wide(r + 32, 32768 + i * 16384 - base);
      wide(r + 48, 16384 + i * 4096 - base);
      wide(r + 56, sd - base);
    }
  }
  std::mutex lock;
  std::map<int, Controller> controllers;
  std::atomic<unsigned> active{0};
  static int fail(int e) {
    errno = e;
    return -1;
  }

 public:
  void closing(int fd) {
    if (!active.load(std::memory_order_relaxed)) return;
    std::lock_guard guard(lock);
    if (channels.erase(fd)) --active;
    if (controllers.erase(fd)) {
      --active;
      for (auto it = bindings.begin(); it != bindings.end();)
        if (it->second.fd == fd)
          it = bindings.erase(it);
        else
          ++it;
    }
  }
  int bind(int fd, unsigned option, const unsigned char* arg, unsigned size) {
    if (!arg || option != 21 || size != 56) return fail(EINVAL);
    std::lock_guard guard(lock);
    auto ctl = controllers.find(fd);
    if (ctl == controllers.end() || ctl->second.owner != getpid()) return fail(EBADF);
    Id instance;
    memcpy(instance.data(), arg, 16);
    auto it = ctl->second.objects.find(instance);
    if (it == ctl->second.objects.end() || it->second == Id{}) return fail(ENOENT);
    uint32_t port = word(arg + 16) & 65535, len = word(arg + 48);
    const unsigned char* key;
    memcpy(&key, arg + 40, 8);
    if ((len && !key) || len > 1024 || port > 1) return fail(EINVAL);
    auto& b = bindings[{instance, port}];
    b.fd = fd;
    b.key.resize(len);
    if (len) memcpy(b.key.data(), key, len);
    return 0;
  }
  int channel(unsigned char* init, unsigned size) {
    if (!init || size != 72) return fail(EINVAL);
    std::lock_guard guard(lock);
    // ch_init: UUID follows a 16-bit port without alignment padding.
    Id instance;
    memcpy(instance.data(), init + 14, 16);
    unsigned port = word(init + 12) & 65535, len = word(init + 40);
    auto b = bindings.find({instance, port});
    if (b == bindings.end() || controllers.at(b->second.fd).owner != getpid()) return fail(ENOENT);
    const unsigned char* key;
    memcpy(&key, init + 32, 8);
    if (len != b->second.key.size() || (len && (!key || memcmp(key, b->second.key.data(), len))))
      return fail(EACCES);
    if (channels.size() >= 32) return fail(ENOSPC);
    int fd = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    if (fd < 0) return -1;
    Channel& ch = channels[fd];
    ch.instance = instance;
    ch.port = port;
    ch.mode = word(init + 4);
    ch.ring = word(init + 8);
    ch.map = static_cast<unsigned char*>(
        mmap(nullptr, kMap, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0));
    if (ch.map == MAP_FAILED || getrandom(ch.id.data(), 16, 0) != 16) {
      channels.erase(fd);
      close(fd);
      return fail(ENOMEM);
    }
    ++active;
    initMap(ch.map);
    memcpy(init + 64, ch.id.data(), 8);
    return fd;
  }
  int info(int fd, unsigned char* out, unsigned size) {
    if (!out || size < 336 || size > 512) return fail(EINVAL);
    std::lock_guard guard(lock);
    auto it = channels.find(fd);
    if (it == channels.end() || it->second.owner != getpid()) return fail(EBADF);
    auto& ch = it->second;
    memset(out, 0, size);
    memcpy(out, ch.id.data(), 16);
    put(out + 16, ch.mode);
    put(out + 20, ch.ring);
    auto* provider = out + 64;
    memcpy(provider, "bt-audio", 8);
    put(provider + 64, 8);
    put(provider + 72, 2);
    put(provider + 76, 2);
    put(provider + 80, 2);
    put(provider + 88, 1);
    put(provider + 92, 1);
    put(provider + 96, 8);
    put(provider + 100, 8);
    put(provider + 104, 2048);
    put(provider + 108, 256);
    put(provider + 148, 1);
    memcpy(out + 256, ch.instance.data(), 16);
    put(out + 272, ch.port);
    put(out + 276, 16);
    wide(out + 280, kMap);
    wide(out + 288, reinterpret_cast<uintptr_t>(ch.map));
    return 0;
  }
  int open(const void* init, unsigned size) {
    if (!init || size != 16) return fail(EINVAL);
    std::lock_guard guard(lock);
    int fd = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    if (fd < 0) return -1;
    if (controllers.insert_or_assign(fd, Controller{}).second) ++active;
    return fd;
  }
  int change(int fd, bool provider, const void* input, unsigned size, void* output, unsigned capacity) {
    if (!input || !size || (!provider && size != 16) || (output && capacity != 16)) return fail(EINVAL);
    std::lock_guard guard(lock);
    auto ctl = controllers.find(fd);
    if (ctl == controllers.end() || ctl->second.owner != getpid()) return fail(EBADF);
    auto& objects = ctl->second.objects;
    Id parent{};
    if (!provider || !output) {
      if (size != 16) return fail(EINVAL);
      Id id;
      memcpy(id.data(), input, 16);
      auto found = objects.find(id);
      if (found == objects.end()) return fail(ENOENT);
      bool isProvider = found->second == Id{};
      if (!output) {
        if (isProvider != provider) return fail(EINVAL);
        for (auto& entry : objects)
          if (entry.second == id) return fail(EBUSY);
        for (auto it = bindings.begin(); it != bindings.end();)
          if (it->first.first == id)
            it = bindings.erase(it);
          else
            ++it;
        objects.erase(found);
        return 0;
      }
      if (!isProvider) return fail(EINVAL);
      parent = id;
    }
    if (objects.size() >= 256) return fail(ENOSPC);
    Id id;
    if (getrandom(id.data(), 16, 0) != 16) return fail(EIO);
    id[6] = (id[6] & 15) | 64;
    id[8] = (id[8] & 63) | 128;
    objects.emplace(id, parent);
    memcpy(output, id.data(), 16);
    return 0;
  }
};
inline AudioNexus audio_nexus;
}  // namespace idroid::bluetooth
