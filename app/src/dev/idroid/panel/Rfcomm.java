// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.function.Consumer;

// Bluetooth RFCOMM 1.2 responder. The virtual server channel numbers are
// local to ClassicSdp. Android resolves each physical channel by service UUID.
final class Rfcomm {
  interface Port {
    void open(Channel owner);
    void write(byte[] data);
    void close();
  }
  private final Consumer<byte[]> emit;
  private boolean mux;
  private final Channel handsfree, accessory;

  Rfcomm(Port hf, Port iap, Consumer<byte[]> emit) {
    this.emit = emit;
    handsfree = new Channel(2, hf);
    accessory = new Channel(4, iap);
  }
  void services(boolean hf, boolean iap) {
    handsfree.allow(hf);
    accessory.allow(iap);
  }
  void accessoryLost() {
    accessory.lost();
  }
  void close() {
    mux = false;
    handsfree.close();
    accessory.close();
  }
  private Channel channel(int dlci) {
    Channel c = dlci == 2 ? handsfree : dlci == 4 ? accessory : null;
    return c != null && c.allowed ? c : null;
  }
  static byte fcs(byte[] p, int n) {
    int v = 255;
    for (int i = 0; i < n; i++) {
      v ^= p[i] & 255;
      for (int j = 0; j < 8; j++) v = (v >> 1) ^ ((v & 1) == 0 ? 0 : 0xe0);
    }
    return (byte) (255 - v);
  }
  private void frame(int addr, int ctrl, byte[] bytes) {
    int n = bytes == null ? 0 : bytes.length;
    byte[] p = new byte[n + 4];
    p[0] = (byte) addr;
    p[1] = (byte) ctrl;
    p[2] = (byte) (2 * n + 1);
    if (n > 0)
      System.arraycopy(bytes, 0, p, 3, n);
    p[n + 3] = fcs(p, ctrl == 239 ? 2 : 3);
    emit.accept(p);
  }

  // Flow control and stale data must never leak between services, even
  // when the phone opens both DLCs on the same multiplexer.
  final class Channel {
    private final int addr;
    private final Port port;
    private boolean allowed, opening, ready, creditMode;
    private int mtu = 127, credits, granted;
    private final ArrayDeque<byte[]> backlog = new ArrayDeque<>();

    Channel(int dlci, Port port) {
      addr = (dlci << 2) | 1;
      this.port = port;
    }
    void allow(boolean enabled) {
      allowed = enabled;
      if (!enabled)
        lost();
    }
    void negotiate(byte[] b) {
      creditMode = (b[3] & 255) == 240;
      credits = b[9] & 7;
      granted = creditMode ? 7 : 0;
      mtu = Math.max(1, Math.min(127, (b[6] & 255) | ((b[7] & 255) << 8)));
      b[3] = (byte) (creditMode ? 224 : 0);
      b[6] = (byte) mtu;
      b[7] = 0;
      b[9] = (byte) granted;
    }
    void open() {
      if (ready)
        frame(addr | 2, 115, null);
      else if (!opening) {
        opening = true;
        port.open(this);
      }
    }
    void connected(boolean ok) {
      if (!opening)
        return;
      opening = false;
      ready = ok;
      frame(addr | 2, ok ? 115 : 31, null);
      if (ok)
        frame(1, 239, new byte[] {(byte) 227, 5, (byte) (addr | 2), (byte) 141});
      else
        close();
    }
    void close() {
      if (opening || ready)
        port.close();
      opening = ready = creditMode = false;
      credits = granted = 0;
      mtu = 127;
      backlog.clear();
    }
    void lost() {
      if (opening)
        frame(addr | 2, 31, null);
      if (ready)
        frame(addr, 83, null);
      close();
    }
    void data(byte[] p) {
      if (!ready)
        return;
      for (int i = 0; i < p.length; i += mtu) {
        if (backlog.size() >= 64) {
          lost();
          return;
        }
        backlog.add(Arrays.copyOfRange(p, i, Math.min(i + mtu, p.length)));
      }
      flush();
    }
    private void flush() {
      while (ready && !backlog.isEmpty() && (!creditMode || credits > 0)) {
        if (creditMode)
          credits--;
        frame(addr, 239, backlog.remove());
      }
    }
    void receive(byte[] b, int grant) {
      if (!ready)
        return;
      if (grant > 0) {
        credits = Math.min(65535, credits + grant);
        flush();
      }
      if (b.length == 0)
        return;
      if (b.length > mtu || (creditMode && granted == 0)) {
        lost();
        return;
      }
      port.write(b);
      if (creditMode && --granted < 3) {
        byte[] replenish = {(byte) addr, (byte) 255, 1, 5, 0};
        replenish[4] = fcs(replenish, 2);
        emit.accept(replenish);
        granted += 5;
      }
    }
  }

  void receive(byte[] p) {
    if (p.length < 4 || (p[0] & 1) == 0 || (p[2] & 1) == 0)
      return;
    int addr = p[0] & 255, dlci = addr >> 2, ctrl = p[1] & 255;
    Channel c = channel(dlci);
    boolean grant = ctrl == 255 && c != null && c.creditMode;
    if (((p[2] & 255) >> 1) != p.length - (grant ? 5 : 4))
      return;
    if (fcs(p, ctrl == 239 || grant ? 2 : 3) != p[p.length - 1])
      return;
    if (ctrl == 63) {
      if (dlci == 0) {
        mux = true;
        frame(3, 115, null);
      } else if (c == null || !mux)
        frame(addr, 31, null);
      else
        c.open();
    } else if (ctrl == 83) {
      frame(addr, 115, null);
      if (dlci == 0)
        close();
      else if (c != null)
        c.close();
    } else if ((ctrl == 239 || grant) && mux) {
      byte[] b = Arrays.copyOfRange(p, grant ? 4 : 3, p.length - 1);
      if (c != null) {
        c.receive(b, grant ? p[3] & 255 : 0);
        return;
      }
      if (dlci != 0 || b.length < 2 || (b[0] & 2) == 0 || (b[1] & 255) != 2 * (b.length - 2) + 1)
        return;
      int type = b[0] & 255;
      b[0] &= ~2;
      if (type == 131 && b.length == 10 && channel(b[2]) != null)
        channel(b[2]).negotiate(b);
      else if (type != 227 && type != 35 && type != 163 && type != 99)
        b = new byte[] {17, 3, (byte) type};
      frame(1, 239, b);
    }
  }
}
