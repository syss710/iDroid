// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.ByteArrayOutputStream;
import java.util.*;

public final class IncomingRfcommTest implements Rfcomm.Port {
  private final Queue<byte[]> events = new ArrayDeque<>();
  private final ByteArrayOutputStream upstream = new ByteArrayOutputStream();
  private final ByteArrayOutputStream downstream = new ByteArrayOutputStream();
  private int closed;
  private final IncomingRfcomm link =
      new IncomingRfcomm(2, events, b -> upstream.write(b, 0, b.length), () -> closed++);
  private final Rfcomm ios = new Rfcomm(this, this, b -> check(link.receive(l2(68, b))));
  private Rfcomm.Channel channel;

  public void open(Rfcomm.Channel c) {
    channel = c;
    c.connected(true);
  }
  public void close() {}
  public void write(byte[] b) {
    downstream.write(b, 0, b.length);
  }
  private static void check(boolean ok) {
    if (!ok)
      throw new AssertionError();
  }
  private static byte[] l2(int cid, byte[] body) {
    byte[] p = new byte[4 + body.length];
    p[0] = (byte) body.length;
    p[2] = (byte) cid;
    System.arraycopy(body, 0, p, 4, body.length);
    return p;
  }
  private static byte[] sig(int code, int id, int... words) {
    byte[] b = new byte[4 + 2 * words.length];
    b[0] = (byte) code;
    b[1] = (byte) id;
    b[2] = (byte) (b.length - 4);
    for (int i = 0; i < words.length; ++i) {
      b[4 + 2 * i] = (byte) words[i];
      b[5 + 2 * i] = (byte) (words[i] >> 8);
    }
    return l2(1, b);
  }
  private void expect(byte[] body) {
    byte[] p = events.remove();
    check(p[0] == 2 && p[1] == 1 && p[2] == 32 && Arrays.equals(body, Arrays.copyOfRange(p, 5, p.length)));
  }
  private void pump() {
    int limit = 512;
    while (!events.isEmpty()) {
      byte[] p = events.remove();
      check(--limit > 0 && p[7] == 92 && p[8] == 0 && (p[5] & 255) <= 131);
      ios.receive(Arrays.copyOfRange(p, 9, p.length));
    }
  }
  private void test() {
    ios.services(false, true);
    link.start();
    expect(sig(2, 65, 3, 68));
    check(!link.receive(sig(3, 75, 90, 69, 0, 0)));
    check(link.receive(sig(3, 65, 0, 68, 1, 1)) && events.isEmpty());
    check(link.receive(sig(3, 65, 92, 68, 0, 0)));
    expect(sig(4, 66, 92, 0, 0x0201, 247));
    check(!link.receive(sig(4, 2, 69, 0)));
    byte[] other = sig(5, 76, 69, 0, 0), cfg = sig(4, 8, 68, 0, 0x0201, 180);
    byte[] combined = Arrays.copyOf(cfg, cfg.length + other.length - 4);
    combined[0] = (byte) (combined.length - 4);
    System.arraycopy(other, 4, combined, cfg.length, other.length - 4);
    List<byte[]> rest = new ArrayList<>();
    link.receive(combined, rest::add);
    check(rest.size() == 1 && Arrays.equals(rest.get(0), other));
    expect(sig(5, 8, 92, 0, 0));
    byte[] bytes = new byte[4096];
    new Random(5).nextBytes(bytes);
    link.data(bytes);
    check(events.isEmpty() && !link.ready());
    check(link.receive(sig(5, 66, 68, 0, 0)));
    pump();
    check(link.ready() && Arrays.equals(bytes, downstream.toByteArray()));
    check(link.receive(l2(68, new byte[] {17, (byte) 239, 3, 5, 0})));
    check(upstream.size() == 0);
    channel.data(bytes);
    pump();
    check(Arrays.equals(bytes, upstream.toByteArray()));
    check(link.receive(sig(6, 15, 68, 92)));
    expect(sig(7, 15, 68, 92));
    link.close();
    link.data(bytes);
    check(closed == 1 && events.isEmpty() && !link.ready());
  }

  public static void main(String[] args) {
    new IncomingRfcommTest().test();
    IncomingRfcommTest t = new IncomingRfcommTest();
    t.link.start();
    check(t.link.receive(sig(3, 65, 0, 68, 2, 0)) && t.closed == 1);
    t = new IncomingRfcommTest();
    t.link.start();
    t.link.data(new byte[32769]);
    check(t.closed == 1);
    System.out.println("Incoming RFCOMM tests passed");
  }
}
