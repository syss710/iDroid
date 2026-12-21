// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.net.Inet6Address;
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
    // The older of the two ways a head unit names its network: iAP2 0x5703
    // AccessoryWiFiConfigurationInformation, the answer to the device's own 0x5702. It carries
    // the access point and its key but no AirPlay endpoint, so the endpoint is found on it.
    private static final int WIFI_INFO = 0x5703;
    // 0x1D01 IdentificationInformation, the accessory's answer to the device's own 0x1D00. Its
    // parameter 6 is the list of messages the accessory says it will send, and parameter 7 the
    // ones it accepts. A head unit that never lists the start session is one that never sends it,
    // which is why this port has to speak it - and why the list is worth reading out loud.
    private static final int IDENTIFICATION = 0x1D01;
    // Whether the car's own identification lists the start session. A modern head unit sends it
    // itself and this port must not speak a second one: a repeated start session is the same
    // session asked for twice. Only the older boxes, which never name one, need it spoken for them.
    // Conservative default: a car that never identified itself is assumed to need no help.
    private static volatile boolean carDeclaresStartSession = true;

    static boolean declaresStartSession() {
        return carDeclaresStartSession;
    }
    // A message can be longer than one RFCOMM frame, so the stream is kept until it is whole.
    // One CarPlay start session is a few hundred bytes; anything past this is not one.
    private static final int KEEP = 8192;
    private static final Handler main = new Handler(Looper.getMainLooper());
    private static byte[] pending = new byte[0];
    // The five bytes that stood in front of the 0x40 0x40 pair in the last frame read off the
    // car's link, in the order they arrived. A frame this port builds for the guest needs one of
    // these: the reader on that side locates the message by the same offset, so a header of the
    // wrong size shifts everything behind it and the message is not a message at all. Taken from
    // the car rather than invented, because the fields are the car's own accounting.
    private static byte[] lastHeader = {0x40, 0, 0, 0, 0};
    // The car's own 0x5703 frame, whole. A message this port builds is that frame with the
    // message id and the payload swapped, so every field whose meaning is not certain - the
    // lengths, the header, the tail - keeps whatever the car put there.
    private static byte[] lastWifi;

    static byte[] wifiTemplate() {
        return lastWifi;
    }

    static byte[] header() {
        return lastHeader;
    }

    // The security the car named for its own network, as it wrote it, or -1 before it has said.
    // The start session this port speaks on the car's behalf has to describe the same access
    // point, so this is read back rather than assumed: a value invented here names a network
    // that does not exist.
    private static volatile int lastWifiSecurity = -1;

    static int wifiSecurity() {
        return lastWifiSecurity;
    }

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
            int what = be16(stream, i + 4);
            // A pair of 0x40 bytes turns up in random payload too; anything claiming an
            // implausible length is not a frame header.
            if (length < 2 || length > 4096) continue;
            // Where the frame ends, which is not where the payload length says: that field runs
            // three bytes past the payload on every frame the car sends (see
            // AccessoryStartSession), so stepping by it lands three bytes into the next frame -
            // and every header after the first then comes out shifted, which is why the frames
            // this port built carried five zero bytes for a header. The frame's own length field
            // is the one to step by, and the sync word in front of the pair is what makes it
            // readable at all: the pair also turns up in random payload.
            int end = i + 4 + length;
            final boolean framed = i >= 9 && (stream[i - 9] & 255) == 0xff
                    && (stream[i - 8] & 255) == 0x5a;
            if (framed) {
                int declared = be16(stream, i - 7);
                if (declared >= 13 && declared <= KEEP) end = i - 9 + declared;
                if (end > stream.length) {
                    keepFrom = i - 9;
                    held = true;
                    break;
                }
                lastHeader = Arrays.copyOfRange(stream, i - 5, i);
                if (what == WIFI_INFO) lastWifi = Arrays.copyOfRange(stream, i - 9, end);
            }
            if (end > stream.length) {
                keepFrom = i;
                held = true;
                break;
            }
            if (what == START_SESSION) start(context, stream, i + 6, end);
            else if (what == WIFI_INFO) wifi(context, stream, i + 6, end);
            else if (what == IDENTIFICATION) identification(stream, i + 6, end);
            // Every other message in the iAP2 ranges, by id and length only. A car that starts a
            // session the guest ignores is either speaking a shape this port reads differently or
            // leaving out a parameter the guest needs, and both questions are answered by the
            // sequence of ids - which costs one line each and never carries a value.
            else RadioLog.log(TAG, "carplay frame id=0x" + Integer.toHexString(what) + " len=" + length);
            keepFrom = end;
            i = end - 1;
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
        StringBuilder params = new StringBuilder();
        for (int at = from; at + 4 <= to; ) {
            int length = be16(p, at), id = be16(p, at + 2);
            if (length < 4 || at + length > to) break;
            params.append(params.length() == 0 ? "" : ",").append(id);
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
            RadioLog.log(TAG, "carplay start unread: head=" + head(p, from, to));
            return;
        }
        InetAddress endpoint = parse(address);
        // A DIRECT group's own endpoint is the group owner's IPv4. The car sometimes names the
        // group's link-local IPv6 instead, which the guest's en0 answers no route for: the frame
        // is then pinned to an address nothing can reach and the session dies in its first
        // phase. Only the car's own message is read here, so a Direct link is the test.
        if (endpoint instanceof Inet6Address && ((Inet6Address) endpoint).isLinkLocalAddress()
                && ssid.startsWith("DIRECT-")) {
            RadioLog.log(TAG, "carplay start: link-local endpoint ignored "
                    + endpoint.getHostAddress());
            endpoint = null;
        }
        final InetAddress target = endpoint;
        // The passphrase never goes to the log: this one is the head unit's own network key.
        RadioLog.log(TAG, "carplay start: ssid=" + ssid + " security=" + security + " port=" + port
                + " endpoint=" + (endpoint == null ? "-" : endpoint.getHostAddress())
                + " passphrase=" + (passphrase == null || passphrase.isEmpty() ? "none" : "given")
                + " params=[" + params + "] bytes=" + (to - from));
        final String network = ssid;
        final String key = passphrase == null || passphrase.isEmpty() ? null : passphrase;
        final int airplay = port;
        main.post(() -> AccessoryJoin.begin(context, network, key, target, airplay));
    }

    // What the car says it will send, and what it accepts. One line, because the list decides
    // whether a message can arrive at all: an accessory that does not list 0x4301 is one the
    // device has no reason to be waiting for one from.
    private static void identification(byte[] p, int from, int to) {
        StringBuilder sent = new StringBuilder();
        StringBuilder recv = new StringBuilder();
        for (int at = from; at + 4 <= to; ) {
            int length = be16(p, at), id = be16(p, at + 2);
            if (length < 4 || at + length > to) break;
            if (id == 6 || id == 7) {
                StringBuilder list = id == 6 ? sent : recv;
                for (int v = at + 4; v + 2 <= at + length; v += 2) {
                    if (list.length() > 0) list.append(',');
                    list.append(String.format("%04x", be16(p, v)));
                }
            }
            at += length;
        }
        carDeclaresStartSession = ("," + sent + ",").contains(",4301,");
        RadioLog.log(TAG, "carplay identification send=[" + sent + "] recv=[" + recv
                + "] declaresStartSession=" + carDeclaresStartSession);
    }

    private static String head(byte[] p, int from, int to) {
        return head(p, from, to, 24);
    }

    // The body of 0x5703 names the network in one of three shapes: a list of parameters that
    // hold a list each (iAP2's own), that inner list alone with the length first, or the same
    // with the tag first, as the older firmware in the field writes it. Each reading is tried in
    // turn and the first that names an access point wins; the raw body is logged either way, so
    // a fourth shape would show up as one.
    private static void wifi(Context context, byte[] p, int from, int to) {
        String ssid = null, passphrase = null;
        int security = 0, channel = 0, shape = 0;
        for (int attempt = 1; attempt <= 3 && ssid == null; ++attempt) {
            ssid = field(p, from, to, 1, attempt);
            if (ssid == null) continue;
            passphrase = field(p, from, to, 2, attempt);
            security = number(p, from, to, 3, attempt);
            channel = number(p, from, to, 4, attempt);
            shape = attempt;
        }
        if (ssid == null || ssid.isEmpty()) {
            // Said once, so a message this port cannot read is not silent about it.
            RadioLog.log(TAG, "carplay wifi unread: body=" + head(p, from, to, 96));
            return;
        }
        if ((passphrase == null || passphrase.isEmpty()) && security != 0)
            passphrase = printable(p, from, to, ssid);
        // The passphrase never goes to the log: this one is the head unit's own network key.
        RadioLog.log(TAG, "carplay wifi: ssid=" + ssid + " security=" + security
                + " channel=" + channel + " shape=" + shape
                + " passphrase=" + (passphrase == null || passphrase.isEmpty() ? "none" : "given")
                + " body=" + head(p, from, to, 96));
        lastWifiSecurity = security;
        final String network = ssid;
        final String key = passphrase == null || passphrase.isEmpty() ? null : passphrase;
        final int airplayChannel = channel;
        main.post(() -> {
            // With the guest-joins switch the association is not made here: see
            // AccessoryJoin.guestJoins(). This port waits for the join the guest asks for.
            if (AccessoryJoin.guestJoins()) {
                AccessoryJoin.armOnGuestJoin();
                return;
            }
            AccessoryJoin.start(context, network, key, airplayChannel, null, 0, true);
            // The car has just named its network on this link, which is the earliest moment this
            // port may speak a start session: the guest has identified and sent 0x5702, so the
            // session it will read the frame against is whole.
            AccessoryJoin.armInject();
            // The car has just spoken: if the endpoint is already published, this is the frame
            // to hang the start session on.
            AccessoryJoin.onCarSpoke();
        });
    }

    private static String field(byte[] p, int from, int to, int want, int shape) {
        for (int at = from; at + 4 <= to; ) {
            int id, length, base, end;
            if (shape == 3) {
                // Tag, then the length of its value only.
                id = be16(p, at);
                length = be16(p, at + 2);
                base = at + 4;
                end = Math.min(to, base + length);
            } else {
                // A parameter's length includes its own four-byte header.
                length = be16(p, at);
                if (length < 4) return null;
                id = be16(p, at + 2);
                base = at + 4;
                end = Math.min(to, at + length);
                if (shape == 2) {
                    String inner = field(p, base, end, want, 1);
                    if (inner != null) return inner;
                    at += length;
                    continue;
                }
            }
            if (id == want) return text(p, base, end);
            at = end;
        }
        return null;
    }

    private static int number(byte[] p, int from, int to, int want, int shape) {
        // Not through text(): that strips bytes at or below a space, which is every value this
        // range holds. A box that declares WPA2 writes 0x02 and read back as 0 - "open" - and
        // the log said so for two rounds. The byte is taken as it lies.
        int[] range = locate(p, from, to, want, shape);
        if (range == null || range[1] <= range[0]) return 0;
        return p[range[0]] & 255;
    }

    // Where a parameter's value starts and ends, without interpreting it. Mirrors field(), which
    // reads the same parameters as text for the two that are text.
    private static int[] locate(byte[] p, int from, int to, int want, int shape) {
        for (int at = from; at + 4 <= to; ) {
            int id, length, base, end;
            if (shape == 3) {
                id = be16(p, at);
                length = be16(p, at + 2);
                base = at + 4;
                end = Math.min(to, base + length);
            } else {
                length = be16(p, at);
                if (length < 4) return null;
                id = be16(p, at + 2);
                base = at + 4;
                end = Math.min(to, at + length);
                if (shape == 2) {
                    int[] inner = locate(p, base, end, want, 1);
                    if (inner != null) return inner;
                    at += length;
                    continue;
                }
            }
            if (id == want) return new int[]{base, end};
            at = end;
        }
        return null;
    }

    // Last resort for a key nothing above could place: the other printable run in the message.
    // A passphrase is 8 to 63 printable characters, and an access point's own name is longer
    // only when it is not one.
    private static String printable(byte[] p, int from, int to, String ssid) {
        String best = null;
        int at = from;
        while (at < to) {
            int start = at;
            while (at < to && p[at] >= 0x20 && p[at] < 0x7f) ++at;
            int length = at - start;
            String run = new String(p, start, length, StandardCharsets.UTF_8);
            if (length >= 8 && length <= 63 && !run.equals(ssid)) best = run;
            ++at;
        }
        return best;
    }

    private static String head(byte[] p, int from, int to, int limit) {
        StringBuilder text = new StringBuilder();
        for (int i = from; i < to && i < from + limit; ++i)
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
        // A head unit pads some of these strings - the same-LAN message in the field carried
        // "Redmi_7CA0\n" - and a name with one stray byte in it matches no network at all.
        while (end > from && (p[end - 1] & 255) <= ' ') --end;
        return new String(p, from, end - from, StandardCharsets.UTF_8);
    }

    private static int be16(byte[] p, int i) {
        return ((p[i] & 255) << 8) | (p[i + 1] & 255);
    }
}
