// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <cstdlib>
#include <cstdint>
#include <cstring>

namespace idroid::bluetooth {
// The controller the guest presents, from --android-bluetooth (the panel's own Android radio) or
// --usb-bluetooth (a USB adapter the panel drives). Anything else: no controller at all.
inline bool enabled() {
  const char* model = getenv("IDROID_BT_CONTROLLER");
  return model && (!strcmp(model, "panel") || !strcmp(model, "panel-usb"));
}
// The host's own Bluetooth address, which the panel provisions (RadioAddress.java) and this
// publishes as the virtual controller's: the guest then sees one radio, and a device that
// paired with the host addresses the same radio inside iOS.
inline bool paired_phone(uint8_t (&bytes)[6]) {
  const char* value = getenv("IDROID_PAIRED_PHONE");
  if (!value || strlen(value) != 12) return false;
  for (int i = 0; i < 12; ++i) {
    char c = value[i];
    if (c >= 'a' && c <= 'f') c -= 'a' - 'A';
    int digit = c >= '0' && c <= '9' ? c - '0' : c >= 'A' && c <= 'F' ? c - 'A' + 10 : -1;
    if (digit < 0) return false;
    bytes[i / 2] = (i % 2) ? bytes[i / 2] | digit : digit << 4;
  }
  constexpr uint8_t zero[6]{}, invalid[] = {255, 255, 255, 255, 255, 255};
  return memcmp(bytes, zero, 6) && memcmp(bytes, invalid, 6);
}
void closing(int fd);
int open_endpoint(const char* path, int flags);
}
