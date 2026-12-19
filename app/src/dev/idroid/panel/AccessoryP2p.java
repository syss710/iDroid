// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.wifi.p2p.WifiP2pConfig;
import android.net.wifi.p2p.WifiP2pDevice;
import android.net.wifi.p2p.WifiP2pInfo;
import android.net.wifi.p2p.WifiP2pManager;
import android.os.Handler;
import android.os.Looper;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.util.Collection;
import java.util.Collections;
import java.util.List;

// A head unit's Wi-Fi Direct group, joined as a Wi-Fi Direct client.
//
// WifiNetworkSpecifier refuses a group whose name starts with DIRECT- (Android keeps P2P groups out
// of that path), so a group the car created is joined here instead: the group already exists and the
// car owns it, so this only has to recognise the owner among the peers, ask to be a client of it,
// and read the address DHCP hands the new interface. Nothing is pinned: the group is a network of
// its own in Android's routing table, so a guest's connection to the car already leaves through it.
final class AccessoryP2p implements AutoCloseable {
    interface Sink {
        void joined(String iface, InetAddress self, InetAddress owner);
        void failed(String reason);
    }

    private final Context context;
    private final Sink sink;
    private final Handler main = new Handler(Looper.getMainLooper());
    private WifiP2pManager p2p;
    private WifiP2pManager.Channel channel;
    private BroadcastReceiver receiver;
    private String wanted;
    private boolean asking, connected;
    private String tried;
    private long triedAt;

    // The car gives up on a group that nobody joins within its own patience; this matches it.
    private final Runnable timeout = () -> {
        if (!connected) fail("Wi-Fi Direct 组没有连上");
    };

    AccessoryP2p(Context context, Sink sink) {
        this.context = context.getApplicationContext();
        this.sink = sink;
    }

    void start(String ssid) {
        wanted = ssid;
        p2p = context.getSystemService(WifiP2pManager.class);
        if (p2p == null) {
            fail("设备没有 Wi-Fi Direct 服务");
            return;
        }
        channel = p2p.initialize(context, main.getLooper(), null);
        if (channel == null) {
            fail("Wi-Fi Direct 通道建立失败");
            return;
        }
        IntentFilter filter = new IntentFilter();
        filter.addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION);
        filter.addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION);
        receiver = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent intent) {
                if (intent == null || intent.getAction() == null) return;
                if (WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION.equals(intent.getAction())) {
                    if (!asking && !connected) askPeers();
                } else if (WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION.equals(intent.getAction())) {
                    readConnection();
                }
            }
        };
        try {
            context.registerReceiver(receiver, filter);
        } catch (RuntimeException denied) {
            fail("无法监听 Wi-Fi Direct 状态");
            return;
        }
        RadioLog.log("iDroidBLE", "carplay p2p looking for " + ssid);
        // Nothing is torn down here: removeGroup right after initialize leaves the framework in a
        // state where discovery answers with an empty peer list for the rest of the session, and a
        // join that never even sees the car is worse than one that has to be retried.
        
        // A remembered owner cannot be dialled blind: the framework answers ERROR for an address it
        // has not just discovered, so the join still starts from a fresh peer list. The remembered
        // one is only a note in the log of what this phone expects to find.
        String known = rememberedOwner();
        if (known != null) RadioLog.log("iDroidBLE", "carplay p2p remembered owner " + known);
        p2p.discoverPeers(channel, new WifiP2pManager.ActionListener() {
            @Override public void onSuccess() {
                askPeers();
            }

            @Override public void onFailure(int reason) {
                // Discovery failing is not fatal: the group may still be reachable through a
                // connect, and the timeout below covers the case where it is not.
                RadioLog.log("iDroidBLE", "carplay p2p discoverPeers failed reason=" + reason);
            }
        });
        main.postDelayed(timeout, 45000);
    }

    // Discovery answers with an empty list until the radio has actually heard the group, so the
    // question is asked again rather than left to a broadcast that may never come.
    private final Runnable ask = () -> {
        if (connected || p2p == null || channel == null) return;
        askPeers();
    };

    private void askPeers() {
        if (p2p == null || channel == null) return;
        main.removeCallbacks(ask);
        asking = true;
        p2p.requestPeers(channel, list -> {
            asking = false;
            if (connected) return;
            WifiP2pDevice owner = owner(list == null ? null : list.getDeviceList());
            if (owner == null) {
                if (!connected) main.postDelayed(ask, 2000);
                return;
            }
            connect(owner.deviceAddress, owner.deviceName);
        });
    }

    // The group's name carries its owner's device name (DIRECT-dp44fbf1327e80-dERJ, or a vendor's
    // own prefix), so the peer whose name appears in the SSID is the one that owns the group. A
    // single peer is taken as it is: nothing else is in range of that group.
    private WifiP2pDevice owner(Collection<WifiP2pDevice> peers) {
        if (peers == null || peers.isEmpty()) return null;
        // The owner this phone joined before comes first: a group's name carries a random P2P
        // identifier (DIRECT-dp44fbf1327e80-XXXX), not the device's own name, so the name check
        // below only works by luck. The address does not change.
        String known = rememberedOwner();
        for (WifiP2pDevice device : peers) {
            if (device == null || device.deviceAddress == null) continue;
            if (known != null && known.equalsIgnoreCase(device.deviceAddress)) return device;
        }
        for (WifiP2pDevice device : peers) {
            if (device == null || device.deviceName == null) continue;
            String name = device.deviceName.trim();
            if (!name.isEmpty() && wanted != null && wanted.contains(name)) return device;
        }
        // One car in range: whatever the only peer is, it owns the group the car just announced.
        return peers.iterator().next();
    }

    private void connect(String address, String name) {
        if (address == null) return;
        // Tried before and nothing came of it: retried, but not in a tight loop - the car rejects a
        // second negotiation while the first is still running.
        long now = System.currentTimeMillis();
        if (address.equals(tried) && now - triedAt < 2500) return;
        tried = address;
        triedAt = now;
        try {
            WifiP2pConfig config = new WifiP2pConfig();
            config.deviceAddress = address;
            config.groupOwnerIntent = 0;  // the car owns the group; this side is only a client
            RadioLog.log("iDroidBLE", "carplay p2p connecting " + address
                    + " name=" + (name == null ? "-" : name));
            rememberOwner(address);
            p2p.connect(channel, config, new WifiP2pManager.ActionListener() {
                @Override public void onSuccess() {
                    RadioLog.log("iDroidBLE", "carplay p2p connect accepted " + address);
                }

                @Override public void onFailure(int reason) {
                    RadioLog.log("iDroidBLE", "carplay p2p connect refused reason=" + reason);
                    fail("Wi-Fi Direct 连接被拒绝 reason=" + reason);
                }
            });
        } catch (RuntimeException bad) {
            fail("Wi-Fi Direct 连接失败: " + bad.getMessage());
        }
    }

    private void readConnection() {
        if (p2p == null || channel == null) return;
        p2p.requestConnectionInfo(channel, info -> {
            if (info == null || !info.groupFormed || info.isGroupOwner || connected) return;
            Object[] group = interfaceAndAddress();
            if (group == null) return;  // DHCP has not handed out the group's address yet
            connected = true;
            main.removeCallbacks(timeout);
            sink.joined((String) group[0], (InetAddress) group[1], info.groupOwnerAddress);
        });
    }

    // {interface name, this side's address} of the group's interface, or null until DHCP answers.
    private Object[] interfaceAndAddress() {
        try {
            for (NetworkInterface nic : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                String name = nic.getName();
                if (name == null || !name.startsWith("p2p") || !nic.isUp()) continue;
                for (InterfaceAddress address : nic.getInterfaceAddresses()) {
                    InetAddress ip = address.getAddress();
                    if (!(ip instanceof Inet4Address) || ip.isLoopbackAddress()) continue;
                    return new Object[] {name, ip};
                }
            }
        } catch (RuntimeException | java.net.SocketException ignored) {
        }
        return null;
    }

    // The owner this phone last joined, kept across sessions: one car in range means one address,
    // and dialling it straight away is what fits inside the car's own group lifetime.
    private String rememberedOwner() {
        try {
            java.io.File file = new java.io.File(context.getFilesDir(), "p2p-owner");
            if (!file.isFile()) return null;
            String text = new String(java.nio.file.Files.readAllBytes(file.toPath()),
                    java.nio.charset.StandardCharsets.UTF_8).trim();
            return text.matches("([0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}") ? text : null;
        } catch (java.io.IOException | RuntimeException none) {
            return null;
        }
    }

    private void rememberOwner(String address) {
        try {
            java.io.File file = new java.io.File(context.getFilesDir(), "p2p-owner");
            java.nio.file.Files.write(file.toPath(),
                    address.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (java.io.IOException | RuntimeException ignored) {
        }
    }

    private void fail(String reason) {
        main.removeCallbacks(timeout);
        sink.failed(reason);
        close();
    }

    // True while this side is a client of the group it was asked to join.
    boolean joined() {
        return connected;
    }

    @Override public void close() {
        main.removeCallbacks(timeout);
        if (receiver != null) {
            try {
                context.unregisterReceiver(receiver);
            } catch (RuntimeException ignored) {
            }
            receiver = null;
        }
        if (p2p != null && channel != null) {
            try {
                p2p.cancelConnect(channel, null);
            } catch (RuntimeException ignored) {
            }
        }
        connected = false;
    }
}
