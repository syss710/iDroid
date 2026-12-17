// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

// Bluetooth Core Vol 3 Part F, Read and Read Blob. Android returns the full
// attribute. Preserve a snapshot only between consecutive fragments of a read.
final class AttRead {
  private int handle, next;
  private byte[] snapshot;

  void clear() {
    snapshot = null;
    handle = next = 0;
  }

  static boolean isRead(byte[] p) {
    return p.length > 0 && (p[0] == 10 || p[0] == 12);
  }

  static boolean valid(byte[] p) {
    return isRead(p) && p.length == (p[0] == 10 ? 3 : 5);
  }

  private static int word(byte[] p, int i) {
    return (p[i] & 255) | ((p[i + 1] & 255) << 8);
  }

  // Null means a fresh Android read is necessary.
  byte[] resume(byte[] request, int mtu) {
    if (valid(request) && request[0] == 12 && snapshot != null && word(request, 1) == handle
        && word(request, 3) == next)
      return respond(request, snapshot, mtu);
    clear();
    return null;
  }

  byte[] respond(byte[] request, byte[] data, int mtu) {
    clear();
    if (!valid(request) || mtu < 23 || mtu > 247)
      throw new IllegalArgumentException();
    int offset = request[0] == 12 ? word(request, 3) : 0;
    if (offset > data.length)
      return new byte[] {1, request[0], request[1], request[2], 7};
    int n = Math.min(mtu - 1, data.length - offset);
    byte[] response = new byte[n + 1];
    response[0] = (byte) (request[0] + 1);
    System.arraycopy(data, offset, response, 1, n);
    // A full last response is followed by a zero-byte Read Blob response.
    if (n == mtu - 1) {
      handle = word(request, 1);
      next = offset + n;
      snapshot = data.clone();
    }
    return response;
  }
}
