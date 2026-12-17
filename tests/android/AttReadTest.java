// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.util.Arrays;

public final class AttReadTest {
  private static void check(boolean ok) {
    if (!ok)
      throw new AssertionError();
  }
  private static byte[] blob(int offset) {
    return new byte[] {12, 5, 1, (byte) offset, (byte) (offset >> 8)};
  }
  public static void main(String[] args) {
    AttRead reader = new AttRead();
    byte[] read = {10, 5, 1};
    check(!AttRead.valid(new byte[] {12, 5, 1}));
    check(!AttRead.valid(new byte[] {10, 5, 1, 0}));
    for (int mtu : new int[] {23, 64, 185, 247}) {
      for (int length = 0; length <= 512; length++) {
        byte[] data = new byte[length];
        for (int i = 0; i < length; i++) data[i] = (byte) i;
        byte[] reply = reader.respond(read, data, mtu);
        Arrays.fill(data, (byte) 0);
        int offset = 0;
        for (;;) {
          check(reply != null && reply[0] == (offset == 0 ? 11 : 13));
          check(reply.length == 1 + Math.min(mtu - 1, length - offset));
          for (int j = 1; j < reply.length; j++) check(reply[j] == (byte) offset++);
          if (reply.length < mtu)
            break;
          reply = reader.resume(blob(offset), mtu);
        }
        check(offset == length && reader.resume(blob(offset), mtu) == null);
      }
    }
    check(Arrays.equals(reader.respond(blob(8), new byte[7], 23), new byte[] {1, 12, 5, 1, 7}));
    check(Arrays.equals(reader.respond(blob(2), new byte[] {0, 0, 1, 2}, 23), new byte[] {13, 1, 2}));
    reader.respond(read, new byte[50], 23);
    check(reader.resume(new byte[] {12, 6, 1, 22, 0}, 23) == null);
    reader.respond(read, new byte[50], 23);
    reader.clear();
    check(reader.resume(blob(22), 23) == null);
    System.out.println("AttReadTest passed: 2052 length/MTU combinations and isolation checks");
  }
}
