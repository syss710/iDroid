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

    static void show(Activity activity) {
        if (current != null) {
            current.inspect(activity);
            return;
        }
        android.net.ConnectivityManager cm = activity.getSystemService(android.net.ConnectivityManager.class);
        java.util.List<String> items = new java.util.ArrayList<>();
        java.util.List<Network> networks = new java.util.ArrayList<>();
        for (Network n : cm.getAllNetworks()) {
            android.net.NetworkCapabilities caps = cm.getNetworkCapabilities(n);
            LinkProperties lp = cm.getLinkProperties(n);
            if (lp == null || lp.getInterfaceName() == null || caps == null ||
                    !caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) continue;
            networks.add(n);
            items.add("使用已连接的 Wi-Fi · " + lp.getInterfaceName());
        }
        android.net.wifi.WifiManager wifi = activity.getSystemService(android.net.wifi.WifiManager.class);
        if (wifi != null && wifi.isStaConcurrencyForLocalOnlyConnectionsSupported())
            items.add("另连车机热点");
        AlertDialog.Builder dialog = new AlertDialog.Builder(activity).setTitle("车机 Wi-Fi")
                .setNegativeButton("取消", null);
        if (items.isEmpty()) dialog.setMessage("请先在 Android 中连接车机热点");
        else dialog.setItems(items.toArray(new String[0]), (d, i) -> {
            if (i == networks.size()) { requestHotspot(activity); return; }
            AccessorySession s = begin(activity);
            if (s != null) s.lease.observe(networks.get(i));
        });
        dialog.show();
    }

    private static AccessorySession begin(Activity activity) {
        if (current != null) return null;
        current = new AccessorySession(activity.getApplicationContext());
        current.inspect(activity);
        return current;
    }

    static void requestHotspot(Activity activity) {
        String permission = android.Manifest.permission.NEARBY_WIFI_DEVICES;
        if (activity.checkSelfPermission(permission) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            activity.requestPermissions(new String[]{permission}, REQUEST_NEARBY_WIFI);
            return;
        }
        LinearLayout fields = column(activity);
        EditText ssid = new EditText(activity);
        ssid.setHint("车机热点名称");
        ssid.setSingleLine();
        ssid.setSaveEnabled(false);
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
                if (s != null) s.lease.start(ssid.getText().toString(), password.getText().toString());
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

    public void found(String instance, InetAddress address, int port) {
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
