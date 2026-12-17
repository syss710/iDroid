// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;
import java.util.*;
public final class ClassicTest implements Avdtp.Output, Rfcomm.Port {
  int rate, packets;
  Rfcomm.Channel active;
  byte[] received;
  public void open(Rfcomm.Channel owner) {
    active = owner;
    owner.connected(true);
  }
  public void write(byte[] data) {
    received = data;
  }
  public void close() {
    active = null;
  }
  public boolean available() {
    return true;
  }
  public boolean start(int hz) {
    rate = hz;
    return true;
  }
  public void stop() {
    rate = 0;
  }
  public void packet(byte[] p) {
    packets++;
  }
  static byte[] bytes(int... values) {
    byte[] p = new byte[values.length];
    for (int i = 0; i < p.length; i++) p[i] = (byte) values[i];
    return p;
  }
  static void check(boolean ok) {
    if (!ok)
      throw new AssertionError();
  }
  static byte[] frame(int addr, int control, int... data) {
    byte[] f = new byte[data.length + 4];
    f[0] = (byte) addr;
    f[1] = (byte) control;
    f[2] = (byte) (data.length * 2 + 1);
    System.arraycopy(bytes(data), 0, f, 3, data.length);
    f[f.length - 1] = Rfcomm.fcs(f, control == 239 ? 2 : 3);
    return f;
  }
  static void serial(ClassicSdp s, int addr, int control, int... data) {
    byte[] f = frame(addr, control, data);
    byte[] p = Arrays.copyOf(bytes(f.length, 0, 67, 0), f.length + 4);
    System.arraycopy(f, 0, p, 4, f.length);
    s.receive(p);
  }
  static void accessory(ClassicSdp s, ClassicTest hf, ClassicTest iap, Queue<byte[]> q) {
    byte[] request = bytes(34, 0, 64, 0, 6, 0, 2, 0, 29, 53, 17, 28, 0, 0, 0, 0, 222, 202, 250, 222, 222, 202,
        222, 175, 222, 202, 202, 255, 0, 247, 53, 5, 10, 0, 0, 255, 255, 0);
    s.receive(request);
    check(q.remove()[15] == 2); // empty result before an accessory advertises its UUID
    s.output(null);
    s.services(new UUID[] {ClassicSdp.HF, BluetoothReports.IAP_ACCESSORY});
    request[27] = (byte) 254;
    s.receive(request);
    check(q.remove()[15] == 2); // phone-side service must not match
    request[27] = (byte) 255;
    s.receive(request);
    byte[] answer = q.remove();
    check(answer[9] == 7 && answer[answer.length - 2] == 2);
    check(Arrays.equals(Arrays.copyOfRange(answer, 34, 50), Arrays.copyOfRange(request, 12, 28)));
    // RFCOMM opens independently while the SDP connection remains active.
    s.receive(bytes(8, 0, 1, 0, 2, 5, 4, 0, 3, 0, 81, 0));
    check(q.remove()[13] == 67 && q.remove()[10] == 4);
    s.receive(bytes(8, 0, 1, 0, 4, 6, 4, 0, 67, 0, 0, 0));
    check(q.remove()[9] == 5);
    s.receive(bytes(10, 0, 1, 0, 5, 4, 6, 0, 67, 0, 0, 0, 0, 0));
    serial(s, 3, 63);
    check(q.remove()[10] == 115);
    for (int addr : new int[] {11, 19}) {
      serial(s, addr, 63);
      check(q.remove()[9] == addr && q.remove()[14] == addr);
    }
    serial(s, 19, 239, 0, 255, 1);
    check(Arrays.equals(iap.received, bytes(0, 255, 1)) && hf.received == null);
    iap.active.data(bytes(22, 33));
    byte[] reply = q.remove();
    check(reply[7] == 81 && reply[9] == 17 && reply[12] == 22 && reply[13] == 33);
    s.services(new UUID[] {ClassicSdp.HF});
    check(q.remove()[10] == 83 && iap.active == null && hf.active != null);
    serial(s, 19, 63);
    check(q.remove()[10] == 31 && iap.active == null);
    serial(s, 11, 239, 65, 84);
    check(Arrays.equals(hf.received, bytes(65, 84)));
    s.reset();
    check(hf.active == null && q.isEmpty());
  }
  public static void main(String[] args) {
    ClassicTest sink = new ClassicTest();
    Queue<byte[]> q = new ArrayDeque<>();
    ClassicTest iap = new ClassicTest();
    ClassicSdp s = new ClassicSdp(q, sink, iap);
    s.output(sink);
    s.services(new UUID[] {UUID.fromString("0000110b-0000-1000-8000-00805f9b34fb"),
        UUID.fromString("0000111e-0000-1000-8000-00805f9b34fb")});
    s.receive(bytes(8, 0, 1, 0, 2, 1, 4, 0, 1, 0, 80, 0));
    check(q.remove()[9] == 3 && q.remove()[9] == 4);
    s.receive(bytes(8, 0, 1, 0, 4, 2, 4, 0, 64, 0, 0, 0));
    check(q.remove()[9] == 5);
    s.receive(bytes(10, 0, 1, 0, 5, 1, 6, 0, 64, 0, 0, 0, 0, 0));
    s.receive(bytes(13, 0, 64, 0, 2, 0, 1, 0, 8, 53, 3, 25, 1, 0, 0, 24, 0));
    byte[] search = q.remove();
    check(search[7] == 80 && search[9] == 3 && search[15] == 2);
    accessory(s, sink, iap, q);
    Rfcomm rf = new Rfcomm(sink, iap, q::add);
    rf.services(true, false);
    rf.receive(bytes(3, 63, 1, 0));
    check(q.isEmpty());
    rf.receive(bytes(3, 63, 1, 28));
    check(q.remove()[1] == 115);
    rf.receive(bytes(3, 239, 21, 131, 17, 2, 240, 0, 0, 255, 0, 0, 3, 112));
    byte[] pn = q.remove();
    check(pn[6] == (byte) 224 && pn[9] == 127 && pn[12] == 7);
    Avdtp a = new Avdtp(sink);
    a.command(bytes(16, 1), q::add);
    check(Arrays.equals(q.remove(), bytes(18, 1, 4, 8)));
    a.command(bytes(32, 3, 4, 8, 1, 0, 7, 6, 0, 0, 17, 21, 2, 53), q::add);
    check(q.remove()[0] == 34);
    byte[] rtp = bytes(128, 96, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 1, 156);
    a.media(rtp);
    check(sink.packets == 0);
    for (int op : new int[] {6, 7, 9, 8}) {
      a.command(bytes(48, op, 4), q::add);
      check(q.remove()[0] == 50);
      if (op == 7) {
        check(sink.rate == 48000);
        a.media(rtp);
        rtp[12] = (byte) 129;
        a.media(rtp);
        check(sink.packets == 1);
      }
    }
    check(!a.opened() && sink.rate == 0);
    System.out.println("SDP 16/128, RFCOMM HFP + accessory DLC, AVDTP RTP passed");
  }
}
