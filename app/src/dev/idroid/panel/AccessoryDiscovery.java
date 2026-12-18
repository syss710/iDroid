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
        void found(String instance, InetAddress address, int port);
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
                if (candidate.equals(address) && port == proposed) return;
                address = candidate;
                port = proposed;
                listener.found(name, address, port);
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
}
