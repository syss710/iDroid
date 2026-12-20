// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.net.wifi.WifiNetworkSpecifier;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;

/** Main-thread lease on a user-selected car AP. Scope only accessory sockets to the returned Network. */
final class AccessoryNetwork implements AutoCloseable {
    interface Listener {
        void ready(Network network, LinkProperties properties);
        void lost(String reason);
    }

    private final Context context;
    private final ConnectivityManager cm;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Listener listener;
    private Lease current;

    AccessoryNetwork(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.cm = this.context.getSystemService(ConnectivityManager.class);
        this.listener = listener;
    }

    // Only called on explicit user action. Do not persist the credentials or log framework
    // exceptions: invalid specifiers may include parts of the supplied network configuration.
    void start(String ssid, String password) {
        start(ssid, password, false);
    }

    // `required`: the guest was told to use this network by the head unit and there is no
    // other way to reach it, so it is joined even on a device that cannot keep the phone's own
    // Wi-Fi alongside it. That is what a wireless session is: the car's access point carries
    // the phone's Wi-Fi for as long as it runs, and the default network falls back to mobile.
    void start(String ssid, String password, boolean required) {
        close();
        if (Build.VERSION.SDK_INT < 31 || cm == null || context.getApplicationInfo().targetSdkVersion < 31) {
            listener.lost("车机独立网络需要 Android 12 或更高版本");
            return;
        }
        // A null password asks for an open network: a head unit's own hotspot is not always
        // WPA2, and the caller learned which it is from the scan it listed.
        if (ssid == null || ssid.isEmpty() || ssid.indexOf('\0') >= 0
                || ssid.getBytes(StandardCharsets.UTF_8).length > 32
                || (password != null && !password.matches("[ -~]{8,63}"))) {
            listener.lost("请检查车机热点名称和 WPA2 密码");
            return;
        }
        String permission = Build.VERSION.SDK_INT >= 33
                ? Manifest.permission.NEARBY_WIFI_DEVICES : Manifest.permission.ACCESS_FINE_LOCATION;
        if (context.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
            listener.lost("未授予车机 Wi-Fi 连接权限");
            return;
        }
        try {
            WifiManager wifi = context.getSystemService(WifiManager.class);
            boolean concurrent = wifi != null && wifi.isStaConcurrencyForLocalOnlyConnectionsSupported();
            if (wifi == null || (!concurrent && !required)) {
                listener.lost("设备不支持同时连接独立的车机 Wi-Fi");
                return;
            }
            if (!wifi.isWifiEnabled()) {
                listener.lost("请先打开 Wi-Fi");
                return;
            }
            WifiNetworkSpecifier.Builder specifier = new WifiNetworkSpecifier.Builder().setSsid(ssid);
            if (password != null) specifier.setWpa2Passphrase(password);
            NetworkRequest request = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .setNetworkSpecifier(specifier.build())
                    .build();
            Lease lease = new Lease(cm.getActiveNetwork());
            current = lease;
            if (concurrent) {
                cm.registerDefaultNetworkCallback(lease.monitor, main);
                lease.monitorRegistered = true;
            }
            cm.requestNetwork(request, lease, main);
            lease.requested = true;
            main.postDelayed(lease.timeout, 90000);
        } catch (SecurityException denied) {
            close();
            listener.lost("系统拒绝了车机 Wi-Fi 请求，请检查权限");
        } catch (RuntimeException failed) {
            close();
            listener.lost("无法申请独立车机 Wi-Fi");
        }
    }

    // Observe an already associated Wi-Fi without asking Android to bring
    // up a new network. The head unit may have no Internet capability.
    void observe(Network selected) {
        close();
        try {
            Lease lease = new Lease(null);
            lease.observed = true;
            lease.car = selected;
            current = lease;
            NetworkRequest request = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build();
            cm.registerNetworkCallback(request, lease, main);
            lease.requested = true;
            main.postDelayed(lease.timeout, 10000);
        } catch (RuntimeException denied) {
            close();
            listener.lost("无法监测已连接的 Wi-Fi");
        }
    }

    // True when the endpoint the head unit named is an address on the network the phone is already
    // using: the car sits on the same LAN (DiPlay's "Existing Wi-Fi / Same LAN"), and nothing has to
    // be joined. The SSID cannot answer this - Android redacts it for a network this app did not
    // create - so the address is asked instead, and only IPv4: a link-local IPv6 endpoint belongs to
    // every interface and would say nothing about which network the car is on.
    boolean reaches(InetAddress endpoint) {
        if (cm == null || !(endpoint instanceof Inet4Address)) return false;
        Network active;
        LinkProperties links;
        NetworkCapabilities caps;
        try {
            active = cm.getActiveNetwork();
            links = active == null ? null : cm.getLinkProperties(active);
            caps = active == null ? null : cm.getNetworkCapabilities(active);
        } catch (RuntimeException ignored) {
            return false;
        }
        if (links == null || caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
            return false;
        }
        return AccessoryRoute.onLink(links, endpoint);
    }

    // True when the network the head unit named is the one the phone is already on, by name. Android
    // hides the SSID from apps it does not trust with location or nearby devices; the panel holds
    // both, so this reads it straight from the association rather than guessing.
    // The name the phone is associated with right now, as the system reports it; "" when none.
    String currentSsid() {
        WifiManager wifi = context.getSystemService(WifiManager.class);
        if (wifi == null) return "";
        String now;
        try {
            WifiInfo info = wifi.getConnectionInfo();
            now = info == null ? null : info.getSSID();
        } catch (RuntimeException ignored) {
            return "";
        }
        if (now == null) return "";
        if (now.length() > 1 && now.startsWith("\"") && now.endsWith("\"")) {
            now = now.substring(1, now.length() - 1);
        }
        return now;
    }

    // True while this lease still stands - requested, and not yet given up. A car that repeats its
    // message must not be answered with a second request for the same network: Android takes the
    // association the first one holds down to serve it, and the session goes with it.
    boolean holding() {
        return current != null;
    }

    boolean alreadyOn(String ssid) {
        if (cm == null || ssid == null || ssid.isEmpty()) return false;
        WifiManager wifi = context.getSystemService(WifiManager.class);
        if (wifi == null) return false;
        String now;
        try {
            WifiInfo info = wifi.getConnectionInfo();
            now = info == null ? null : info.getSSID();
        } catch (RuntimeException ignored) {
            return false;
        }
        if (now == null || now.isEmpty()) return false;
        if (now.length() > 1 && now.startsWith("\"") && now.endsWith("\"")) {
            now = now.substring(1, now.length() - 1);
        }
        return now.equals(ssid);
    }

    // Publish that network as the car's: nothing is joined, nothing is replaced, so a phone whose
    // only Wi-Fi is the car's LAN keeps it - and the phone's own traffic keeps using it too.
    void reuseActive() {
        close();
        Network active = null;
        LinkProperties links = null;
        try {
            active = cm.getActiveNetwork();
            if (active != null) links = cm.getLinkProperties(active);
        } catch (RuntimeException ignored) {
        }
        if (active == null || links == null || links.getInterfaceName() == null) {
            listener.lost("车机点名的网络就是当前网络，但读不到它的地址");
            return;
        }
        Lease lease = new Lease(active);
        lease.observed = true;
        lease.car = active;
        lease.accepted = true;
        lease.links = links;
        current = lease;
        listener.ready(active, links);
    }

    @Override public void close() {
        if (Looper.myLooper() != main.getLooper()) throw new IllegalStateException("Main thread required");
        Lease lease = current;
        current = null;
        if (lease == null) return;
        main.removeCallbacks(lease.timeout);
        if (lease.requested) unregister(lease);
        if (lease.monitorRegistered) unregister(lease.monitor);
    }

    private void unregister(ConnectivityManager.NetworkCallback callback) {
        try {
            cm.unregisterNetworkCallback(callback);
        } catch (IllegalArgumentException alreadyReleased) {
            // Android may have automatically released a rejected request.
        }
    }

    private final class Lease extends ConnectivityManager.NetworkCallback {
        final Network previousDefault;
        boolean monitorRegistered, requested, accepted, published, observed;
        Network car;
        LinkProperties links;
        final Runnable timeout = () -> fail("等待车机 Wi-Fi 超时");
        final ConnectivityManager.NetworkCallback monitor = new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(Network network) {
                if (!network.equals(previousDefault)) fail("默认网络已切换，已停止车机连接");
            }
            @Override public void onLost(Network network) {
                if (network.equals(previousDefault)) fail("默认网络已断开，已停止车机连接");
            }
        };

        Lease(Network previousDefault) {
            this.previousDefault = previousDefault;
        }

        void fail(String reason) {
            if (current != this) return;
            close();
            listener.lost(reason);
        }

        @Override public void onAvailable(Network network) {
            if (current != this || observed) return;
            if (network.equals(previousDefault) || (car != null && !network.equals(car))) {
                fail("未能保持独立车机网络");
                return;
            }
            car = network;
        }

        @Override public void onUnavailable() {
            if (current != this) return;
            requested = false;
            fail("未找到车机热点或连接已取消");
        }

        @Override public void onLost(Network network) {
            if (network.equals(car)) fail("车机 Wi-Fi 已断开");
        }

        @Override public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
            if (current != this || !network.equals(car)) return;
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                    || (!observed && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))) {
                fail("车机网络不符合独立 Wi-Fi 条件");
                return;
            }
            if (!accepted) {
                accepted = true;
                publish();
            }
        }

        @Override public void onLinkPropertiesChanged(Network network, LinkProperties properties) {
            if (current != this || !network.equals(car) || properties.equals(links)) return;
            if (published && (!links.getInterfaceName().equals(properties.getInterfaceName())
                    || !properties.getLinkAddresses().containsAll(links.getLinkAddresses()))) {
                fail("车机网络接口或地址已变更，请重新连接");
                return;
            }
            links = properties;
            publish();
        }

        private void publish() {
            if (published || !accepted || links == null || links.getInterfaceName() == null
                    || links.getLinkAddresses().isEmpty()) return;
            main.removeCallbacks(timeout);
            published = true;
            listener.ready(car, links);
        }
    }
}
