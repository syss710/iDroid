// SPDX-License-Identifier: GPL-3.0-or-later

// The accessory route trap against a stand-in for AccessoryRoute.java: the guest reaches the
// one endpoint the app published, and nothing else is touched or let through.

#include "../../kernel/accessory_route.h"

#include <net/if.h>
#include <netinet/in.h>
#include <sys/stat.h>

#include <atomic>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <thread>

namespace idroid {
// log.h names the running image in every line it writes.
char g_exe_path[1024] = "accessoryroutetest";
}  // namespace idroid

namespace idroid::path {
char g_root[4096];
const char* root() { return g_root; }
}  // namespace idroid::path

using namespace idroid;

namespace {

constexpr const char* kAppHome = "home";
constexpr const char* kRoot = "home/root";
constexpr const char* kRecord = "accessory-route";
constexpr const char* kName = "idroid-accessory-route-test-endpoint";  // 36 ASCII bytes
constexpr uint16_t kPort = 7000;

std::string g_home;
std::atomic<int> g_served{0};      // requests the app stand-in received
std::atomic<int> g_answer{1};      // what it puts on the socket it was handed
std::atomic<unsigned long> g_handed{0};  // the inode the stand-in was handed
int g_server = -1;
std::thread g_thread;

void fail(const char* what) {
  std::fprintf(stderr, "accessory route: %s\n", what);
  std::exit(1);
}

// The record AccessoryRoute.java publishes, written the way it does.
void publish(uint16_t port, uint32_t index) {
  unsigned char record[trap::kRouteRecord] = {};
  std::memcpy(record, "IDR1", 4);
  record[4] = 4;
  inet_pton(AF_INET, "192.0.2.1", record + 5);
  const uint16_t be = htons(port);
  std::memcpy(record + 21, &be, 2);
  const uint32_t be_index = htonl(index);
  std::memcpy(record + 23, &be_index, 4);
  std::memcpy(record + 27, kName, trap::kRouteName);
  const std::string file = g_home + "/" + kRecord;
  const std::string tmp = file + ".tmp";
  FILE* out = std::fopen(tmp.c_str(), "wb");
  if (!out || std::fwrite(record, sizeof record, 1, out) != 1 || std::fclose(out)) fail("cannot publish");
  if (std::rename(tmp.c_str(), file.c_str())) fail("cannot rename the record");
}

// Answers every request the way the app would, once the socket is on the accessory's network.
void serve() {
  for (;;) {
    int conn = accept(g_server, nullptr, nullptr);
    if (conn < 0) return;
    unsigned char record[trap::kRouteRecord];
    alignas(cmsghdr) char control[CMSG_SPACE(sizeof(int))] = {};
    iovec iov{record, sizeof record};
    msghdr msg{};
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    msg.msg_control = control;
    msg.msg_controllen = sizeof control;
    int handed = -1;
    if (recvmsg(conn, &msg, 0) == static_cast<ssize_t>(sizeof record)) {
      for (cmsghdr* c = CMSG_FIRSTHDR(&msg); c; c = CMSG_NXTHDR(&msg, c))
        if (c->cmsg_level == SOL_SOCKET && c->cmsg_type == SCM_RIGHTS)
          std::memcpy(&handed, CMSG_DATA(c), sizeof handed);
    }
    ++g_served;
    if (handed >= 0) {
      // The guest's own socket, not a duplicate of anything else.
      struct stat st {};
      if (!fstat(handed, &st)) g_handed = st.st_ino;
      close(handed);
    }
    const char answer = static_cast<char>(g_answer.load());
    if (write(conn, &answer, 1) != 1) fail("cannot answer");
    close(conn);
  }
}

void start() {
  g_server = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
  if (g_server < 0) fail("no stand-in socket");
  sockaddr_un name{};
  name.sun_family = AF_UNIX;
  std::memcpy(name.sun_path + 1, kName, trap::kRouteName);
  if (bind(g_server, reinterpret_cast<sockaddr*>(&name),
           offsetof(sockaddr_un, sun_path) + 1 + trap::kRouteName) ||
      listen(g_server, 4))
    fail("cannot serve the abstract name");
  g_thread = std::thread(serve);
}

void stop() {
  shutdown(g_server, SHUT_RDWR);
  close(g_server);
  g_thread.join();
  g_server = -1;
}

int tcp() {
  const int fd = socket(AF_INET, SOCK_STREAM, 0);
  if (fd < 0) fail("no socket");
  return fd;
}

sockaddr_storage destination(uint16_t port, const char* address = "192.0.2.1") {
  sockaddr_storage storage{};
  auto& v4 = reinterpret_cast<sockaddr_in&>(storage);
  v4.sin_family = AF_INET;
  v4.sin_port = htons(port);
  inet_pton(AF_INET, address, &v4.sin_addr);
  return storage;
}

// IP_UNICAST_IF as the host records it, or 0 where the socket has none.
uint32_t bound_if(int fd) {
  uint32_t index = 0;
  socklen_t len = sizeof index;
  if (getsockopt(fd, IPPROTO_IP, IP_UNICAST_IF, &index, &len)) fail("no IP_UNICAST_IF");
  return ntohl(index);
}

void expect(bool condition, const char* what) {
  if (!condition) fail(what);
}

}  // namespace

int main() {
  const char* tmpdir = std::getenv("TMPDIR");
  if (!tmpdir || !*tmpdir) tmpdir = access("/data/local/tmp", W_OK) ? "/tmp" : "/data/local/tmp";
  char tmp[4096];
  std::snprintf(tmp, sizeof tmp, "%s/idroid-route-XXXXXX", tmpdir);
  if (!mkdtemp(tmp)) fail("no temporary directory");
  g_home = std::string(tmp) + "/" + kAppHome;
  if (mkdir(g_home.c_str(), 0700)) fail("no app home");
  std::snprintf(path::g_root, sizeof path::g_root, "%s/%s", tmp, kRoot);
  if (mkdir(path::root(), 0700)) fail("no root");

  const uint32_t lo = if_nametoindex("lo");
  expect(lo != 0, "no loopback index");
  publish(kPort, lo);
  start();

  // The published endpoint is handed over and scoped to its interface.
  {
    const int fd = tcp();
    auto peer = destination(kPort);
    expect(trap::accessory_route(fd, peer), "the published endpoint was refused");
    expect(bound_if(fd) == lo, "the published endpoint was not scoped");
    struct stat st {};
    expect(!fstat(fd, &st) && st.st_ino == g_handed, "the app was not handed this socket");
    expect(g_served == 1, "the app was not asked once");
    close(fd);
  }

  // Every other endpoint is the phone's business.
  {
    const int fd = tcp();
    auto peer = destination(kPort + 1);
    expect(trap::accessory_route(fd, peer), "another port was refused");
    expect(bound_if(fd) == 0, "another port was scoped");
    close(fd);
  }
  {
    const int fd = tcp();
    auto peer = destination(kPort, "198.51.100.7");
    expect(trap::accessory_route(fd, peer), "another address was refused");
    expect(bound_if(fd) == 0, "another address was scoped");
    close(fd);
  }
  {
    const int fd = socket(AF_INET, SOCK_DGRAM, 0);
    auto peer = destination(kPort);
    expect(trap::accessory_route(fd, peer), "a datagram socket was refused");
    expect(bound_if(fd) == 0, "a datagram socket was scoped");
    close(fd);
  }
  {
    const int fd = tcp();
    sockaddr_storage peer{};
    auto& v4 = reinterpret_cast<sockaddr_in&>(peer);
    v4.sin_family = AF_INET;
    v4.sin_port = htons(kPort);
    inet_pton(AF_INET, "127.0.0.1", &v4.sin_addr);
    expect(trap::accessory_route(fd, peer), "a loopback endpoint was refused");
    expect(bound_if(fd) == 0, "a loopback endpoint was scoped");
    close(fd);
  }

  // A refused hand-over fails the connect rather than letting it out on the phone's network.
  g_answer = 0;
  {
    const int fd = tcp();
    auto peer = destination(kPort);
    expect(!trap::accessory_route(fd, peer), "an unacknowledged socket was let through");
    close(fd);
  }
  g_answer = 1;
  stop();
  {
    const int fd = tcp();
    auto peer = destination(kPort);
    expect(!trap::accessory_route(fd, peer), "a socket with no one to bind it was let through");
    close(fd);
  }

  // A withdrawn endpoint stays closed until a session is set up again.
  publish(kPort, 0);
  {
    const int fd = tcp();
    auto peer = destination(kPort);
    expect(!trap::accessory_route(fd, peer), "a withdrawn endpoint was let through");
    close(fd);
  }

  // Without a record at all the ordinary route stands.
  std::remove((g_home + "/" + kRecord).c_str());
  {
    const int fd = tcp();
    auto peer = destination(kPort);
    expect(trap::accessory_route(fd, peer), "an endpoint without a record was refused");
    expect(bound_if(fd) == 0, "an endpoint without a record was scoped");
    close(fd);
  }

  puts("PASS accessory route");
  return 0;
}
