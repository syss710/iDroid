// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

// A wireless accessory (a CarPlay head unit's AirPlay receiver) sits on a Wi-Fi link Android
// keeps separate from the phone's default network. The guest must reach it, but only through
// a socket bound to that link: on the default route the connect would leave on the phone's
// ordinary network, or fail where that network does not carry the accessory.
//
// AccessoryRoute.java publishes one exact TCP endpoint to <app home>/accessory-route and
// serves the abstract name recorded there. Before the guest connects, hand it the guest's
// socket over SCM_RIGHTS; it answers once Network.bindSocket has put the socket on the
// accessory's network. A published endpoint that cannot be handed over is refused rather
// than left to the default route, so no guest traffic to the accessory can leak out on the
// phone's network, and a withdrawn endpoint stays closed until the session is set up again.

#include <arpa/inet.h>
#include <atomic>
#include <ctime>
#include <fcntl.h>
#include <ifaddrs.h>
#include <net/if.h>
#include <poll.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <algorithm>
#include <atomic>
#include <chrono>
#include <mutex>

#include "path.h"
#include "log.h"

namespace idroid { extern char g_exe_path[1024]; }

namespace idroid::trap {

// While a socket is scoped to the accessory's network, that interface is the guest's en0: it is
// the only Wi-Fi the guest knows, and its own index belongs to the host. iOS resolves the local
// address of a connection back to an interface and fails the session when the index is one it
// does not have, so the accessory's host index is answered as en0's.
inline std::atomic<uint32_t> g_accessory_host_index{0};

inline void note_accessory_activity();

// A socket the app scoped to the accessory's network is the CarPlay conversation itself. What
// the guest says on it is the only place its side of that conversation appears: the daemons
// that write it keep their logs in a format this port cannot read. Keep the first bytes.
inline constexpr size_t kAccessoryFds = 4096;
inline constexpr unsigned kAccessoryDump = 256;
inline bool g_accessory_fd[kAccessoryFds];
inline unsigned g_accessory_sent[kAccessoryFds];

inline void accessory_note_send(int fd, const void* p, size_t n) {
  if (fd < 0 || fd >= static_cast<int>(kAccessoryFds) || !g_accessory_fd[fd] || !n) return;
  note_accessory_activity();  // a session that only talks is as alive as one that streams
  unsigned seen = g_accessory_sent[fd];
  if (seen >= kAccessoryDump) return;
  const auto* bytes = static_cast<const uint8_t*>(p);
  const size_t take = std::min<size_t>(n, kAccessoryDump - seen);
  g_accessory_sent[fd] = seen + static_cast<unsigned>(take);
  static const char digits[] = "0123456789abcdef";
  char text[3 * 48 + 1] = {};
  unsigned k = 0;
  for (size_t i = 0; i < take && i < 48; ++i) {
    text[k++] = digits[bytes[i] >> 4];
    text[k++] = digits[bytes[i] & 15];
  }
  text[k] = 0;
  ILOG(kMissing, "accessory send %s fd %d len %zu: %s%s", ::idroid::g_exe_path, fd, n, text,
       take < n ? "..." : "");
}

// IDR1: magic, address length, the address padded to 16, the port, the host interface index
// in network order (0: withdrawn), then the abstract socket's name.
inline constexpr size_t kRouteRecord = 63;
inline constexpr size_t kRouteName = 36;
inline constexpr int kRouteAnswerMs = 1000;

// The record the panel publishes names the interface the accessory's network is on, and it is
// rewritten withdrawn when the panel lets go, so the file is the truth about whether one is in
// use. Reading it is one small file: cache it long enough to keep per-syscall callers cheap and
// short enough that a session starting or ending is seen at once.
inline uint32_t accessory_index() {
  static std::atomic<uint32_t> cached{0};
  static std::atomic<int64_t> when{0};
  const int64_t now = std::chrono::duration_cast<std::chrono::milliseconds>(
                          std::chrono::steady_clock::now().time_since_epoch())
                          .count();
  if (now - when.load(std::memory_order_relaxed) < 1000)
    return cached.load(std::memory_order_relaxed);
  when.store(now, std::memory_order_relaxed);
  uint32_t index = 0;
  char file[path::kMax + 32];
  if (snprintf(file, sizeof file, "%s/../accessory-route", path::root()) <
      static_cast<int>(sizeof file)) {
    int published = open(file, O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK);
    if (published >= 0) {
      unsigned char record[kRouteRecord];
      const ssize_t n = read(published, record, sizeof record);
      close(published);
      if (n == static_cast<ssize_t>(kRouteRecord) && !memcmp(record, "IDR1", 4)) {
        memcpy(&index, record + 23, sizeof index);
        index = ntohl(index);
      }
    }
  }
  cached.store(index, std::memory_order_relaxed);
  return index;
}

// The panel lets go of the accessory's network when nothing has reached it for a while: the car
// closes its Bluetooth bootstrap as soon as the Wi-Fi handoff is done, so that link ending says
// nothing about the session, but a connection arriving is proof one is running.
inline void mark_accessory_seen() {
  char file[path::kMax + 32];
  if (snprintf(file, sizeof file, "%s/../accessory-seen", path::root()) >=
      static_cast<int>(sizeof file))
    return;
  int mark = open(file, O_WRONLY | O_CREAT | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK, 0600);
  if (mark >= 0) {
    const char seen = 1;
    ssize_t ignored = write(mark, &seen, 1);
    (void)ignored;
    close(mark);
  }
}

// The accessory's network is in use while anything the guest says leaves on it. A CarPlay
// sender's /feedback every two seconds while the screen is still is as much a live session as
// a video stream, and only the mark's mtime tells the panel so: marking on connect alone let
// the panel call a quiet session idle and drop the network under it, which the head unit sees
// as the control connection timing out. Written at most every couple of seconds, because a
// syscall per packet would cost more than the traffic it describes.
inline void note_accessory_activity() {
  static std::atomic<uint64_t> written{0};
  timespec ts{};
  clock_gettime(CLOCK_MONOTONIC, &ts);
  const uint64_t now = static_cast<uint64_t>(ts.tv_sec) * 1000000000ull + static_cast<uint64_t>(ts.tv_nsec);
  const uint64_t last = written.load(std::memory_order_relaxed);
  if (last && now - last < 2000000000ull) return;
  written.store(now, std::memory_order_relaxed);
  mark_accessory_seen();
}

inline void note_accessory_send(int fd, long bytes) {
  if (fd < 0 || fd >= static_cast<int>(kAccessoryFds) || !g_accessory_fd[fd]) return;
  note_accessory_activity();
  // What the guest hands the link, once a second: the car's own counters say what arrived, and
  // the difference between the two is where a picture stops for a moment and then catches up.
  // Datagrams rather than bytes are the picture's cadence - one frame is a burst of them.
  struct Pace {
    std::mutex lock;
    uint64_t datagrams = 0, bytes = 0, since = 0, worst_us = 0, gaps = 0, last = 0;
  };
  static Pace pace;
  timespec ts{};
  clock_gettime(CLOCK_MONOTONIC, &ts);
  const uint64_t now = static_cast<uint64_t>(ts.tv_sec) * 1000000ull + static_cast<uint64_t>(ts.tv_nsec) / 1000;
  uint64_t datagrams = 0, sent = 0, worst = 0, over = 0, span = 0;
  {
    std::lock_guard<std::mutex> hold(pace.lock);
    if (!pace.since) pace.since = now;
    ++pace.datagrams;
    if (bytes > 0) pace.bytes += static_cast<uint64_t>(bytes);
    if (pace.last && now > pace.last) {
      const uint64_t gap = now - pace.last;
      if (gap > pace.worst_us) pace.worst_us = gap;
      if (gap >= 100000) ++pace.gaps;  // a hundred milliseconds with nothing sent
    }
    pace.last = now;
    if (now - pace.since >= 1000000) {
      datagrams = pace.datagrams, sent = pace.bytes, worst = pace.worst_us, over = pace.gaps;
      span = now - pace.since;
      pace.datagrams = pace.bytes = pace.worst_us = pace.gaps = 0;
      pace.since = now;
    }
  }
  if (datagrams && ::idroid::log_on(::idroid::Log::kFrames))
    ::idroid::logf("accessory: %llu datagrams, %llu bytes in %llu ms, quiet max %llu ms, %llu over 100 ms",
                   (unsigned long long)datagrams, (unsigned long long)sent,
                   (unsigned long long)(span / 1000), (unsigned long long)(worst / 1000),
                   (unsigned long long)over);
}

// What left for the accessory, whatever socket sent it: a session's streams are datagrams on a
// socket the panel never saw, so the count has to sit in the routing decision itself. Bytes a
// second next to the head unit's own count says which end is the narrow one.
inline void note_accessory_egress(long bytes) {
  struct Egress {
    std::mutex lock;
    uint64_t datagrams = 0, bytes = 0, since = 0, worst_us = 0, quiet = 0, last = 0;
  };
  static Egress egress;
  timespec ts{};
  clock_gettime(CLOCK_MONOTONIC, &ts);
  const uint64_t now = static_cast<uint64_t>(ts.tv_sec) * 1000000ull + static_cast<uint64_t>(ts.tv_nsec) / 1000;
  uint64_t datagrams = 0, sent = 0, worst = 0, over = 0, span = 0;
  {
    std::lock_guard<std::mutex> hold(egress.lock);
    if (!egress.since) egress.since = now;
    ++egress.datagrams;
    if (bytes > 0) egress.bytes += static_cast<uint64_t>(bytes);
    if (egress.last && now > egress.last) {
      const uint64_t gap = now - egress.last;
      if (gap > egress.worst_us) egress.worst_us = gap;
      if (gap >= 100000) ++egress.quiet;
    }
    egress.last = now;
    if (now - egress.since >= 1000000) {
      datagrams = egress.datagrams, sent = egress.bytes, worst = egress.worst_us, over = egress.quiet;
      span = now - egress.since;
      egress.datagrams = egress.bytes = egress.worst_us = egress.quiet = 0;
      egress.since = now;
    }
  }
  if (datagrams && ::idroid::log_on(::idroid::Log::kFrames))
    ::idroid::logf("accessory: sent %llu datagrams, %llu bytes in %llu ms (%llu kbit/s), quiet max %llu ms, %llu over 100 ms",
                   (unsigned long long)datagrams, (unsigned long long)sent,
                   (unsigned long long)(span / 1000),
                   (unsigned long long)(span ? sent * 8 / span : 0),
                   (unsigned long long)(worst / 1000), (unsigned long long)over);
}


inline bool route_own_address(const sockaddr_storage& s) {
  if (s.ss_family == AF_INET) {
    const auto& v4 = reinterpret_cast<const sockaddr_in&>(s);
    return (ntohl(v4.sin_addr.s_addr) >> 24) == 127;
  }
  const auto& v6 = reinterpret_cast<const sockaddr_in6&>(s);
  return IN6_IS_ADDR_LOOPBACK(&v6.sin6_addr);
}

// The accessory's link as the host has it: that interface's IPv4 address and mask. Asked once a
// datagram, so cached for a few seconds; an interface that comes up or changes address inside
// that window is rare enough to wait for.
inline bool accessory_subnet(uint32_t index, uint32_t* net, uint32_t* mask) {
  static std::atomic<uint32_t> cached_index{0}, cached_net{0}, cached_mask{0}, cached_known{0};
  static std::atomic<int64_t> when{0};
  const int64_t now = std::chrono::duration_cast<std::chrono::milliseconds>(
                          std::chrono::steady_clock::now().time_since_epoch()).count();
  if (cached_index.load(std::memory_order_relaxed) == index &&
      now - when.load(std::memory_order_relaxed) < 5000) {
    *net = cached_net.load(std::memory_order_relaxed);
    *mask = cached_mask.load(std::memory_order_relaxed);
    return cached_known.load(std::memory_order_relaxed) != 0;
  }
  uint32_t net4 = 0, mask4 = 0;
  bool known = false;
  ifaddrs* list = nullptr;
  if (getifaddrs(&list) == 0 && list) {
    for (ifaddrs* it = list; it; it = it->ifa_next) {
      if (!it->ifa_name || !it->ifa_addr || it->ifa_addr->sa_family != AF_INET ||
          !(it->ifa_flags & IFF_UP) || (it->ifa_flags & IFF_LOOPBACK))
        continue;
      if (if_nametoindex(it->ifa_name) != index) continue;
      const uint32_t address = ntohl(reinterpret_cast<sockaddr_in*>(it->ifa_addr)->sin_addr.s_addr);
      uint32_t m = 0xffffffffu;
      if (it->ifa_netmask)
        m = ntohl(reinterpret_cast<sockaddr_in*>(it->ifa_netmask)->sin_addr.s_addr);
      net4 = address & m;
      mask4 = m;
      known = true;
      break;
    }
    freeifaddrs(list);
  }
  cached_index.store(index, std::memory_order_relaxed);
  cached_net.store(net4, std::memory_order_relaxed);
  cached_mask.store(mask4, std::memory_order_relaxed);
  cached_known.store(known ? 1 : 0, std::memory_order_relaxed);
  when.store(now, std::memory_order_relaxed);
  *net = net4;
  *mask = mask4;
  return known;
}

// Whether a datagram belongs to the accessory's link: the multicast a head unit is found on, and
// that interface's own subnet. Everything else is the phone's traffic, which must keep leaving on
// the phone's network even while the guest's own Wi-Fi is the accessory's.
inline bool accessory_link_destination(const sockaddr_storage& s, uint32_t index) {
  if (s.ss_family == AF_INET) {
    const auto& v4 = reinterpret_cast<const sockaddr_in&>(s);
    const uint32_t address = ntohl(v4.sin_addr.s_addr);
    if ((address >> 28) == 0xE || (address >> 24) == 0xEF) return true;  // 224/4 and 239/8
    uint32_t net = 0, mask = 0;
    if (accessory_subnet(index, &net, &mask)) return (address & mask) == net;
    return false;
  }
  const auto& v6 = reinterpret_cast<const sockaddr_in6&>(s);
  if (IN6_IS_ADDR_MULTICAST(&v6.sin6_addr)) return true;
  return IN6_IS_ADDR_LINKLOCAL(&v6.sin6_addr);
}

// The streams of the session are datagrams whose ports the head unit picks after the fact, so
// there is no address to match in the published record. While a record is published the guest's
// Wi-Fi is that network, so its datagrams leave through that interface.
inline bool accessory_send_route(int fd, const sockaddr_storage& destination, long bytes = 0) {
  const uint32_t index = accessory_index();
  if (index <= 1) return true;
  const auto family = destination.ss_family;
  if (family != AF_INET && family != AF_INET6) return true;
  if (route_own_address(destination)) return true;
  // The guest's Wi-Fi is the accessory's network, but only the accessory lives there: a datagram
  // to anything else is the phone's own traffic and has to leave on the phone's own network.
  // Forcing every datagram onto the accessory's interface sent the guest's DNS to a head unit
  // that answers nothing, so while a session ran no name resolved and the apps that need one
  // (music, navigation) looked offline even though their connections would have worked.
  if (!accessory_link_destination(destination, index)) return true;
  // Only what goes to the head unit itself is counted: the multicast a session is found on is
  // small and is not the stream.
  if (destination.ss_family == AF_INET) {
    const auto& v4 = reinterpret_cast<const sockaddr_in&>(destination);
    const uint32_t address = ntohl(v4.sin_addr.s_addr);
    if ((address >> 28) != 0xE && (address >> 24) != 0xEF) note_accessory_egress(bytes);
  }
  const uint32_t host_index = htonl(index);
  const int level = family == AF_INET ? IPPROTO_IP : IPPROTO_IPV6;
  const int unicast = family == AF_INET ? IP_UNICAST_IF : IPV6_UNICAST_IF;
  if (setsockopt(fd, level, unicast, &host_index, sizeof host_index) == 0) {
    static bool told = false;
    if (!told) {
      told = true;
      ILOG(kMissing, "accessory send route: %s fd %d -> index %u", ::idroid::g_exe_path, fd, index);
    }
  }
  return true;
}

// A connected socket names its peer itself, so whether that peer is the accessory's is asked the
// same way as for a datagram that carries its destination: the session's audio and timing sockets
// are connected ones, and a send with no address is the only place left to scope them.
inline void accessory_send_route_peer(int fd, long bytes = 0) {
  sockaddr_storage peer{};
  socklen_t peer_len = sizeof peer;
  if (getpeername(fd, reinterpret_cast<sockaddr*>(&peer), &peer_len) != 0) return;
  accessory_send_route(fd, peer, bytes);
}

// Returns false when this is the accessory's endpoint and the socket could not be scoped to
// its network: the caller fails the connect with ENETUNREACH. True lets it proceed.
inline bool accessory_route(int fd, sockaddr_storage& destination) {
  const auto family = destination.ss_family;
  if (family != AF_INET && family != AF_INET6) return true;
  if (route_own_address(destination)) return true;

  // iOS connects non-blocking and asks for the outcome by calling connect() again on the same
  // socket. That second call must reach the host and answer EISCONN like any other socket:
  // handing it to the app again would fail - an already connected socket cannot be scoped - and
  // the client would read that failure as the connection having failed and close it. A datagram
  // socket has no such second call, so it is scoped whenever its peer is the accessory's - one
  // connected before the endpoint was published must not be left sending into the phone's
  // network either.
  int early_type = 0;
  socklen_t early_len = sizeof early_type;
  const bool stream = !getsockopt(fd, SOL_SOCKET, SO_TYPE, &early_type, &early_len) &&
                      early_type == SOCK_STREAM;
  sockaddr_storage connected{};
  socklen_t connected_len = sizeof connected;
  if (stream && getpeername(fd, reinterpret_cast<sockaddr*>(&connected), &connected_len) == 0) {
    if (fd >= 0 && fd < static_cast<int>(kAccessoryFds) && g_accessory_fd[fd])
      ILOG(kMissing, "accessory route: %s fd %d already connected", ::idroid::g_exe_path, fd);
    return true;
  }

  char file[path::kMax + 32];
  if (snprintf(file, sizeof file, "%s/../accessory-route", path::root()) >=
      static_cast<int>(sizeof file))
    return true;
  int published = open(file, O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK);
  if (published < 0) return true;  // no accessory: the ordinary route stands
  unsigned char record[kRouteRecord];
  const ssize_t n = read(published, record, sizeof record);
  close(published);
  if (n != static_cast<ssize_t>(kRouteRecord) || memcmp(record, "IDR1", 4)) return true;

  auto& v4 = reinterpret_cast<sockaddr_in&>(destination);
  auto& v6 = reinterpret_cast<sockaddr_in6&>(destination);
  const size_t bytes = family == AF_INET ? 4 : 16;
  const void* address = family == AF_INET ? static_cast<const void*>(&v4.sin_addr) : &v6.sin6_addr;
  const void* port = family == AF_INET ? static_cast<const void*>(&v4.sin_port) : &v6.sin6_port;
  uint32_t index;
  memcpy(&index, record + 23, sizeof index);
  index = ntohl(index);
  // A published port of zero means every port on that address: the head unit picks its event and
  // data ports only after it has answered, and the guest has to reach those on the same link as
  // the one it dialled. Everything on the accessory's own address belongs to the accessory.
  const bool any_port = record[21] == 0 && record[22] == 0;
  const bool named = record[4] == bytes && !memcmp(record + 5, address, bytes);
  const bool port_ok = any_port || !memcmp(record + 21, port, 2);
  // The head unit repeats its message with whichever of its own addresses it feels like - the
  // IPv4 one on its group, or the link-local IPv6 one - and the guest dials either. Only the
  // address the panel published last was carried to the car; the other left on the phone's own
  // network, where the head unit never sees it and waits the session out (measured: airplayd
  // dialling 192.168.49.1:7000 while the record named fe80::..., "family 2 port 7000, published
  // port 0", and no session at all). Anything on the accessory's own link is the accessory's.
  bool on_link = false;
  if (!named && port_ok && index > 1) {
    if (family == AF_INET) {
      uint32_t net = 0, mask = 0;
      on_link = accessory_subnet(index, &net, &mask) &&
                (ntohl(v4.sin_addr.s_addr) & mask) == net;
    } else {
      on_link = IN6_IS_ADDR_LINKLOCAL(&v6.sin6_addr);
    }
  }
  if (!port_ok || !(named || on_link)) {
    // Another endpoint, but this is where a routing mistake would hide: the guest dialling
    // something the app published a different answer for. The address itself is worth printing -
    // a record naming one of the head unit's two addresses and a guest dialling the other looks
    // exactly like a routing bug from the port alone, and telling them apart is what took longest.
    char where[64] = "?";
    if (family == AF_INET) {
      const auto* b = reinterpret_cast<const uint8_t*>(&v4.sin_addr);
      snprintf(where, sizeof where, "%u.%u.%u.%u:%u", b[0], b[1], b[2], b[3],
               ntohs(v4.sin_port));
    } else {
      snprintf(where, sizeof where, "[ipv6]:%u", ntohs(v6.sin6_port));
    }
    ILOG(kMissing, "accessory route: %s family %d, published port %u", where, family,
         static_cast<unsigned>(record[21] << 8 | record[22]));
    return true;  // another endpoint: not the one the user confirmed
  }

  int type = 0;
  socklen_t type_len = sizeof type;
  if (getsockopt(fd, SOL_SOCKET, SO_TYPE, &type, &type_len)) return false;

  if (!index) {  // withdrawn: the session ended and nothing may reach it
    ILOG(kMissing, "accessory route: withdrawn, connect refused");
    return false;
  }

  // A datagram to the head unit's own address is the session's audio or its timing: it has no
  // connection to hand over, and the phone's routing table would send it out on the mobile
  // network, where the head unit never sees it. Scoping it to the published interface is the
  // whole of what it needs.
  if (type != SOCK_STREAM) {
    const uint32_t datagram_index = htonl(index);
    const int datagram_level = family == AF_INET ? IPPROTO_IP : IPPROTO_IPV6;
    const int datagram_unicast = family == AF_INET ? IP_UNICAST_IF : IPV6_UNICAST_IF;
    const bool scoped = !setsockopt(fd, datagram_level, datagram_unicast, &datagram_index,
                                    sizeof datagram_index);
    if (scoped && fd >= 0 && fd < static_cast<int>(kAccessoryFds)) {
      g_accessory_fd[fd] = true;
      g_accessory_sent[fd] = 0;
    }
    if (scoped) {
      g_accessory_host_index.store(index, std::memory_order_release);
      note_accessory_activity();
    }
    ILOG(kMissing, "accessory route: datagram %s fd %d port %u -> index %u %s",
         ::idroid::g_exe_path, fd,
         ntohs(family == AF_INET ? v4.sin_port : v6.sin6_port), index,
         scoped ? "scoped" : "setsockopt failed");
    return true;
  }

  sockaddr_un name{};
  name.sun_family = AF_UNIX;
  memcpy(name.sun_path + 1, record + 27, kRouteName);
  int control = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
  if (control < 0) return false;
  bool scoped = false;
  if (!connect(control, reinterpret_cast<sockaddr*>(&name),
               offsetof(sockaddr_un, sun_path) + 1 + kRouteName)) {
    // Only this app may be handed a guest socket. It is the same UID as the guest.
    ucred peer{};
    socklen_t peer_len = sizeof peer;
    scoped = !getsockopt(control, SOL_SOCKET, SO_PEERCRED, &peer, &peer_len) && peer.uid == getuid();
    if (scoped) {
      alignas(cmsghdr) char control_data[CMSG_SPACE(sizeof(int))] {};
      iovec iov{record, kRouteRecord};
      msghdr msg{};
      msg.msg_iov = &iov;
      msg.msg_iovlen = 1;
      msg.msg_control = control_data;
      msg.msg_controllen = sizeof control_data;
      if (auto* c = CMSG_FIRSTHDR(&msg)) {
        c->cmsg_level = SOL_SOCKET;
        c->cmsg_type = SCM_RIGHTS;
        c->cmsg_len = CMSG_LEN(sizeof(int));
        memcpy(CMSG_DATA(c), &fd, sizeof fd);
      }
      scoped = sendmsg(control, &msg, MSG_NOSIGNAL) == static_cast<ssize_t>(kRouteRecord);
    }
    // Without the acknowledgement the socket is still on the default network.
    if (scoped) {
      pollfd wait{control, POLLIN, 0};
      unsigned char answer = 0;
      scoped = poll(&wait, 1, kRouteAnswerMs) > 0 && recv(control, &answer, 1, 0) == 1 && answer == 1;
    }
  }
  close(control);
  if (!scoped) return false;

  // A guest may have scoped this socket to en0 for the default network earlier; the
  // accessory's interface has to win, or the connect still leaves on the phone's network.
  if (family == AF_INET6 && IN6_IS_ADDR_LINKLOCAL(&v6.sin6_addr)) v6.sin6_scope_id = index;
  const uint32_t host_index = htonl(index);
  const int level = family == AF_INET ? IPPROTO_IP : IPPROTO_IPV6;
  const int unicast = family == AF_INET ? IP_UNICAST_IF : IPV6_UNICAST_IF;
  bool bound = !setsockopt(fd, level, unicast, &host_index, sizeof host_index);
  if (bound && fd >= 0 && fd < static_cast<int>(kAccessoryFds)) {
    g_accessory_fd[fd] = true;
    g_accessory_sent[fd] = 0;
  }
  if (bound) {
    g_accessory_host_index.store(index, std::memory_order_release);
    note_accessory_activity();
  }
  ILOG(kMissing, "accessory route: %s fd %d port %u -> index %u %s", ::idroid::g_exe_path, fd,
       ntohs(family == AF_INET ? v4.sin_port : v6.sin6_port), index,
       bound ? "scoped" : "setsockopt failed");
  return bound;
}

}  // namespace idroid::trap
