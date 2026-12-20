// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.Network;
import android.os.Process;
import android.system.ErrnoException;
import android.system.Os;
import java.io.*;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;

// One explicitly confirmed, on-link TCP service. No default-network changes.
final class AccessoryRoute implements Closeable {
    private final File file;
    private final LocalServerSocket server;
    private final byte[] record;
    private final Network network;
    private volatile boolean closed;

    static boolean onLink(LinkProperties link, InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isMulticastAddress())
            return false;
        for (LinkAddress local : link.getLinkAddresses())
            if (address.equals(local.getAddress())) return false;
        for (android.net.RouteInfo route : link.getRoutes()) {
            if (!route.isDefaultRoute() && !route.hasGateway() && route.getDestination().contains(address)
                    && link.getInterfaceName() != null && link.getInterfaceName().equals(route.getInterface()))
                return true;
        }
        return false;
    }

    AccessoryRoute(File home, Network network, LinkProperties link, InetAddress address, int port)
            throws IOException {
        this(home, network, checkedIndex(link, address, port), address, port);
    }

    // A group joined as a Wi-Fi Direct client has no Network to bind sockets to - Android keeps the
    // group's interface out of ConnectivityManager - but its subnet is already in the host's routing
    // table, so the interface index alone is what the kernel needs to scope this endpoint.
    static AccessoryRoute onInterface(File home, int index, InetAddress address, int port)
            throws IOException {
        // Port zero is "every port on this address": the head unit only names its event and data
        // ports after it has answered, so the link has to carry those too.
        if (port < 0 || port > 65535 || index <= 0 || address == null) {
            throw new IOException("No interface for this endpoint");
        }
        return new AccessoryRoute(home, null, index, address, port);
    }

    static int checkedIndex(LinkProperties link, InetAddress address, int port) throws IOException {
        if (port < 0 || port > 65535 || !onLink(link, address)) throw new IOException("Not on link");
        NetworkInterface iface = NetworkInterface.getByName(link.getInterfaceName());
        if (iface == null || iface.getIndex() <= 0) throw new IOException("No interface");
        return iface.getIndex();
    }

    private AccessoryRoute(File home, Network network, int index, InetAddress address, int port)
            throws IOException {

        this.network = network;
        file = new File(home, "accessory-route");
        String name = UUID.randomUUID().toString();
        ByteBuffer b = ByteBuffer.allocate(63);
        byte[] ip = address.getAddress();
        b.putInt(0x49445231).put((byte) ip.length).put(ip);
        b.position(21);
        b.putShort((short) port).putInt(index).put(name.getBytes(StandardCharsets.US_ASCII));
        record = b.array();
        server = new LocalServerSocket(name);
        try {
            publish(record);
            Thread worker = new Thread(this::serve, "accessory-route");
            worker.setDaemon(true);
            worker.start();
        } catch (IOException | RuntimeException failure) {
            server.close();
            throw failure;
        }
    }

    private void publish(byte[] bytes) throws IOException {
        File tmp = new File(file.getParentFile(), "accessory-route.tmp");
        try {
            try (FileOutputStream out = new FileOutputStream(tmp)) { out.write(bytes); }
            if (!tmp.renameTo(file)) throw new IOException("Route publication failed");
        } finally {
            tmp.delete();
        }
    }

    private void serve() {
        while (!closed) {
            try (LocalSocket client = server.accept()) {
                client.setSoTimeout(800);
                if (client.getPeerCredentials().getUid() != Process.myUid()) continue;
                FileDescriptor[] descriptors = null;
                try {
                    byte[] request = new byte[record.length];
                    int count = client.getInputStream().read(request);
                    descriptors = client.getAncillaryFileDescriptors();
                    if (closed || descriptors == null || descriptors.length != 1 ||
                            count != record.length || !Arrays.equals(request, record)) continue;
                    // No network means the group's own interface already carries the route: the
                    // socket is left to the ordinary one, and only the scoping index is published.
                    if (network != null) network.bindSocket(descriptors[0]);
                    if (!closed) client.getOutputStream().write(1);
                } finally {
                    if (descriptors != null) for (FileDescriptor fd : descriptors) {
                        try { Os.close(fd); } catch (ErrnoException ignored) {}
                    }
                }
            } catch (IOException | RuntimeException ignored) {
                // Without the success byte the kernel rejects this connection.
            }
        }
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        // Preserve the withdrawn endpoint until another session replaces it.
        // Even if rewriting fails, the stale socket name no longer accepts requests.
        byte[] retired = record.clone();
        Arrays.fill(retired, 23, 27, (byte) 0);
        try { publish(retired); } catch (IOException ignored) {}
        try { Os.shutdown(server.getFileDescriptor(), android.system.OsConstants.SHUT_RDWR); }
        catch (ErrnoException ignored) {}
        try { server.close(); } catch (IOException ignored) {}
    }
}
