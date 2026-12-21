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
import java.net.Inet4Address;
import java.net.Inet6Address;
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
    // What is published for the car's address is published for every port on it: the one message
    // that names the AirPlay port is not the last one - the head unit picks an event port of its
    // own after it answers, and the guest's connection to that must leave on the same link.
    private static final int ANY_PORT = 0;
    private static AccessoryJoin current;

    private final Context app;
    private final AccessoryNetwork lease;
    private final AccessoryDiscovery discovery;
    private final File home;
    private final String ssid;
    private final byte security;
    // Not final: the car names whichever of its two addresses it likes in each repeat of its own
    // message, and the published endpoint follows the newest one while the link is left alone.
    private InetAddress endpoint;
    private int port;
    // The key and channel the car named, kept for the frame this port speaks: a start session
    // restates them, and a guest that reads an empty key next to WPA2 has a message that
    // contradicts itself.
    private final String psk;
    private final int channel;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final java.util.concurrent.Executor worker =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    private Network network;
    private LinkProperties link;
    private AccessoryRoute route;
    // Set when the car's network is a Wi-Fi Direct group joined as a client: its subnet is already
    // in Android's routing table, so nothing here is pinned through AccessoryRoute.
    private AccessoryP2p group;
    // Set when the car named the network the phone is already on (same-LAN mode). Its endpoint may
    // be a link-local IPv6 address that only belongs to the car's own group interface, so an IPv4
    // address for the same head unit is preferred there - see ready().
    private boolean ownNetwork;
    // The missing start session is spoken once per join; a repeat would ask for a second dial.
    private boolean startInjected;
    // Set when the endpoint is published and the session is still waiting for the one message
    // that starts it. The message is spoken on the car's own link, so it goes out right behind
    // one of the car's own frames - see onCarSpoke().
    // Static on purpose: a repeat of the car's own message tears this instance down and builds
    // another, so a per-instance flag is always false by the time the endpoint is published -
    // which is why nothing was injected at all in the round that had this as a field.
    private static volatile boolean wantInject;
    // Set when the car named its network and the join was left to the guest: the start session is
    // armed once that join comes back through the Wi-Fi host link, not before.
    private static volatile boolean armOnJoin;
    // The panel's own directory, kept statically because the switch below is read before any
    // session exists - the decision it makes is whether one is ever made.
    private static volatile File homeDir;
    // The endpoint discovery named, kept because the car's own message never names one: a box
    // that speaks only 0x5703 leaves endpoint null for the whole session, and anything that waits
    // on endpoint waits forever.
    private static volatile InetAddress discovered;
    // The receiver's AirPlay public key ("pk" of its _airplay._tcp record, 64 hex characters),
    // kept beside the address for the same reason and used for the same message: it is the
    // session's fourth parameter, and iOS carries it into the AirPlay handshake.
    private static volatile String discoveredKey;
    private static volatile String discoveredVersion;
    // How many times the waiting start session has looked for a link to speak on.
    private int injectTries;
    // Whether to speak the start session this port's guest is waiting for, on the car's own link,
    // when the car named only its network (iAP2 0x5703) and never a session.
    //
    // On, and this is the whole point of the class: the box in hand speaks only the old pair
    // (0x5702/0x5703), which names an access point and no AirPlay endpoint, and the guest here
    // never browses _airplay._tcp on its own - so without this message the session has no
    // address to dial and the box waits it out. The frame carries one of the car's own headers,
    // taken from the last frame read off its link, because the guest locates the message by that
    // offset.
    private static final boolean INJECT_START = true;
    // The Wi-Fi Direct fallback: the group is an access point at the radio level, so an ordinary
    // association is tried first and only a framework that refuses DIRECT- names ends up here.
    private Runnable p2pFallback;
    private boolean p2pStarted;
    // The address a Wi-Fi Direct group gave this phone, reported to the guest in place of a
    // LinkProperties it cannot be given: Android keeps that class's constructors private, and the
    // guest only needs to be told which address it is on.
    private byte[] groupIpv4;
    private int groupPrefix;
    private int groupIndex;
    private InetAddress groupOwner;
    // A network held for a session that has stopped talking is let go, whatever the Bluetooth
    // link does about it: the phone belongs back on its own network, and nothing here should
    // need the app to be restarted to get it there.
    private final Runnable watchdog = new Runnable() {
        @Override public void run() {
            if (current != AccessoryJoin.this) return;
            if (!releaseIfIdle(120000)) main.postDelayed(this, 30000);
        }
    };

    private AccessoryJoin(Context context, String ssid, boolean open, String psk, int channel,
                          InetAddress endpoint, int port) {
        this.app = context;
        this.home = context.getFilesDir();
        homeDir = home;
        this.ssid = ssid;
        this.psk = psk;
        this.channel = channel;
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
        start(context, ssid, psk, 0, endpoint, port, required);
    }

    static void start(Context context, String ssid, String psk, int channel, InetAddress endpoint,
                      int port, boolean required) {
        if (context == null || ssid == null || ssid.isEmpty()) return;
        AccessoryJoin held = current;
        if (held != null && held.ssid.equals(ssid) && held.port == port &&
                java.util.Objects.equals(held.endpoint, endpoint))
            return;  // the same start said twice: leave the session it already holds alone
        // A car that recreates its group keeps announcing a new name every half minute. While a
        // Wi-Fi Direct negotiation for a name is in flight, a repeat of that name is the car's own
        // retry and must not pull it down: the negotiation is the only thing that can still end in
        // a session, and starting it again from scratch is what loses the race. A different name is
        // the opposite - the car has rebuilt, and the group this phone is in or asking for is one it
        // has already given up on - so that one is left and the new one joined.
        if (held != null && held.group != null && !held.group.finished()) {
            if (held.ssid.equals(ssid)) {
                held.group.recheck();
                if (held.port != port || !java.util.Objects.equals(held.endpoint, endpoint)) {
                    held.endpoint = endpoint;
                    held.port = port;
                }
                return;
            }
            RadioLog.log(TAG, "carplay p2p the car moved to " + ssid + ", leaving " + held.ssid);
            stop(null);
            held = null;
        }
        // The head unit repeats its message about every half minute, and a repeat names whichever
        // of its two addresses it feels like: its IPv4 one on its own network, or the link-local
        // one that reaches nothing from here. A repeat is not a new request. Asking Android for the
        // same SSID again takes the association the running session is on down - a vendor that
        // hides the SSID of a network kept for another app makes the name unreadable, so the name
        // the car sent cannot be compared with the one the system reports - and the car then spends
        // the next half minute waiting out a re-association nobody asked for. Only the endpoint is
        // refreshed; the link stays as it is.
        if (held != null && held.lease.holding() && held.ssid.equals(ssid)) {
            if (held.port != port || !java.util.Objects.equals(held.endpoint, endpoint)) {
                RadioLog.log(TAG, "carplay endpoint now "
                        + (endpoint == null ? "-" : endpoint.getHostAddress()) + " on " + ssid
                        + ", still joined");
                held.endpoint = endpoint;
                held.port = port;
                if (endpoint instanceof Inet4Address) held.remember(endpoint, port);
                held.reclaim(endpoint, port);
            }
            return;
        }
        stop(null);
        AccessoryJoin join = new AccessoryJoin(context.getApplicationContext(), ssid, psk == null,
                psk, channel, endpoint, port);
        current = join;
        // Which way this name goes, spelled out: the two paths differ in what the framework allows
        // and a name that looks like one kind is not always the other (a vendor's own group prefix).
        StringBuilder hex = new StringBuilder();
        for (byte b : ssid.getBytes(java.nio.charset.StandardCharsets.UTF_8)) {
            hex.append(String.format("%02x", b));
        }
        RadioLog.log(TAG, "carplay route: ssid=" + ssid + " hex=" + hex
                + " p2p=" + (ssid.startsWith("DIRECT-") ? "yes" : "no"));
        // A group named DIRECT- is refused by WifiNetworkSpecifier, so it is joined as a Wi-Fi
        // Direct client instead; every other name goes the ordinary access-point way.
        if (ssid.startsWith("DIRECT-")) {
            // A group is still an access point at the radio level: suggest it to the system and let
            // the ordinary association run first. Only if nothing comes of that within six seconds
            // does this become a Wi-Fi Direct negotiation - which a vendor that refuses DIRECT-
            // connects outright can still make impossible, but a 2.4 GHz group often just joins.
            join.suggest(ssid, psk);
            final String group = ssid;
            final String key = psk;
            join.p2pFallback = () -> join.startP2p(group, key);
            join.main.postDelayed(join.p2pFallback, 6000);
            join.lease.start(ssid, psk == null ? "" : psk, true);
            join.main.postDelayed(join.watchdog, 60000);
            return;
        }
        // A head unit in same-LAN mode (DiPlay's "Existing Wi-Fi / Same LAN", 0x4301 still carries
        // the LAN's name) names an endpoint on the network the phone is already on. There is nothing
        // to join, and asking Android for a second local-only connection to the same SSID takes the
        // first one down where two cannot be held - or comes back a minute later, long after the car
        // started waiting. So that network is published as the car's instead, at once.
        // The two reasons to reuse the phone's own network are not the same thing, and a wrong yes
        // here leaves the car waiting for a join that never happened - so both are said out loud.
        final boolean onIt = join.lease.alreadyOn(ssid);
        final boolean reaches = join.lease.reaches(endpoint);
        RadioLog.log(TAG, "carplay reuse? wanted=" + ssid + " current=" + join.lease.currentSsid()
                + " onIt=" + onIt + " reaches=" + reaches
                + " endpoint=" + (endpoint == null ? "-" : endpoint.getHostAddress()));
        // Reuse publishes a network that is already there - but only the one the car named. The
        // flag has to be set before the lease reports, and cleared again if nothing carries that
        // name: a phone still holding the previous head unit's association answers here just as it
        // does for the new one, and publishing that one leaves this session with an address that
        // is not on its link.
        if (onIt || reaches) {
            join.ownNetwork = true;
            if (join.lease.reuseActive(ssid)) {
                RadioLog.log(TAG, "carplay network reused: " + ssid);
            } else {
                join.ownNetwork = false;
                join.lease.start(ssid, psk == null ? "" : psk, required);
            }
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

    // True when the network the head unit named is a Wi-Fi Direct group, joined either as an
    // ordinary association or by negotiation. Such a group has no way out: the head unit's own p2p
    // interface answers nothing but the group, and a ping sent out of it from the car is 100% loss.
    // So the guest must not be told its Wi-Fi address is there. iOS sends its captive check from
    // the address it believes its Wi-Fi has; the check never completes, wifid never evaluates the
    // network, and every app that asks the system whether it is online says no - while their own
    // connections would have worked. A session does not need it: the endpoint is pinned by
    // interface, so the guest's connections to the car leave through the group whatever en0 says.
    static boolean groupNetwork() {
        AccessoryJoin join = current;
        return join != null && join.ssid.startsWith("DIRECT-");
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

    // Hand the car's group to the system as a network to join by itself. The suggestion is what
    // Android lets an app do without holding the radio: the system decides, and the user's approval
    // (a notification) is what turns it into an actual association.
    private void suggest(String ssid, String psk) {
        try {
            android.net.wifi.WifiManager wifi = app.getSystemService(android.net.wifi.WifiManager.class);
            if (wifi == null) return;
            android.net.wifi.WifiNetworkSuggestion suggestion =
                    new android.net.wifi.WifiNetworkSuggestion.Builder()
                            .setSsid(ssid)
                            .setWpa2Passphrase(psk == null || psk.isEmpty() ? "0123456789" : psk)
                            .setIsMetered(false)
                            .build();
            int status = wifi.addNetworkSuggestions(java.util.Collections.singletonList(suggestion));
            RadioLog.log(TAG, "carplay suggest: ssid=" + ssid + " status=" + status);
        } catch (RuntimeException failed) {
            RadioLog.log(TAG, "carplay suggest failed: " + failed.getClass().getSimpleName());
        }
    }

    private void release() {
        if (p2pFallback != null) main.removeCallbacks(p2pFallback);
        new File(home, "accessory-if").delete();
        new File(home, "accessory-group").delete();
        WifiLink.forgetCar();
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
        if (p2pFallback != null) main.removeCallbacks(p2pFallback);
        this.network = network;
        this.link = properties;
        // On the phone's own network the head unit sometimes names a link-local IPv6 address that
        // belongs to its Wi-Fi Direct group interface and cannot be reached from here at all (the
        // phone answers 100% loss to that address while its IPv4 one answers). What can be reached
        // is remembered from a previous message or found by discovery, so neither is rushed.
        if ((ownNetwork && endpoint instanceof Inet6Address) ||
            (groupNetwork() && endpoint instanceof Inet6Address
                && ((Inet6Address) endpoint).isLinkLocalAddress())) {
            if (groupNetwork() && !ownNetwork)
                RadioLog.log(TAG, "carplay endpoint v6 link-local ignored at "
                        + endpoint.getHostAddress());
            InetAddress remembered = remember(null, 0);
            if (remembered != null) {
                RadioLog.log(TAG, "carplay endpoint v4 remembered at " + remembered.getHostAddress());
                claim(remembered, port);
            }
            discovery.start(network);
            main.postDelayed(this::lastResort, 8000);
            return;
        }
        // The address a box names is not always on the network it just handed us: the dongles in
        // the field write their own LAN address there while the hotspot they opened hands out
        // another subnet. Publishing an address the link cannot carry is a session nothing dials,
        // so an unreachable one falls through to the access point's own address instead.
        final boolean reachable = endpoint != null && link != null
                && AccessoryRoute.onLink(link, endpoint);
        if (reachable && endpoint instanceof Inet4Address) remember(endpoint, port);
        // en0 has to describe the network the car is on, not the phone's own: the guest is told it
        // is associated with the car here, and an en0 pointing elsewhere is a car it cannot reach
        // even though the report says it is next to it. kernel/bsd_if.cpp accessory_link() reads it.
        publishLink(properties);
        discovery.start(network);
        if (reachable) {
            // A car that named its address in one message and its network in another leaves the
            // port at zero here. claim() refuses a zero port, so this used to publish nothing and
            // inject nothing - the one path where the address was good and the session still
            // never started. Its AirPlay service is on 7000 in every box seen so far.
            claim(endpoint, port > 0 ? port : 7000, true);
        } else {
            RadioLog.log(TAG, "carplay endpoint "
                    + (endpoint == null ? "not named" : endpoint.getHostAddress())
                    + " is not on this link, using the access point's own address");
            main.postDelayed(this::gateway, 1500);
        }
        if (endpoint == null) main.postDelayed(this::gateway, 8000);
        // The guest is told about the association here, on every path that joins a network - a
        // report it never receives is a car it never dials.
        WifiLink.refresh();
        // A join the guest asked for (files/carplay-guest-joins): the start session was waiting on
        // this link, and the car named its network over the car link before it existed.
        if (armOnJoin) {
            armOnJoin = false;
            armInject();
            onCarSpoke();
        }
    }

    // Nothing else answered: the address the car named is the only one left to try, even if it is
    // the link-local one this network cannot reach.
    private void lastResort() {
        if (current != this || route != null || endpoint == null) return;
        if (groupNetwork() && endpoint instanceof Inet6Address
                && ((Inet6Address) endpoint).isLinkLocalAddress()) {
            // Nothing named an IPv4 and discovery has not answered yet: the group owner's
            // link-local is what the car named, and it cannot answer from the guest's en0.
            InetAddress remembered = remember(null, 0);
            if (remembered != null) {
                RadioLog.log(TAG, "carplay endpoint v4 remembered at " + remembered.getHostAddress());
                claim(remembered, port, true);
                return;
            }
            RadioLog.log(TAG, "carplay endpoint v6 link-local, no v4 found: " + endpoint.getHostAddress());
            return;
        }
        RadioLog.log(TAG, "carplay endpoint v4 unknown, trying " + endpoint.getHostAddress());
        claim(endpoint, port, true);
    }

    // The IPv4 endpoint this head unit named before, kept per SSID: a car's own LAN address does not
    // move between sessions, and that is the one that reaches it. Written when a message carries an
    // IPv4 address; read when it carries only an IPv6 one.
    private InetAddress remember(InetAddress store, int storePort) {
        File file = new File(home, "accessory-v4");
        if (store != null) {
            try (java.io.FileWriter out = new java.io.FileWriter(file, true)) {
                out.write(ssid + "\t" + store.getHostAddress() + "\t" + storePort + "\n");
            } catch (IOException | RuntimeException ignored) {
            }
            return store;
        }
        try (java.io.BufferedReader in = new java.io.BufferedReader(new java.io.FileReader(file))) {
            String line, found = null;
            while ((line = in.readLine()) != null) {
                String[] parts = line.split("\t");
                if (parts.length >= 2 && parts[0].equals(ssid)) found = parts[1];
            }
            return found == null ? null : InetAddress.getByName(found);
        } catch (IOException | RuntimeException none) {
            return null;
        }
    }

    // The car's Wi-Fi Direct group is up and this phone is a client of it. Nothing is pinned: the
    // group's subnet is already a route in Android's table, so the guest's own connection to the car
    // leaves through it. Reported like any joined network, so the guest is told the link is up.
    // The address, prefix and default gateway of the joined network, in the one line the kernel
    // reads for en0 while this session lasts.
    private void publishLink(LinkProperties links) {
        publishLink(links, null);
    }

    private void publishLink(LinkProperties links, InetAddress carGateway) {
        if (links == null) return;
        byte[] addr = null, gw = null;
        int prefix = 24;
        for (android.net.LinkAddress la : links.getLinkAddresses()) {
            InetAddress a = la.getAddress();
            if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                addr = a.getAddress();
                prefix = Math.max(0, Math.min(32, la.getPrefixLength()));
                break;
            }
        }
        if (addr == null) return;
        for (android.net.RouteInfo ri : links.getRoutes()) {
            InetAddress g = ri.getGateway();
            if (ri.isDefaultRoute() && g instanceof Inet4Address) {
                gw = g.getAddress();
                break;
            }
        }
        // A CarPlay access point usually hands out no default router: the guest then holds a link
        // whose gateway is 0.0.0.0 and its CarPlay side never starts, while the same head unit's
        // own hotspot (where the car is the gateway) works. The car's address is the head of this
        // link whether it says so or not.
        if (gw == null && carGateway instanceof Inet4Address) gw = carGateway.getAddress();
        String text = (addr[0] & 255) + "." + (addr[1] & 255) + "." + (addr[2] & 255) + "."
                + (addr[3] & 255) + " " + prefix + " "
                + (gw == null ? "0.0.0.0" : (gw[0] & 255) + "." + (gw[1] & 255) + "."
                        + (gw[2] & 255) + "." + (gw[3] & 255));
        if (groupNetwork()) {
            // A group has no upstream, so it must not become the address the guest's Wi-Fi has or
            // the default route it reaches the internet by: its captive check would leave on a link
            // that answers nothing, wifid would never finish evaluating the network and iOS would
            // report no internet. en0 keeps the phone's own address and default route; the group's
            // address is published next to it instead (kernel/bsd_if.cpp accessory_group()), which
            // is all AirPlay needs to place the local address of its session socket.
            writeGroup(addr, prefix);
            RadioLog.log(TAG, "carplay en0 keeps the phone's network, group is additional: " + text);
            return;
        }
        new File(home, "accessory-group").delete();
        try (java.io.FileWriter out = new java.io.FileWriter(new File(home, "accessory-if"))) {
            out.write(text);
        } catch (IOException | RuntimeException ignored) {
        }
        // Remembered here, beside the file the kernel reads, so the guest's Wi-Fi report keeps
        // naming this network even after the session that joined it is gone.
        WifiLink.rememberCar(ssid, addr, prefix, gw, security);
        RadioLog.log(TAG, "carplay en0 follows the car: " + text);
    }

    // The group's own address, published for the kernel to list as an additional en0 address.
    private void writeGroup(byte[] addr, int prefix) {
        if (addr == null || addr.length != 4) return;
        String text = (addr[0] & 255) + "." + (addr[1] & 255) + "." + (addr[2] & 255) + "."
                + (addr[3] & 255) + " " + prefix;
        new File(home, "accessory-if").delete();
        try (java.io.FileWriter out = new java.io.FileWriter(new File(home, "accessory-group"))) {
            out.write(text);
        } catch (IOException | RuntimeException ignored) {
        }
    }

    // The ordinary association did not take the group, so it is negotiated instead.
    private void startP2p(String ssid, String psk) {
        if (current != this || p2pStarted) return;
        p2pStarted = true;
        RadioLog.log(TAG, "carplay p2p fallback for " + ssid);
        lease.close();
        group = new AccessoryP2p(app, this);
        group.start(ssid);
    }

    @Override public void joined(String iface, InetAddress self, InetAddress owner) {
        if (current != this) return;
        if (self instanceof Inet4Address) {
            byte[] raw = self.getAddress();
            if (raw != null && raw.length == 4) groupIpv4 = raw;
            groupPrefix = prefixOf(iface);
            groupIndex = indexOf(iface);
            groupOwner = owner;
        }
        // No LinkProperties is built here: Android keeps its constructors private, and the group's
        // subnet is already in the host's routing table, so the guest's connection to the car leaves
        // through it without any link being published on its behalf. What the guest is told about
        // Wi-Fi still comes from the panel's own association report.
        RadioLog.log(TAG, "carplay p2p joined iface=" + iface + " self="
                + (self == null ? "-" : self.getHostAddress())
                + " owner=" + (owner == null ? "-" : owner.getHostAddress())
                + " endpoint=" + (endpoint == null ? "-" : endpoint.getHostAddress()));
        // A group has no upstream, so it must not become the address the guest's Wi-Fi has or the
        // default route it reaches the internet by - see groupNetwork(). en0 keeps the phone's own
        // network, and the group's address is published next to it because AirPlay resolves the
        // local address of its session socket back to an interface.
        writeGroup(groupIpv4, groupPrefix);
        File seen = new File(home, "accessory-seen");
        try {
            if (!seen.isFile() || !seen.setLastModified(System.currentTimeMillis())) seen.createNewFile();
        } catch (IOException | RuntimeException ignored) {
        }
        // The guest's own network stack only asks what en0 is when something changes on its side,
        // and joining a group here changes nothing it can see. One report makes it ask - and the
        // answer is the phone's own network, with the group listed beside it.
        WifiLink.refresh();
        // The car named its own address on that group (192.168.49.1, the owner). Pinning it is what
        // tells the guest where the accessory's AirPlay service is - the same one endpoint the
        // access-point path publishes.
        p2pClaim(owner != null ? owner : endpoint, port);
    }

    private void p2pClaim(InetAddress address, int want) {
        if (address == null || want <= 0 || route != null || groupIndex <= 0) return;
        final int index = groupIndex;
        worker.execute(() -> {
            AccessoryRoute named;
            try {
                named = AccessoryRoute.onInterface(home, index, address, ANY_PORT);
            } catch (IOException | RuntimeException failed) {
                RadioLog.log(TAG, "carplay p2p endpoint not published: " + failed.getMessage());
                return;
            }
            main.post(() -> {
                if (current == this && route == null) route = named;
                else named.close();
            });
        });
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
        // An endpoint found this way is only ever the old protocol's: the box named no address,
        // and nothing has told the guest to dial this one.
        claim(address, 7000, true);
    }

    // An endpoint the car named is the one its AirPlay service listens on, so it is published
    // the moment the link is up: the guest's first connect then already has a route to it.
    // A link that does not carry it yet falls through to discovery below.
    private void claim(InetAddress address, int want) {
        claim(address, want, false);
    }

    // inject: whether this endpoint came from a message that named no address (0x5703). The
    // modern head unit names its own, sends CarPlayStartSession itself, and needs no help.
    private void claim(InetAddress address, int want, boolean inject) {
        if (address == null || want <= 0 || route != null) return;
        if (groupNetwork() && address instanceof Inet6Address
                && ((Inet6Address) address).isLinkLocalAddress()) {
            RadioLog.log(TAG, "carplay endpoint v6 link-local refused " + address.getHostAddress());
            return;
        }
        final Network held = network;
        final LinkProperties links = link;
        worker.execute(() -> {
            AccessoryRoute named;
            try {
                named = new AccessoryRoute(home, held, links, address, ANY_PORT);
            } catch (IOException | RuntimeException e) {
                Log.i(TAG, "carplay endpoint not on link yet: " + e.getMessage());
                return;
            }
            main.post(() -> {
                if (current == this && route == null) {
                    route = named;
                    if (inject) injectStart(address, want);
                } else {
                    named.close();
                }
            });
        });
    }

    // A later message from the car named another of its addresses while this network is held: the
    // published endpoint moves to it, the link itself is left alone. Before ready() there is
    // nothing published yet, and the newer address is simply the one that will be.
    private void reclaim(InetAddress address, int want) {
        if (link == null || address == null || want <= 0) return;
        publishLink(link, address);
        AccessoryRoute old = route;
        route = null;
        if (old != null) worker.execute(old::close);
        claim(address, want);
    }

    // The head unit is the only AirPlay receiver on its own access point, so the first one on
    // link is the one to reach. Anything else on that network is left alone.
    @Override public void found(String instance, InetAddress address, int port, String publicKey,
                                String version) {
        // Before anything is remembered of it: a link-local IPv6 of the group interface is not
        // an address the guest's en0 can reach, and recording it here is what made the frame go
        // out pinned to it.
        if (groupNetwork() && address instanceof Inet6Address
                && ((Inet6Address) address).isLinkLocalAddress()) {
            RadioLog.log(TAG, "carplay discovery v6 link-local ignored " + address.getHostAddress());
            return;
        }
        discovered = address;
        if (publicKey != null) discoveredKey = publicKey;
        if (version != null) discoveredVersion = version;
        RadioLog.log(TAG, "carplay discovery hit " + instance + " " + address.getHostAddress() + ":"
                + port + (publicKey != null ? " pk=" + publicKey.substring(0, 16) + "…" : " no pk")
                + (route != null ? " (already published)" : ""));
        if (current != this) return;
        // An endpoint that is already published still needs the frame when this link has not had
        // one: otherwise a car that repeated its message, or a link rebuilt after the car lost
        // power, is answered with nothing at all.
        if (route != null) {
            // The endpoint is already published. Whether a frame is still due is the car's own
            // network message's call (armInject), not this second sighting of the record.
            if (wantInject) onCarSpoke();
            return;
        }
        if (ownNetwork && address instanceof Inet6Address) return;
        if (link == null || !AccessoryRoute.onLink(link, address)) return;
        final Network held = network;
        final LinkProperties links = link;
        worker.execute(() -> {
            AccessoryRoute published;
            try {
                published = new AccessoryRoute(home, held, links, address, ANY_PORT);
            } catch (IOException | RuntimeException e) {
                return;
            }
            main.post(() -> {
                if (current == this && route == null) {
                    route = published;
                    // The box's access point often hands out no default router at all; a link whose
                    // gateway is 0.0.0.0 is one the guest's CarPlay side never starts on.
                    if (link != null) publishLink(link, address);
                    // The frame is still due on this link. Clearing the flag before asking made
                    // onCarSpoke() return on its own first line, so the session ended with the
                    // endpoint published and nothing spoken - and it did so on every fresh join,
                    // because the record answers a second or two behind the network message and
                    // the boxes do not speak again after it. Injection only ever happened when an
                    // earlier round had already published the route, which is the "(already
                    // published)" path above. The header it uses is the car's own 0x5703 frame
                    // with its number stepped once, so it is the next number the car would have
                    // used, not a stale one.
                    onCarSpoke();
                } else {
                    published.close();
                }
            });
        });
    }

    // Called right after one of the car's own frames has been read off the link, which is the
    // only moment a frame this port speaks can carry the next sequence number: the header is the
    // one just received, and the car is not going to speak again for several seconds. Injecting
    // on discovery instead - as this did - picks a header from whenever the car last spoke, and
    // by then its number has moved on; the guest treats that as a repeat and says nothing.
    // files/carplay-guest-joins: leave the association to the guest instead of making it here.
    //
    // wifid only records a network it joined itself, and that list of known networks is what
    // APConnectivityHelperCopyCurrentWiFiNetworkInfo reads before an AirPlay browse may start. A
    // join made by this port leaves the guest associated on paper with nothing in that list, and
    // airplayd gives up with -72205 without ever asking for _airplay - which is what every round
    // against the box showed. With the file present the join is the guest's: it stages the
    // credentials it was handed over the car link, the Wi-Fi host link carries kCmdJoin back to
    // this port, and this port performs the join the guest asked for.
    static boolean guestJoins() {
        File dir = homeDir;
        if (dir == null) return false;
        try {
            return new File(dir, "carplay-guest-joins").exists();
        } catch (RuntimeException gone) {
            return false;
        }
    }

    // The car named its network and the join is the guest's to make: arm the start session for
    // the link that join will bring up.
    static void armOnGuestJoin() {
        armOnJoin = true;
        RadioLog.log(TAG, "carplay waiting for the guest to join the car's network");
    }

    static void onCarSpoke() {
        AccessoryJoin join = current;
        if (join == null || !wantInject || join.startInjected) return;
        final InetAddress where = discovered;
        if (where == null) return;
        final int want = join.port > 0 ? join.port : 7000;
        join.main.postDelayed(() -> {
            if (current == join) join.injectStart(where, want);
        }, 60);
    }

    // A new link is a new session on the car's side: it identifies itself again and names its
    // network again, so the frame this port speaks has to be spoken on this link too. Without this
    // the "one frame per join" flag stays spent, and a car that was power-cycled - or a phone whose
    // first attempt came too early - is never offered one. The joined network is kept: the car's
    // own message repeats the same name, and leaving would tear down the session being served.
    static void onNewLink() {
        AccessoryJoin join = current;
        if (join == null) return;
        join.startInjected = false;
        // Nothing is spoken on a fresh link until the car has named its network on it (0x5703,
        // see AccessoryStart.wifi). A start session sent before the guest has finished
        // identifying is one it reads against a half-built session, and the next round opens
        // with the guest identifying again and the car never answering - carkitd then records
        // CARBluetoothWirelessIAPProfileConnectionSuccess = 0 for that link.
        wantInject = false;
        // Look again on this link: a box that was power-cycled may answer on another address, and
        // its record is where the public key of a receiver that has one comes from.
        join.discovery.close();
        if (join.network != null) join.discovery.start(join.network);
    }

    // Arm the start session for a link whose car has just named its network. Only AccessoryStart
    // calls this, right where 0x5703 was read, so the frame can never lead the identification.
    static void armInject() {
        AccessoryJoin join = current;
        if (join == null || join.startInjected) return;
        if (!join.injectWanted() || AccessoryStart.declaresStartSession()) return;
        wantInject = true;
        // The car has just named its network, and its address is the head of its own access point -
        // no record is needed to know where it listens. Waiting for the mDNS answer costs seconds,
        // and the browser this frame is meant to satisfy opens a forty-second window that may
        // already be running: measured on the box, the record arrived thirteen seconds after the
        // gateway was known and the frame landed just after the window closed. Speak it now when
        // nothing is published yet; the record still gets its own chance below.
        if (join.route == null && discovered == null) join.gateway();
    }

    // A file in the panel's own directory turns the spoken start session off without a rebuild.
    // The path an iPhone takes is "say nothing, find the receiver by mDNS", so the two are one
    // flag apart: create files/carplay-no-inject and the port speaks only what the car spoke.
    private boolean injectWanted() {
        if (!INJECT_START) return false;
        try {
            return !new java.io.File(home, "carplay-no-inject").exists();
        } catch (RuntimeException gone) {
            return true;
        }
    }

    // The public key this port speaks for a receiver that publishes none - the older dongles,
    // which are legacy AirPlay and carry no "pk" in their record.
    //
    // It has to be the same key every time. A receiver is one device with one identity, so a
    // value generated per join makes this port a different device on every link: the guest keeps
    // the key it was handed, and the next round is a stranger holding a well-formed point. It is
    // generated once and kept in the panel's own directory, so every round and every restart
    // speaks the same 32 bytes.
    private String receiverKey() {
        String hex = keepHex(new File(home, "carplay-pk"));
        final boolean generated = hex == null;
        if (generated) {
            hex = AccessoryStartSession.identity();
            try (java.io.FileOutputStream out =
                         new java.io.FileOutputStream(new File(home, "carplay-pk"))) {
                out.write(hex.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            } catch (IOException | RuntimeException unwritable) {
                // Read-only directory: still speak the key, it is just not remembered.
            }
        }
        RadioLog.log(TAG, "carplay receiver key " + hex.substring(0, 16) + "… "
                + (generated ? "generated" : "kept"));
        return hex;
    }

    // A stored 64-hex-character key, or null when the file is absent, the wrong length, or has
    // anything in it that is not a hex digit.
    private static String keepHex(File file) {
        try {
            if (!file.isFile()) return null;
            String text = new String(java.nio.file.Files.readAllBytes(file.toPath()),
                    java.nio.charset.StandardCharsets.UTF_8).trim();
            if (text.length() != 64) return null;
            for (int i = 0; i < 64; ++i) {
                if (Character.digit(text.charAt(i), 16) < 0) return null;
            }
            return text;
        } catch (IOException | RuntimeException unreadable) {
            return null;
        }
    }

    // The message the box never sent. The guest holds the network and the receiver is published,
    // but an accessory that spoke only 0x5703 named no address, and iOS will not look for one by
    // itself: it waits for 0x4301 CarPlayStartSession, which is what the modern head units send
    // and what makes airplayd dial. Spoken on the car's own link, once per join.
    private void injectStart(InetAddress address, int port) {
        if (!injectWanted() || startInjected || address == null || port <= 0) return;
        if (current != this) return;
        if (groupNetwork() && address instanceof Inet6Address
                && ((Inet6Address) address).isLinkLocalAddress()) {
            RadioLog.log(TAG, "carplay start not injected with v6 link-local " + address.getHostAddress());
            return;
        }
        // A car that lists the start session in its own identification sends it itself - DiPlay
        // does, in the same second this port joined - and a second one asks for the same session
        // twice. Only the boxes that never name one need it spoken for them.
        if (AccessoryStart.declaresStartSession()) return;
        // No passphrase: the guest already holds this network, and a wrong key would only
        // make it try to join again.
        // On the car's own 0x5703 frame when one has been seen: its header, its lengths and the
        // three unknown bytes at its end are then the car's, and only the message id and the
        // payload differ. Built from scratch only for a car whose network arrived some other way.
        final String carMac = Radio.peerAddress();
        final String publicKey = discoveredKey != null ? discoveredKey : receiverKey();
        final String receiverVersion = discoveredVersion;
        final int security = AccessoryStart.wifiSecurity();
        byte[] frame = AccessoryStartSession.rebuild(AccessoryStart.wifiTemplate(), ssid, psk,
                channel, address.getHostAddress(), port, carMac, publicKey, security,
                receiverVersion);
        if (frame == null)
            frame = AccessoryStartSession.build(AccessoryStart.header(), ssid, psk, channel,
                    address.getHostAddress(), port, carMac, publicKey, security, receiverVersion);
        if (frame == null) {
            startInjected = true;
            return;
        }
        if (Radio.injectToGuest(frame)) {
            startInjected = true;
            wantInject = false;
            RadioLog.log(TAG, "carplay start session injected " + address.getHostAddress() + ":" + port
                    + " ok");
            return;
        }
        // The link is not up yet. The multiplexor the guest reads iAP2 from is created when its
        // own SDP answer to the car arrives, and the endpoint from the discovery record is
        // published before that - by about five seconds on this phone. Giving up there loses the
        // one message that starts the session, so the frame waits for the link instead.
        if (++injectTries <= 20) {
            if (injectTries == 1) RadioLog.log(TAG, "carplay start session waiting for the link");
            main.postDelayed(() -> injectStart(address, port), 500);
        } else {
            RadioLog.log(TAG, "carplay start session injected " + address.getHostAddress() + ":" + port
                    + " failed: the link never came up");
        }
    }

    @Override public void removed(String instance) {
        // The endpoint went away: the route stays until the network does, so a poll interval
        // does not tear the session down and set it up again.
    }

    // The IPv4 address and prefix of the group this phone joined as a Wi-Fi Direct client, and the
    // car's own address on it; null until such a group is joined.
    static byte[] groupIpv4Of() {
        AccessoryJoin join = current;
        return join == null ? null : join.groupIpv4;
    }

    static int groupPrefixOf() {
        AccessoryJoin join = current;
        return join == null ? 0 : join.groupPrefix;
    }

    static InetAddress groupOwnerOf() {
        AccessoryJoin join = current;
        return join == null ? null : join.groupOwner;
    }

    private static int indexOf(String iface) {
        try {
            java.net.NetworkInterface nic = java.net.NetworkInterface.getByName(iface);
            return nic == null ? 0 : nic.getIndex();
        } catch (java.io.IOException | RuntimeException none) {
            return 0;
        }
    }

    private static int prefixOf(String iface) {
        try {
            for (java.net.NetworkInterface nic : java.util.Collections.list(
                    java.net.NetworkInterface.getNetworkInterfaces())) {
                if (nic.getName() == null || !nic.getName().equals(iface)) continue;
                for (java.net.InterfaceAddress address : nic.getInterfaceAddresses()) {
                    if (address.getAddress() instanceof Inet4Address) return address.getNetworkPrefixLength();
                }
            }
        } catch (java.io.IOException | RuntimeException ignored) {
        }
        return 24;
    }

    @Override public void lost(String reason) {
        main.post(() -> {
            if (current != this) return;
            // A DIRECT- name is not given up on the first refusal: the group is tried again as a
            // Wi-Fi Direct client, which is how a phone that refuses the name still gets in.
            if (!p2pStarted && p2pFallback != null && group == null) {
                p2pFallback.run();
                return;
            }
            stop(reason);
        });
    }

    @Override public void failed(String reason) { main.post(() -> { if (current == this) stop(reason); }); }

    // The group this phone was a client of is gone - the car rebuilt it, or the radio dropped it.
    // Everything published for it points at an interface that no longer exists, so the whole join is
    // let go rather than left answering for a link nothing can reach; the next message from the car
    // then starts a fresh one.
    @Override public void groupLost(String reason) {
        main.post(() -> {
            if (current != this) return;
            RadioLog.log(TAG, "carplay p2p left: " + reason);
            group = null;
            stop(reason);
        });
    }
}
