// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include <stdint.h>

namespace idroid::bluetooth {
// Bluetooth Core Vol 4 E 5.4.2 and Vol 3 A 3.1. One active link (handle 1).
// LE uses ATT CID 4; BR/EDR also carries signaling and dynamic channels.
struct AttAssembler {
  uint8_t bytes[1012]{};
  unsigned used = 0;

  constexpr void reset() { used = 0; }

  // Returns the complete L2CAP length including the four-byte header, or
  // zero for incomplete or invalid data. Never mix fragments across links.
  constexpr unsigned push(unsigned handle_flags, const uint8_t* src, unsigned n, bool classic = false) {
    if ((handle_flags & 0x0fff) != 1) return 0;
    const unsigned pb = (handle_flags >> 12) & 3;
    if (pb != 1) reset();
    if ((handle_flags & 0xc000) || pb == 3 || !n || n > sizeof bytes - used || (pb == 1 && !used)) {
      reset();
      return 0;
    }
    for (unsigned i = 0; i < n; ++i) bytes[used++] = src[i];
    if (used < 4) return 0;
    const unsigned total = 4 + bytes[0] + (bytes[1] << 8);
    if (total > (classic ? sizeof bytes : 251) || total == 4 || (!classic && (bytes[2] != 4 || bytes[3])) ||
        used > total) {
      reset();
      return 0;
    }
    if (used < total) return 0;
    reset();
    return total;
  }
};

// H4 controller-to-host ACL header. Only the first fragment contains the
// L2CAP header. The host's ACL packet length excludes the H4/HCI headers.
template <typename Send>
constexpr bool send_att(const uint8_t* payload, unsigned size, unsigned limit, Send send,
                        bool classic = false) {
  if (size < 5 || size > 251 || payload[0] + 4u != size || payload[1] ||
      (!classic && (payload[2] != 4 || payload[3])) || limit < 4)
    return false;
  uint8_t frame[256] = {2, 1, 0x20, 0, 0};
  for (unsigned pos = 0; pos < size;) {
    const unsigned chunk = size - pos < limit ? size - pos : limit;
    frame[3] = static_cast<uint8_t>(chunk);
    for (unsigned i = 0; i < chunk; ++i) frame[5 + i] = payload[pos + i];
    if (!send(frame, 5 + chunk)) return false;
    frame[2] = 0x10;
    pos += chunk;
  }
  return true;
}
}  // namespace idroid::bluetooth
