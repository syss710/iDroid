// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.util.Arrays;
import java.util.function.Consumer;

// AVDTP 1.3 section 8, A2DP 1.3 SBC media payload. One sink SEP.
final class Avdtp {
  interface Output {
    boolean available();
    boolean start(int rate);
    void packet(byte[] rtp);
    void stop();
  }
  // Installed by the panel; null where the protocol runs on its own.
  static java.util.function.Consumer<String> trace;
  private final Output output;
  private byte[] config;
  private int rate;
  private boolean opened, streaming;
  Avdtp(Output output) {
    this.output = output;
  }
  boolean available() {
    return output != null && output.available();
  }
  boolean opened() {
    return opened;
  }
  void close() {
    if (output != null)
      output.stop();
    opened = streaming = false;
    config = null;
  }
  void media(byte[] p) {
    if (streaming && payload(p) >= 0)
      output.packet(p);
  }
  static int payload(byte[] p) {
    if (p.length < 14 || (p[0] & 0xe0) != 0x80)
      return -1;
    int at = 12 + (p[0] & 15) * 4;
    if ((p[0] & 16) != 0) {
      if (at + 4 > p.length)
        return -1;
      at += 4 + 4 * ((p[at + 2] & 255) * 256 + (p[at + 3] & 255));
    }
    return at + 1 < p.length && (p[at] & 0xf0) == 0 && p[at] != 0 ? at : -1;
  }
  private boolean configure(byte[] p, int at) {
    int hz = 0;
    for (; at < p.length;) {
      if (at + 2 > p.length)
        return false;
      int kind = p[at++] & 255, n = p[at++] & 255;
      if (at + n > p.length)
        return false;
      if (kind == 7) {
        if (n != 6 || p[at] != 0 || p[at + 1] != 0)
          return false;
        int fmt = p[at + 2] & 255, opts = p[at + 3] & 255;
        // A2DP 1.3 section 4.3.2: each field is a mask of the values it allows, so the
        // sampling frequency's nibble is one bit (0x20 is 44.1 kHz, 0x10 is 48 kHz) and
        // the channel mode's is one bit too — joint stereo (0x08) as ordinary as stereo.
        hz = (fmt >> 4) == 2 ? 44100 : (fmt >> 4) == 1 ? 48000 : 0;
        if (hz == 0 || Integer.bitCount(fmt & 15) != 1 || Integer.bitCount(opts & 240) != 1
            || Integer.bitCount(opts & 12) != 1 || Integer.bitCount(opts & 3) != 1 || (p[at + 4] & 255) < 2
            || (p[at + 5] & 255) > 53 || (p[at + 4] & 255) > (p[at + 5] & 255))
          return false;
      } else if (kind != 1 || n != 0)
        return false;
      at += n;
    }
    if (hz == 0)
      return false;
    rate = hz;
    return true;
  }
  void command(byte[] p, Consumer<byte[]> reply) {
    if (p.length < 2 || (p[0] & 15) != 0)
      return;
    int op = p[1] & 63, err = 0;
    byte[] body = {};
    if (op == 1)
      body = new byte[] {(byte) (config == null ? 4 : 6), 8};
    else if (p.length < 3 || (p[2] & 252) != 4)
      err = 18;
    else
      switch (op) {
        case 2:
        case 12:
          body = new byte[] {1, 0, 7, 6, 0, 0, 0x37, (byte) 255, 2, 53};
          break;
        case 3:
        case 5:
          if ((op == 3 && config != null) || (op == 5 && (!opened || streaming)))
            err = 49;
          else if (!configure(p, op == 3 ? 4 : 3))
            err = 41;
          else
            config = Arrays.copyOfRange(p, op == 3 ? 4 : 3, p.length);
          break;
        case 4:
          if (config == null)
            err = 49;
          else
            body = config;
          break;
        case 6:
          if (config == null || opened)
            err = 49;
          else
            opened = true;
          break;
        case 7:
          if (!opened || streaming || !output.start(rate))
            err = 49;
          else
            streaming = true;
          break;
        case 9:
          if (!streaming)
            err = 49;
          else {
            output.stop();
            streaming = false;
          }
          break;
        case 8:
        case 10:
          close();
          break;
        default:
          err = 25;
      }
    // Which step of the negotiation this controller answered, and whether it accepted.
    // This class stays plain Java — tests/android/ClassicTest runs it on a desktop JVM —
    // so the panel installs the logger (Radio).
    if (trace != null)
      trace.accept("avdtp op=" + op + " err=" + err + " config=" + (config == null ? 0 : config.length)
          + " opened=" + opened + " streaming=" + streaming + " rate=" + rate);
    if (err != 0) {
      if (op == 3 || op == 5)
        body = new byte[] {7, (byte) err};
      else if (op == 7 || op == 9)
        body = new byte[] {4, (byte) err};
      else
        body = new byte[] {(byte) err};
    }
    byte[] r = new byte[body.length + 2];
    r[0] = (byte) ((p[0] & 240) | (err == 0 ? 2 : 3));
    r[1] = (byte) op;
    System.arraycopy(body, 0, r, 2, body.length);
    reply.accept(r);
  }
}
