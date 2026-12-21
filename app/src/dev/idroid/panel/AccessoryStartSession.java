// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

// The message a head unit sends to start a wireless CarPlay session: iAP2 0x4301
// CarPlayStartSession, carrying the network name, the AirPlay address on it and the port.
//
// A modern head unit sends it itself (DiPlay does). The older dongles in the field only send
// 0x5703, which names the access point and nothing else - no address, no port. iOS takes that
// message as far as "join this network", and then waits for a start session that never comes:
// it does not look for the receiver on the network by itself (mDNSResponder only ever asks for
// _companion-link and _rdlink), so the AirPlay dial is never made and the box times out.
//
// What the panel already has at that point is exactly what the message is missing: it joined the
// network, found the receiver's _airplay._tcp record and published its address. Speaking the
// missing message on the car's own link is what turns that into a session.
final class AccessoryStartSession {
    private AccessoryStartSession() {}

    // One iAP2 frame in the shape the head unit's own writer uses, which is the shape this port
    // already reads the car's messages out of:
    //   ff 5a <length> 40 40 <payload length> <message id> <body>
    // The length counts from the 40 40 pair to the end; the payload length counts the message
    // id and the body. An earlier version of this wrote a second header (40 6e and four zero
    // bytes) before the pair, which shifted the payload length four bytes late: the guest read
    // 0x4040 as the payload length and waited for a message that never came.
    static byte[] build(byte[] header, String ssid, String passphrase, int channel, String address,
                        int port, String carMac, String publicKey, int security, String version) {
        byte[] body = body(ssid, passphrase, channel, address, port, carMac, publicKey, security,
                version);
        if (body == null) return null;
        byte[] head = header != null && header.length == 5 ? next(header) : new byte[]{0x40, 0, 0, 0, 0};
        return frame(head, body);
    }

    // The five parameters a start session carries, read off two frames a real head unit sent
    // (DiPlay, Wi-Fi Direct and its own hotspot, 210 and 198 bytes):
    //   1 wireless: 0 SSID+NUL, 1 passphrase+NUL, 2 channel, 3 the car's address+NUL, 4 security
    //   2 AirPlay port, four bytes
    //   3 the car's own Bluetooth address, as text
    //   4 the receiver's own public key, 32 bytes in hex (AirPlay "pk", 64 characters)
    //   5 the car's version string, "950.7.1" on both
    // An earlier version sent only the first two, which is why the guest read the session and
    // never acted on it.
    private static byte[] body(String ssid, String passphrase, int channel, String address, int port,
                               String carMac, String publicKey, int security, String version) {
        if (ssid == null || address == null || port <= 0) return null;
        ByteArrayOutputStream wireless = new ByteArrayOutputStream();
        put(wireless, 0, nul(ssid));
        put(wireless, 1, nul(passphrase == null ? "" : passphrase));
        // The channel the car named, not a zero: a start session that restates the network with
        // an empty key and channel 0 is a message that contradicts the access point it describes.
        put(wireless, 2, new byte[]{(byte) channel});
        put(wireless, 3, nul(address));
        // The security the car declared for this network, for the same reason as the channel: it
        // says 0x02 (WPA2) for the box that started this, and a second opinion from here would
        // describe an access point that is not the one the guest was just told to use.
        put(wireless, 4, new byte[]{(byte) (security >= 0 ? security : 2)});
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        put(body, 1, wireless.toByteArray());
        put(body, 2, new byte[]{(byte) (port >>> 24), (byte) (port >>> 16), (byte) (port >>> 8),
                (byte) port});
        if (carMac != null && !carMac.isEmpty()) put(body, 3, nul(carMac));
        put(body, 4, nul(publicKey == null || publicKey.isEmpty() ? identity() : publicKey));
        // The receiver's own AirPlay version, read off its record ("475.8" on the boxes). The
        // value used to be the one DiPlay reports, which describes a receiver that is not this
        // one: a start session naming another device's version is a message about a stranger.
        put(body, 5, nul(version == null || version.isEmpty() ? "950.7.1" : version));
        return body.toByteArray();
    }

    // Text parameters end with a NUL, as the car writes them; the two length fields count it.
    private static byte[] nul(String text) {
        byte[] value = text.getBytes(StandardCharsets.UTF_8);
        byte[] out = new byte[value.length + 1];
        System.arraycopy(value, 0, out, 0, value.length);
        return out;
    }

    // The fourth parameter is the receiver's public key: the same 32 bytes an AirPlay receiver
    // publishes as "pk" in its _airplay._tcp record, here as 64 hex characters.
    //
    // The key the receiver advertises is the right one and is used whenever discovery finds it.
    // This is the fallback for a box that advertises none - the older dongles, which are legacy
    // AirPlay and never carry a pk. It has to be a real Ed25519 public key rather than simply
    // thirty-two random bytes: a random value is not a point on the curve about half the time, and
    // a message whose key does not decode is one the guest drops before it ever tries to dial.
    static String identity() {
        byte[] point = ed25519Point();
        if (point != null) {
            StringBuilder key = new StringBuilder(64);
            for (byte b : point) {
                key.append(Character.forDigit((b >> 4) & 15, 16));
                key.append(Character.forDigit(b & 15, 16));
            }
            return key.toString();
        }
        return random();
    }

    // A freshly generated Ed25519 public key, as its 32 raw bytes; null when the platform cannot
    // make one.
    private static byte[] ed25519Point() {
        try {
            java.security.KeyPairGenerator generator = java.security.KeyPairGenerator.getInstance("Ed25519");
            byte[] encoded = generator.generateKeyPair().getPublic().getEncoded();
            // X.509 SubjectPublicKeyInfo: a 12-byte header and then the 32-byte key.
            if (encoded != null && encoded.length >= 32) {
                byte[] raw = new byte[32];
                System.arraycopy(encoded, encoded.length - 32, raw, 0, 32);
                return raw;
            }
        } catch (java.security.NoSuchAlgorithmException | RuntimeException ignored) {
            // Older platforms: fall through to the random bytes, which at least keep the length.
        }
        return null;
    }

    private static String random() {
        StringBuilder sb = new StringBuilder(64);
        java.util.Random random = new java.util.Random();
        for (int i = 0; i < 32; ++i) {
            int b = random.nextInt(256);
            sb.append(Character.forDigit(b >> 4, 16));
            sb.append(Character.forDigit(b & 15, 16));
        }
        return sb.toString();
    }

    // The car numbers its own frames: the second header byte goes up by one each time, and the
    // last goes down by one, so the two always add to the same sum within a run. Only the number
    // is taken here - the last byte is a checksum over the header, and it is recomputed when the
    // frame is written (see frame()), because the lengths in front of it are this port's now.
    // Measured on the link: 40 59 ec 01 e8 followed by 40 5a ec 01 e7, and the pair after the
    // join repeated the same step.
    private static byte[] next(byte[] header) {
        byte[] out = header.clone();
        out[1] += 1;
        return out;
    }

    // Two checksums, and neither can be the car's: every frame on this link ends its header and
    // its payload with a byte that brings the running eight-bit sum of what it covers to zero -
    // both of the head unit's start sessions (210 and 198 bytes) hold to it, and so does every
    // other frame on the link. This frame replaces the lengths and the whole payload, so both
    // bytes are computed:
    //   header   ff 5a, the frame length, 40 and the car's three remaining header bytes
    //   payload  the 4040 pair, the payload length, the message id and the body
    // The payload length counts the pair, itself and the message id - not the checksum that
    // follows; the frame length counts everything, that checksum included. Writing the payload
    // length three past the payload and the frame length three short, which is what this did
    // while the tail was thought to be unexplained bytes, leaves the guest reading a frame that
    // never ends: it drops it at the link layer and answers nothing at all, which is exactly
    // what the link showed for two rounds of this message.
    private static byte[] frame(byte[] head, byte[] body) {
        final int payloadLength = 6 + body.length;             // pair, length, id, body
        final int frameLength = 9 + payloadLength + 1;         // header, payload, its checksum
        byte[] frame = new byte[frameLength];
        frame[0] = (byte) 0xff;
        frame[1] = 0x5a;
        frame[2] = (byte) (frameLength >>> 8);
        frame[3] = (byte) frameLength;
        System.arraycopy(head, 0, frame, 4, 5);
        frame[9] = 0x40;
        frame[10] = 0x40;
        frame[11] = (byte) (payloadLength >>> 8);
        frame[12] = (byte) payloadLength;
        frame[13] = 0x43;                                      // 0x4301: CarPlay start session
        frame[14] = 0x01;
        System.arraycopy(body, 0, frame, 15, body.length);
        frame[8] = checksum(frame, 0, 8);                      // the header's own last byte
        frame[frameLength - 1] = checksum(frame, 9, frameLength - 1);
        return frame;
    }

    // The byte that brings the eight-bit sum of [from, to) to zero.
    private static byte checksum(byte[] bytes, int from, int to) {
        int sum = 0;
        for (int i = from; i < to; ++i) sum += bytes[i] & 0xff;
        return (byte) ((256 - (sum & 0xff)) & 0xff);
    }

    private static final int IDENTIFICATION = 0x1D01;
    private static final int MESSAGES_SENT = 6;
    private static final int MESSAGES_RECEIVED = 7;
    private static final int START_SESSION_ID = 0x4301;
    private static final int AVAILABILITY_ID = 0x4300;

    // The car's identification carries two lists: what it says it will send (parameter 6), and what
    // it accepts (7). Both matter to a device here, and for different reasons:
    //
    //   - 0x4301 in the send list is what makes a wireless session worth waiting for at all. An
    //     accessory that never lists it is one the device has no expectation of a start session
    //     from, so one spoken on the car's behalf is acknowledged at the link and dropped above it.
    //     That ACK-then-silence is exactly what the link showed.
    //   - 0x4300 in the receive list is the other half, and the one a device reads before it
    //     offers itself: CarPlayAvailability is the device announcing it is ready, and it is sent
    //     first - the receiver answers it with the start session. The head unit the deck works with
    //     carries both entries; the older boxes carry neither.
    //
    // So the missing entries are put in on the way through, and only those the car's own frame has
    // a list for. Three lengths move per entry (the frame's, the payload's, the parameter's) and
    // both checksums are recomputed. Anything that is not a whole 0x1D01 is returned untouched.
    // The car's identification is 371 bytes and the link's mtu is 127, so it arrives in three
    // pieces. Rewriting needs the whole frame, and a piece on its own is just "not 0x1D01" - which
    // is why the first version of this changed nothing at all. The pieces are collected here and
    // only complete frames are handed on.
    private static byte[] carried = new byte[0];

    static synchronized byte[] declare(byte[] chunk) {
        if (chunk == null || chunk.length == 0) return new byte[0];
        byte[] joined = new byte[carried.length + chunk.length];
        System.arraycopy(carried, 0, joined, 0, carried.length);
        System.arraycopy(chunk, 0, joined, carried.length, chunk.length);
        int at = 0;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        while (at < joined.length) {
            final int here = joined[at] & 0xff;
            if (at + 1 >= joined.length) {
                // A lone 0xff may be the first half of the sync word of the next chunk.
                if (here == 0xff) break;
                out.write(here);
                at += 1;
                continue;
            }
            if (here != 0xff || (joined[at + 1] & 0xff) != 0x5a) {
                // Link-level traffic, not a frame: the iAP2 marker pair that opens the link is
                // exactly this. Holding it back would stall the link before any frame exists.
                out.write(here);
                at += 1;
                continue;
            }
            if (joined.length - at < 4) break;
            final int length = ((joined[at + 2] & 0xff) << 8) | (joined[at + 3] & 0xff);
            if (length < 9) {
                out.write(here);
                at += 1;
                continue;
            }
            if (joined.length - at < length) break;
            byte[] frame = Arrays.copyOfRange(joined, at, at + length);
            // 0xff 0x5a turns up inside payloads too; a frame whose header does not add up to zero
            // is not a frame, and stepping over it is cheaper than passing a wrong one on.
            if (!headerChecksOut(frame)) {
                out.write(here);
                at += 1;
                continue;
            }
            byte[] rewritten = rewrite(frame);
            out.write(rewritten, 0, rewritten.length);
            at += length;
        }
        carried = Arrays.copyOfRange(joined, at, joined.length);
        return out.toByteArray();
    }

    private static boolean headerChecksOut(byte[] frame) {
        int sum = 0;
        for (int i = 0; i < 9 && i < frame.length; ++i) sum += frame[i] & 0xff;
        return (sum & 0xff) == 0;
    }

    // One whole frame in, one whole frame out: unchanged unless it is the car's identification.
    private static byte[] rewrite(byte[] frame) {
        if (frame == null || frame.length < 17) return frame;
        if ((frame[0] & 0xff) != 0xff || (frame[1] & 0xff) != 0x5a) return frame;
        if ((((frame[2] & 0xff) << 8) | (frame[3] & 0xff)) != frame.length) return frame;
        if ((frame[9] & 0xff) != 0x40 || (frame[10] & 0xff) != 0x40) return frame;
        if ((((frame[13] & 0xff) << 8) | (frame[14] & 0xff)) != IDENTIFICATION) return frame;
        final int end = frame.length - 1;                  // the payload checksum is not body
        int sendAt = -1, sendLen = 0, recvAt = -1, recvLen = 0;
        boolean sendHolds = true, recvHolds = true;
        for (int at = 15; at + 4 <= end; ) {
            final int length = ((frame[at] & 0xff) << 8) | (frame[at + 1] & 0xff);
            final int id = ((frame[at + 2] & 0xff) << 8) | (frame[at + 3] & 0xff);
            if (length < 4 || at + length > end) return frame;
            if (id == MESSAGES_SENT) {
                sendAt = at;
                sendLen = length;
                sendHolds = holds(frame, at + 4, at + length, START_SESSION_ID);
            } else if (id == MESSAGES_RECEIVED) {
                recvAt = at;
                recvLen = length;
                recvHolds = holds(frame, at + 4, at + length, AVAILABILITY_ID);
            }
            at += length;
        }
        final boolean addSend = sendAt >= 0 && !sendHolds;
        final boolean addRecv = recvAt >= 0 && !recvHolds;
        if (!addSend && !addRecv) return frame;
        byte[] out = frame;
        if (addSend && addRecv) {
            // Two insertions, later one first so the earlier position keeps its offset.
            if (sendAt < recvAt) {
                out = insert(out, sendAt, sendLen, START_SESSION_ID);
                out = insert(out, recvAt + 2, recvLen, AVAILABILITY_ID);
            } else {
                out = insert(out, recvAt, recvLen, AVAILABILITY_ID);
                out = insert(out, sendAt + 2, sendLen, START_SESSION_ID);
            }
        } else if (addSend) {
            out = insert(out, sendAt, sendLen, START_SESSION_ID);
        } else {
            out = insert(out, recvAt, recvLen, AVAILABILITY_ID);
        }
        RadioLog.log("iDroidBLE", "carplay declare: addStartSession=" + addSend
                + " addAvailability=" + addRecv + " " + frame.length + "->" + out.length);
        return out;
    }

    private static boolean holds(byte[] frame, int from, int to, int id) {
        for (int v = from; v + 2 <= to; v += 2) {
            if ((((frame[v] & 0xff) << 8) | (frame[v + 1] & 0xff)) == id) return true;
        }
        return false;
    }

    private static byte[] insert(byte[] frame, int paramAt, int paramLength, int id) {
        final int insertAt = paramAt + paramLength;
        byte[] out = new byte[frame.length + 2];
        System.arraycopy(frame, 0, out, 0, insertAt);
        out[insertAt] = (byte) (id >>> 8);
        out[insertAt + 1] = (byte) id;
        System.arraycopy(frame, insertAt, out, insertAt + 2, frame.length - insertAt);
        write16(out, 2, frame.length + 2);
        write16(out, 11, (((frame[11] & 0xff) << 8) | (frame[12] & 0xff)) + 2);
        write16(out, paramAt, paramLength + 2);
        out[8] = checksum(out, 0, 8);
        out[out.length - 1] = checksum(out, 9, out.length - 1);
        return out;
    }

    private static void write16(byte[] out, int at, int value) {
        out[at] = (byte) (value >>> 8);
        out[at + 1] = (byte) value;
    }

    // The same message built on one of the car's own frames, so every byte whose meaning is not
    // certain is the car's: its header, its session id, its acknowledgement. Only the sequence
    // number, the lengths, the message id, the payload and the two checksums are this port's.
    static byte[] rebuild(byte[] template, String ssid, String passphrase, int channel,
                          String address, int port, String carMac, String publicKey,
                          int security, String version) {
        if (template == null || template.length < 16) return null;
        byte[] head = java.util.Arrays.copyOfRange(template, 4, 9);
        byte[] body = body(ssid, passphrase, channel, address, port, carMac, publicKey, security,
                version);
        if (body == null) return null;
        return frame(next(head), body);
    }

    // A parameter: a big-endian length (header included), a big-endian id, the value, and NULs
    // up to the four-byte boundary the accessory's own writer uses.
    // A parameter: a big-endian length that includes its own four-byte header, a big-endian id,
    // then the value. No padding - the car pads nothing, and its nested list comes out at 83
    // bytes, which is not a multiple of four.
    private static void put(ByteArrayOutputStream out, int id, byte[] value) {
        int length = 4 + value.length;
        out.write((length >>> 8) & 0xff);
        out.write(length & 0xff);
        out.write(0);
        out.write(id & 0xff);
        out.write(value, 0, value.length);
    }
}
