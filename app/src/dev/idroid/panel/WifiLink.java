// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.RouteInfo;
import android.net.TransportInfo;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The client end of ikernel's Wi-Fi link (kernel/hostlink.h): mirrors Android's live
 * Wi-Fi state, nearby scan tables, link properties, security type, and signal metrics
 * into iOS's en0 bridge (kernel/wifi.h), and triggers fresh scans on guest scan
 * requests using public Android SDK APIs. Without location permission Android redacts
 * SSID, BSSID, and scan results, in which case the guest receives the synthetic
 * "Android Wi-Fi" identity.
 */
final class WifiLink {
    private static final int MAGIC = 0x46574449;       // 'IDWF'
    private static final int SCAN_MAGIC = 0x53574449;  // 'IDWS'
    private static final int CMD_MAGIC = 0x43574449;   // 'IDWC'

    private static final int CMD_SCAN = 1;
    // Followed by one join record: wifid is joining a network Android is not on. Upstream's
    // CarPlay leave/approve took 2 and 3 when the two branches met, so this one is 4 - an app
    // built before the merge would read a join as a CarPlay leave.
    private static final int CMD_JOIN = 4;
    private static final int JOIN_MAGIC = 0x4a574449;   // 'IDWJ'
    private static final int JOIN_BYTES = 120;

    private static final int MAX_SCAN_RESULTS = 64;
    private static final int MAX_SCAN_IE_BYTES = 512;
    private static final int SCAN_ENTRY_BYTES = 564;
    private static final int COMMAND_BYTES = 16;

    private static final byte[] FALLBACK_SSID = "Android Wi-Fi".getBytes(StandardCharsets.UTF_8);
    private static final byte[] FALLBACK_BSSID = {0x02, (byte) 0xd2, 0x7a, 0x00, 0x00, 0x02};

    // The link this port published for en0, kept past the object that published it. Android cannot
    // be asked about the car's network: a car access point has no upstream, so it never becomes the
    // default network, and a report built from Android's own state names whatever the phone is
    // really on - while en0 holds the car's address. The guest then believes it is somewhere else,
    // and an accessory that named this network is one it never dials. Kept here so a report taken
    // after the join has been torn down still describes the link the kernel is still using.
    private static volatile String carSsidKept;
    private static volatile byte[] carIpKept;
    private static volatile byte[] carMaskKept;
    private static volatile byte[] carGwKept;
    private static volatile byte carSecurityKept = 0;  // SEC_UNKNOWN, declared below

    static void rememberCar(String ssid, byte[] ip, int prefix, byte[] gw, byte security) {
        if (ssid == null || ssid.isEmpty() || ip == null || ip.length != 4) return;
        final int bits = prefix <= 0 ? 0 : (int) (0xffffffffL << (32 - Math.min(32, prefix)));
        carIpKept = ip.clone();
        carMaskKept = new byte[]{(byte) (bits >>> 24), (byte) (bits >>> 16), (byte) (bits >>> 8), (byte) bits};
        carGwKept = gw != null && gw.length == 4 ? gw.clone() : new byte[4];
        carSecurityKept = security;
        carSsidKept = ssid;
        // The guest reads this report, and the session that published the link can be gone by the
        // next time it asks. Re-send now, while the join is still here to describe.
        refresh();
    }

    static void forgetCar() {
        carSsidKept = null;
        carIpKept = null;
        carMaskKept = null;
        carGwKept = null;
        carSecurityKept = SEC_UNKNOWN;
    }

    static final byte SEC_UNKNOWN = 0;
    static final byte SEC_OPEN = 1;
    static final byte SEC_WEP = 2;
    static final byte SEC_WPA2_PSK = 3;
    static final byte SEC_WPA3_SAE = 4;
    static final byte SEC_EAP = 5;

    private static final class NetEntry {
        NetworkCapabilities caps;
        LinkProperties props;
    }

    private static volatile WifiLink instance;

    private final Context app;
    // Reads the stream on its own thread; the join it may carry is ConnectivityManager work.
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Object lock = new Object();
    private final LinkedHashMap<Network, NetEntry> wifiNetworks = new LinkedHashMap<>();
    // Callbacks can arrive before the initial active-network query returns.
    // Only a committed update or a loss supersedes the seed. A callback
    // still waiting for Android has no replacement snapshot to publish.
    private HashSet<Network> observedDuringSeed = new HashSet<>();
    private byte[] last;
    private byte[] lastScans;
    private boolean fresh;
    private boolean freshScans;
    private int reportSeq, scanSeq;
    private LocalSocket socket;
    private boolean started = true;
    private int pokeGen;
    private Thread worker;
    private ConnectivityManager.NetworkCallback networkCallback;
    private BroadcastReceiver receiver;

    private WifiLink(Context c) {
        app = c;
    }

    static File socketPath(Context c) {
        return new File(Kernel.home(c), "wifi.sock");
    }

    static void start(Context c) {
        // The privileged Wi-Fi backend is an iOS feature; Mac keeps the standard Android
        // APIs and the location-permission path so switching guests does not silently
        // activate a backend the Mac settings cannot inspect.
        boolean ios = Device.current(c).ios();
        Context app = c.getApplicationContext();
        WifiLink link;
        synchronized (WifiLink.class) {
            if (ios) HostPrivilege.onWifiLinkStarted(c);
            if (instance != null) return;
            instance = link = new WifiLink(app);
        }
        link.begin();
    }

    /** Wakes any reconnect backoff immediately when a new ikernel process starts. */
    static void poke() {
        WifiLink cur = instance;
        if (cur == null) return;
        synchronized (cur.lock) {
            cur.pokeGen++;
            cur.lock.notifyAll();
        }
    }

    static void stop() {
        WifiLink link;
        synchronized (WifiLink.class) {
            // Unregistering cannot recall callbacks already in flight. Their
            // receiver, cached packets and socket belong to this session only.
            link = instance;
            instance = null;
            if (link != null) {
                synchronized (link.lock) {
                    link.started = false;
                    link.lock.notifyAll();
                }
            }
            HostPrivilege.onWifiLinkStopped();
        }
        if (link != null) link.shutdown();
    }

    /** Nudges the link to re-send when Android's default IPv4 route changes (e.g. VPN or cellular). */
    static void refresh() {
        WifiLink cur = instance;
        if (cur != null) cur.publish();
    }

    private void begin() {
        boolean cancelled;
        ConnectivityManager cm = app.getSystemService(ConnectivityManager.class);
        if (cm != null) {
            NetworkRequest req = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build();
            ConnectivityManager.NetworkCallback cb = createNetworkCallback(cm);
            try {
                cm.registerNetworkCallback(req, cb);
                synchronized (lock) {
                    cancelled = !started;
                    if (!cancelled) networkCallback = cb;
                }
                if (cancelled) {
                    cm.unregisterNetworkCallback(cb);
                    return;
                }
            } catch (SecurityException ignored) {
            }

            // Seed initial snapshot from the current active network if it is non-VPN Wi-Fi.
            try {
                Network cur = cm.getActiveNetwork();
                if (cur != null) {
                    NetworkCapabilities caps = cm.getNetworkCapabilities(cur);
                    if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) {
                        LinkProperties props = cm.getLinkProperties(cur);
                        synchronized (lock) {
                            if (started && !observedDuringSeed.contains(cur)) {
                                NetEntry e = new NetEntry();
                                e.caps = caps;
                                e.props = props;
                                wifiNetworks.put(cur, e);
                            }
                        }
                    }
                }
            } catch (SecurityException ignored) {
            }
        }

        synchronized (lock) {
            observedDuringSeed = null;
            if (!started) return;
        }

        BroadcastReceiver r = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (intent != null && WifiManager.SCAN_RESULTS_AVAILABLE_ACTION.equals(intent.getAction())) {
                    publishScans();
                } else {
                    publish();
                }
            }
        };
        IntentFilter filter = new IntentFilter();
        filter.addAction(WifiManager.WIFI_STATE_CHANGED_ACTION);
        filter.addAction(WifiManager.RSSI_CHANGED_ACTION);
        filter.addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION);
        filter.addAction(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION);
        if (Build.VERSION.SDK_INT >= 33)
            app.registerReceiver(r, filter, Context.RECEIVER_NOT_EXPORTED);
        else
            app.registerReceiver(r, filter);

        Thread t = new Thread(this::run, "wifi-link");
        synchronized (lock) {
            cancelled = !started;
            if (!cancelled) {
                receiver = r;
                worker = t;
            }
        }
        if (cancelled) {
            app.unregisterReceiver(r);
            return;
        }

        // Publish the primary Wi-Fi state and start the worker before querying scan results
        // so ikernel's initial wifi::wait_for_report() receives the link state right away.
        publish();
        t.start();
        publishScans();
    }

    private void shutdown() {
        ConnectivityManager.NetworkCallback cb;
        BroadcastReceiver r;
        LocalSocket s;
        Thread t;
        synchronized (lock) {
            fresh = false;
            freshScans = false;
            wifiNetworks.clear();
            cb = networkCallback;
            networkCallback = null;
            r = receiver;
            receiver = null;
            s = socket;
            socket = null;
            t = worker;
            worker = null;
            lock.notifyAll();
        }
        ConnectivityManager cm = app.getSystemService(ConnectivityManager.class);
        if (cm != null && cb != null) {
            try {
                cm.unregisterNetworkCallback(cb);
            } catch (IllegalArgumentException ignored) {
            }
        }
        if (r != null) {
            try {
                app.unregisterReceiver(r);
            } catch (IllegalArgumentException ignored) {
            }
        }
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
        if (t != null) t.interrupt();
    }

    private ConnectivityManager.NetworkCallback createNetworkCallback(ConnectivityManager cm) {
        if (Build.VERSION.SDK_INT >= 31) {
            return new ConnectivityManager.NetworkCallback(
                    ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO) {
                @Override
                public void onAvailable(Network network) {
                    onWifiAvailable(cm, network);
                }

                @Override
                public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                    onWifiCapabilitiesChanged(cm, network, caps);
                }

                @Override
                public void onLinkPropertiesChanged(Network network, LinkProperties props) {
                    onWifiLinkPropertiesChanged(cm, network, props);
                }

                @Override
                public void onLost(Network network) {
                    onWifiLost(network);
                }
            };
        }
        return new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network network) {
                onWifiAvailable(cm, network);
            }

            @Override
            public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                onWifiCapabilitiesChanged(cm, network, caps);
            }

            @Override
            public void onLinkPropertiesChanged(Network network, LinkProperties props) {
                onWifiLinkPropertiesChanged(cm, network, props);
            }

            @Override
            public void onLost(Network network) {
                onWifiLost(network);
            }
        };
    }

    private void onWifiAvailable(ConnectivityManager cm, Network network) {
        synchronized (lock) {
            if (!started) return;
        }
        NetworkCapabilities caps = null;
        LinkProperties props = null;
        try {
            caps = cm.getNetworkCapabilities(network);
            props = cm.getLinkProperties(network);
        } catch (SecurityException ignored) {
        }
        synchronized (lock) {
            if (!started) return;
            if (observedDuringSeed != null) observedDuringSeed.add(network);
            NetEntry e = wifiNetworks.remove(network);
            if (e == null) e = new NetEntry();
            if (caps != null) e.caps = caps;
            if (props != null) e.props = props;
            wifiNetworks.put(network, e);
        }
        publish();
    }

    private void onWifiCapabilitiesChanged(ConnectivityManager cm, Network network, NetworkCapabilities caps) {
        boolean needProps;
        synchronized (lock) {
            if (!started) return;
            NetEntry cur = wifiNetworks.get(network);
            needProps = cur == null || cur.props == null;
        }
        LinkProperties fetchedProps = null;
        if (needProps) {
            try {
                fetchedProps = cm.getLinkProperties(network);
            } catch (SecurityException ignored) {
            }
        }
        synchronized (lock) {
            if (!started) return;
            if (observedDuringSeed != null) observedDuringSeed.add(network);
            NetEntry e = wifiNetworks.remove(network);
            if (e == null) e = new NetEntry();
            e.caps = caps;
            if (e.props == null && fetchedProps != null) e.props = fetchedProps;
            wifiNetworks.put(network, e);
        }
        publish();
    }

    private void onWifiLinkPropertiesChanged(ConnectivityManager cm, Network network, LinkProperties props) {
        boolean needCaps;
        synchronized (lock) {
            if (!started) return;
            NetEntry cur = wifiNetworks.get(network);
            needCaps = cur == null || cur.caps == null;
        }
        NetworkCapabilities fetchedCaps = null;
        if (needCaps) {
            try {
                fetchedCaps = cm.getNetworkCapabilities(network);
            } catch (SecurityException ignored) {
            }
        }
        synchronized (lock) {
            if (!started) return;
            if (observedDuringSeed != null) observedDuringSeed.add(network);
            NetEntry e = wifiNetworks.remove(network);
            if (e == null) e = new NetEntry();
            e.props = props;
            if (e.caps == null && fetchedCaps != null) e.caps = fetchedCaps;
            wifiNetworks.put(network, e);
        }
        publish();
    }

    private void onWifiLost(Network network) {
        synchronized (lock) {
            if (!started) return;
            if (observedDuringSeed != null) observedDuringSeed.add(network);
            if (wifiNetworks.remove(network) == null) return;
        }
        publish();
    }

    private NetEntry selectActiveWifiLocked(Network active) {
        if (wifiNetworks.isEmpty()) return null;
        if (active != null) {
            NetEntry e = wifiNetworks.get(active);
            if (e != null && e.caps != null && e.caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))
                return e;
        }
        List<Map.Entry<Network, NetEntry>> entries = new ArrayList<>(wifiNetworks.entrySet());
        NetEntry fallback = null;
        for (int i = entries.size() - 1; i >= 0; i--) {
            NetEntry e = entries.get(i).getValue();
            if (e == null || e.caps == null || !e.caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))
                continue;
            if (e.caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
                return e;
            if (fallback == null) fallback = e;
        }
        return fallback;
    }

    @SuppressWarnings("deprecation")
    private WifiInfo currentWifiInfo(NetworkCapabilities caps) {
        if (useHostPrivilege()) {
            WifiInfo priv = HostPrivilege.getPrivilegedConnectionInfo();
            if (priv != null) return priv;
        }
        WifiInfo fromCaps = null;
        if (Build.VERSION.SDK_INT >= 29 && caps != null) {
            TransportInfo ti = caps.getTransportInfo();
            if (ti instanceof WifiInfo) fromCaps = (WifiInfo) ti;
        }
        // A callback registered before location permission was granted keeps a redacted
        // WifiInfo in its capabilities. Query WifiManager live so a later grant plus
        // WifiLink.refresh() can still report the real SSID.
        if (fromCaps != null) {
            String ssid = fromCaps.getSSID();
            if (ssid != null && !ssid.isEmpty() && !"<unknown ssid>".equals(ssid))
                return fromCaps;
        }
        WifiManager wm = app.getSystemService(WifiManager.class);
        if (wm != null) {
            try {
                WifiInfo fresh = wm.getConnectionInfo();
                if (fresh != null) return fresh;
            } catch (SecurityException ignored) {
            }
        }
        return fromCaps;
    }

    private static byte mapSecurityType(WifiInfo info) {
        if (info == null || Build.VERSION.SDK_INT < 31) return SEC_UNKNOWN;
        switch (info.getCurrentSecurityType()) {
            case WifiInfo.SECURITY_TYPE_OPEN:
            case WifiInfo.SECURITY_TYPE_OWE:
                return SEC_OPEN;
            case WifiInfo.SECURITY_TYPE_WEP:
                return SEC_WEP;
            case WifiInfo.SECURITY_TYPE_PSK:
                return SEC_WPA2_PSK;
            case WifiInfo.SECURITY_TYPE_SAE:
                return SEC_WPA3_SAE;
            case WifiInfo.SECURITY_TYPE_EAP:
            case WifiInfo.SECURITY_TYPE_EAP_WPA3_ENTERPRISE:
            case WifiInfo.SECURITY_TYPE_EAP_WPA3_ENTERPRISE_192_BIT:
            case WifiInfo.SECURITY_TYPE_PASSPOINT_R1_R2:
            case WifiInfo.SECURITY_TYPE_PASSPOINT_R3:
                return SEC_EAP;
            default:
                return SEC_UNKNOWN;
        }
    }

    private void publish() {
        // A refresh and a network callback can finish in reverse order.
        // Never hold the state lock while querying the Android services.
        final int seq;
        synchronized (lock) {
            if (!started) return;
            seq = ++reportSeq;
        }
        ConnectivityManager cm = app.getSystemService(ConnectivityManager.class);
        WifiManager wm = app.getSystemService(WifiManager.class);
        boolean powered = false;
        if (wm != null) {
            try {
                powered = wm.isWifiEnabled();
            } catch (SecurityException ignored) {
            }
        }
        Network active = null;
        if (cm != null) {
            try {
                active = cm.getActiveNetwork();
            } catch (SecurityException ignored) {
            }
        }
        NetworkCapabilities caps = null;
        LinkProperties props = null;
        synchronized (lock) {
            if (!started) return;
            NetEntry chosen = selectActiveWifiLocked(active);
            if (chosen != null) {
                caps = chosen.caps;
                props = chosen.props;
            }
        }
        boolean associated = caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
        if (associated) powered = true;

        int rssi = -52;
        int freq = 5180;
        int speed = 866;
        byte security = SEC_UNKNOWN;
        byte[] ssidBytes = FALLBACK_SSID;
        byte[] bssidBytes = FALLBACK_BSSID;

        // A head unit's own network stands in for the phone's while iOS is on it: it asked for
        // that network over the car link, and wifid reads the association from this report. A
        // Wi-Fi Direct group is the exception (AccessoryJoin.groupNetwork()): it has no way out, so
        // only its name is taken and the address stays the one the phone's traffic really leaves by.
        boolean group = AccessoryJoin.groupNetwork();
        LinkProperties car = group ? null : AccessoryJoin.linkOf();
        String carSsid = AccessoryJoin.ssidOf();
        // The join may already be gone while en0 still holds the link it published - the car tore
        // the session down, or a repeat of its own message replaced it. The remembered link is the
        // truth then: falling back to Android's state here describes the phone's own network, and
        // the guest is told it is somewhere the car is not.
        boolean rememberedLink = false;
        if (!group && car == null && carSsid == null && carSsidKept != null) {
            // A remembered link is only worth reporting while an interface still carries it. The
            // box may be off, and Android keeps naming its SSID long after the hotspot is gone;
            // telling the guest it holds a network nobody answers on hides exactly the fault the
            // report exists to show. When nothing carries an address, say so instead.
            final boolean stillThere = !"none".equals(liveText());
            carSsid = carSsidKept;
            associated = stillThere;
            powered = true;
            if (stillThere) {
                security = carSecurityKept;
                ssidBytes = carSsid.getBytes(StandardCharsets.UTF_8);
                if (ssidBytes.length > 32) ssidBytes = FALLBACK_SSID;
            }
            rememberedLink = true;
        }
        if (car != null && carSsid != null) {
            props = car;
            caps = null;
            // Reporting the association is what keeps the guest from making one. wifid reads this
            // report, so a guest told "you are on the car's network" never stages a join of its
            // own - and its list of known networks stays empty, which is exactly what
            // APConnectivityHelperCopyCurrentWiFiNetworkInfo reads before an AirPlay browse can
            // start, so airplayd gives up with -72205 and never asks for _airplay. With the file
            // present the association is left to the guest (the credentials arrive over the car
            // link) and this port only publishes the link en0 carries.
            associated = !guestJoins();
            powered = true;
            security = AccessoryJoin.securityOf();
            ssidBytes = carSsid.getBytes(StandardCharsets.UTF_8);
            if (ssidBytes.length > 32) ssidBytes = FALLBACK_SSID;
        } else if (carSsid != null && (group || AccessoryJoin.groupIpv4Of() != null)) {
            // The name it is reported under is what makes the guest treat this as the car's
            // network, but the address is the one the phone's own traffic leaves by. A guest told
            // it holds an address on a group with no upstream sends its captive check from there,
            // the check never completes, wifid never evaluates the network and every app that asks
            // the system whether it is online says no (Safari and the music app stall, while their
            // own connections would have worked). The car's endpoint is pinned separately, so it
            // does not need this address to be reachable.
            LinkProperties own = ownLink(cm, active);
            if (own != null) props = own;
            caps = null;
            associated = true;
            powered = true;
            security = AccessoryJoin.securityOf();
            ssidBytes = carSsid.getBytes(StandardCharsets.UTF_8);
            if (ssidBytes.length > 32) ssidBytes = FALLBACK_SSID;
        }

        // On the head unit's network there is no WifiInfo for it to describe: the link
        // properties above are the truth, and the phone's own network must not overwrite them.
        WifiInfo info = carSsid == null ? currentWifiInfo(caps) : null;
        if (info != null) {
            int r = info.getRssi();
            if (r > -120 && r < 0) rssi = r;
            int f = info.getFrequency();
            if (f >= 2400 && f <= 7200) freq = f;
            int s = Build.VERSION.SDK_INT >= 29 ? info.getTxLinkSpeedMbps() : info.getLinkSpeed();
            if (s <= 0) s = info.getLinkSpeed();
            if (s > 0) speed = s;
            security = mapSecurityType(info);
            String rawSsid = info.getSSID();
            if (rawSsid != null && !rawSsid.isEmpty() && !"<unknown ssid>".equals(rawSsid)) {
                if (rawSsid.length() >= 2 && rawSsid.startsWith("\"") && rawSsid.endsWith("\"")) {
                    rawSsid = rawSsid.substring(1, rawSsid.length() - 1);
                }
                if (!rawSsid.isEmpty()) {
                    byte[] utf8 = rawSsid.getBytes(StandardCharsets.UTF_8);
                    if (utf8.length <= 32) ssidBytes = utf8;
                }
            }
            byte[] parsedBssid = parseMac(info.getBSSID());
            if (parsedBssid != null) bssidBytes = parsedBssid;
        }

        byte[] ip4 = new byte[4];
        byte[] mask4 = new byte[4];
        byte[] gw4 = new byte[4];
        if (associated && props != null) {
            for (LinkAddress la : props.getLinkAddresses()) {
                InetAddress addr = la.getAddress();
                if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                    ip4 = addr.getAddress();
                    int prefix = Math.max(0, Math.min(32, la.getPrefixLength()));
                    int m = prefix == 0 ? 0 : (int) (0xffffffffL << (32 - prefix));
                    mask4[0] = (byte) ((m >>> 24) & 0xff);
                    mask4[1] = (byte) ((m >>> 16) & 0xff);
                    mask4[2] = (byte) ((m >>> 8) & 0xff);
                    mask4[3] = (byte) (m & 0xff);
                    break;
                }
            }
            for (RouteInfo ri : props.getRoutes()) {
                InetAddress gw = ri.getGateway();
                if (ri.isDefaultRoute() && gw instanceof Inet4Address) {
                    gw4 = gw.getAddress();
                    break;
                }
            }
        }
        // A car access point hands out no default route, so the link above usually carries none and
        // the gateway reads 0.0.0.0 - which publishLink() already replaces with the car's own
        // address for en0, because a guest holding a link whose gateway is nothing never starts its
        // CarPlay side. That fix never reached this report, and the report is what wifid reads: the
        // same 0.0.0.0 went to the guest while en0 knew better. The remembered link carries the
        // address the car was reached by, so it fills both fields in.
        // en0 and this report are two separate paths, and they must not disagree: the guest dials
        // the address it is told about, and a session that never starts is usually these two
        // naming different links. What publishLink() handed the kernel is what the guest is told,
        // whatever Android's own view of the Wi-Fi is - so the address, the mask and the gateway
        // come from there whenever the car's network is the one being described.
        if (carSsid != null && !group && carIpKept != null && carMaskKept != null) {
            ip4 = carIpKept.clone();
            mask4 = carMaskKept.clone();
            if (carGwKept != null) gw4 = carGwKept.clone();
        }

        // 88-byte little-endian record: u32 'IDWF' + wifi::Report (84 bytes).
        ByteBuffer b = ByteBuffer.allocate(88).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(MAGIC);
        b.putInt(powered ? 1 : 0);
        b.putInt(associated ? 1 : 0);
        b.putInt(rssi);
        b.putInt(freq);
        b.putInt(speed);
        b.put(ip4);    // network byte order
        b.put(mask4);  // network byte order
        b.put(gw4);    // network byte order
        int slen = associated ? Math.min(ssidBytes.length, 32) : 0;
        b.putInt(slen);
        byte[] ssidField = new byte[32];
        if (slen > 0) System.arraycopy(ssidBytes, 0, ssidField, 0, slen);
        b.put(ssidField);
        b.put(bssidBytes, 0, 6);
        b.put(associated ? security : SEC_UNKNOWN);
        b.put((byte) 0);  // reserved0
        // The last two words are upstream's carplay_peer and carplay_session. This fork's panel
        // joins the head unit's network on its own iAP2 path and never asks the kernel to approve
        // a session, so both stay zero and the kernel's approval protocol never starts.
        b.putInt(0);
        b.putInt(0);

        // What the guest is actually being told. A session that never starts is usually this line
        // disagreeing with the kernel's own "en0 is ...", so both are worth one line each.
        if (carSsid != null) {
            RadioLog.log("iDroidBLE", "carplay report: ssid=" + carSsid + " ip=" + ipText(ip4)
                    + " gw=" + ipText(gw4) + " kept=" + rememberedLink + " group=" + group
                    + " assoc=" + associated + " live=" + liveText());
        }

        synchronized (lock) {
            if (!started || reportSeq != seq) return;
            last = b.array();
            fresh = true;
            lock.notifyAll();
        }
    }

    // Every interface that carries an IPv4 and is not the phone's own mobile link or a tunnel. This
    // is what answers "is the car's network really there" - Android's own state keeps naming a
    // hotspot that has already gone off.
    private static String liveText() {
        StringBuilder text = new StringBuilder();
        try {
            java.util.Enumeration<java.net.NetworkInterface> all =
                    java.net.NetworkInterface.getNetworkInterfaces();
            while (all != null && all.hasMoreElements()) {
                java.net.NetworkInterface iface = all.nextElement();
                if (!iface.isUp() || iface.isLoopback()) continue;
                String name = iface.getName();
                if (name == null || name.startsWith("rmnet") || name.startsWith("dummy")
                        || name.startsWith("tun") || name.startsWith("ip6tnl")) continue;
                for (java.net.InterfaceAddress address : iface.getInterfaceAddresses()) {
                    if (!(address.getAddress() instanceof Inet4Address)) continue;
                    if (text.length() > 0) text.append(',');
                    text.append(name).append(':').append(address.getAddress().getHostAddress());
                }
            }
        } catch (Exception ignored) {
        }
        return text.length() == 0 ? "none" : text.toString();
    }

    private static String ipText(byte[] raw) {
        if (raw == null || raw.length != 4) return "-";
        return (raw[0] & 255) + "." + (raw[1] & 255) + "." + (raw[2] & 255) + "." + (raw[3] & 255);
    }

    // files/carplay-guest-joins: leave the association to the guest instead of reporting one.
    // Read every sample, so the two behaviours can be compared without a rebuild.
    private boolean guestJoins() {
        try {
            return app != null && new File(Kernel.home(app), "carplay-guest-joins").exists();
        } catch (RuntimeException gone) {
            return false;
        }
    }

    // The link the phone's own traffic leaves by: the default network, whatever carries it. Null
    // when there is none to read.
    private static LinkProperties ownLink(ConnectivityManager cm, Network active) {
        if (cm == null || active == null) return null;
        try {
            return cm.getLinkProperties(active);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private void publishScansIfStarted() {
        synchronized (lock) {
            if (!started) return;
        }
        publishScans();
    }

    private static byte mapScanCapabilities(String caps) {
        if (caps == null || caps.isEmpty()) return SEC_OPEN;
        String u = caps.toUpperCase(java.util.Locale.ROOT);
        if (u.contains("SAE")) return SEC_WPA3_SAE;
        if (u.contains("EAP")) return SEC_EAP;
        if (u.contains("OWE")) return SEC_OPEN;
        if (u.contains("PSK") || u.contains("WPA2") || u.contains("WPA"))
            return SEC_WPA2_PSK;
        if (u.contains("WEP")) return SEC_WEP;
        return SEC_OPEN;
    }

    private static int packScanIes(ScanResult sr, byte[] dst) {
        if (Build.VERSION.SDK_INT < 30 || sr == null) return 0;
        List<ScanResult.InformationElement> elems;
        try {
            elems = sr.getInformationElements();
        } catch (RuntimeException e) {
            return 0;
        }
        if (elems == null || elems.isEmpty()) return 0;
        int pos = 0;
        for (ScanResult.InformationElement ie : elems) {
            if (ie == null) continue;
            int id = ie.getId();
            if (id < 0 || id > 255) continue;
            ByteBuffer bb = ie.getBytes();
            if (bb == null) continue;
            int payloadLen = bb.remaining();
            if (payloadLen < 0) continue;
            boolean hasExt = (id == 255);
            int totalLen = payloadLen + (hasExt ? 1 : 0);
            if (totalLen > 255) continue;
            if (pos + 2 + totalLen > dst.length) break;
            dst[pos++] = (byte) id;
            dst[pos++] = (byte) totalLen;
            if (hasExt) {
                dst[pos++] = (byte) ie.getIdExt();
            }
            bb.get(dst, pos, payloadLen);
            pos += payloadLen;
        }
        return pos;
    }

    // The information elements a head unit's own network would carry: its name, the rates every
    // 2.4 GHz access point advertises, the channel it is on, and WPA2-PSK. wifid reads them into
    // the association's record; a network without them is one it does not go on to evaluate.
    private static int packHeldIes(byte[] ssid, byte[] dst) {
        int pos = 0;
        if (pos + 2 + ssid.length > dst.length) return 0;
        dst[pos++] = 0;  // SSID
        dst[pos++] = (byte) ssid.length;
        System.arraycopy(ssid, 0, dst, pos, ssid.length);
        pos += ssid.length;
        final byte[] rates = {(byte) 0x82, (byte) 0x84, (byte) 0x8b, (byte) 0x96,
                              (byte) 0x0c, (byte) 0x12, (byte) 0x18, (byte) 0x24};
        if (pos + 2 + rates.length > dst.length) return pos;
        dst[pos++] = 1;  // Supported rates
        dst[pos++] = (byte) rates.length;
        System.arraycopy(rates, 0, dst, pos, rates.length);
        pos += rates.length;
        if (pos + 3 > dst.length) return pos;
        dst[pos++] = 3;  // DS parameter set: channel 6
        dst[pos++] = 1;
        dst[pos++] = 6;
        final byte[] rsn = {0x01, 0x00,                    // version 1
                            0x00, 0x0f, (byte) 0xac, 0x04,  // group cipher: CCMP
                            0x01, 0x00, 0x00, 0x0f, (byte) 0xac, 0x04,  // one pairwise: CCMP
                            0x01, 0x00, 0x00, 0x0f, (byte) 0xac, 0x02,  // one akm: PSK
                            0x00, 0x00};
        if (pos + 2 + rsn.length > dst.length) return pos;
        dst[pos++] = 48;  // RSN
        dst[pos++] = (byte) rsn.length;
        System.arraycopy(rsn, 0, dst, pos, rsn.length);
        return pos + rsn.length;
    }

    @SuppressWarnings("deprecation")
    private void publishScans() {
        final int seq;
        synchronized (lock) {
            if (!started) return;
            seq = ++scanSeq;
        }
        List<ScanResult> raw = useHostPrivilege()
                ? HostPrivilege.getPrivilegedWifiScanResults() : null;
        if (raw == null) {
            WifiManager wm = app.getSystemService(WifiManager.class);
            if (wm != null) {
                try {
                    raw = wm.getScanResults();
                } catch (SecurityException ignored) {
                    raw = null;
                }
            }
        }

        List<ScanResult> filtered = new ArrayList<>();
        if (raw != null) {
            for (ScanResult sr : raw) {
                if (sr == null || sr.frequency < 2400 || sr.frequency > 7200) continue;
                if (sr.SSID == null || sr.SSID.isEmpty()) continue;
                if (sr.SSID.getBytes(StandardCharsets.UTF_8).length > 32) continue;
                filtered.add(sr);
            }
        }
        Collections.sort(filtered, new Comparator<ScanResult>() {
            @Override
            public int compare(ScanResult a, ScanResult b) {
                return Integer.compare(b.level, a.level);
            }
        });
        // A network this app holds for a head unit is not in Android's scan results - a Wi-Fi Direct
        // group is kept off that list - and wifid only evaluates a network it has a scan result for.
        // Without one the association is recorded and never assessed: no reachability check is made,
        // no verdict is stored for it, and every app that asks the system whether it is online is
        // told no while its own connections would have worked. The entry is synthesized from what
        // this app already reports for that network.
        String held = AccessoryJoin.ssidOf();
        byte[] heldSsid = null;
        if (held != null && !held.isEmpty()) {
            byte[] utf8 = held.getBytes(StandardCharsets.UTF_8);
            if (utf8.length > 0 && utf8.length <= 32) heldSsid = utf8;
            for (ScanResult sr : filtered) {
                if (sr.SSID != null && sr.SSID.equals(held)) {
                    heldSsid = null;  // the radio found it: its own entry is the better one
                    break;
                }
            }
        }
        int count = Math.min(filtered.size(),
                MAX_SCAN_RESULTS - (heldSsid != null ? 1 : 0)) + (heldSsid != null ? 1 : 0);

        ByteBuffer b = ByteBuffer.allocate(12 + count * SCAN_ENTRY_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(SCAN_MAGIC);
        b.putInt(seq);
        b.putInt(count);
        byte[] ieBuf = new byte[MAX_SCAN_IE_BYTES];
        byte[] ssidField = new byte[32];
        for (int i = 0; i < count; i++) {
            if (heldSsid != null && i == count - 1) {
                b.putInt(-52);         // level, as the report gives it
                b.putInt(2437);        // frequency: the 2.4 GHz channel a head unit's group uses
                b.putShort((short) 0); // capability synthesized from security
                b.put(SEC_WPA2_PSK);
                b.put((byte) heldSsid.length);
                java.util.Arrays.fill(ssidField, (byte) 0);
                System.arraycopy(heldSsid, 0, ssidField, 0, heldSsid.length);
                b.put(ssidField);
                b.put(FALLBACK_BSSID, 0, 6);
                int ieLen = packHeldIes(heldSsid, ieBuf);
                b.putShort((short) ieLen);
                if (ieLen > 0) b.put(ieBuf, 0, ieLen);
                if (ieLen < MAX_SCAN_IE_BYTES) b.put(new byte[MAX_SCAN_IE_BYTES - ieLen]);
                continue;
            }
            ScanResult sr = filtered.get(i);
            b.putInt(sr.level);
            b.putInt(sr.frequency);
            b.putShort((short) 0);  // capability synthesized from security
            b.put(mapScanCapabilities(sr.capabilities));
            byte[] ssidBytes = sr.SSID.getBytes(StandardCharsets.UTF_8);
            int slen = Math.min(ssidBytes.length, 32);
            b.put((byte) slen);
            java.util.Arrays.fill(ssidField, (byte) 0);
            System.arraycopy(ssidBytes, 0, ssidField, 0, slen);
            b.put(ssidField);
            byte[] bssid = parseMac(sr.BSSID);
            b.put(bssid != null ? bssid : FALLBACK_BSSID, 0, 6);
            int ieLen = packScanIes(sr, ieBuf);
            b.putShort((short) ieLen);
            if (ieLen > 0) b.put(ieBuf, 0, ieLen);
            if (ieLen < MAX_SCAN_IE_BYTES) b.put(new byte[MAX_SCAN_IE_BYTES - ieLen]);
        }

        synchronized (lock) {
            if (!started || scanSeq != seq) return;
            lastScans = b.array();
            freshScans = true;
            lock.notifyAll();
        }
    }

    private static boolean joinOp(byte[] pkt) {
        if (pkt.length < COMMAND_BYTES) return false;
        ByteBuffer b = ByteBuffer.wrap(pkt).order(ByteOrder.LITTLE_ENDIAN);
        if (b.getInt() != CMD_MAGIC) return false;
        b.getInt();  // seq
        return b.getInt() == CMD_JOIN;
    }

    @SuppressWarnings("deprecation")
    private void handleCommand(byte[] pkt, byte[] join) {
        ByteBuffer b = ByteBuffer.wrap(pkt).order(ByteOrder.LITTLE_ENDIAN);
        int magic = b.getInt();
        if (magic != CMD_MAGIC) return;
        b.getInt(); // seq
        int op = b.getInt();
        b.getInt(); // arg: upstream's CarPlay request generation, which this panel never acts on
        // Ops 2 and 3 are upstream's CarPlay leave and approve. This fork's panel never asks the
        // kernel for a CarPlay session, so there is nothing to answer; see CMD_JOIN.
        if (op == CMD_SCAN) {
            boolean startedScan = useHostPrivilege() && HostPrivilege.startWifiScan();
            if (!startedScan) {
                WifiManager wm = app.getSystemService(WifiManager.class);
                if (wm != null) {
                    try {
                        wm.startScan();
                    } catch (SecurityException ignored) {
                    }
                }
            }
            publishScansIfStarted();
        } else if (op == CMD_JOIN && join != null) {
            ByteBuffer j = ByteBuffer.wrap(join).order(ByteOrder.LITTLE_ENDIAN);
            if (j.getInt() != JOIN_MAGIC) return;
            j.getInt(); // seq
            int ssidLen = j.get() & 0xff;
            int pskLen = j.get() & 0xff;
            j.getShort(); // reserved
            if (ssidLen <= 0 || ssidLen > 32 || pskLen > 64) return;
            byte[] ssidBytes = new byte[ssidLen];
            j.get(ssidBytes);
            j.position(j.position() + (32 - ssidLen));
            byte[] pskBytes = new byte[pskLen];
            j.get(pskBytes);
            String ssid = new String(ssidBytes, StandardCharsets.UTF_8);
            String psk = new String(pskBytes, StandardCharsets.UTF_8);
            // The join itself is main-thread work: ConnectivityManager callbacks arrive there.
            main.post(() -> AccessoryJoin.begin(app, ssid, pskLen == 0 ? null : psk));
        }
    }

    private boolean useHostPrivilege() {
        return Device.current(app).ios() && HostPrivilege.isAvailable();
    }

    private static void readFully(InputStream in, byte[] buf) throws IOException {
        int off = 0;
        while (off < buf.length) {
            int n = in.read(buf, off, buf.length - off);
            if (n < 0) throw new EOFException();
            off += n;
        }
    }

    private static byte[] parseMac(String s) {
        if (s == null || "02:00:00:00:00:00".equals(s)) return null;
        String[] parts = s.split(":");
        if (parts.length != 6) return null;
        byte[] out = new byte[6];
        try {
            for (int i = 0; i < 6; i++) out[i] = (byte) Integer.parseInt(parts[i], 16);
        } catch (NumberFormatException e) {
            return null;
        }
        return out;
    }

    private boolean allowDisplayIdentity() {
        try {
            android.location.LocationManager manager = app.getSystemService(android.location.LocationManager.class);
            return manager != null && manager.isLocationEnabled()
                    && app.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)
                    == android.content.pm.PackageManager.PERMISSION_GRANTED;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    // Permission may have changed since a capabilities callback or between
    // caching a report and reattaching the socket. Check on every delivery.
    private byte[] forDelivery(byte[] packet) {
        if (packet.length != 88) return packet;
        ByteBuffer b = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN);
        if (b.getInt(0) != MAGIC || b.getInt(80) == 0 || b.getInt(84) == 0 || allowDisplayIdentity()) return packet;
        byte[] copy = packet.clone();
        java.util.Arrays.fill(copy, 40, 72, (byte) 0);
        ByteBuffer.wrap(copy).order(ByteOrder.LITTLE_ENDIAN).putInt(36, FALLBACK_SSID.length);
        System.arraycopy(FALLBACK_SSID, 0, copy, 40, FALLBACK_SSID.length);
        System.arraycopy(FALLBACK_BSSID, 0, copy, 72, FALLBACK_BSSID.length);
        return copy;
    }

    private void run() {
        int attempt = 0;
        while (true) {
            byte[] packet = null;
            LocalSocket s;
            int seenPoke;
            synchronized (lock) {
                while (started && !fresh && !freshScans) {
                    try {
                        lock.wait();
                    } catch (InterruptedException e) {
                        return;
                    }
                }
                if (!started) return;
                seenPoke = pokeGen;
                if (fresh && last != null) {
                    packet = last;
                    fresh = false;
                } else if (freshScans && lastScans != null) {
                    packet = lastScans;
                    freshScans = false;
                }
                s = socket;
            }
            if (packet == null) continue;
            try {
                if (s == null) s = connect();
                if (s == null) return;
                OutputStream out = s.getOutputStream();
                out.write(forDelivery(packet));
                out.flush();
                attempt = 0;
            } catch (IOException e) {
                lost(s);
                long delayMs = BootWait.retryDelayMs(attempt++, 1000);
                long deadline = System.nanoTime() + delayMs * 1_000_000L;
                synchronized (lock) {
                    while (started && pokeGen == seenPoke) {
                        long leftNs = deadline - System.nanoTime();
                        if (leftNs <= 0) break;
                        try {
                            lock.wait(leftNs / 1_000_000L, (int) (leftNs % 1_000_000L));
                        } catch (InterruptedException x) {
                            return;
                        }
                    }
                    if (!started) return;
                    if (pokeGen != seenPoke) attempt = 0;
                }
            }
        }
    }

    private LocalSocket connect() throws IOException {
        LocalSocket s = new LocalSocket();
        try {
            s.connect(new LocalSocketAddress(socketPath(app).getPath(), LocalSocketAddress.Namespace.FILESYSTEM));
            if (s.getPeerCredentials().getUid() != android.os.Process.myUid())
                throw new IOException("unexpected wifi socket peer");
        } catch (IOException e) {
            s.close();
            throw e;
        }
        boolean cancelled;
        synchronized (lock) {
            cancelled = !started;
            if (!cancelled) socket = s;
        }
        if (cancelled) {
            s.close();
            return null;
        }
        new Thread(() -> {
            try {
                InputStream in = new LocalSocketInput(s.getInputStream());
                byte[] cmd = new byte[COMMAND_BYTES];
                while (true) {
                    readFully(in, cmd);
                    // A join is one command and one record, written as a pair.
                    byte[] join = null;
                    if (joinOp(cmd)) {
                        join = new byte[JOIN_BYTES];
                        readFully(in, join);
                    }
                    synchronized (lock) {
                        if (!started || socket != s) return;
                    }
                    handleCommand(cmd, join);
                }
            } catch (IOException ignored) {
            }
            lost(s);
        }, "wifi-link-watch").start();
        return s;
    }

    private void lost(LocalSocket s) {
        synchronized (lock) {
            if (socket != s) return;
            socket = null;
            if (started) {
                if (last != null) fresh = true;
                if (lastScans != null) freshScans = true;
                lock.notifyAll();
            }
        }
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }
}
