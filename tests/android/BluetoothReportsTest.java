// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Random;
import java.util.UUID;

public final class BluetoothReportsTest {
  private static final String MAC = "02:05:04:03:02:01";
  private static final UUID AUDIO = UUID.fromString("0000110b-0000-1000-8000-00805f9b34fb");
  private static final UUID CUSTOM = UUID.fromString("55a1ba27-8d11-4049-9ec8-3c90631b563e");

  private static void check(boolean ok) {
    if (!ok)
      throw new AssertionError();
  }

  public static void main(String[] args) {
    BluetoothReports.Inquiry inquiry = new BluetoothReports.Inquiry();
    ArrayDeque<byte[]> events = new ArrayDeque<>();
    inquiry.metadata(MAC, 0x240418, "unsolicited", null, 0, events);
    check(events.isEmpty());
    inquiry.seen(MAC, -40, 100);
    inquiry.metadata(MAC, 0x1f00, null, null, 100, events);
    byte[] first = events.remove();
    check(first.length == 258 && first[1] == 47 && first[2] == -1 && first[18] == 0);
    check(Arrays.equals(Arrays.copyOfRange(first, 4, 10), new byte[] {1, 2, 3, 4, 5, 2}));
    check(first[12] == 0 && first[13] == 31 && first[14] == 0 && first[17] == -40);
    // An unclassified result can be followed by the computer's real CoD.
    byte[] pc = BluetoothReports.classic(MAC, 0x2e4104, -48, "Computer", null);
    check(pc[12] == 4 && pc[13] == 0x41 && pc[14] == 0x2e && pc[19] == 9);
    byte[] accessory = BluetoothReports.classic(
        MAC, 0x1f00, -30, null, new UUID[] {BluetoothReports.IAP_ACCESSORY, BluetoothReports.IAP_ACCESSORY});
    check(Arrays.equals(Arrays.copyOfRange(accessory, 18, 37),
        new byte[] {17, 6, -1, -54, -54, -34, -81, -34, -54, -34, -34, -6, -54, -34, 0, 0, 0, 0, 0}));
    check(BluetoothReports.classic(MAC, 0x1f00, -30, null,
              new UUID[] {UUID.fromString("00000000-deca-fade-deca-deafdecacafe")})[18]
        == 0);
    inquiry.metadata(MAC, 0x240418, "耳机", new UUID[] {AUDIO, AUDIO, CUSTOM}, 150, events);
    byte[] enriched = events.remove();
    check(enriched[12] == 24 && enriched[13] == 4 && enriched[14] == 36);
    check(Arrays.equals(Arrays.copyOfRange(enriched, 18, 24), new byte[] {3, 2, 11, 17, 7, 9}));
    check(new String(enriched, 24, 6, StandardCharsets.UTF_8).equals("耳机"));
    inquiry.metadata(MAC, 0x1f00, null, null, 160, events);
    check(events.isEmpty());
    inquiry.replay(14999, events);
    check(Arrays.equals(events.remove(), enriched));
    inquiry.replay(15100, events);
    check(events.isEmpty() && !inquiry.recent(MAC, 15100));
    inquiry.seen(MAC, -30, 16000);
    inquiry.metadata(MAC, 0x1f00, "电脑", new UUID[] {CUSTOM}, 16000, null);
    check(events.isEmpty());
    inquiry.replay(16100, events);
    check(events.remove()[19] == 9);
    inquiry.clear();
    inquiry.replay(16200, events);
    check(events.isEmpty());
    String longName = new String(new char[120]).replace("\0", "蓝");
    byte[] named = BluetoothReports.classic(MAC, 0x1f00, -40, longName, null);
    check(named[19] == 8 && (named[18] & 255) == 238);
    check(!new String(named, 20, 237, StandardCharsets.UTF_8).contains("\ufffd"));

    BluetoothReports.Advertisements duplicates = new BluetoothReports.Advertisements();
    byte[] flags = {2, 1, 6};
    check(duplicates.accept(MAC, flags, false, 0));
    check(!duplicates.accept(MAC, flags.clone(), false, 100));
    check(duplicates.accept(MAC, flags, true, 110));
    byte[] withHid = {2, 1, 6, 3, 3, 18, 24};
    check(duplicates.accept(MAC, withHid, true, 120));
    check(!duplicates.accept(MAC, withHid, true, 919));
    check(duplicates.accept(MAC, withHid, true, 920));
    duplicates.clear();
    check(duplicates.accept(MAC, withHid, true, 921));
    byte[] raw = new byte[40];
    raw[0] = 33;
    raw[1] = -1;
    raw[34] = 3;
    raw[35] = 3;
    raw[36] = 18;
    raw[37] = 24;
    byte[] hid = BluetoothReports.le(MAC, true, true, -42, raw)[0];
    check(hid[6] == 1 && hid[5] == 0 && hid[13] == 4 && hid[18] == -42);
    check(Arrays.equals(Arrays.copyOfRange(hid, 14, 18), Arrays.copyOfRange(raw, 34, 38)));
    raw[0] = 30;
    raw[31] = 6;
    raw[32] = 9;
    byte[][] parts = BluetoothReports.le(MAC, false, true, -42, raw);
    check(parts[0][13] == 31 && parts[1][5] == 4 && parts[1][13] == 7);
    Random random = new Random(42);
    for (int i = 0; i < 10000; i++) {
      byte[] input = new byte[random.nextInt(512)];
      random.nextBytes(input);
      for (byte[] p : BluetoothReports.le(MAC, false, false, -50, input)) {
        if (p == null)
          continue;
        check(p.length == p[2] + 3 && p.length == 15 + p[13] && p[13] <= 31);
        int pos = 14;
        while (pos < p.length - 1) pos += 1 + (p[pos] & 255);
        check(pos == p.length - 1);
      }
    }
    System.out.println("BluetoothReportsTest passed, including 10000 randomized advertisements");
  }
}
