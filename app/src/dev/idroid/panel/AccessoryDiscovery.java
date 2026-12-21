// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.content.Context;
import android.net.Network;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/** Network-scoped AirPlay receiver candidates. Discovery alone does not establish CarPlay trust. */
final class AccessoryDiscovery implements AutoCloseable {
    interface Listener {
        void found(String instance, InetAddress address, int port, String publicKey, String version);
        void removed(String instance);
        void failed(String reason);
    }

    // The head unit advertises AirPlay. The phone's separate _carplay-ctrl._tcp
    // service requires a live guest control endpoint and is not advertised here.
    private static final String TYPE = "_airplay._tcp";
    private final Handler main = new Handler(Looper.getMainLooper());
    private final NsdManager nsd;
    private final Listener listener;
    private Browse current;

    AccessoryDiscovery(Context context, Listener listener) {
        nsd = context.getSystemService(NsdManager.class);
        this.listener = listener;
    }

    void start(Network network) {
        if (Looper.myLooper() != main.getLooper()) {
            main.post(() -> start(network));
            return;
        }
        if (current != null && current.network.equals(network)) return;
        close();
        if (Build.VERSION.SDK_INT < 34 || nsd == null || network == null) {
            listener.failed("需要 Android 14 或更高版本及已连接的车机网络");
            return;
        }
        Browse browse = new Browse(network);
        current = browse;
        try {
            nsd.discoverServices(TYPE, NsdManager.PROTOCOL_DNS_SD, network, main::post, browse);
        } catch (RuntimeException e) {
            browse.fail("无法在车机网络启动 Bonjour 发现");
        }
    }

    @Override public void close() {
        if (Looper.myLooper() != main.getLooper()) {
            main.post(this::close);
            return;
        }
        Browse old = current;
        current = null;
        if (old == null) return;
        try {
            nsd.stopServiceDiscovery(old);
        } catch (RuntimeException ignored) {
            // A failed or already stopped browse no longer has a listener.
        }
        for (Browse.Watch watch : old.watches.values()) watch.release();
        old.watches.clear();
    }

    // A distinct listener per browse keeps late callbacks from a previous
    // association from resurrecting a receiver after a network change.
    private final class Browse implements NsdManager.DiscoveryListener {
        final Network network;
        final Map<String, Watch> watches = new HashMap<>();

        Browse(Network network) { this.network = network; }

        void fail(String reason) {
            if (current != this) return;
            RadioLog.log("iDroidBLE", "carplay discovery failed: " + reason);
            close();
            listener.failed(reason);
        }

        @Override public void onDiscoveryStarted(String type) {}
        @Override public void onDiscoveryStopped(String type) { fail("车机网络发现已停止"); }
        @Override public void onStartDiscoveryFailed(String type, int error) {
            fail("Bonjour 发现启动失败 (" + error + ")");
        }
        @Override public void onStopDiscoveryFailed(String type, int error) {
            fail("Bonjour 发现停止失败 (" + error + ")");
        }

        @Override public void onServiceFound(NsdServiceInfo info) {
            if (current != this || !network.equals(info.getNetwork())) return;
            String name = info.getServiceName();
            if (name == null || name.trim().isEmpty() || name.getBytes(StandardCharsets.UTF_8).length > 63
                    || watches.containsKey(name) || watches.size() >= 8) return;
            for (int i = 0; i < name.length(); i++) {
                char c = name.charAt(i);
                if (Character.isISOControl(c) || Character.getType(c) == Character.FORMAT) return;
            }
            RadioLog.log("iDroidBLE", "carplay discovery service " + name);
            Watch watch = new Watch(name);
            watches.put(name, watch);
            try {
                nsd.registerServiceInfoCallback(info, main::post, watch);
            } catch (RuntimeException e) {
                watches.remove(name);
                fail("无法解析车机网络服务");
            }
        }

        @Override public void onServiceLost(NsdServiceInfo info) {
            if (current != this || !network.equals(info.getNetwork())) return;
            Watch watch = watches.remove(info.getServiceName());
            if (watch != null) watch.release();
        }

        private final class Watch implements NsdManager.ServiceInfoCallback {
            final String name;
            InetAddress address;
            int port;
            String publicKey;
            // The receiver's own AirPlay version, from the "srcvers" of its record. A start
            // session that describes this receiver has to restate it: the value is the receiver's
            // own, and one borrowed from another head unit names a device that is not on the link.
            String version;

            Watch(String name) { this.name = name; }

            boolean active() { return current == Browse.this && watches.get(name) == this; }

            @Override public void onServiceInfoCallbackRegistrationFailed(int error) {
                if (!active()) return;
                watches.remove(name);
                fail("车机网络服务解析失败 (" + error + ")");
            }

            @Override public void onServiceInfoCallbackUnregistered() {}
            @Override public void onServiceLost() {
                if (active()) withdraw();
            }

            @Override public void onServiceUpdated(NsdServiceInfo info) {
                if (!active() || !network.equals(info.getNetwork()) || !name.equals(info.getServiceName())) return;
                InetAddress candidate = null;
                for (InetAddress ip : info.getHostAddresses()) {
                    if (ip.isLoopbackAddress() || ip.isAnyLocalAddress() || ip.isMulticastAddress()) continue;
                    if (ip instanceof Inet6Address && ip.isLinkLocalAddress()
                            && ((Inet6Address) ip).getScopeId() == 0) continue;
                    candidate = ip;
                    if (ip instanceof Inet4Address) break;
                }
                int proposed = info.getPort();
                if (candidate == null || proposed < 1 || proposed > 65535) {
                    withdraw();
                    return;
                }
                String key = publicKeyOf(info);
                String ver = versionOf(info);
                RadioLog.log("iDroidBLE", "carplay txt " + name + " " + attributesText(info));
                if (candidate.equals(address) && port == proposed && key == null) return;
                address = candidate;
                port = proposed;
                if (key != null) publicKey = key;
                if (ver != null) version = ver;
                listener.found(name, address, port, publicKey, version);
            }

            void withdraw() {
                if (address == null) return;
                address = null;
                listener.removed(name);
            }

            void release() {
                try {
                    nsd.unregisterServiceInfoCallback(this);
                } catch (RuntimeException ignored) {
                    // The framework also unregisters callbacks on registration failure.
                }
                withdraw();
            }
        }
    }

    // Every TXT key the receiver publishes, so a record that cannot start a session says why on
    // its own: "features" carries the legacy flag a box without a pk has to be judged by.
    private static String attributesText(NsdServiceInfo info) {
        Map<String, byte[]> attributes;
        try {
            attributes = info.getAttributes();
        } catch (RuntimeException e) {
            return "-";
        }
        if (attributes == null) return "-";
        StringBuilder text = new StringBuilder();
        for (Map.Entry<String, byte[]> attribute : attributes.entrySet()) {
            String key = attribute.getKey();
            byte[] value = attribute.getValue();
            if (text.length() > 0) text.append(' ');
            if ("pk".equals(key)) {
                text.append("pk=").append(value == null ? 0 : value.length).append("B");
                continue;
            }
            String body = value == null ? "" : new String(value, StandardCharsets.UTF_8).trim();
            if (body.length() > 40) body = body.substring(0, 40) + "…";
            text.append(key).append('=').append(body.replace(' ', '_'));
        }
        return text.length() == 0 ? "-" : text.toString();
    }

    // The receiver's AirPlay public key, which its _airplay._tcp record carries as "pk": 32 bytes,
    // either raw or as their 64 hex characters. The start session this port speaks has to name
    // it, because iOS takes that value into the AirPlay handshake and the receiver must hold the
    // matching private key - a key made up here starts nothing.
    private static String publicKeyOf(NsdServiceInfo info) {
        Map<String, byte[]> attributes;
        try {
            attributes = info.getAttributes();
        } catch (RuntimeException e) {
            return null;
        }
        if (attributes == null) return null;
        byte[] value = attributes.get("pk");
        if (value == null) return null;
        if (value.length == 32) {
            StringBuilder hex = new StringBuilder(64);
            for (byte b : value) {
                hex.append(Character.forDigit((b >> 4) & 15, 16));
                hex.append(Character.forDigit(b & 15, 16));
            }
            return hex.toString();
        }
        if (value.length != 64) return null;
        for (byte b : value) {
            if (b != 0 && !((b >= '0' && b <= '9') || (b >= 'a' && b <= 'f') || (b >= 'A' && b <= 'F')))
                return null;
        }
        return new String(value, 0, 64, StandardCharsets.US_ASCII);
    }

    // The receiver's AirPlay version, as the "srcvers" of its _airplay._tcp record: "475.8" on the
    // boxes, "950.7.1" on a modern head unit. Null when the record does not carry one.
    private static String versionOf(NsdServiceInfo info) {
        Map<String, byte[]> attributes;
        try {
            attributes = info.getAttributes();
        } catch (RuntimeException e) {
            return null;
        }
        if (attributes == null) return null;
        byte[] value = attributes.get("srcvers");
        if (value == null) return null;
        String text = new String(value, StandardCharsets.UTF_8).trim();
        if (text.isEmpty() || text.length() > 32) return null;
        for (int i = 0; i < text.length(); ++i) {
            char c = text.charAt(i);
            if ((c < '0' || c > '9') && c != '.') return null;
        }
        return text;
    }
}
