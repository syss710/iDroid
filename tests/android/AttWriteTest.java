// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

public final class AttWriteTest {
  private static void check(boolean ok) {
    if (!ok)
      throw new AssertionError();
  }
  private static byte[] fragment(int offset, int n) {
    byte[] p = new byte[5 + n];
    p[0] = 22;
    p[1] = 4;
    p[2] = 1;
    p[3] = (byte) offset;
    p[4] = (byte) (offset >> 8);
    for (int i = 0; i < n; i++) p[i + 5] = (byte) (offset + i);
    return p;
  }
  public static void main(String[] args) {
    AttWrite queue = new AttWrite();
    for (int mtu : new int[] {23, 64, 185, 247}) {
      for (int size = 0; size <= 512; size++) {
        int offset = 0;
        do {
          int n = Math.min(mtu - 5, size - offset);
          check(queue.prepare(fragment(offset, n)) == 0);
          offset += n;
        } while (offset < size);
        byte[] result = queue.execute(true);
        check(result.length == size + 3 && result[0] == 24 && result[1] == 4 && result[2] == 1);
        for (int i = 0; i < size; i++) check(result[3 + i] == (byte) i);
        check(queue.execute(true).length == 0);
      }
    }
    check(queue.prepare(fragment(0, 16)) == 0);
    check(queue.prepare(fragment(17, 1)) == 7);
    check(queue.execute(true) == null);
    check(queue.prepare(fragment(0, 16)) == 0);
    byte[] other = fragment(16, 2);
    other[1]++;
    check(queue.prepare(other) == 9);
    check(queue.execute(true) == null);
    check(queue.prepare(fragment(0, 16)) == 0);
    check(queue.execute(false).length == 0 && queue.execute(true).length == 0);
    check(queue.prepare(fragment(0, 513)) == 13 && queue.execute(true) == null);
    check(queue.prepare(fragment(0, 10)) == 0);
    queue.clear();
    check(queue.execute(true).length == 0);
    System.out.println(
        "AttWriteTest passed: 2052 cases, cancellation, gaps, overflow, mixed handles and disconnect");
  }
}
