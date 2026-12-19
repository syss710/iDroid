// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Queue;
import java.util.UUID;

// Bluetooth Core Vol 4 Part E, Extended Inquiry Result and LE Advertising Report.
// The 240-byte EIR field uses the AD types from the Core Specification Supplement.
final class BluetoothReports {
  // Accessory-side Wireless iAP service class, not the phone-side CAFE UUID.
  // Interface reference: https://wiomoc.de/misc/posts/mfi_iap.html
  static final UUID IAP_ACCESSORY = UUID.fromString("00000000-deca-fade-deca-deafdecacaff");
  // Vehicle side of wireless CarPlay. A car carries it in its EIR so that iOS offers it under
  // Settings > General > CarPlay; Android keeps the remote EIR to itself, so it is put back here.
  static final UUID CARPLAY_VEHICLE = UUID.fromString("EC884348-CD41-40A2-9727-575D50BF1FD3");
  private BluetoothReports() {}

  // Different payloads from the same peer (notably a name or service that
  // arrives in a scan response) must survive duplicate suppression.
  static final class Advertisements {
    private static final class Entry {
      long time;
      byte[] data;
      boolean connectable;
    }
    private final LinkedHashMap<String, Entry> last = new LinkedHashMap<>();

    boolean accept(String mac, byte[] raw, boolean connectable, long now) {
      Entry entry = last.get(mac);
      if (entry != null && now - entry.time < 800 && entry.connectable == connectable
          && Arrays.equals(entry.data, raw))
        return false;
      if (entry == null) {
        if (last.size() >= 512)
          last.remove(last.keySet().iterator().next());
        entry = new Entry();
        last.put(mac, entry);
      }
      entry.time = now;
      entry.connectable = connectable;
      entry.data = raw.clone();
      return true;
    }

    void clear() {
      last.clear();
    }
  }

  // Keep a physical inquiry across short iOS stop/start gaps. Metadata alone
  // must not revive an old observation or introduce an unrelated paired device.
  static final class Inquiry {
    private static final class Peer {
      long seen;
      int rssi, cod;
      String name;
      UUID[] services;
      byte[] packet;
    }
    private final LinkedHashMap<String, Peer> peers = new LinkedHashMap<>();

    void seen(String mac, int rssi, long now) {
      Peer peer = peers.remove(mac);
      if (peer == null || now - peer.seen >= 15000)
        peer = new Peer();
      if (peers.size() >= 128)
        peers.remove(peers.keySet().iterator().next());
      peer.seen = now;
      peer.rssi = rssi;
      peers.put(mac, peer);
    }

    boolean recent(String mac, long now) {
      Peer peer = peers.get(mac);
      return peer != null && now - peer.seen < 15000;
    }

    void metadata(String mac, int cod, String name, UUID[] ids, long now, Queue<byte[]> out) {
      if (!recent(mac, now))
        return;
      Peer peer = peers.get(mac);
      if (peer.cod == 0 || cod != 0x1f00)
        peer.cod = cod;
      if (name != null && !name.isEmpty())
        peer.name = name;
      if (ids != null && ids.length > 0)
        peer.services = ids;
      byte[] packet = classic(mac, peer.cod, peer.rssi, peer.name, peer.services);
      if (out != null && !Arrays.equals(peer.packet, packet))
        out.offer(packet);
      peer.packet = packet;
    }

    void replay(long now, Queue<byte[]> out) {
      peers.values().removeIf(peer -> now - peer.seen >= 15000);
      for (Peer peer : peers.values())
        if (peer.packet != null)
          out.offer(peer.packet);
    }

    void clear() {
      peers.clear();
    }
  }

  private static void address(byte[] packet, int offset, String mac) {
    for (int i = 0; i < 6; i++)
      packet[offset + 5 - i] = (byte) Integer.parseInt(mac.substring(i * 3, i * 3 + 2), 16);
  }

  static byte[] classic(String mac, int cod, int rssi, String name, UUID[] services) {
    byte[] p = new byte[258];
    p[0] = 4;
    p[1] = 0x2f;
    p[2] = -1;
    p[3] = 1;
    address(p, 4, mac);
    p[10] = 1;
    p[12] = (byte) cod;
    p[13] = (byte) (cod >> 8);
    p[14] = (byte) (cod >> 16);
    p[17] = (byte) rssi;
    int at = 18;
    LinkedHashSet<Integer> ids = new LinkedHashSet<>();
    if (services != null)
      for (UUID service : services) {
        if (service == null)
          continue;
        long hi = service.getMostSignificantBits();
        if ((hi & 0xffff0000ffffffffL) != 0x1000L || service.getLeastSignificantBits() != 0x800000805f9b34fbL)
          continue;
        int id = (int) (hi >>> 32);
        // Classic service classes, not the ATT primary services of a dual-mode peer.
        if (id >= 0x1100 && id <= 0x13ff)
          ids.add(id);
        if (ids.size() == 64)
          break;
      }
    if (!ids.isEmpty()) {
      p[at++] = (byte) (1 + 2 * ids.size());
      p[at++] = 2; // The Android cache may be incomplete.
      for (int id : ids) {
        p[at++] = (byte) id;
        p[at++] = (byte) (id >> 8);
      }
    }
    if (services != null && Arrays.asList(services).contains(IAP_ACCESSORY)) {
      p[at++] = 17;
      p[at++] = 6; // Incomplete list of 128-bit Service Class UUIDs; EIR is little-endian.
      for (long word :
          new long[] {IAP_ACCESSORY.getLeastSignificantBits(), IAP_ACCESSORY.getMostSignificantBits()})
        for (int i = 0; i < 8; i++) p[at++] = (byte) (word >>> (8 * i));
    }
    if (services != null && Arrays.asList(services).contains(CARPLAY_VEHICLE)) {
      p[at++] = 17;
      p[at++] = 7; // Complete list: this is what makes the peer a car in bluetoothd's eyes.
      for (long word :
          new long[] {CARPLAY_VEHICLE.getLeastSignificantBits(), CARPLAY_VEHICLE.getMostSignificantBits()})
        for (int i = 0; i < 8; i++) p[at++] = (byte) (word >>> (8 * i));
    }
    if (name == null || name.isEmpty())
      return p;
    byte[] text = name.getBytes(StandardCharsets.UTF_8);
    int len = Math.min(text.length, p.length - at - 2);
    while (len < text.length && (text[len] & 0xc0) == 0x80) --len;
    p[at++] = (byte) (len + 1);
    p[at++] = (byte) (len == text.length ? 9 : 8);
    System.arraycopy(text, 0, p, at, len);
    return p;
  }

  // Android may concatenate advertising data and the scan response. Never
  // split a field, truncate a UUID or pass malformed lengths to bluetoothd.
  static byte[][] le(String mac, boolean random, boolean connectable, int rssi, byte[] raw) {
    byte[][] result = new byte[2][];
    byte[] data = new byte[31];
    int used = 0, part = 0;
    for (int pos = 0; pos < raw.length;) {
      int size = 1 + (raw[pos] & 255);
      if (size == 1 || size > raw.length - pos)
        break;
      if (size <= 31) {
        if (used + size > 31) {
          result[part] = report(mac, random, connectable, rssi, part, data, used);
          if (++part == 2)
            return result;
          used = 0;
        }
        System.arraycopy(raw, pos, data, used, size);
        used += size;
      }
      pos += size;
    }
    if (used > 0)
      result[part] = report(mac, random, connectable, rssi, part, data, used);
    return result;
  }

  private static byte[] report(
      String mac, boolean random, boolean connectable, int rssi, int part, byte[] data, int len) {
    byte[] p = new byte[15 + len];
    p[0] = 4;
    p[1] = 0x3e;
    p[2] = (byte) (12 + len);
    p[3] = 2;
    p[4] = 1;
    p[5] = (byte) (part == 1 ? 4 : connectable ? 0 : 3);
    p[6] = (byte) (random ? 1 : 0);
    address(p, 7, mac);
    p[13] = (byte) len;
    System.arraycopy(data, 0, p, 14, len);
    p[14 + len] = (byte) rssi;
    return p;
  }
}
