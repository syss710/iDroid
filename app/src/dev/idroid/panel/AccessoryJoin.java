// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.content.Context;
import android.net.LinkProperties;
import android.net.Network;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;

// A head unit's own network, joined because iOS asked for it. wifid finds the SSID over the
// car's classic-bluetooth link and sends it here (wifi::kCmdJoin); Android owns the radio, so
// this joins it, watches the link and hands iOS the one AirPlay endpoint the head unit
// publishes on it. Nothing here is chosen by the user: the car asked, and the car is the only
// device on its own access point.
//
// The association is reported back to the guest through WifiLink's Report, which asks this
// class for the network it is holding while one is.
final class AccessoryJoin implements AccessoryNetwork.Listener, AccessoryDiscovery.Listener {
    private static final String TAG = "iDroidBLE";
    private static AccessoryJoin current;

    private final AccessoryNetwork lease;
    private final AccessoryDiscovery discovery;
    private final File home;
    private final String ssid;
    private final byte security;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final java.util.concurrent.Executor worker =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    private Network network;
    private LinkProperties link;
    private AccessoryRoute route;

    private AccessoryJoin(Context context, String ssid, boolean open) {
        this.home = context.getFilesDir();
        this.ssid = ssid;
        this.security = open ? WifiLink.SEC_OPEN : WifiLink.SEC_WPA2_PSK;
        this.lease = new AccessoryNetwork(context, this);
        this.discovery = new AccessoryDiscovery(context, this);
    }

    // The guest asked to join a network. Called on the main thread from WifiLink.
    static void begin(Context context, String ssid, String psk) {
        if (context == null || ssid == null || ssid.isEmpty()) return;
        stop(null);
        AccessoryJoin join = new AccessoryJoin(context.getApplicationContext(), ssid, psk == null);
        current = join;
        join.lease.start(ssid, psk == null ? "" : psk);
    }

    // The network iOS is on while a join is active, or null when Android's own is.
    static LinkProperties linkOf() {
        AccessoryJoin join = current;
        return join == null ? null : join.link;
    }

    static Network networkOf() {
        AccessoryJoin join = current;
        return join == null ? null : join.network;
    }

    static String ssidOf() {
        AccessoryJoin join = current;
        return join == null ? null : join.ssid;
    }

    static byte securityOf() {
        AccessoryJoin join = current;
        return join == null ? WifiLink.SEC_UNKNOWN : join.security;
    }

    static void stop(String reason) {
        AccessoryJoin join = current;
        if (join == null) return;
        current = null;
        join.release();
        if (reason != null) Log.i(TAG, "carplay network left: " + reason);
    }

    private void release() {
        discovery.close();
        lease.close();
        AccessoryRoute old = route;
        route = null;
        if (old != null) worker.execute(old::close);
    }

    @Override public void ready(Network network, LinkProperties properties) {
        if (current != this) return;
        this.network = network;
        this.link = properties;
        discovery.start(network);
    }

    // The head unit is the only AirPlay receiver on its own access point, so the first one on
    // link is the one to reach. Anything else on that network is left alone.
    @Override public void found(String instance, InetAddress address, int port) {
        if (current != this || route != null) return;
        if (link == null || !AccessoryRoute.onLink(link, address)) return;
        final Network held = network;
        final LinkProperties links = link;
        worker.execute(() -> {
            AccessoryRoute published;
            try {
                published = new AccessoryRoute(home, held, links, address, port);
            } catch (IOException | RuntimeException e) {
                return;
            }
            main.post(() -> {
                if (current == this && route == null) route = published;
                else published.close();
            });
        });
    }

    @Override public void removed(String instance) {
        // The endpoint went away: the route stays until the network does, so a poll interval
        // does not tear the session down and set it up again.
    }

    @Override public void lost(String reason) { main.post(() -> { if (current == this) stop(reason); }); }

    @Override public void failed(String reason) { main.post(() -> { if (current == this) stop(reason); }); }
}
