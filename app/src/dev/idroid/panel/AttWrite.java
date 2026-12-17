// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.util.Arrays;

// Bluetooth Core Vol 3 Part F, Prepare/Execute Write. This bridge accepts
// sequential replacement of a single characteristic, never multi-handle writes.
final class AttWrite {
  private final byte[] data = new byte[512];
  private int handle, used;
  private boolean rejected;

  void clear() {
    Arrays.fill(data, 0, used, (byte) 0);
    handle = used = 0;
    rejected = false;
  }

  int reject(int error) {
    rejected = true;
    return error;
  }

  int prepare(byte[] p) {
    if (p.length < 5 || p[0] != 22)
      return reject(4);
    int h = (p[1] & 255) | ((p[2] & 255) << 8);
    int offset = (p[3] & 255) | ((p[4] & 255) << 8);
    if (h == 0)
      return reject(1);
    if (rejected || (handle != 0 && handle != h))
      return reject(9);
    if (offset != used)
      return reject(7);
    if (p.length - 5 > data.length - used)
      return reject(13);
    handle = h;
    System.arraycopy(p, 5, data, used, p.length - 5);
    used += p.length - 5;
    return 0;
  }

  // Null means a rejected transaction. Empty means cancellation or no work.
  // The first three bytes of an accepted result identify the request for
  // matching its asynchronous Android callback and any ATT error.
  byte[] execute(boolean commit) {
    try {
      if (!commit)
        return new byte[0];
      if (rejected)
        return null;
      if (handle == 0)
        return new byte[0];
      byte[] request = new byte[3 + used];
      request[0] = 24;
      request[1] = (byte) handle;
      request[2] = (byte) (handle >> 8);
      System.arraycopy(data, 0, request, 3, used);
      return request;
    } finally {
      clear();
    }
  }
}
