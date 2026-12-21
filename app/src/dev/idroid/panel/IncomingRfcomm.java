// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Queue;
import java.util.function.Consumer;

// Bluetooth Core Vol 3 Part A (Basic Mode) and RFCOMM 1.2. The caller owns
// an authenticated physical socket. Only its byte stream crosses this DLC;
// link keys and accessory authentication stay at their respective endpoints.
// Called on the Radio handler, one object per accepted connection.
final class IncomingRfcomm {
  private static final int LOCAL = 68, CONNECT = 65, CONFIG = 66, DISCONNECT = 67;
  private enum State { IDLE, LINK, CONFIGURE, MUX, PN, DLC, OPEN, CLOSED }
  private State state = State.IDLE;
  private final Queue<byte[]> events;
  private final Consumer<byte[]> write;
  private final Consumer<byte[]> inbound;
  private final Runnable closed;
  private final int dlci, addr;
  private final ArrayDeque<byte[]> pending = new ArrayDeque<>();
  private boolean configured, acked, creditMode, paused, modemPaused;
  private int peer, mtu = 127, credits, granted, queued, offset;

  IncomingRfcomm(int channel, Queue<byte[]> events, Consumer<byte[]> write,
                 Consumer<byte[]> inbound, Runnable closed) {
    if (channel < 1 || channel > 30)
      throw new IllegalArgumentException("RFCOMM server channel");
    dlci = channel * 2;
    addr = (dlci << 2) | 3;
    this.events = events;
    this.write = write;
    this.inbound = inbound;
    this.closed = closed;
  }

  boolean ready() {
    return state == State.OPEN;
  }

  void start() {
    if (state != State.IDLE)
      return;
    state = State.LINK;
    signal(2, CONNECT, 3, LOCAL);
  }

  // The accessory conversation is opaque binary, and the interesting part is the iAP2
  // control message id, so keep the head of each payload in the log.
  private static void trace(String direction, byte[] p, int from, int size) {
    StringBuilder text = new StringBuilder();
    for (int i = from, end = Math.min(from + 64, from + size); i < end; ++i)
      text.append(String.format(java.util.Locale.ROOT, "%02x", p[i] & 255));
    RadioLog.log("iDroidBLE", "iAP2 " + direction + "=" + text + (size > 64 ? "…" : ""));
  }

  void close() {
    if (state == State.CLOSED)
      return;
    if (peer != 0)
      signal(6, DISCONNECT, peer, LOCAL);
    finish();
  }

  private void finish() {
    if (state == State.CLOSED)
      return;
    state = State.CLOSED;
    pending.clear();
    queued = offset = 0;
    closed.run();
  }

  private static int le(byte[] p, int i) {
    return (p[i] & 255) | ((p[i + 1] & 255) << 8);
  }
  private static void put(byte[] p, int i, int value) {
    p[i] = (byte) value;
    p[i + 1] = (byte) (value >> 8);
  }

  private void send(int cid, byte[] body) {
    if (state == State.CLOSED)
      return;
    byte[] acl = new byte[9 + body.length];
    acl[0] = 2;
    put(acl, 1, 0x2001);
    put(acl, 3, body.length + 4);
    put(acl, 5, body.length);
    put(acl, 7, cid);
    System.arraycopy(body, 0, acl, 9, body.length);
    if (!events.offer(acl))
      finish();
  }

  private void signal(int code, int id, int... words) {
    byte[] p = new byte[4 + words.length * 2];
    p[0] = (byte) code;
    p[1] = (byte) id;
    put(p, 2, words.length * 2);
    for (int i = 0; i < words.length; ++i) put(p, 4 + 2 * i, words[i]);
    send(1, p);
  }

  // Split compound signalling PDUs so one response cannot swallow an
  // unrelated SDP request or a configuration command for another CID.
  void receive(byte[] p, Consumer<byte[]> other) {
    if (p.length < 8 || le(p, 0) != p.length - 4 || le(p, 2) != 1 || le(p, 6) == p.length - 8) {
      if (!receive(p))
        other.accept(p);
      return;
    }
    for (int i = 4; i + 4 <= p.length;) {
      int length = 4 + le(p, i + 2);
      if (length > p.length - i)
        return;
      byte[] cmd = new byte[length + 4];
      put(cmd, 0, length);
      cmd[2] = 1;
      System.arraycopy(p, i, cmd, 4, length);
      if (!receive(cmd))
        other.accept(cmd);
      i += length;
    }
  }

  boolean receive(byte[] p) {
    if (p.length < 5 || le(p, 0) != p.length - 4)
      return false;
    int cid = le(p, 2);
    if (cid == LOCAL) {
      if (peer != 0 && configured && acked && state != State.CLOSED && p.length <= 251)
        rf(Arrays.copyOfRange(p, 4, p.length));
      return true;
    }
    if (cid != 1 || p.length < 10 || le(p, 6) != p.length - 8 || p[5] == 0)
      return false;
    int code = p[4] & 255, id = p[5] & 255, a = le(p, 8);
    int b = p.length >= 12 ? le(p, 10) : 0;
    if (code == 1
        && ((id == CONNECT && state == State.LINK) || (id == CONFIG && state == State.CONFIGURE))) {
      close();
    } else if (code == 3 && id == CONNECT && p.length == 16 && b == LOCAL) {
      if (state != State.LINK || le(p, 12) == 1)
        return true;
      if (le(p, 12) != 0 || a < 64)
        finish();
      else {
        peer = a;
        state = State.CONFIGURE;
        signal(4, CONFIG, peer, 0, 0x0201, 247);
      }
    } else if (code == 7 && id == DISCONNECT && p.length == 12 && b == LOCAL && a == peer) {
      return true;
    } else if (a != LOCAL || peer == 0 || state == State.CLOSED) {
      return false;
    } else if (code == 6 && p.length == 12 && b == peer) {
      signal(7, id, LOCAL, peer);
      finish();
    } else if (code == 4 && p.length >= 12) {
      if (b != 0 || !options(p, 12)) {
        signal(5, id, peer, 0, 2);
        close();
        return true;
      }
      configured = true;
      signal(5, id, peer, 0, 0);
    } else if (code == 5 && id == CONFIG && p.length >= 14) {
      if (le(p, 12) == 4)
        return true;
      if (b != 0 || le(p, 12) != 0)
        close();
      else
        acked = true;
    } else
      return false;
    if (state == State.CONFIGURE && configured && acked) {
      state = State.MUX;
      frame(3, 63, null);
    }
    return true;
  }

  private boolean options(byte[] p, int i) {
    while (i < p.length) {
      if (i + 2 > p.length)
        return false;
      int type = p[i++] & 255, size = p[i++] & 255;
      if (i + size > p.length)
        return false;
      if ((type & 127) == 1) {
        if (size != 2 || le(p, i) < 48)
          return false;
        mtu = Math.min(mtu, le(p, i) - 5);
      } else if (type == 4 && (size != 9 || p[i] != 0))
        return false;
      else if (type < 128 && type != 2 && type != 4 && type != 5)
        return false;
      i += size;
    }
    return true;
  }

  private void frame(int address, int control, byte[] body) {
    int n = body == null ? 0 : body.length;
    byte[] p = new byte[n + 4];
    p[0] = (byte) address;
    p[1] = (byte) control;
    p[2] = (byte) (n * 2 + 1);
    if (n != 0)
      System.arraycopy(body, 0, p, 3, n);
    p[n + 3] = Rfcomm.fcs(p, control == 239 ? 2 : 3);
    send(peer, p);
  }

  private void rf(byte[] p) {
    if (p.length < 4 || (p[0] & 1) == 0 || (p[2] & 1) == 0)
      return;
    int d = (p[0] & 255) >> 2, ctrl = p[1] & 255;
    if (d != dlci && d != 0)
      return;
    boolean grant = ctrl == 255 && d == dlci && creditMode;
    int start = grant ? 4 : 3, size = (p[2] & 255) >> 1;
    if (size + start + 1 != p.length || p[p.length - 1] != Rfcomm.fcs(p, ctrl == 239 || grant ? 2 : 3))
      return;
    if (ctrl == 115 && size == 0 && (p[0] & 2) != 0) {
      if (state == State.MUX && d == 0) {
        state = State.PN;
        frame(3, 239, new byte[] {(byte) 131, 17, (byte) dlci, (byte) 240, 7, 0, (byte) mtu, 0, 0, 7});
      } else if (state == State.DLC && d == dlci) {
        state = State.OPEN;
        frame(3, 239, new byte[] {(byte) 227, 5, (byte) addr, (byte) 141});
        flush();
      }
    } else if (ctrl == 83 && size == 0) {
      frame((d << 2) | 1, 115, null);
      close();
    } else if (ctrl == 31 || ctrl == 15) {
      close();
    } else if (ctrl == 239 && d == 0 && size >= 2 && (p[4] & 255) == 2 * (size - 2) + 1) {
      int type = p[3] & 255;
      if (type == 129 && state == State.PN && size == 10 && p[5] == dlci) {
        int offered = le(p, 9);
        if (offered == 0 || (p[6] != 0 && (p[6] & 255) != 224)) {
          close();
          return;
        }
        mtu = Math.min(mtu, offered);
        creditMode = p[6] != 0;
        credits = p[12] & 7;
        granted = creditMode ? 7 : 0;
        state = State.DLC;
        frame(addr, 63, null);
      } else if ((type & 2) != 0) {
        byte[] response = Arrays.copyOfRange(p, 3, p.length - 1);
        response[0] &= ~2;
        if (type == 227 && size >= 4 && ((p[5] & 255) >> 2) == dlci)
          modemPaused = !creditMode && (p[6] & 2) != 0;
        else if (type == 99 || type == 163)
          paused = type == 99;
        else if (type != 35)
          response = new byte[] {17, 3, (byte) type};
        frame(3, 239, response);
        flush();
      }
    } else if (d == dlci && ready() && (ctrl == 239 || grant)) {
      if (size > mtu || (creditMode && size > 0 && granted == 0)) {
        close();
        return;
      }
      if (grant)
        credits = Math.min(65535, credits + (p[3] & 255));
      if (size != 0) {
        trace("in", p, start, size);
        // Passed through unchanged. The identification this port rewrites travels the other way
        // (see data()); rewriting here as well would drain the same buffer on the wrong stream.
        write.accept(Arrays.copyOfRange(p, start, start + size));
        if (creditMode && --granted <= 2 && ready()) {
          byte[] add = {(byte) addr, (byte) 255, 1, 5, 0};
          add[4] = Rfcomm.fcs(add, 2);
          granted += 5;
          send(peer, add);
        }
      }
      flush();
    }
  }

  void data(byte[] bytes) {
    if (state == State.CLOSED || bytes.length == 0)
      return;
    // What the head unit says on this link is the only place it names its own network and the
    // AirPlay port on it, so let the panel see the same bytes the guest does.
    inbound.accept(bytes);
    trace("out", bytes, 0, bytes.length);
    // The one place a frame the car sent is changed: its identification gains the start session in
    // the list of messages it says it sends, and CarPlayAvailability in the list it says it
    // receives. This has to happen on the way to the guest - 0x1D01 travels car to guest, and the
    // rewrite that sat on the other direction never ran once.
    byte[] onward = AccessoryStartSession.declare(bytes);
    if (onward.length == 0)
      return;
    if (onward.length > 32768 - queued) {
      close();
      return;
    }
    queued += onward.length;
    pending.add(onward);
    flush();
  }

  // Bytes the panel speaks on the car's behalf: handed to the guest and to nobody else.
  //
  // Not data(): that one is also the panel's own listening post on this link, so anything put
  // through it is read back as if the car had said it. A frame built here would be parsed by
  // AccessoryStart again, logged as the car's own message, and turned into a second join - the
  // panel arguing with itself. This goes straight into the queue the guest reads.
  void inject(byte[] bytes) {
    if (state == State.CLOSED || bytes.length == 0)
      return;
    if (bytes.length > 32768 - queued) {
      close();
      return;
    }
    // trace() only writes the log; the loop back into the panel is inbound.accept, which this
    // path deliberately does not touch. So a message built here can still be accounted for.
    trace("out", bytes, 0, bytes.length);
    queued += bytes.length;
    pending.add(bytes.clone());
    flush();
    // Whether it left is not the same question as whether it was queued: the frame goes out one
    // credit at a time, and a link the car has stopped granting on keeps it here forever.
    RadioLog.log("iDroidBLE", "iAP2 inject " + bytes.length + "B ready=" + ready()
        + " credits=" + credits + " left=" + pending.size() + " queued=" + queued);
  }

  private void flush() {
    while (ready() && !paused && !modemPaused && !pending.isEmpty() && (!creditMode || credits > 0)) {
      byte[] bytes = pending.peek();
      int end = Math.min(offset + mtu, bytes.length);
      byte[] slice = Arrays.copyOfRange(bytes, offset, end);
      queued -= slice.length;
      offset = end;
      if (offset == bytes.length) {
        pending.remove();
        offset = 0;
      }
      if (creditMode)
        --credits;
      frame(addr, 239, slice);
    }
  }
}
