// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.*;

// Bluetooth Core Vol 3 A and B. Single Basic Mode SDP channel. Android
// exposes service UUIDs, not the remote records or RFCOMM channel numbers.
final class ClassicSdp {
  private final Queue<byte[]> out;
  private int peer, serial;
  private final Rfcomm rf;
  private boolean handsfree, stereo, accessory, serialReady, serialAcked;
  private Avdtp av = new Avdtp(null);
  private int control, media;
  private final boolean[] ready = new boolean[2], acked = new boolean[2];
  void output(Avdtp.Output sink) {
    av.close();
    av = new Avdtp(sink);
  }
  static final UUID HF = UUID.fromString("0000111e-0000-1000-8000-00805f9b34fb");
  private static final UUID AUDIO_SINK = UUID.fromString("0000110b-0000-1000-8000-00805f9b34fb");
  private boolean configured, accepted;
  private UUID[] services;
  private byte[] pending;
  ClassicSdp(Queue<byte[]> out, Rfcomm.Port port, Rfcomm.Port iap) {
    this.out = out;
    rf = new Rfcomm(port, iap, bytes -> {
      if (serial != 0)
        send(serial, bytes);
    });
  }
  void reset() {
    av.close();
    control = media = 0;
    stereo = false;
    rf.close();
    handsfree = accessory = serialReady = serialAcked = false;
    peer = serial = 0;
    configured = accepted = false;
    services = null;
    pending = null;
  }
  void accessoryLost() {
    rf.accessoryLost();
  }
  // The guest is not offered an A2DP sink. Android already holds the accessory's A2DP
  // link, and a second logical one inside iOS competes for the same physical output: the
  // negotiation reaches Open and then no media ever flows, so the output appears in iOS
  // and plays nothing. Its own speaker output is the path that sounds — the panel carries
  // it and Android sends it on to the accessory. (A CarPlay head unit is a different
  // matter: carkitd hands audio to the accessory's own transport, not to this one.)
  private static final boolean A2DP_SINK_OFFERED = false;
  void services(UUID[] ids) {
    stereo = A2DP_SINK_OFFERED && Arrays.asList(ids).contains(AUDIO_SINK);
    services = ids.clone();
    handsfree = Arrays.asList(ids).contains(HF);
    accessory = Arrays.asList(ids).contains(BluetoothReports.IAP_ACCESSORY);
    rf.services(handsfree && !av.available(), accessory);
    if (pending != null) {
      byte[] request = pending;
      pending = null;
      request(request);
    }
  }
  private static int le(byte[] p, int i) {
    return (p[i] & 255) | ((p[i + 1] & 255) << 8);
  }
  private static int be(byte[] p, int i) {
    return (p[i + 1] & 255) | ((p[i] & 255) << 8);
  }
  private void send(int cid, byte[] data) {
    if (data.length > 247)
      throw new IllegalArgumentException();
    byte[] p = new byte[data.length + 9];
    p[0] = 2;
    p[1] = 1;
    p[2] = 32;
    p[3] = (byte) (data.length + 4);
    p[5] = (byte) data.length;
    p[7] = (byte) cid;
    p[8] = (byte) (cid >> 8);
    System.arraycopy(data, 0, p, 9, data.length);
    out.offer(p);
  }
  private void signal(int code, int id, int... body) {
    byte[] p = new byte[4 + body.length * 2];
    p[0] = (byte) code;
    p[1] = (byte) id;
    p[2] = (byte) (body.length * 2);
    for (int i = 0; i < body.length; i++) {
      p[4 + i * 2] = (byte) body[i];
      p[5 + i * 2] = (byte) (body[i] >> 8);
    }
    send(1, p);
  }
  void receive(byte[] p) {
    if (p.length < 5 || le(p, 0) != p.length - 4)
      return;
    int cid = le(p, 2);
    if (cid == 67 && serial != 0 && serialReady && serialAcked) {
      rf.receive(Arrays.copyOfRange(p, 4, p.length));
      return;
    }
    if (cid == 64 && peer != 0 && accepted && configured) {
      if (services == null)
        pending = p;
      else
        request(p);
      return;
    }
    if (cid == 65 && control != 0 && ready[0] && acked[0]) {
      av.command(Arrays.copyOfRange(p, 4, p.length), r -> send(control, r));
      return;
    }
    if (cid == 66 && media != 0 && ready[1] && acked[1]) {
      av.media(Arrays.copyOfRange(p, 4, p.length));
      return;
    }
    if (cid != 1)
      return;
    for (int pos = 4; pos + 4 <= p.length;) {
      int code = p[pos] & 255, id = p[pos + 1] & 255, len = le(p, pos + 2);
      pos += 4;
      if (id == 0 || pos + len > p.length)
        return;
      int a = len >= 2 ? le(p, pos) : 0, b = len >= 4 ? le(p, pos + 2) : 0;
      if (code == 2 && len == 4 && b >= 64 && (b == peer || b == serial || b == control || b == media)) {
        signal(3, id, 0, b, 7, 0);
      } else if (code == 2 && len == 4 && a == 3) {
        boolean hf = handsfree && !av.available();
        int result = !hf && !accessory ? 2 : b < 64 ? 6 : serial != 0 ? 4 : 0;
        signal(3, id, result == 0 ? 67 : 0, b, result, 0);
        if (result == 0) {
          serial = b;
          rf.services(hf, accessory);
          signal(4, 4, b, 0, 0x0201, 247);
        }
      } else if (a == 67 && serial != 0 && code == 4 && len >= 4) {
        serialReady = b == 0;
        signal(5, id, serial, b, 0);
      } else if (a == 67 && serial != 0 && code == 5 && id == 4 && len >= 6) {
        serialAcked = b == 0 && le(p, pos + 4) == 0;
      } else if (a == 67 && serial != 0 && code == 6 && len == 4 && b == serial) {
        signal(7, id, a, b);
        rf.close();
        serialReady = serialAcked = false;
        serial = 0;
      } else if (code == 2 && len == 4 && a == 25) {
        int slot = control == 0 ? 0 : 1;
        int result = !stereo || !av.available()         ? 2
            : b < 64                                    ? 6
            : slot == 1 && (!av.opened() || media != 0) ? 4
                                                        : 0;
        signal(3, id, result == 0 ? 65 + slot : 0, b, result, 0);
        if (result == 0) {
          if (slot == 0)
            control = b;
          else
            media = b;
          ready[slot] = acked[slot] = false;
          signal(4, 2 + slot, b, 0, 0x0201, 1008);
        }
      } else if ((a == 65 || a == 66) && (a == 65 ? control : media) != 0) {
        int ch = a == 65 ? control : media;
        if (code == 4 && len >= 4) {
          ready[a - 65] = b == 0;
          signal(5, id, ch, b, 0);
        } else if (code == 5 && len >= 6 && id == a - 63)
          acked[a - 65] = b == 0 && le(p, pos + 4) == 0;
        else if (code == 6 && len == 4 && b == ch) {
          signal(7, id, a, b);
          if (a == 65)
            control = 0;
          media = 0;
          av.close();
        } else
          signal(1, id, 0);
      } else if (code == 2 && len == 4) {
        int result = a != 1 ? 2 : b < 64 ? 6 : peer != 0 ? 4 : 0;
        signal(3, id, result == 0 ? 64 : 0, b, result, 0);
        if (result == 0) {
          peer = b;
          signal(4, 1, peer, 0, 0x0201, 247);
        }
      } else if (code == 4 && len >= 4 && a == 64 && peer != 0) {
        configured = b == 0;
        signal(5, id, peer, b, 0);
      } else if (code == 5 && id == 1 && len >= 6 && a == 64 && peer != 0) {
        accepted = b == 0 && le(p, pos + 4) == 0;
      } else if (code == 6 && len == 4 && a == 64 && b == peer) {
        signal(7, id, a, b);
        peer = 0;
        configured = accepted = false;
        pending = null;
      } else if (code == 10 && len == 2) {
        if (a == 2)
          signal(11, id, a, 0, 0, 0);
        else
          signal(11, id, a, 1);
      } else if (code == 8) {
        byte[] echo = Arrays.copyOfRange(p, pos - 4, pos + len);
        echo[0] = 9;
        send(1, echo);
      } else if (code != 1)
        signal(1, id, 0);
      pos += len;
    }
  }
  private void reply(byte[] req, int code, byte[] body) {
    byte[] p = new byte[5 + body.length];
    p[0] = (byte) code;
    p[1] = req[5];
    p[2] = req[6];
    p[4] = (byte) body.length;
    System.arraycopy(body, 0, p, 5, body.length);
    send(peer, p);
  }
  private void error(byte[] req, int reason) {
    reply(req, 1, new byte[] {0, (byte) reason});
  }
  private static void word(ByteArrayOutputStream b, int n) {
    b.write(n >> 8);
    b.write(n);
  }
  private static byte[] sequence(byte[] data) {
    byte[] r = new byte[data.length + 2];
    r[0] = 53;
    r[1] = (byte) data.length;
    System.arraycopy(data, 0, r, 2, data.length);
    return r;
  }
  private void request(byte[] r) {
    if (r.length < 9)
      return;
    if (be(r, 7) != r.length - 9) {
      error(r, 4);
      return;
    }
    int code = r[4] & 255, at = 9, handle = -1, uuid = -1;
    UUID longUuid = null;
    if (code == 4) {
      if (r.length < 16 || be(r, 9) != 1) {
        error(r, 2);
        return;
      }
      handle = be(r, 11);
      at = 13;
    } else if (code == 2 || code == 6) {
      if (r.length >= 31 && r[at] == 53 && r[at + 1] == 17 && r[at + 2] == 28) {
        ByteBuffer id = ByteBuffer.wrap(r, at + 3, 16);
        longUuid = new UUID(id.getLong(), id.getLong());
        at += 19;
      } else if (r.length >= 17 && r[at] == 53 && r[at + 1] == 3 && r[at + 2] == 25) {
        uuid = be(r, at + 3);
        at += 5;
      } else {
        error(r, 3);
        return;
      }
    } else {
      error(r, 3);
      return;
    }
    int max = be(r, at);
    at += 2;
    if (max == 0) {
      error(r, 3);
      return;
    }
    boolean record = false, classes = false, protocol = false, profile = false, features = false;
    if (code != 2) {
      if (at + 3 > r.length || r[at] != 53) {
        error(r, 3);
        return;
      }
      int end = at + 2 + (r[at + 1] & 255);
      at += 2;
      if (end >= r.length) {
        error(r, 3);
        return;
      }
      while (at < end) {
        if (at + 3 > end || (r[at] != 9 && r[at] != 10)) {
          error(r, 3);
          return;
        }
        boolean range = r[at++] == 10;
        int start = be(r, at);
        at += 2;
        if (range && at + 2 > end) {
          error(r, 3);
          return;
        }
        int last = range ? be(r, at) : start;
        if (range)
          at += 2;
        record |= start == 0;
        protocol |= start <= 4 && last >= 4;
        profile |= start <= 9 && last >= 9;
        features |= start <= 0x311 && last >= 0x311;
        classes |= start <= 1 && last >= 1;
      }
    }
    int offset = 0;
    if (at + 3 == r.length && r[at] == 2)
      offset = be(r, at + 1);
    else if (at + 1 != r.length || r[at] != 0) {
      error(r, 5);
      return;
    }
    ByteArrayOutputStream list = new ByteArrayOutputStream();
    int count = 0;
    for (int i = 0; i < services.length && i < 512; i++) {
      UUID u = services[i];
      if (u == null)
        continue;
      boolean iap = BluetoothReports.IAP_ACCESSORY.equals(u);
      int id = (int) (u.getMostSignificantBits() >>> 32);
      if (!iap
          && (u.getLeastSignificantBits() != 0x800000805f9b34fbL
              || (u.getMostSignificantBits() & 0xffff0000ffffffffL) != 0x1000L || id < 0x1100 || id > 0x13ff))
        continue;
      boolean serialService = iap || (id == 0x111e && !av.available());
      boolean match = uuid == 0x1002 || uuid == 0x0100 || (uuid == 3 && serialService) || (!iap && uuid == id)
          || u.equals(longUuid);
      if (handle >= 0 ? handle != i : !match)
        continue;
      if (code == 2) {
        if (count >= max)
          break;
        word(list, 1);
        word(list, i);
      } else {
        ByteArrayOutputStream attrs = new ByteArrayOutputStream();
        if (record) {
          attrs.write(9);
          word(attrs, 0);
          attrs.write(10);
          word(attrs, 1);
          word(attrs, i);
        }
        if (classes) {
          attrs.write(9);
          word(attrs, 1);
          attrs.write(53);
          if (iap) {
            attrs.write(17);
            attrs.write(28);
            byte[] full = ByteBuffer.allocate(16)
                              .putLong(u.getMostSignificantBits())
                              .putLong(u.getLeastSignificantBits())
                              .array();
            attrs.write(full, 0, full.length);
          } else {
            attrs.write(3);
            attrs.write(25);
            word(attrs, id);
          }
        }
        if (id == 0x110b && A2DP_SINK_OFFERED && av.available()) {
          if (protocol) {
            byte[] desc = {9, 0, 4, 53, 16, 53, 6, 25, 1, 0, 9, 0, 25, 53, 6, 25, 0, 25, 9, 1, 3};
            attrs.write(desc, 0, desc.length);
          }
          if (profile) {
            byte[] desc = {9, 0, 9, 53, 8, 53, 6, 25, 17, 13, 9, 1, 3};
            attrs.write(desc, 0, desc.length);
          }
          if (features) {
            attrs.write(9);
            word(attrs, 0x311);
            attrs.write(9);
            word(attrs, 1);
          }
        }
        // Android already holds the hands-free DLC while it routes stereo
        // audio. Do not open a competing control socket to that headset.
        if (serialService && protocol) {
          // Local RFCOMM endpoint. No physical server channel or optional
          // features are inferred from the peer's service UUID.
          byte[] descriptor = {9, 0, 4, 53, 12, 53, 3, 25, 1, 0, 53, 5, 25, 0, 3, 8, (byte) (iap ? 2 : 1)};
          attrs.write(descriptor, 0, descriptor.length);
        }
        if (id == 0x111e && serialService) {
          if (profile) {
            byte[] descriptor = {9, 0, 9, 53, 8, 53, 6, 25, 17, 30, 9, 1, 1};
            attrs.write(descriptor, 0, descriptor.length);
          }
          if (features) {
            attrs.write(9);
            word(attrs, 0x311);
            attrs.write(9);
            word(attrs, 0);
          }
        }
        byte[] attr = attrs.toByteArray();
        if (code == 4)
          list.write(attr, 0, attr.length);
        else if (attr.length != 0) {
          byte[] seq = sequence(attr);
          list.write(seq, 0, seq.length);
        }
      }
      count++;
    }
    if (code == 4 && count == 0) {
      error(r, 2);
      return;
    }
    byte[] bytes = list.toByteArray();
    if (code != 2) {
      if (bytes.length <= 255)
        bytes = sequence(bytes);
      else {
        list.reset();
        list.write(54);
        word(list, bytes.length);
        list.write(bytes, 0, bytes.length);
        bytes = list.toByteArray();
      }
    }
    if (offset > bytes.length || (code == 2 && offset % 4 != 0)) {
      error(r, 5);
      return;
    }
    int take = Math.min(bytes.length - offset, code == 2 ? 232 : Math.min(236, max));
    ByteArrayOutputStream body = new ByteArrayOutputStream();
    if (code == 2)
      word(body, count);
    word(body, code == 2 ? take / 4 : take);
    body.write(bytes, offset, take);
    if (offset + take < bytes.length) {
      body.write(2);
      word(body, offset + take);
    } else
      body.write(0);
    reply(r, code + 1, body.toByteArray());
  }
}
