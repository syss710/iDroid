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
import android.net.wifi.WifiManager;
import android.net.wifi.WifiNetworkSpecifier;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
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
