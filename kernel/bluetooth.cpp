// SPDX-License-Identifier: GPL-3.0-or-later
#include "bluetooth.h"

#include <fcntl.h>
#include <poll.h>
#include <sys/random.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <cerrno>
#include <chrono>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <string>

#include "bluetooth_acl.h"
#include "log.h"
#include "signals.h"

namespace idroid::bluetooth {
namespace {
std::mutex link_lock;
int pending = -1;
std::atomic<int> event_fd{-1};
ino_t event_inode = 0;
pid_t event_owner = 0;

int panel_radio() {
  sockaddr_un addr{};
  addr.sun_family = AF_UNIX;
  int n = snprintf(addr.sun_path + 1, sizeof(addr.sun_path) - 1, "dev.idroid.panel.radio.%u", getuid());
  int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
  if (fd < 0) return -1;
  ucred peer{};
  socklen_t size = sizeof peer;
  timeval timeout{2, 0};
  if (connect(fd, reinterpret_cast<sockaddr*>(&addr), offsetof(sockaddr_un, sun_path) + 1 + n) ||
      getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &peer, &size) || peer.uid != getuid() ||
      setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &timeout, sizeof timeout) ||
      setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof timeout)) {
    close(fd);
    return -1;
  }
  return fd;
}

bool transfer(int fd, uint8_t* p, size_t size, bool sending) {
  while (size) {
    ssize_t n = sending ? send(fd, p, size, MSG_NOSIGNAL) : recv(fd, p, size, 0);
    if (n < 0 && errno == EINTR) continue;
    if (n <= 0) return false;
    p += n;
    size -= n;
  }
  return true;
}

std::string hex(const uint8_t* p, unsigned n) {
  static const char digits[] = "0123456789abcdef";
  std::string text;
  text.reserve(n * 2);
  for (unsigned i = 0; i < n; ++i) {
    text.push_back(digits[p[i] >> 4]);
    text.push_back(digits[p[i] & 15]);
  }
  return text;
}

// Bluetooth Core, Vol 4 parts A and E: H4 command and Command Complete.
// Only expose the capabilities modeled by the development controller.
void* controller(void* arg) {
  const int fd = static_cast<int>(reinterpret_cast<intptr_t>(arg));
  uint8_t address[] = {2, 0, 0, 0x7a, 0xd2, 2};
  uint8_t phone[6];
  const bool paired = paired_phone(phone);
  if (paired) std::reverse_copy(phone, phone + 6, address);
  uint8_t header[4], params[255];
  uint8_t events[8]{}, le_events[8]{}, random_address[6]{}, scan[7]{};
  uint8_t eir[241]{}, name[248]{}, cod[3]{}, scan_enable = 0;
  // The panel's radio is the only one on air: a car can only find this phone if the
  // guest's local name and its inquiry/page scan state are pushed there.
  bool presence_dirty = true;
  uint8_t sequence = 0;
  uint8_t peer[7]{};
  bool listed = false;
  bool connecting = false, connected = false, classic_link = false;
  uint8_t classic_peer[6]{};
  struct SeenName {
    uint8_t address[6], text[248];
    std::chrono::steady_clock::time_point last;
  };
  SeenName names[32]{};
  unsigned replace_name = 0;
  uint8_t inquiry_mode = 0, pairing_mode = 0;
  uint8_t lp_scan[12]{}, scan_control[9]{};
  uint8_t host = 0;
  unsigned host_acl_limit = 251;
  uint8_t encryption_size = 0;
  // Policy on the virtual ACL. Physical scheduling belongs to Android.
  unsigned policy = 0, default_policy = 0, supervision = 0x7d00, flush_timeout = 0;
  AttAssembler att;
  bool scanning = false;
  using Clock = std::chrono::steady_clock;
  auto deadline = Clock::time_point::max();
  auto report = deadline, next_adv = deadline;
  // --android-bluetooth: the panel's own radio, reached over its local socket.
  const bool live = !strcmp(getenv("IDROID_BT_CONTROLLER"), "panel");
  const char* incoming_switch = getenv("IDROID_IAP_IN");
  const bool listen = live && incoming_switch && !strcmp(incoming_switch, "1");
  // Core Vol 4 E 7.1.8/9, 7.7.3/4. Reserve the single ACL slot until
  // bluetoothd decides, then wait for the companion's physical link status.
  bool pending_request = false;
  uint8_t role = 0;
  auto accept_by = Clock::time_point::max();
  int radio = -1;
  auto answer = [&](const uint8_t* peer_addr, bool accept, uint8_t value) {
    uint8_t command[8]{};
    command[0] = accept ? 14 : 15;
    memcpy(command + 1, peer_addr, 6);
    command[7] = value;
    return transfer(radio, command, sizeof command, true);
  };
  auto fail_incoming = [&](uint8_t reason) {
    uint8_t complete[14] = {4, 3, 11, reason};
    memcpy(complete + 6, classic_peer, 6);
    complete[12] = 1;
    pending_request = connecting = false;
    accept_by = Clock::time_point::max();
    return transfer(fd, complete, sizeof complete, true);
  };
  uint8_t previous = 0;
  auto retry = Clock::now();
  auto stop_le = Clock::time_point::max();
  auto idle_close = Clock::time_point::max();
  unsigned classic_count = 0;
  for (;;) {
    if (!connected) att.reset();
    auto now = Clock::now();
    if (now >= accept_by) {
      if (!answer(classic_peer, false, 0x10)) shutdown(radio, SHUT_RDWR);
      if (!fail_incoming(0x10)) break;
    }
    // A busy advertising stream can keep poll readable indefinitely, even
    // with a zero timeout. Service the inquiry timer before accepting input.
    if (now >= deadline) {
      deadline = report = Clock::time_point::max();
      uint8_t done[] = {4, 1, 1, 0};
      if (!transfer(fd, done, sizeof done, true)) break;
      ILOG(kBluetooth, "bt-hci inquiry complete reports=%u", classic_count);
    }
    if (live) {
      // bluetoothd switches scan profiles with a disable/enable pair.
      // Keep one Android registration during those transitions (scan quota).
      // Reports are still gated by the current HCI state below.
      if (scanning || !(previous & 1))
        stop_le = Clock::time_point::max();
      else if (stop_le == Clock::time_point::max())
        stop_le = now + std::chrono::seconds(3);
      uint8_t request = (scanning || ((previous & 1) && now < stop_le) ? 1 : 0) |
                        (deadline != Clock::time_point::max() ? 2 : 0);
      // Scan enable 2 is inquiry scan plus page scan: the state a car's own
      // discovery expects, so it keeps the session open on its own.
      const bool visible = scan_enable != 0;
      if (radio < 0 && (request || listen || visible) && now >= retry) {
        radio = panel_radio();
        previous = 0;
        presence_dirty = true;
        uint8_t enable = 13;
        if (listen && radio >= 0 && !transfer(radio, &enable, 1, true)) {
          close(radio);
          radio = -1;
        }
        ILOG(kBluetooth, "bt-radio connected=%d", radio >= 0);
        retry = Clock::now() + std::chrono::seconds(5);
      }
      if (radio >= 0 && request != previous) {
        if (send(radio, &request, 1, MSG_NOSIGNAL) != 1) {
          if (listen)
            shutdown(radio, SHUT_RDWR);  // Drain the common link-loss path below.
          else {
            close(radio);
            radio = -1;
          }
        } else
          previous = request;
      }
      if (radio >= 0 && presence_dirty) {
        uint8_t frame[] = {17, scan_enable, static_cast<uint8_t>(strnlen(reinterpret_cast<char*>(name), sizeof name))};
        presence_dirty = false;
        if (!transfer(radio, frame, sizeof frame, true) || !transfer(radio, name, frame[2], true)) {
          ILOG(kBluetooth, "bt-radio presence send failed");
          shutdown(radio, SHUT_RDWR);
        } else
          ILOG(kBluetooth, "bt-radio presence=%u name=%.*s", scan_enable, frame[2], name);
      }
      if (!listen && !request && !visible && radio >= 0 && !connecting && !connected) {
        // Keep the session across a short gap between classic-only inquiries.
        if (idle_close == Clock::time_point::max()) idle_close = now + std::chrono::milliseconds(1500);
        if (now >= idle_close) {
          close(radio);
          radio = -1;
          idle_close = Clock::time_point::max();
        }
      } else
        idle_close = Clock::time_point::max();
    }
    if (live || !scanning)
      next_adv = Clock::time_point::max();
    else if (next_adv == Clock::time_point::max())
      next_adv = now + std::chrono::milliseconds(350);
    if (now >= next_adv) {
      next_adv = now + std::chrono::milliseconds(900);
      // H4 LE Advertising Report, discoverable HID test peripheral.
      uint8_t adv[43] = {4, 0x3e, 40, 2, 1, 0,    0,    4, 2,    3,    4, 5,  2, 28,
                         2, 1,    6,  3, 3, 0x12, 0x18, 3, 0x19, 0xc1, 3, 11, 9};
      memcpy(adv + 27, "iDroid BLE", 10);
      // Vary test service data so a later scan can distinguish reports.
      adv[37] = 4;
      adv[38] = 0x16;
      adv[39] = 0xf0;
      adv[40] = 0xff;
      adv[41] = sequence++;
      adv[42] = 0xd8;
      if (!transfer(fd, adv, sizeof adv, true)) break;
      ILOG(kBluetooth, "bt-hci LE test report");
    }
    auto wake = std::min({report, deadline, next_adv, stop_le, idle_close, accept_by});
    if (live && radio < 0 && (listen || scanning || scan_enable || deadline != Clock::time_point::max()))
      wake = std::min(wake, retry);
    if (wake != Clock::time_point::max() || radio >= 0) {
      int ms =
          wake == Clock::time_point::max()
              ? -1
              : std::max<int>(0, std::chrono::ceil<std::chrono::milliseconds>(wake - Clock::now()).count());
      pollfd input[] = {{fd, POLLIN, 0}, {radio, POLLIN, 0}};
      int ready = poll(input, 2, ms);
      if (ready < 0 && errno == EINTR) continue;
      if (ready < 0) break;
      if (ready && !input[0].revents) {
        uint8_t packet[258];
        if (!transfer(radio, packet, 3, false) || (packet[0] != 4 && packet[0] != 2) ||
            (packet[0] == 2 && (!transfer(radio, packet + 3, 2, false) || packet[4] || packet[3] > 251 ||
                                !transfer(radio, packet + 5, packet[3], false))) ||
            (packet[0] == 4 && !transfer(radio, packet + 3, packet[2], false))) {
          ILOG(kBluetooth, "bt-radio disconnected");
          close(radio);
          radio = -1;
          if (connected) {
            uint8_t lost[] = {4, 5, 4, 0, 1, 0, 8};
            if (!transfer(fd, lost, sizeof lost, true)) break;
          } else if (connecting) {
            uint8_t fail[22] = {4, 62, 19, 1, 0x3e};
            if (classic_link) {
              fail[1] = 3;
              fail[2] = 11;
              fail[3] = 4;
              fail[4] = 0;
              memcpy(fail + 6, classic_peer, 6);
              fail[12] = 1;
            }
            if (!transfer(fd, fail, 3 + fail[2], true)) break;
          }
          connected = connecting = false;
          pending_request = false;
          accept_by = Clock::time_point::max();
          retry = Clock::now() + std::chrono::seconds(5);
          continue;
        }
        if (packet[0] == 2) {
          if (connected && packet[1] == 1 && packet[2] == 0x20 &&
              !send_att(
                  packet + 5, packet[3], host_acl_limit,
                  [fd](uint8_t* p, unsigned n) { return transfer(fd, p, n, true); }, classic_link))
            break;
          continue;
        }
        if (listen && packet[1] == 4 && packet[2] == 10 && packet[12] == 1) {
          if (connecting || connected) {
            if (!answer(packet + 3, false, 0x0d)) shutdown(radio, SHUT_RDWR);
            continue;
          }
          memcpy(classic_peer, packet + 3, 6);
          classic_link = connecting = pending_request = true;
          accept_by = Clock::now() + std::chrono::milliseconds(5060);
          ILOG(kBluetooth, "bt-radio BR incoming request");
          if (!transfer(fd, packet, 13, true)) break;
          continue;
        }
        if (classic_link && packet[1] == 3 && packet[2] == 11 && connecting &&
            (!pending_request || packet[3]) &&
            !memcmp(packet + 6, classic_peer, 6)) {
          pending_request = false;
          accept_by = Clock::time_point::max();
          connecting = false;
          connected = packet[3] == 0;
          encryption_size = 0;
          policy = default_policy;
          supervision = 0x7d00;
          flush_timeout = 0;
          ILOG(kBluetooth, "bt-radio BR connection status=%u", packet[3]);
          if (!transfer(fd, packet, 14, true)) break;
          continue;
        }
        if (classic_link && connected && packet[1] == 89 && packet[2] == 5 && packet[4] == 1 && !packet[5]) {
          encryption_size =
              (!packet[3] && (packet[6] == 1 || packet[6] == 2) && packet[7] <= 16) ? packet[7] : 0;
          ILOG(kBluetooth, "bt-radio BR key size=%u", encryption_size);
          packet[1] = 8;
          packet[2] = 4;
        }
        if (classic_link && connected && packet[1] == 8 && packet[2] == 4) {
          ILOG(kBluetooth, "bt-radio BR encryption status=%u enabled=%u", packet[3], packet[6]);
          if (!transfer(fd, packet, 7, true)) break;
          continue;
        }
        if (classic_link && connected && packet[1] == 24 && packet[2] == 23 &&
            !memcmp(packet + 3, classic_peer, 6)) {
          ILOG(kBluetooth, "bt-radio BR platform bond type=%u", packet[25]);
          if (!transfer(fd, packet, 26, true)) break;
          continue;
        }
        if (classic_link && connected && packet[1] == 6 && packet[2] == 3) {
          if (!transfer(fd, packet, 6, true)) break;
          continue;
        }
        if (!classic_link && packet[1] == 62 && packet[2] == 19 && packet[3] == 1 && connecting) {
          connecting = false;
          connected = !packet[4];
          ILOG(kBluetooth, "bt-radio LE connection status=%u", packet[4]);
          if (!transfer(fd, packet, 22, true)) break;
          continue;
        }
        if (packet[1] == 5 && packet[2] == 4 && connected) {
          ILOG(kBluetooth, "bt-radio disconnected reason=%u", packet[6]);
          connected = false;
          if (!transfer(fd, packet, 7, true)) break;
          continue;
        }
        const bool classic = packet[1] == 0x2f && packet[2] == 255 && packet[3] == 1;
        const bool le = packet[1] == 0x3e && packet[2] >= 12 && packet[3] == 2 && packet[4] == 1 &&
                        packet[13] <= 31 && packet[2] == 12 + packet[13];
        if ((classic && deadline != Clock::time_point::max()) || (le && scanning)) {
          if (!transfer(fd, packet, 3 + packet[2], true)) break;
          ILOG(kBluetooth, "bt-radio %s report", classic ? "classic" : "LE");
          if (classic) {
            ++classic_count;
            for (unsigned i = 18; i < sizeof packet && packet[i] && packet[i] < sizeof packet - i;
                 i += 1 + packet[i]) {
              if (packet[i + 1] != 9 || packet[i] < 2) continue;
              SeenName* slot = nullptr;
              for (auto& entry : names)
                if (!memcmp(entry.address, packet + 4, 6)) {
                  slot = &entry;
                  break;
                }
              if (!slot) slot = &names[replace_name++ % 32];
              memcpy(slot->address, packet + 4, 6);
              memset(slot->text, 0, sizeof slot->text);
              memcpy(slot->text, packet + i + 2, packet[i] - 1);
              slot->last = Clock::now();
              break;
            }
            ILOG(kBluetooth, "bt-radio class=%02x%02x%02x", packet[14], packet[13], packet[12]);
          }
        }
        continue;
      }
      if (!ready && !live && wake == report && report < deadline) {
        uint8_t result[258] = {4, 0x2f, 255, 1, 3, 2, 3, 4, 5, 2, 1, 0, 0x18, 4, 0x24, 0, 0, 0xd8, 12, 9};
        memcpy(result + 20, "iDroid Test", 11);
        result[31] = 3;
        result[32] = 3;
        result[33] = 0x0b;
        result[34] = 0x11;
        if (!transfer(fd, result, sizeof result, true)) break;
        ++classic_count;
        report = Clock::time_point::max();
        continue;
      }
      if (!ready) continue;
    }
    if (!transfer(fd, header, sizeof header, false)) break;
    if (header[0] == 2) {
      ILOG(kBluetooth, "bt-acl length=%u", header[3]);
      uint8_t high, payload[251];
      if (!transfer(fd, &high, 1, false) || high || header[3] > sizeof payload ||
          !transfer(fd, payload, header[3], false))
        break;
      const unsigned length =
          connected ? att.push(header[1] | (header[2] << 8), payload, header[3], classic_link) : 0;
      if (length && classic_link) {
        ILOG(kBluetooth, "bt-radio BR channel=%u code=%u", att.bytes[2] | (att.bytes[3] << 8), att.bytes[4]);
        uint8_t prefix[] = {12, static_cast<uint8_t>(length), static_cast<uint8_t>(length >> 8)};
        if (!transfer(radio, prefix, sizeof prefix, true) || !transfer(radio, att.bytes, length, true)) break;
      } else if (length) {
        ILOG(kBluetooth, "bt-radio ATT op=%02x", att.bytes[4]);
        att.bytes[2] = 6;
        att.bytes[3] = att.bytes[0];
        if (!transfer(radio, att.bytes + 2, length - 2, true)) break;
      }
      uint8_t ack[] = {4, 19, 5, 1, header[1], static_cast<uint8_t>(header[2] & 15), 1, 0};
      if (!transfer(fd, ack, sizeof ack, true)) break;
      continue;
    }
    if (header[0] != 1 || !transfer(fd, params, header[3], false)) break;
    const unsigned op = header[1] | (header[2] << 8);
    uint8_t event[258] = {4, 0x0e, 4, 1, header[1], header[2], 0};
    uint8_t* data = event + 7;
    switch (op) {
      case 0x1408:
        if (header[3] != 2)
          event[6] = 18;
        else {
          memcpy(data, params, 2);
          if (!connected || !classic_link || params[0] != 1 || params[1])
            event[6] = 2;
          else if (!encryption_size)
            event[6] = 12;
          else
            data[2] = encryption_size;
          event[2] += 3;
        }
        break;
      case 0x040f: {
        uint8_t status[] = {4, 15, 4, 0, 1, 15, 4};
        if (header[3] != 4)
          status[3] = 18;
        else if (!classic_link || !connected || params[0] != 1 || params[1])
          status[3] = 2;
        if (!transfer(fd, status, sizeof status, true)) goto finished;
        if (!status[3]) {
          uint8_t changed[] = {4, 29, 5, 0, 1, 0, params[2], params[3]};
          if (!transfer(fd, changed, sizeof changed, true)) goto finished;
        }
        continue;
      }
      case 0x080c:
      case 0x080d:
      case 0x080e:
      case 0x080f:
      case 0x0c27:
      case 0x0c28:
      case 0x0c36:
      case 0x0c37: {
        const bool defaults = op == 0x080e || op == 0x080f;
        const bool write = op == 0x080d || op == 0x080f || op == 0x0c28 || op == 0x0c37;
        unsigned offset = defaults ? 0 : 2;
        if (header[3] != offset + (write ? 2 : 0)) {
          event[6] = 18;
          break;
        }
        if (!defaults) {
          memcpy(data, params, 2);
          event[2] += 2;
          if (!connected || !classic_link || params[0] != 1 || params[1]) {
            event[6] = 2;
            break;
          }
        }
        unsigned& value = defaults      ? default_policy
                          : op < 0x0c00 ? policy
                          : op < 0x0c30 ? flush_timeout
                                        : supervision;
        if (write)
          value = params[offset] | (params[offset + 1] << 8);
        else {
          data[offset] = value;
          data[offset + 1] = value >> 8;
          event[2] += 2;
        }
        break;
      }
      case 0x0809:  // Role Discovery on the virtual ACL.
        if (header[3] != 2)
          event[6] = 18;
        else {
          memcpy(data, params, 2);
          if (!connected || !classic_link || params[0] != 1 || params[1]) event[6] = 2;
          data[2] = role;
          event[2] += 3;
        }
        break;
      case 0x0409:
      case 0x040a: {
        if (!listen) {
          event[6] = 1;
          break;
        }
        const bool accept = op == 0x0409;
        uint8_t status[] = {4, 15, 4, 0, 1, header[1], header[2]};
        if (header[3] != 7 || (accept ? params[6] > 1 : params[6] < 0x0d || params[6] > 0x0f))
          status[3] = 0x12;
        else if (!pending_request || memcmp(classic_peer, params, 6))
          status[3] = 2;
        else if (!answer(params, accept, params[6])) {
          status[3] = 3;
          shutdown(radio, SHUT_RDWR);
        }
        ILOG(kBluetooth, "bt-radio BR incoming op=%04x status=%u", op, status[3]);
        if (!transfer(fd, status, sizeof status, true)) goto finished;
        if (!status[3]) {
          if (accept) {
            role = params[6];
            pending_request = false;
            accept_by = Clock::time_point::max();
          } else if (!fail_incoming(params[6]))
            goto finished;
        }
        continue;
      }
      case 0x0405:
      case 0x0408:
      case 0x0413:
      case 0x0411: {
        uint8_t status[] = {4, 15, 4, 0, 1, header[1], header[2]};
        if (!live || radio < 0)
          status[3] = 12;
        else if (op == 0x0405) {
          if (header[3] != 13)
            status[3] = 18;
          else if (connecting || connected)
            status[3] = 12;
          else {
            uint8_t command[7] = {7};
            role = 0;
            memcpy(command + 1, params, 6);
            memcpy(classic_peer, params, 6);
            ILOG(kBluetooth, "bt-radio BR connect %02x:%02x:%02x:%02x:%02x:%02x", params[0], params[1],
                 params[2], params[3], params[4], params[5]);
            classic_link = connecting = transfer(radio, command, sizeof command, true);
            if (!connecting) status[3] = 3;
          }
        } else if (op == 0x0408) {
          uint8_t cancel = 9;
          if (header[3] != 6) {
            event[6] = 18;
            break;
          }
          if (!classic_link || !connecting || pending_request || memcmp(classic_peer, params, 6) ||
              !transfer(radio, &cancel, 1, true))
            event[6] = 2;
          memcpy(data, params, 6);
          event[2] += 6;
          break;
        } else {
          uint8_t auth = op == 0x0413 ? 10 : 8;
          if (op == 0x0413 && (header[3] != 3 || params[2] != 1))
            status[3] = 12;
          else if (header[3] != (op == 0x0413 ? 3 : 2) || params[0] != 1 || params[1] != 0 || !classic_link ||
                   !connected || !transfer(radio, &auth, 1, true))
            status[3] = 2;
        }
        ILOG(kBluetooth, "bt-radio BR op=%04x status=%u", op, status[3]);
        if (!transfer(fd, status, sizeof status, true)) goto finished;
        continue;
      }
      case 0x2043:
      case 0x200d: {
        const bool ext = op == 0x2043;
        const int offset = ext ? 2 : 5;
        uint8_t status[] = {4, 15, 4, 0, 1, header[1], header[2]};
        if (!live || radio < 0 || connecting || connected)
          status[3] = 12;
        else if (header[3] < (ext ? 26 : 25))
          status[3] = 18;
        else {
          bool filter = params[ext ? 0 : 4];
          uint8_t command[8] = {4};
          if (filter && !listed)
            status[3] = 12;
          else {
            memcpy(command + 1, filter ? peer : params + offset, 7);
            classic_link = false;
            connecting = transfer(radio, command, sizeof command, true);
            if (!connecting) status[3] = 3;
          }
        }
        ILOG(kBluetooth, "bt-radio connect status=%u", status[3]);
        if (!transfer(fd, status, sizeof status, true)) goto finished;
        continue;
      }
      case 0x0406:
      case 0x200e: {
        if (op == 0x0406 && header[3] == 3)
          ILOG(kBluetooth, "bt-radio BR local disconnect=%u reason=%u", classic_link, params[2]);
        uint8_t cancel = classic_link ? 9 : 5;
        if (!(op == 0x0406 ? connected : (connecting && !classic_link)) || !transfer(radio, &cancel, 1, true))
          event[6] = 2;
        if (op == 0x200e) break;
        uint8_t status[] = {4, 15, 4, event[6], 1, 6, 4};
        if (!transfer(fd, status, sizeof status, true)) goto finished;
        continue;
      }
      case 0x0419: {
        // The EIR Complete Local Name came from Android's discovery callback.
        // Do not upgrade a shortened name to a complete response.
        uint8_t status[] = {4, 15, 4, 0, 1, 25, 4};
        if (!live || header[3] != 10) status[3] = 18;
        if (!transfer(fd, status, sizeof status, true)) goto finished;
        if (status[3]) continue;
        uint8_t response[258] = {4, 7, 255, 4};
        memcpy(response + 4, params, 6);
        for (const auto& entry : names) {
          if (entry.text[0] && !memcmp(entry.address, params, 6) &&
              Clock::now() - entry.last < std::chrono::seconds(60)) {
            memcpy(response + 10, entry.text, 248);
            response[3] = 0;
            break;
          }
        }
        ILOG(kBluetooth, "bt-radio BR remote name status=%u", response[3]);
        if (!transfer(fd, response, sizeof response, true)) goto finished;
        continue;
      }
      case 0x041b:
      case 0x041c: {
        // Describe the Android endpoint. Its SSP exchange is handled by the
        // platform, and the remote device's raw LMP pages aren't available.
        const bool extended = op == 0x041c;
        uint8_t status[] = {4, 15, 4, 0, 1, header[1], header[2]};
        if (header[3] != (extended ? 3 : 2))
          status[3] = 18;
        else if (!connected || !classic_link || params[0] != 1 || params[1])
          status[3] = 2;
        else if (extended && params[2] > 1)
          status[3] = 18;
        ILOG(kBluetooth, "bt-radio BR features op=%04x status=%u", op, status[3]);
        if (!transfer(fd, status, sizeof status, true)) goto finished;
        if (status[3]) continue;
        uint8_t response[16] = {4, 11, 11, 0, 1, 0};
        auto* page = response + 6;
        if (extended) {
          response[1] = 35;
          response[2] = 13;
          response[6] = params[2];
          response[7] = 1;
          page += 2;
        }
        if (!extended || !params[2]) {
          page[0] = 4;
          page[6] = 1;
          page[7] = 0x80;
        } else
          page[0] = 1;
        if (!transfer(fd, response, 3 + response[2], true)) goto finished;
        continue;
      }
      case 0x041d: {
        ILOG(kBluetooth, "bt-radio remote version connected=%d", connected);
        // Version of the virtual GATT endpoint. Android hides the remote LMP version.
        uint8_t status[] = {4, 15, 4, static_cast<uint8_t>(connected ? 0 : 2), 1, 29, 4};
        uint8_t version[] = {4, 12, 8, 0, 1, 0, 9, 255, 255, 0, 0};
        if (!transfer(fd, status, sizeof status, true) ||
            (connected && !transfer(fd, version, sizeof version, true)))
          goto finished;
        continue;
      }
      case 0x2016: {
        uint8_t status[] = {4, 15, 4, static_cast<uint8_t>(connected ? 0 : 2), 1, 22, 32};
        uint8_t features[15] = {4, 62, 12, 4, 0, 1, 0};
        if (!transfer(fd, status, sizeof status, true) ||
            (connected && !transfer(fd, features, sizeof features, true)))
          goto finished;
        continue;
      }
      case 0x0c55:
        data[0] = pairing_mode;
        event[2]++;
        break;
      case 0x0c56:
        if (header[3] == 1 && params[0] <= 1) {
          pairing_mode = params[0];
          host = (host & ~1u) | pairing_mode;
        } else
          event[6] = 0x12;
        break;
      case 0x0c44:
        data[0] = inquiry_mode;
        event[2]++;
        break;
      case 0x0c45:
        if (header[3] == 1 && params[0] <= 2)
          inquiry_mode = params[0];
        else
          event[6] = 0x12;
        break;
      case 0x0402:
        if (deadline == Clock::time_point::max()) event[6] = 0x0c;
        deadline = report = Clock::time_point::max();
        break;
      case 0x0401: {
        if (header[3] != 5 || !params[3]) {
          event[6] = 0x12;
          break;
        }
        ILOG(kBluetooth, "bt-hci inquiry mode=%u", inquiry_mode);
        classic_count = 0;
        uint8_t status[] = {4, 15, 4, 0, 1, 1, 4};
        deadline = Clock::now() + std::chrono::milliseconds(1280 * params[3]);
        if (!live) report = Clock::now() + std::chrono::milliseconds(900);
        if (!transfer(fd, status, sizeof status, true)) goto finished;
        continue;
      }
      case 0xfe3b:
        if (header[3] != 1)
          event[6] = 0x12;
        else
          event[2] += 248;  // Empty profiling counters.
        break;
      case 0xfe29:
        if (header[3] == sizeof scan_control)
          memcpy(scan_control, params, sizeof scan_control);
        else
          event[6] = 0x12;
        if (!event[6]) scanning = scan_control[0] != 0;
        break;
      case 0xfe37:  // 24B156 leScanParamsLPCoreCb
        if (header[3] == sizeof lp_scan)
          memcpy(lp_scan, params, sizeof lp_scan);
        else
          event[6] = 0x12;
        break;
      case 0xfce2:
        if (header[3] < 4 || header[3] > 251) {
          event[6] = 0x12;
          break;
        }
        // Echo the 24B156 configuration record. No physical power state.
        memcpy(data, params, header[3]);
        event[2] += header[3];
        break;
      case 0xfc01:  // Broadcom Write BD_ADDR
        if (header[3] == 6) {
          if (!paired) memcpy(address, params, 6);
        }
        else
          event[6] = 0x12;
        break;
      case 0x0c03:
        default_policy = 0;
        host_acl_limit = 251;
        if (radio >= 0) {
          close(radio);
          radio = -1;
          previous = 0;
          retry = Clock::now();
        }
        connected = connecting = false;
        pending_request = false;
        accept_by = Clock::time_point::max();
        listed = false;
        deadline = report = Clock::time_point::max();
        scanning = false;
        memset(events, 0, sizeof events);
        memset(le_events, 0, sizeof le_events);
        break;
      case 0x0c01:
      case 0x2001:
        if (header[3] == 8)
          memcpy(op == 0x0c01 ? events : le_events, params, 8);
        else
          event[6] = 0x12;
        break;
      case 0x1001:  // Read Local Version Information
        data[0] = data[3] = 9;
        data[4] = 0x0f;
        event[2] += 8;
        break;
      case 0x1002:  // Read Local Supported Commands (Core Vol 4 E, 6.27)
        data[0] = live ? 0xb3 : 3;
        if (live) {
          data[1] = listen ? 0xc3 : 0xc0;
          data[2] = 0xe9;
        }
        if (live) data[4] = 0x80;
        data[5] = live ? 0xde : 0xc0;
        data[12] = 0xc0;
        data[7] = 0xc3;
        data[9] = live ? 0x33 : 0x03;
        if (live) data[11] = 3;
        data[10] = 0x60;
        data[14] = 0xe8;
        data[15] = 0x02;
        data[17] = 0x63;
        data[18] = 0x08;
        if (live) data[20] = 0x10;
        data[24] = 0x40;
        data[25] = 0x17;
        data[26] = live ? 0xfc : 0xcc;
        data[27] = live ? 0xa3 : 0x80;
        data[28] = 0x08;
        data[37] = live ? 0xe0 : 0x60;
        event[2] += 64;
        break;
      case 0x1003:  // Read Local Supported Features: BR/EDR and LE
        if (live) data[0] = 4;
        data[3] = 0x40;
        data[4] = 0x40;
        data[6] = 1;
        data[7] = 0x80;
        event[2] += 8;
        break;
      case 0x1004:
        if (header[3] != 1 || params[0] > 2) {
          event[6] = 0x12;
          break;
        }
        data[0] = params[0];
        data[1] = 2;
        if (!params[0]) {
          if (live) data[2] = 4;
          data[5] = 0x40;
          data[6] = 0x40;
          data[8] = 1;
          data[9] = 0x80;
        }
        event[2] += 10;
        if (params[0] == 1) data[2] = host;
        break;
      case 0x0c6d:
        if (header[3] != 2)
          event[6] = 0x12;
        else
          host = (pairing_mode & 1) | (params[0] << 1) | (params[1] << 2);
        break;
      case 0x0c33:
        if (header[3] == 7) {
          unsigned limit = params[0] | (params[1] << 8);
          host_acl_limit = limit >= 4 ? std::min(limit, 251u) : 251;
        } else
          event[6] = 0x12;
        break;
      case 0x0c31:
        // No ACL/SCO packets to flow-control in discovery mode.
        if (header[3] != 1 || params[0] > 3) event[6] = 0x12;
        break;
      case 0x0c5b:
        // No synchronous data errors in discovery mode.
        if (header[3] != 1 || params[0] > 1) event[6] = 0x12;
        break;
      case 0x0c13:
        if (header[3] == sizeof name) {
          memcpy(name, params, sizeof name);
          presence_dirty = true;
        } else
          event[6] = 0x12;
        break;
      case 0x0c14:
        memcpy(data, name, sizeof name);
        event[2] += sizeof name;
        break;
      case 0x0c23:
        memcpy(data, cod, 3);
        event[2] += 3;
        break;
      case 0x0c24:
        if (header[3] == 3)
          memcpy(cod, params, 3);
        else
          event[6] = 0x12;
        break;
      case 0x0c19:
        data[0] = scan_enable;
        event[2]++;
        break;
      case 0x0c1a:
        if (header[3] == 1 && params[0] <= 3) {
          scan_enable = params[0];
          presence_dirty = true;
        } else
          event[6] = 0x12;
        break;
      case 0x0c51:
        memcpy(data, eir, sizeof eir);
        event[2] += sizeof eir;
        break;
      case 0x0c52:
        if (header[3] == sizeof eir) {
          memcpy(eir, params, sizeof eir);
          // First byte is the FEC flag; the structures follow it.
          unsigned used = sizeof eir;
          while (used > 1 && !eir[used - 1]) --used;
          ILOG(kBluetooth, "bt-hci extended-inquiry=%s", hex(eir + 1, used - 1).c_str());
        } else
          event[6] = 0x12;
        break;
      case 0x1005:  // Read Buffer Size
        data[0] = 0xfb;
        data[3] = 4;
        event[2] += 7;
        break;
      case 0x1009:
        memcpy(data, address, 6);
        event[2] += 6;
        break;
      case 0x2002:  // LE Read Buffer Size
        data[0] = 0xfb;
        data[2] = 4;
        event[2] += 3;
        break;
      case 0x2003:
        event[2] += 8;
        break;
      case 0x2005:
        if (header[3] == 6)
          memcpy(random_address, params, 6);
        else
          event[6] = 0x12;
        break;
      case 0x2041:
        if (scanning)
          event[6] = 0x0c;
        else if (header[3] == 8 && params[2] == 1) {
          memcpy(scan, params + 3, 5);
          memcpy(scan + 5, params, 2);
        } else
          event[6] = 0x12;
        break;
      case 0x2042:
        if (header[3] != 6 || params[0] > 1)
          event[6] = 0x12;
        else
          scanning = params[0];
        break;
      case 0x200b:
        if (scanning)
          event[6] = 0x0c;
        else if (header[3] == 7)
          memcpy(scan, params, 7);
        else
          event[6] = 0x12;
        break;
      case 0x200c:
        if (header[3] != 2 || params[0] > 1 || params[1] > 1)
          event[6] = 0x12;
        else
          scanning = params[0];
        break;
      case 0x200f:
        data[0] = live ? 1 : 0;
        event[2]++;
        break;
      case 0x2010:
        listed = false;
        break;
      case 0x2011:
        if (header[3] != 7)
          event[6] = 0x12;
        else if (!live || (listed && memcmp(peer, params, 7)))
          event[6] = 7;
        else {
          memcpy(peer, params, 7);
          listed = true;
        }
        break;
      case 0x2012:
        if (header[3] != 7 || !listed || memcmp(peer, params, 7))
          event[6] = 0x12;
        else
          listed = false;
        break;
      case 0x2018:
        if (getrandom(data, 8, 0) != 8) event[6] = 3;
        event[2] += 8;
        break;
      case 0x201c:
        data[0] = live ? 0xf0 : 0x30;
        if (live) data[2] = 0xf0;
        event[2] += 8;
        break;  // Passive and active scanning
      default:
        event[6] = 1;
        break;  // Unknown HCI Command
    }
    ILOG(kBluetooth, "bt-hci op=%04x len=%u status=%u", op, header[3], event[6]);
    if (!transfer(fd, event, event[2] + 3, true)) break;
  }
finished:
  if (radio >= 0) close(radio);
  close(fd);
  return nullptr;
}
}  // namespace

// Linux close alone leaves select on another thread waiting on the socket.
// Wake the VIRT reader before bluetoothd joins it during a power cycle.
void closing(int fd) {
  if (event_fd.load(std::memory_order_relaxed) != fd) return;
  std::lock_guard<std::mutex> lock(link_lock);
  if (event_fd != fd || event_owner != getpid()) return;
  event_fd = -1;
  struct stat st {};
  if (!fstat(fd, &st) && S_ISSOCK(st.st_mode) && st.st_ino == event_inode) shutdown(fd, SHUT_RDWR);
}

// 24B156 VIRT opens -in for commands and -out for events, in that order.
int open_endpoint(const char* path, int flags) {
  std::lock_guard<std::mutex> lock(link_lock);
  ILOG(kBluetooth, "bt-hci open %s flags=%x", path, flags);
  if (!strcmp(path, "/dev/idroid-bt-out")) {
    if (pending < 0) {
      errno = ENXIO;
      return -1;
    }
    int fd = pending;
    pending = -1;
    struct stat st {};
    if (!fstat(fd, &st)) {
      event_inode = st.st_ino;
      event_owner = getpid();
      event_fd = fd;
    }
    return fd;
  }
  if (pending >= 0) {
    close(pending);
    pending = -1;
  }
  // With a dedicated HCI controller the guest owns the host stack. Keep the
  // H4 stream intact instead of interpreting ACL payloads as GATT requests.
  const char* model = getenv("IDROID_BT_CONTROLLER");
  if (model && !strcmp(model, "panel-usb")) {
    int fd = panel_radio();
    if (fd < 0) return -1;
    timeval blocking{};
    if (send(fd, "usb-hci\n", 8, MSG_NOSIGNAL) != 8 ||
        setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &blocking, sizeof blocking) ||
        (pending = fcntl(fd, F_DUPFD_CLOEXEC, 0)) < 0) {
      int error = errno;
      close(fd);
      errno = error ? error : EIO;
      return -1;
    }
    return fd;
  }
  int pair[2];
  if (socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, pair)) return -1;
  pending = fcntl(pair[0], F_DUPFD_CLOEXEC, 0);
  pthread_t thread;
  int err = pending < 0 ? errno
                        : create_host_thread(&thread, nullptr, controller,
                                             reinterpret_cast<void*>(static_cast<intptr_t>(pair[1])));
  if (err) {
    if (pending >= 0) close(pending);
    pending = -1;
    close(pair[0]);
    close(pair[1]);
    errno = err;
    return -1;
  }
  pthread_detach(thread);
  return pair[0];
}
}  // namespace idroid::bluetooth
