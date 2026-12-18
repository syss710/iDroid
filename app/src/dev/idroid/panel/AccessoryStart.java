// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

// A wireless head unit names the network it just made, the passphrase for it and the AirPlay
// port it opened on it in one message over the car link: iAP2 0x4301 CarPlayStartSession, sent
// the moment the device says CarPlay is available.
//
// iOS takes that message as far as wifid writing the network into its own preferences, and
// stops: iOS 26 asks its Wi-Fi driver to join through ioctls this port does not implement, so
// no association is ever made, and the AirPlay connection the car is waiting for is never
// dialled. The panel is the side holding the radio, so it does the join the guest would have
// asked for - on the network the car named, and no other - and then publishes the endpoint the
// car named on it, which is what the guest's own connect is routed by.
final class AccessoryStart {
    private static final String TAG = "iDroidBLE";
    private static final int START_SESSION = 0x4301;
    // A message can be longer than one RFCOMM frame, so the stream is kept until it is whole.
    // One CarPlay start session is a few hundred bytes; anything past this is not one.
    private static final int KEEP = 8192;
    private static final Handler main = new Handler(Looper.getMainLooper());
    private static byte[] pending = new byte[0];

    private AccessoryStart() {}

    // Every payload the head unit sends, in order, on the radio thread.
    static synchronized void feed(Context context, byte[] p) {
        if (context == null || p == null || p.length == 0) return;
        byte[] stream = new byte[pending.length + p.length];
        System.arraycopy(pending, 0, stream, 0, pending.length);
        System.arraycopy(p, 0, stream, pending.length, p.length);

        int keepFrom = stream.length;  // nothing unresolved
        boolean held = false;
        for (int i = 0; i + 6 <= stream.length; ++i) {
            if ((stream[i] & 255) != 0x40 || (stream[i + 1] & 255) != 0x40) continue;
            int length = be16(stream, i + 2);
            if (length < 2 || be16(stream, i + 4) != START_SESSION) continue;
            if (i + 4 + length > stream.length) {
                // The rest of this message is still on its way: hold the stream from its start.
                keepFrom = i;
                held = true;
                break;
            }
            start(context, stream, i + 6, i + 4 + length);
            keepFrom = i + 4 + length;
            i = keepFrom - 1;
        }
        if (!held && keepFrom == stream.length) {
            // Nothing was found at all. Keep only enough to see a marker split across reads.
            keepFrom = Math.max(0, stream.length - 3);
        }
        int kept = stream.length - keepFrom;
        pending = kept > KEEP ? new byte[0] : Arrays.copyOfRange(stream, keepFrom, stream.length);
    }

    // The body is a list of parameters, each a big-endian u16 length that includes its own
    // four-byte header and a u16 id, exactly as the car writes them.
    private static void start(Context context, byte[] p, int from, int to) {
        String ssid = null, passphrase = null, address = null;
        int security = 0, port = 0;
        for (int at = from; at + 4 <= to; ) {
            int length = be16(p, at), id = be16(p, at + 2);
            if (length < 4 || at + length > to) break;
            if (id == 1) {
                for (int w = at + 4; w + 4 <= at + length; ) {
                    int wl = be16(p, w), wid = be16(p, w + 2);
                    if (wl < 4 || w + wl > at + length) break;
                    if (wid == 0) ssid = text(p, w + 4, w + wl);
                    else if (wid == 1) passphrase = text(p, w + 4, w + wl);
                    else if (wid == 3) address = text(p, w + 4, w + wl);
                    else if (wid == 4 && w + 4 < w + wl) security = p[w + 4] & 255;
                    w += wl;
                }
            } else if (id == 2 && at + 8 <= to) {
                port = ((p[at + 4] & 255) << 24) | ((p[at + 5] & 255) << 16)
                        | ((p[at + 6] & 255) << 8) | (p[at + 7] & 255);
            }
            at += length;
        }
        if (ssid == null || ssid.isEmpty()) {
            // Said once, so a message this port cannot read is not silent about it.
            Log.i(TAG, "carplay start unread: head=" + head(p, from, to));
            return;
        }
        InetAddress endpoint = parse(address);
        // The passphrase never goes to the log: this one is the head unit's own network key.
        Log.i(TAG, "carplay start: ssid=" + ssid + " security=" + security + " port=" + port
                + " endpoint=" + (endpoint == null ? "-" : endpoint.getHostAddress())
                + " passphrase=" + (passphrase == null || passphrase.isEmpty() ? "none" : "given"));
        final String network = ssid;
        final String key = passphrase == null || passphrase.isEmpty() ? null : passphrase;
        final int airplay = port;
        main.post(() -> AccessoryJoin.begin(context, network, key, endpoint, airplay));
    }

    private static String head(byte[] p, int from, int to) {
        StringBuilder text = new StringBuilder();
        for (int i = from; i < to && i < from + 24; ++i)
            text.append(String.format(java.util.Locale.ROOT, "%02x", p[i] & 255));
        return text.toString();
    }

    private static InetAddress parse(String address) {
        if (address == null || address.isEmpty()) return null;
        try {
            return InetAddress.getByName(address);
        } catch (UnknownHostException | SecurityException notAnAddress) {
            return null;
        }
    }

    private static String text(byte[] p, int from, int to) {
        int end = from;
        while (end < to && p[end] != 0) ++end;
        return new String(p, from, end - from, StandardCharsets.UTF_8);
    }

    private static int be16(byte[] p, int i) {
        return ((p[i] & 255) << 8) | (p[i + 1] & 255);
    }
}
