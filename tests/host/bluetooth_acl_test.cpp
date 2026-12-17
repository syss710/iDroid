// SPDX-License-Identifier: GPL-3.0-or-later
// Compile-time protocol checks, runnable with clang++ -std=c++20 -fsyntax-only.
#include "../../kernel/bluetooth_acl.h"

using namespace idroid::bluetooth;

constexpr bool roundtrip(unsigned size, unsigned limit) {
  uint8_t p[251] = {static_cast<uint8_t>(size - 4), 0, 4, 0, 0x12};
  for (unsigned i = 5; i < size; ++i) p[i] = static_cast<uint8_t>(i);
  AttAssembler a;
  unsigned consumed = 0;
  auto accept = [&](uint8_t* f, unsigned n) {
    if (f[0] != 2 || f[1] != 1 || f[2] != (consumed ? 16 : 32) || n != 5u + f[3] || f[4] || f[3] > limit)
      return false;
    consumed += f[3];
    return a.push(f[1] | (f[2] << 8), f + 5, f[3]) == (consumed == size ? size : 0);
  };
  if (!send_att(p, size, limit, accept) || consumed != size || a.used) return false;
  for (unsigned i = 0; i < size; ++i)
    if (a.bytes[i] != p[i]) return false;
  return true;
}

constexpr bool invalid_fragments() {
  AttAssembler a;
  uint8_t p[] = {3, 0, 4, 0, 10, 1, 0};
  if (a.push(0x1001, p, 7) || a.used) return false;
  if (a.push(1, p, 2)) return false;
  if (a.push(0x1002, p + 2, 5) || a.used != 2) return false;
  if (a.push(0x1001, p + 2, 5) != 7) return false;
  if (a.push(1, p, 5)) return false;
  a.reset();
  if (a.push(0x1001, p + 5, 2) || a.used) return false;
  if (a.push(1, p, 4) || a.push(1, p, 7) != 7) return false;
  if (a.push(0x4001, p, 7) || a.push(0x3001, p, 7)) return false;
  p[2] = 6;
  if (a.push(1, p, 7) || a.used) return false;
  p[2] = 4;
  p[0] = 2;
  if (a.push(1, p, 7) || a.used) return false;
  p[0] = 248;
  return !a.push(1, p, 7) && !a.used;
}

static_assert(invalid_fragments());
static_assert(roundtrip(5, 4));
static_assert(roundtrip(27, 27));
static_assert(roundtrip(189, 27));
static_assert(roundtrip(251, 4));
static_assert(roundtrip(251, 251));

constexpr bool classic_media() {
  uint8_t p[1012] = {240, 3, 66, 0};
  AttAssembler a;
  if (a.push(1, p, 251) || a.used) return false;
  for (unsigned i = 0; i < 1004; i += 251)
    if (a.push(i ? 0x1001 : 1, p + i, 251, true)) return false;
  return a.push(0x1001, p + 1004, 8, true) == 1012 && !a.used;
}
static_assert(classic_media());
