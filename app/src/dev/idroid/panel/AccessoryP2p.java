// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.wifi.p2p.WifiP2pConfig;
import android.net.wifi.p2p.WifiP2pDevice;
import android.net.wifi.p2p.WifiP2pGroup;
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

// A head unit's Wi-Fi Direct group, joined as a Wi-Fi Direct client.
//
// WifiNetworkSpecifier refuses a group whose name starts with DIRECT- (Android keeps P2P groups out
// of that path), so a group the car created is joined here instead: the group already exists and the
// car owns it, so this only has to recognise the owner among the peers, ask to be a client of it,
// and read the address DHCP hands the new interface. Nothing is pinned: the group is a network of
// its own in Android's routing table, so a guest's connection to the car already leaves through it.
//
// The car rebuilds its group about every half minute, and every rebuild names a new one. What made
// this unreliable was never the negotiation itself but what this class did not notice: a group that
// went away was still called joined, the framework was left holding it, and the next message from
// the car found a phone that would neither look for the new group nor answer.
final class AccessoryP2p implements AutoCloseable {
    interface Sink {
        void joined(String iface, InetAddress self, InetAddress owner);
        void failed(String reason);
        // The group this phone was a client of is gone - the head unit rebuilt it, or the radio
        // dropped it. The endpoint published for it is stale and has to go.
        void groupLost(String reason);
    }

    private static final long RETRY_MS = 2500;
    // A group that is gone must not stay believed for long: the car names the next one within half
    // a minute and waits for a client of it.
    private static final long ALIVE_MS = 2000;
    // A negotiation the owner accepted and never answered: cancelled and asked again, which is
    // what the car's own next message would have done.
    private static final long SETTLE_MS = 8000;
    // The framework stops scanning on its own; without a new scan the peer list empties and every
    // later message finds nothing to dial.
    private static final long SCAN_MS = 6000;

    private final Context context;
    private final Sink sink;
    private final Handler main = new Handler(Looper.getMainLooper());
    private WifiP2pManager p2p;
    private WifiP2pManager.Channel channel;
    private BroadcastReceiver receiver;
    private String wanted;
    private boolean asking, connecting, connected, formed, closed;
    private String tried;
    private long triedAt;
    private int refusals;
    private int addressless;
    private int mismatched;

    // The car gives up on a group that nobody joins within its own patience; this matches it.
    private final Runnable timeout = () -> {
        if (!connected && !closed) fail("Wi-Fi Direct 组没有连上");
    };
    private final Runnable ask = () -> {
        if (!connected && !closed) askPeers();
    };
    private final Runnable scan = () -> {
        if (!connected && !closed) discover();
    };
    private final Runnable alive = () -> {
        if (connected && !closed) checkAlive();
    };
    private final Runnable settle = () -> {
        if (!connected && !closed) settleJoin();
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
                if (intent == null || intent.getAction() == null || closed) return;
                if (WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION.equals(intent.getAction())) {
                    if (!asking && !connected && !connecting) askPeers();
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
        // A remembered owner cannot be dialled blind: the framework answers ERROR for an address it
        // has not just discovered, so the join still starts from a fresh peer list. The remembered
        // one is only a note in the log of what this phone expects to find.
        String known = rememberedOwner();
        if (known != null) RadioLog.log("iDroidBLE", "carplay p2p remembered owner " + known);
        // What this phone is already part of is asked first. Tearing a group down to look for the
        // one the car just named is how a session that was working was lost: the framework answers
        // with an empty peer list for a while after, and the car has given up by then.
        adopt();
        main.postDelayed(timeout, 45000);
    }

    // Already a client of the group the car named: nothing to negotiate. A group that is not that
    // one - this phone's own, or another device's - keeps the framework busy and answers discovery
    // with nothing, so it is left before anything is dialled.
    private void adopt() {
        if (p2p == null || channel == null || closed) return;
        p2p.requestConnectionInfo(channel, info -> {
            if (closed || connected) return;
            if (info == null || !info.groupFormed) {
                discover();
                return;
            }
            formed = true;
            p2p.requestGroupInfo(channel, group -> {
                if (closed || connected) return;
                String name = group == null ? null : group.getNetworkName();
                if (info.isGroupOwner || name == null || !name.equals(wanted)) {
                    RadioLog.log("iDroidBLE", "carplay p2p leaving a group that is not the car's: "
                            + (name == null ? "?" : name));
                    connecting = false;
                    removeGroup(this::discover);
                    return;
                }
                Object[] found = interfaceAndAddress(group.getInterface());
                if (found == null) {
                    main.postDelayed(this::adopt, 1000);
                    return;
                }
                RadioLog.log("iDroidBLE", "carplay p2p already in " + name);
                joined((String) found[0], (InetAddress) found[1], info.groupOwnerAddress);
            });
        });
    }

    private void discover() {
        if (p2p == null || channel == null || connected || closed || connecting) return;
        main.removeCallbacks(scan);
        p2p.discoverPeers(channel, new WifiP2pManager.ActionListener() {
            @Override public void onSuccess() {
                askPeers();
            }

            @Override public void onFailure(int reason) {
                // A busy radio is the ordinary answer right after a group went away; the scan is
                // asked for again rather than the join being given up.
                RadioLog.log("iDroidBLE", "carplay p2p discoverPeers failed reason=" + reason);
                main.postDelayed(scan, RETRY_MS);
            }
        });
        main.postDelayed(scan, SCAN_MS);
    }

    // Discovery answers with an empty list until the radio has actually heard the group, so the
    // question is asked again rather than left to a broadcast that may never come.
    private void askPeers() {
        if (p2p == null || channel == null || connected || closed || connecting) return;
        main.removeCallbacks(ask);
        asking = true;
        p2p.requestPeers(channel, list -> {
            asking = false;
            if (connected || closed || connecting) return;
            WifiP2pDevice owner = owner(list == null ? null : list.getDeviceList());
            if (owner == null) {
                // An empty list is the ordinary answer while the radio is scanning: the question is
                // asked again, and a list that stays empty is what the periodic scan is for.
                main.postDelayed(ask, 2000);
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
        if (address == null || connected || closed) return;
        // Tried before and nothing came of it: retried, but not in a tight loop - the car rejects a
        // second negotiation while the first is still running.
        long now = System.currentTimeMillis();
        if (address.equals(tried) && now - triedAt < RETRY_MS) return;
        tried = address;
        triedAt = now;
        connecting = true;
        main.removeCallbacks(scan);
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
                    main.removeCallbacks(settle);
                    main.postDelayed(settle, SETTLE_MS);
                }

                @Override public void onFailure(int reason) {
                    RadioLog.log("iDroidBLE", "carplay p2p connect refused reason=" + reason);
                    // Refused is not given up on: the radio answers BUSY while it tears a group
                    // down and ERROR while the car is still negotiating with someone else. Both
                    // pass, and the car announces its next group half a minute later.
                    connecting = false;
                    if (++refusals > 8) {
                        fail("Wi-Fi Direct 连接被拒绝 reason=" + reason);
                        return;
                    }
                    main.postDelayed(scan, RETRY_MS);
                }
            });
        } catch (RuntimeException bad) {
            connecting = false;
            if (++refusals > 8) fail("Wi-Fi Direct 连接失败: " + bad.getMessage());
            else main.postDelayed(scan, RETRY_MS);
        }
    }

    // The negotiation was accepted and no group came of it: cancelled and asked again, rather than
    // left waiting for a connection change that is not coming.
    private void settleJoin() {
        if (p2p == null || channel == null || connected || closed) return;
        p2p.requestConnectionInfo(channel, info -> {
            if (closed) return;
            if (info != null && info.groupFormed) {
                readConnection();
                return;
            }
            RadioLog.log("iDroidBLE", "carplay p2p connect produced no group, asking again");
            connecting = false;
            try {
                p2p.cancelConnect(channel, null);
            } catch (RuntimeException ignored) {
            }
            main.postDelayed(scan, RETRY_MS);
        });
    }

    private void readConnection() {
        if (p2p == null || channel == null || closed) return;
        p2p.requestConnectionInfo(channel, info -> {
            if (closed) return;
            if (info == null || !info.groupFormed) {
                // A group this phone was a client of is gone: the car rebuilt it, and the endpoint
                // published for the old one points at an interface that no longer exists.
                if (connected) lose("Wi-Fi Direct 组已断开");
                return;
            }
            formed = true;
            if (info.isGroupOwner) {
                // Made the owner of a group the car is waiting on: it has to go, or the framework
                // stays busy and finds nothing to dial.
                if (!connected) {
                    RadioLog.log("iDroidBLE", "carplay p2p was made group owner, leaving");
                    connecting = false;
                    removeGroup(this::discover);
                }
                return;
            }
            if (connected) return;
            p2p.requestGroupInfo(channel, group -> {
                if (closed || connected) return;
                Object[] found = interfaceAndAddress(group == null ? null : group.getInterface());
                if (found == null) {
                    // DHCP has not handed out the group's address yet.
                    main.postDelayed(this::readConnection, 500);
                    return;
                }
                joined((String) found[0], (InetAddress) found[1], info.groupOwnerAddress);
            });
        });
    }

    // A group that was joined is asked about for as long as it is held. Nothing else says when it
    // ends: the car does not tell this phone, and a stale "joined" is what made every later message
    // from the car go unanswered.
    private void checkAlive() {
        if (p2p == null || channel == null || !connected || closed) return;
        p2p.requestConnectionInfo(channel, info -> {
            if (!connected || closed) return;
            if (info == null || !info.groupFormed) {
                lose("Wi-Fi Direct 组已不存在");
                return;
            }
            p2p.requestGroupInfo(channel, group -> {
                if (!connected || closed) return;
                String name = group == null ? null : group.getNetworkName();
                // The car names the group it is waiting on. A different name is worth saying out
                // loud, but not worth tearing a working session down for: the car keeps a group it
                // is serving, and only a group that is really gone is given up here.
                if (name != null && wanted != null && !name.equals(wanted) && ++mismatched == 1) {
                    RadioLog.log("iDroidBLE", "carplay p2p still in " + name
                            + " while the car named " + wanted);
                }
                if (interfaceAndAddress(group == null ? null : group.getInterface()) == null
                        && ++addressless >= 2) {
                    lose("Wi-Fi Direct 组的地址已消失");
                    return;
                }
                main.postDelayed(alive, ALIVE_MS);
            });
        });
    }

    private void joined(String iface, InetAddress self, InetAddress owner) {
        connected = true;
        connecting = false;
        formed = true;
        addressless = 0;
        mismatched = 0;
        main.removeCallbacks(timeout);
        main.removeCallbacks(ask);
        main.removeCallbacks(scan);
        main.removeCallbacks(settle);
        main.postDelayed(alive, ALIVE_MS);
        sink.joined(iface, self, owner);
    }

    private void lose(String reason) {
        if (closed) return;
        connected = false;
        main.removeCallbacks(alive);
        RadioLog.log("iDroidBLE", "carplay p2p group lost: " + reason);
        sink.groupLost(reason);
        close();
    }

    // {interface name, this side's address} of the group's interface, or null until DHCP answers.
    // The group names its own interface; anything starting with p2p is only a fallback for when
    // the framework has not said which one yet.
    private Object[] interfaceAndAddress(String preferred) {
        try {
            for (NetworkInterface nic : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                String name = nic.getName();
                if (name == null || !nic.isUp()) continue;
                if (preferred != null ? !preferred.equals(name) : !name.startsWith("p2p")) continue;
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

    private void removeGroup(Runnable then) {
        if (p2p == null || channel == null || closed) {
            if (then != null) main.post(then);
            return;
        }
        formed = false;
        try {
            p2p.removeGroup(channel, new WifiP2pManager.ActionListener() {
                @Override public void onSuccess() {
                    if (then != null) main.post(then);
                }

                @Override public void onFailure(int reason) {
                    RadioLog.log("iDroidBLE", "carplay p2p removeGroup failed reason=" + reason);
                    if (then != null) main.post(then);
                }
            });
        } catch (RuntimeException ignored) {
            if (then != null) main.post(then);
        }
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
        if (closed) return;
        main.removeCallbacks(timeout);
        sink.failed(reason);
        close();
    }

    // True while this side is a client of the group it was asked to join.
    boolean joined() {
        return connected;
    }

    // True once this attempt has ended, one way or the other: a name it cannot answer, a group
    // that went away. The car naming the same group again is then a new request, not a retry of
    // one that is still in flight.
    boolean finished() {
        return closed;
    }

    // Asked again at once rather than at the next poll: the car has just named a group, and what
    // this phone holds may already be gone.
    void recheck() {
        if (connected && !closed) {
            main.removeCallbacks(alive);
            main.post(alive);
        }
    }

    @Override public void close() {
        closed = true;
        main.removeCallbacks(timeout);
        main.removeCallbacks(ask);
        main.removeCallbacks(scan);
        main.removeCallbacks(alive);
        main.removeCallbacks(settle);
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
            // A group this phone is still part of keeps the framework busy and answers discovery
            // with an empty list for the rest of the session: the next message from the car then
            // finds nothing to dial. Only a group that is really there is removed - removeGroup
            // right after initialize leaves discovery empty for a while, which is worse.
            if (formed) {
                formed = false;
                try {
                    p2p.removeGroup(channel, null);
                } catch (RuntimeException ignored) {
                }
            }
        }
        connected = false;
        connecting = false;
    }
}
