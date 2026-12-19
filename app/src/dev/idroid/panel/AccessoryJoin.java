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
final class AccessoryJoin implements AccessoryNetwork.Listener, AccessoryDiscovery.Listener,
        AccessoryP2p.Sink {
    private static final String TAG = "iDroidBLE";
    private static AccessoryJoin current;

    private final AccessoryNetwork lease;
    private final AccessoryDiscovery discovery;
    private final File home;
    private final String ssid;
    private final byte security;
    private final InetAddress endpoint;
    private final int port;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final java.util.concurrent.Executor worker =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    private Network network;
    private LinkProperties link;
    private AccessoryRoute route;
    // Set when the car's network is a Wi-Fi Direct group joined as a client: its subnet is already
    // in Android's routing table, so nothing here is pinned through AccessoryRoute.
    private AccessoryP2p group;
    // A network held for a session that has stopped talking is let go, whatever the Bluetooth
    // link does about it: the phone belongs back on its own network, and nothing here should
    // need the app to be restarted to get it there.
    private final Runnable watchdog = new Runnable() {
        @Override public void run() {
            if (current != AccessoryJoin.this) return;
            if (!releaseIfIdle(120000)) main.postDelayed(this, 30000);
        }
    };

    private AccessoryJoin(Context context, String ssid, boolean open, InetAddress endpoint, int port) {
        this.home = context.getFilesDir();
        this.ssid = ssid;
        this.security = open ? WifiLink.SEC_OPEN : WifiLink.SEC_WPA2_PSK;
        this.endpoint = endpoint;
        this.port = port;
        this.lease = new AccessoryNetwork(context, this);
        this.discovery = new AccessoryDiscovery(context, this);
    }

    // The guest asked to join a network. Called on the main thread from WifiLink.
    static void begin(Context context, String ssid, String psk) {
        start(context, ssid, psk, null, 0, false);
    }

    // The head unit named the network and the endpoint on it in one message: join that
    // network, and publish that endpoint as soon as the link is up.
    static void begin(Context context, String ssid, String psk, InetAddress endpoint, int port) {
        start(context, ssid, psk, endpoint, port, true);
    }

    // The head unit named only its network (iAP2 0x5703): the endpoint on it is whatever it
    // publishes there, which is found once the link is up.
    static void start(Context context, String ssid, String psk, InetAddress endpoint, int port,
                      boolean required) {
        if (context == null || ssid == null || ssid.isEmpty()) return;
        AccessoryJoin held = current;
        if (held != null && held.ssid.equals(ssid) && held.port == port &&
                java.util.Objects.equals(held.endpoint, endpoint))
            return;  // the same start said twice: leave the session it already holds alone
        stop(null);
        AccessoryJoin join =
                new AccessoryJoin(context.getApplicationContext(), ssid, psk == null, endpoint, port);
        current = join;
        // A group named DIRECT- is refused by WifiNetworkSpecifier, so it is joined as a Wi-Fi
        // Direct client instead; every other name goes the ordinary access-point way.
        if (ssid.startsWith("DIRECT-")) {
            join.group = new AccessoryP2p(context, join);
            join.group.start(ssid);
            return;
        }
        // A head unit in same-LAN mode (DiPlay's "Existing Wi-Fi / Same LAN", 0x4301 still carries
        // the LAN's name) names an endpoint on the network the phone is already on. There is nothing
        // to join, and asking Android for a second local-only connection to the same SSID takes the
        // first one down where two cannot be held - or comes back a minute later, long after the car
        // started waiting. So that network is published as the car's instead, at once.
        if (join.lease.alreadyOn(ssid) || join.lease.reaches(endpoint)) {
            RadioLog.log(TAG, "carplay network reused: " + ssid);
            join.lease.reuseActive();
        } else {
            // A network the head unit named is the only way to reach it, so it is joined even
            // where the phone's own Wi-Fi cannot stay up beside it.
            join.lease.start(ssid, psk == null ? "" : psk, required);
        }
        join.main.postDelayed(join.watchdog, 60000);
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

    // The head unit closes its Bluetooth bootstrap as soon as the Wi-Fi handoff is done, so that
    // link ending says nothing about the session - and letting go there would tear down a
    // running one. What the car's network is held for is its own traffic: the kernel marks each
    // connection that reaches the head unit, so an unused network is the only one let go.
    static boolean releaseIfIdle(long idleMs) {
        AccessoryJoin join = current;
        if (join == null) return true;
        // A Wi-Fi Direct group joined as a client has no pinned endpoint, so the kernel marks no
        // traffic for it; the group is held until the car or the app ends it.
        if (join.group != null) return false;
        File seen = new File(join.home, "accessory-seen");
        if (seen.isFile() && System.currentTimeMillis() - seen.lastModified() < idleMs) return false;
        stop("车机网络上没有流量了");
        return true;
    }

    private void release() {
        if (group != null) {
            group.close();
            group = null;
        }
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
        claim(endpoint, port);
        discovery.start(network);
        if (endpoint == null) main.postDelayed(this::gateway, 8000);
    }

    // The car's Wi-Fi Direct group is up and this phone is a client of it. Nothing is pinned: the
    // group's subnet is already a route in Android's table, so the guest's own connection to the car
    // leaves through it. Reported like any joined network, so the guest is told the link is up.
    @Override public void joined(String iface, InetAddress self, InetAddress owner) {
        if (current != this) return;
        // No LinkProperties is built here: Android keeps its constructors private, and the group's
        // subnet is already in the host's routing table, so the guest's connection to the car leaves
        // through it without any link being published on its behalf. What the guest is told about
        // Wi-Fi still comes from the panel's own association report.
        RadioLog.log(TAG, "carplay p2p joined iface=" + iface + " self="
                + (self == null ? "-" : self.getHostAddress())
                + " owner=" + (owner == null ? "-" : owner.getHostAddress())
                + " endpoint=" + (endpoint == null ? "-" : endpoint.getHostAddress()));
        File seen = new File(home, "accessory-seen");
        try {
            if (!seen.isFile() || !seen.setLastModified(System.currentTimeMillis())) seen.createNewFile();
        } catch (IOException | RuntimeException ignored) {
        }
    }

    // A head unit that named only its network still has to be told where its AirPlay service is:
    // it listens on the address of its own access point, at the port an accessory always opens.
    // Asked for only once discovery has had its say, and only when nothing else was published.
    private void gateway() {
        if (current != this || route != null || link == null) return;
        InetAddress address = null;
        for (android.net.RouteInfo r : link.getRoutes()) {
            InetAddress candidate = r.getGateway();
            if (candidate != null && !candidate.isAnyLocalAddress()) { address = candidate; break; }
        }
        if (address == null) return;
        RadioLog.log(TAG, "carplay endpoint assumed at " + address.getHostAddress() + ":7000");
        claim(address, 7000);
    }

    // An endpoint the car named is the one its AirPlay service listens on, so it is published
    // the moment the link is up: the guest's first connect then already has a route to it.
    // A link that does not carry it yet falls through to discovery below.
    private void claim(InetAddress address, int want) {
        if (address == null || want <= 0 || route != null) return;
        final Network held = network;
        final LinkProperties links = link;
        worker.execute(() -> {
            AccessoryRoute named;
            try {
                named = new AccessoryRoute(home, held, links, address, want);
            } catch (IOException | RuntimeException e) {
                Log.i(TAG, "carplay endpoint not on link yet: " + e.getMessage());
                return;
            }
            main.post(() -> {
                if (current == this && route == null) route = named;
                else named.close();
            });
        });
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
