// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.net.LinkProperties;
import android.net.Network;
import android.text.InputType;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.util.LinkedHashMap;
import java.util.Map;

// Explicit setup for a head unit with known credentials, independent of iAP2 provisioning.
// All callbacks run on the main thread. The session can outlive the settings dialog.
final class AccessorySession implements AccessoryNetwork.Listener, AccessoryDiscovery.Listener {
    static final int REQUEST_NEARBY_WIFI = 874;
    // The SSID a permission prompt interrupted, so the dialog it reopens still knows it.
    private static String pendingSsid;
    private static AccessorySession current;
    private final AccessoryNetwork lease;
    private final AccessoryDiscovery discovery;
    private final File home;
    private final Map<String, Endpoint> candidates = new LinkedHashMap<>();
    private String status = "正在检查车机网络…";
    private Network network;
    private LinkProperties link;
    private Runnable release;
    private String selected;
    private Runnable refresh;

    private static final class Endpoint {
        final InetAddress address;
        final int port;
        Endpoint(InetAddress address, int port) { this.address = address; this.port = port; }
    }

    private AccessorySession(Context context) {
        home = context.getFilesDir();
        lease = new AccessoryNetwork(context, this);
        discovery = new AccessoryDiscovery(context, this);
    }

    // One network this phone can see, with what joining it would take.
    private static final class Candidate {
        final String ssid;
        final boolean open;
        final int level;
        final boolean connected;
        Candidate(String ssid, boolean open, int level, boolean connected) {
            this.ssid = ssid; this.open = open; this.level = level; this.connected = connected;
        }
    }

    static void show(Activity activity) {
        if (current != null) {
            current.inspect(activity);
            return;
        }
        android.net.ConnectivityManager cm = activity.getSystemService(android.net.ConnectivityManager.class);
        java.util.List<String> items = new java.util.ArrayList<>();
        java.util.List<Network> networks = new java.util.ArrayList<>();
        java.util.Set<String> connectedSsids = new java.util.HashSet<>();
        for (Network n : cm.getAllNetworks()) {
            android.net.NetworkCapabilities caps = cm.getNetworkCapabilities(n);
            LinkProperties lp = cm.getLinkProperties(n);
            if (lp == null || lp.getInterfaceName() == null || caps == null ||
                    !caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) continue;
            networks.add(n);
            items.add("已连接 · " + lp.getInterfaceName() + "（直接使用）");
        }
        // What this phone has been on and what it can see now: the point of the list is to
        // pick the head unit's network without typing its name.
        java.util.List<Candidate> seen = nearby(activity);
        boolean nearbyListed = !seen.isEmpty();
        for (Candidate c : seen) {
            String detail = c.connected ? "已连接" : (c.open ? "开放" : "加密");
            items.add(c.ssid + " · " + detail + " · " + c.level + " dBm");
            if (c.connected) connectedSsids.add(c.ssid);
        }
        boolean canAskHotspot = canAskHotspot(activity);
        int hotspotAt = -1;
        if (canAskHotspot) {
            hotspotAt = items.size();
            items.add("另连车机热点（手动输入名称与密码）");
        }
        AlertDialog.Builder dialog = new AlertDialog.Builder(activity).setTitle("车机 Wi-Fi")
                .setNegativeButton("取消", null);
        if (items.isEmpty()) {
            dialog.setMessage("没有可用的 Wi-Fi。请先在 Android 中连接车机热点，或授予位置权限以列出周边网络。");
        } else {
            final int hotspotIndex = hotspotAt;
            final boolean listedNearby = nearbyListed;
            dialog.setItems(items.toArray(new String[0]), (d, i) -> {
                if (i < networks.size()) {
                    AccessorySession s = begin(activity);
                    if (s != null) s.lease.observe(networks.get(i));
                    return;
                }
                if (i == hotspotIndex) { requestHotspot(activity, null); return; }
                int at = i - networks.size();
                if (at < 0 || at >= seen.size()) return;
                Candidate pick = seen.get(at);
                if (pick.connected) {
                    // Already on it through Android: only observe, never re-associate.
                    Network held = connectedNetwork(activity, cm);
                    AccessorySession s = begin(activity);
                    if (s != null && held != null) s.lease.observe(held);
                    else if (s != null) s.lost("找不到已连接的 Wi-Fi 网络对象");
                    return;
                }
                if (pick.open) {
                    AccessorySession s = begin(activity);
                    if (s != null) s.lease.start(pick.ssid, null);
                    return;
                }
                requestHotspot(activity, pick.ssid);
            });
        }
        if (!nearbyListed && canAskHotspot) {
            // Make the reason visible rather than an empty list: scan results need location.
            dialog.setNeutralButton("列出周边 Wi-Fi", (d, w) -> askScanPermission(activity));
        }
        dialog.show();
    }

    // Joining another network while the phone is on one needs a radio that keeps both. With
    // no Wi-Fi at all the request is the only way in, and the system takes it.
    private static boolean canAskHotspot(Activity activity) {
        android.net.wifi.WifiManager wifi = activity.getSystemService(android.net.wifi.WifiManager.class);
        if (wifi == null) return false;
        if (wifi.isStaConcurrencyForLocalOnlyConnectionsSupported()) return true;
        android.net.ConnectivityManager cm =
                activity.getSystemService(android.net.ConnectivityManager.class);
        return cm != null && connectedNetwork(activity, cm) == null;
    }

    private static Network connectedNetwork(Activity activity, android.net.ConnectivityManager cm) {
        for (Network n : cm.getAllNetworks()) {
            android.net.NetworkCapabilities caps = cm.getNetworkCapabilities(n);
            LinkProperties lp = cm.getLinkProperties(n);
            if (lp != null && lp.getInterfaceName() != null && caps != null &&
                    caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) &&
                    !caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) return n;
        }
        return null;
    }

    // Scan results are what "networks this phone has seen" means on Android; the ones it has
    // been on rank first because their signal is known to hold here.
    @SuppressWarnings("deprecation")
    private static java.util.List<Candidate> nearby(Activity activity) {
        android.net.wifi.WifiManager wifi = activity.getSystemService(android.net.wifi.WifiManager.class);
        java.util.List<Candidate> out = new java.util.ArrayList<>();
        if (wifi == null) return out;
        String fine = android.Manifest.permission.ACCESS_FINE_LOCATION;
        if (activity.checkSelfPermission(fine) != android.content.pm.PackageManager.PERMISSION_GRANTED)
            return out;
        java.util.List<android.net.wifi.ScanResult> results;
        try {
            results = wifi.getScanResults();
        } catch (RuntimeException denied) {
            return out;
        }
        if (results == null) return out;
        java.util.Map<String, Candidate> best = new java.util.LinkedHashMap<>();
        for (android.net.wifi.ScanResult r : results) {
            if (r == null || r.SSID == null || r.SSID.isEmpty()) continue;
            boolean open = isOpen(r);
            Candidate previous = best.get(r.SSID);
            if (previous == null || r.level > previous.level)
                best.put(r.SSID, new Candidate(r.SSID, open, r.level, false));
        }
        out.addAll(best.values());
        out.sort((a, b) -> Integer.compare(b.level, a.level));
        if (out.size() > 20) out = new java.util.ArrayList<>(out.subList(0, 20));
        return out;
    }

    private static boolean isOpen(android.net.wifi.ScanResult r) {
        String caps = r.capabilities == null ? "" : r.capabilities;
        return !(caps.contains("WPA") || caps.contains("WEP") || caps.contains("EAP")
                || caps.contains("SAE") || caps.contains("OWE"));
    }

    static final int REQUEST_SCAN_LOCATION = 875;

    private static void askScanPermission(Activity activity) {
        activity.requestPermissions(
                new String[]{android.Manifest.permission.ACCESS_FINE_LOCATION}, REQUEST_SCAN_LOCATION);
    }

    private static AccessorySession begin(Activity activity) {
        if (current != null) return null;
        current = new AccessorySession(activity.getApplicationContext());
        current.inspect(activity);
        return current;
    }

    static void requestHotspot(Activity activity) { requestHotspot(activity, null); }

    // The hotspot dialog a permission prompt interrupted, with the SSID it had.
    static void resumeHotspot(Activity activity) {
        String known = pendingSsid;
        pendingSsid = null;
        requestHotspot(activity, known);
    }

    // `known`: the SSID picked from the list, filled in so it need not be typed again.
    static void requestHotspot(Activity activity, String known) {
        String permission = android.Manifest.permission.NEARBY_WIFI_DEVICES;
        if (activity.checkSelfPermission(permission) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            pendingSsid = known;
            activity.requestPermissions(new String[]{permission}, REQUEST_NEARBY_WIFI);
            return;
        }
        LinearLayout fields = column(activity);
        EditText ssid = new EditText(activity);
        ssid.setHint("车机热点名称");
        ssid.setSingleLine();
        ssid.setSaveEnabled(false);
        if (known != null) ssid.setText(known);
        fields.addView(ssid);
        EditText password = new EditText(activity);
        password.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        password.setHint("WPA2 密码");
        password.setSaveEnabled(false);
        fields.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        fields.addView(password);
        new AlertDialog.Builder(activity).setTitle("连接车机 Wi-Fi").setView(fields)
            .setNegativeButton("取消", null).setPositiveButton("连接", (dialog, which) -> {
                AccessorySession s = begin(activity);
                String typed = password.getText().toString();
                // Nothing typed asks for an open network, which the scan already said it is.
                if (s != null) s.lease.start(ssid.getText().toString(), typed.isEmpty() ? null : typed);
                password.setText("");
            }).show();
    }

    private static LinearLayout column(Activity activity) {
        LinearLayout column = new LinearLayout(activity);
        column.setOrientation(LinearLayout.VERTICAL);
        int pad = Math.round(20 * activity.getResources().getDisplayMetrics().density);
        column.setPadding(pad, pad, pad, 0);
        return column;
    }

    private void inspect(Activity activity) {
        LinearLayout list = column(activity);
        android.widget.ScrollView scroll = new android.widget.ScrollView(activity);
        scroll.addView(list);
        AlertDialog dialog = new AlertDialog.Builder(activity).setTitle("车机 Wi-Fi").setView(scroll)
                .setNegativeButton("断开", (d,w) -> stop("已断开")).setPositiveButton("关闭", null).create();
        Runnable render = () -> {
            list.removeAllViews();
            TextView title = new TextView(activity);
            title.setText(status);
            list.addView(title);
            if (selected != null) return;
            for (Map.Entry<String, Endpoint> item : candidates.entrySet()) {
                Endpoint target = item.getValue();
                String name = item.getKey();
                Button choose = new Button(activity);
                choose.setAllCaps(false);
                choose.setText("选择 " + name + "\n" + target.address.getHostAddress() + " · " + target.port);
                choose.setOnClickListener(v -> select(name, target));
                list.addView(choose);
            }
        };
        refresh = render;
        dialog.setOnDismissListener(d -> { if (refresh == render) refresh = null; });
        dialog.show();
        render.run();
    }

    private void update(String message) {
        status = message;
        if (refresh != null) refresh.run();
    }

    private static final java.util.concurrent.Executor worker =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    private final android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());

    private void select(String name, Endpoint endpoint) {
        if (current != this || selected != null || candidates.get(name) != endpoint) return;
        selected = name;
        update("正在设置车机网络路径…");
        // A queued cleanup always runs after its setup and before a subsequent registration.
        final Runnable[] cleanup = new Runnable[1];
        release = () -> worker.execute(() -> { if (cleanup[0] != null) cleanup[0].run(); });
        worker.execute(() -> {
            try {
                cleanup[0] = new AccessoryRoute(home, network, link, endpoint.address, endpoint.port)::close;
                main.post(() -> {
                    if (current == this && name.equals(selected) && candidates.get(name) == endpoint)
                        update("已为 " + name + " 设置网络路径");
                });
            } catch (IOException | RuntimeException e) {
                main.post(() -> {
                    if (current == this && name.equals(selected) && candidates.get(name) == endpoint)
                        stop("无法建立车机服务路由");
                });
            }
        });
    }

    public void ready(Network network, LinkProperties properties) {
        if (current != this) return;
        this.network = network;
        link = properties;
        update("正在查找车机 AirPlay 服务…");
        discovery.start(network);
    }

    public void found(String instance, InetAddress address, int port, String publicKey,
                      String version) {
        if (current != this) return;
        if (!AccessoryRoute.onLink(link, address)) { removed(instance); return; }
        Endpoint previous = candidates.get(instance);
        if (previous != null && previous.address.equals(address) && previous.port == port) return;
        if (instance.equals(selected)) removed(instance);
        candidates.put(instance, new Endpoint(address, port));
        if (selected == null) update("仅选择你确认的车机服务");
    }

    public void removed(String instance) {
        if (current != this) return;
        candidates.remove(instance);
        if (instance.equals(selected)) {
            release.run();
            release = null;
            selected = null;
        }
        if (selected == null) update(candidates.isEmpty() ? "正在查找车机 AirPlay 服务…" : "仅选择你确认的车机服务");
    }

    public void lost(String reason) { stop(reason); }
    public void failed(String reason) { stop(reason); }
    private void stop(String reason) {
        if (current != this) return;
        current = null;
        if (release != null) release.run();
        discovery.close();
        lease.close();
        candidates.clear();
        selected = null;
        update(reason);
    }
}
