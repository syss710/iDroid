// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.remote;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

import rikka.shizuku.Shizuku;

// Holds one connection out to the debug console and runs what it asks. The console is the only
// place these commands come from, and the phone dials it, so nothing has to be reachable from
// outside: a phone on a head unit's hotspot or on a group with no upstream still gets looked at.
//
// A command runs as Shizuku's shell - the same identity adb gives - so run-as, am, input and
// setprop debug.* behave exactly as they do over adb.
public final class ShellService extends Service {
    private static final String TAG = "iDroidRemote";
    private static final String CHANNEL = "remote";
    private static final int NOTIFICATION = 1;
    // The port the one-time adb command left a shell listener on.
    static final int SHELL_PORT = 18081;
    private static final String LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK";

    static volatile String status = "未启动";
    // What the screen draws, kept apart from the sentence above because a log line and a status
    // panel want different things: the log wants one readable sentence, the panel wants a phase,
    // an address, how long it has held and what went wrong last.
    static volatile int phase = 0;          // 0 idle, 1 connecting, 2 connected, 3 failed
    static volatile String target = "";     // host:port being dialled or held
    static volatile String route = "";      // 局域网 / 公网 / 直连
    static volatile int attempt = 0;
    static volatile long connectedAt = 0;   // 0 while not connected
    static volatile String lastError = "";
    // Who this handset is, as the greeting reports it. Shown on the screen too, so what the
    // console sees can be checked without walking over to the machine running it.
    static volatile String self = "";

    private static final int KEEP = 5;
    private static final java.util.ArrayDeque<String> RECENT = new java.util.ArrayDeque<>();
    static volatile int recentVersion = 0;
    private static volatile String cachedSerial = "";

    // One line of history, newest first. The screen rebuilds its list only when this changes, so
    // the once-a-second repaint of the duration does not touch it.
    private static void history(String text) {
        String stamp = new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
                .format(new java.util.Date());
        synchronized (RECENT) {
            RECENT.addFirst(stamp + "  " + text);
            while (RECENT.size() > KEEP) RECENT.removeLast();
            recentVersion++;
        }
    }

    static String[] recent() {
        synchronized (RECENT) { return RECENT.toArray(new String[0]); }
    }

    // The class name alone says nothing to a person; these four cover everything this loop can
    // actually hit, and the rest falls back rather than inventing a cause.
    private static String shortReason(Exception failed) {
        if (failed instanceof java.net.SocketTimeoutException) return "超时";
        if (failed instanceof java.net.ConnectException) return "连接被拒绝";
        if (failed instanceof java.net.UnknownHostException) return "域名解析失败";
        if (failed instanceof java.net.NoRouteToHostException) return "网络不可达";
        return failed.getClass().getSimpleName();
    }
    // How many times this run has dialled out. A number that keeps climbing is the one thing the
    // screen could not show before: "连接失败" repeated forever and "连接失败" once look the same.
    private static volatile int attempts = 0;

    private Thread worker;
    private volatile boolean running;
    private volatile IRemoteService remote;

    // Shizuku starts RemoteUserService in its own shell process; the binder to it is what turns
    // a command string into something with adb's identity. Bound once, at start.
    private void bind() {
        try {
            Shizuku.UserServiceArgs args = new Shizuku.UserServiceArgs(
                    new ComponentName(getPackageName(), RemoteUserService.class.getName()))
                    .processNameSuffix("remote")
                    .debuggable(false)
                    .version(1);
            Shizuku.bindUserService(args, new ServiceConnection() {
                @Override public void onServiceConnected(ComponentName name, IBinder binder) {
                    remote = IRemoteService.Stub.asInterface(binder);
                    Log.i(TAG, "shell service bound");
                }

                @Override public void onServiceDisconnected(ComponentName name) {
                    remote = null;
                }
            });
        } catch (Throwable failed) {
            status = "绑定 shell 失败: " + failed.getClass().getSimpleName();
            Log.i(TAG, "bind failed: " + failed);
        }
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        startForeground(NOTIFICATION, notification());
        if (worker == null) {
            running = true;
            worker = new Thread(this::loop, "remote-shell");
            worker.setDaemon(true);
            worker.start();
        }
        return START_STICKY;
    }

    private Notification notification() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel channel = new NotificationChannel(CHANNEL, "调试通道",
                    NotificationManager.IMPORTANCE_LOW);
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager != null) manager.createNotificationChannel(channel);
        }
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        return builder.setContentTitle("iDroid 远程调试")
                .setContentText("保持与调试端的连接")
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setOngoing(true)
                .build();
    }

    private void loop() {
        SharedPreferences prefs = getSharedPreferences("remote", MODE_PRIVATE);
        // Both addresses may be configured. The LAN one is tried first because it is the same
        // link without a relay in the middle; when it stops answering (phone off that Wi-Fi) the
        // next round moves to the public one and stays there until that fails in turn.
        int index = 0;
        while (running) {
            int port = prefs.getInt("port", 0);
            String token = prefs.getString("token", "");
            String[] targets = targets(prefs);
            if (targets.length == 0 || port <= 0) {
                status = "没有配置地址";
                phase = 0;
                sleep(2000);
                continue;
            }
            if (index >= targets.length) index = 0;
            String host = targets[index];
            attempts++;
            status = "第 " + attempts + " 次连接 " + host + ":" + port
                    + (targets.length > 1 ? (index == 0 ? "（局域网）" : "（公网）") : "");
            phase = 1;
            attempt = attempts;
            target = host + ":" + port;
            route = targets.length > 1 ? (index == 0 ? "局域网" : "公网") : "直连";
            connectedAt = 0;
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(host, port), 10000);
                socket.setTcpNoDelay(true);
                socket.setKeepAlive(true);
                InputStream in = socket.getInputStream();
                OutputStream out = socket.getOutputStream();
                self = describeSelf();
                write(out, "IDROID-REMOTE " + token + " " + self + "\n");
                String hello = readLine(in);
                if (hello == null || !hello.startsWith("OK")) {
                    status = "被调试端拒绝（第 " + attempts + " 次）: " + hello;
                    phase = 3;
                    lastError = "被调试端拒绝";
                    history("被拒绝 " + host);
                    sleep(5000);
                    continue;
                }
                status = "已连接 " + host + ":" + port + "（第 " + attempts + " 次）";
                phase = 2;
                connectedAt = System.currentTimeMillis();
                history("已连接 " + host);
                while (running) {
                    String header = readLine(in);
                    if (header == null) break;
                    if (header.startsWith("PING")) {
                        write(out, "PONG\n");
                    } else if (header.startsWith("CMD ")) {
                        int length = Integer.parseInt(header.substring(4).trim(), 16);
                        byte[] command = new byte[length];
                        readFully(in, command);
                        String output = exec(new String(command, StandardCharsets.UTF_8));
                        byte[] bytes = output.getBytes(StandardCharsets.UTF_8);
                        write(out, "OUT 0 " + Integer.toHexString(bytes.length) + "\n");
                        out.write(bytes);
                        out.flush();
                    }
                }
                status = "连接已断开";
                phase = 0;
                connectedAt = 0;
                history("连接断开 " + host);
            } catch (Exception failed) {
                // The message matters more than the class: "Connection refused" and
                // "Network is unreachable" lead to completely different fixes.
                final String message = failed.getMessage();
                status = "连接失败（第 " + attempts + " 次）: "
                        + failed.getClass().getSimpleName() + (message == null ? "" : ": " + message);
                if (needsLocalNetwork(host)) status += "  [缺本地网络权限]";
                phase = 3;
                connectedAt = 0;
                lastError = shortReason(failed)
                        + (needsLocalNetwork(host) ? "（缺本地网络权限）" : "");
                history("失败 " + host + "：" + shortReason(failed));
                Log.i(TAG, "remote connection failed: " + failed);
                index = (index + 1) % targets.length;
            }
            if (running) sleep(5000);
        }
        status = "已停止";
        phase = 0;
        connectedAt = 0;
        history("已停止");
    }

    // The addresses to dial, LAN first. Empty ones drop out so a single-address setup behaves
    // exactly as it always did.
    private static String[] targets(SharedPreferences prefs) {
        String lan = prefs.getString("lan", "").trim();
        String host = prefs.getString("host", "").trim();
        if (!lan.isEmpty() && !host.isEmpty()) return new String[]{lan, host};
        if (!lan.isEmpty()) return new String[]{lan};
        if (!host.isEmpty()) return new String[]{host};
        return new String[0];
    }

    // The greeting carries who is answering. An address is not an identity - two handsets behind
    // the same relay look identical - and a hardware serial number is unreadable without a
    // privileged permission on modern Android, so this is the model a person recognises plus the
    // per-install identifier that stays the same across reconnects.
    private String describeSelf() {
        StringBuilder text = new StringBuilder();
        appendField(text, "model", (Build.MANUFACTURER + " " + Build.MODEL).trim());
        appendField(text, "device", Build.DEVICE);
        appendField(text, "android", Build.VERSION.RELEASE);
        appendField(text, "sdk", String.valueOf(Build.VERSION.SDK_INT));
        appendField(text, "sn", serial());
        appendField(text, "id", androidId());
        return text.toString();
    }

    // Build.getSerial() is unreadable for an ordinary app, but the shell listener this app already
    // talks to runs as uid 2000 and can simply be asked. Read once: it cannot change without a
    // reinstall of the identity behind it, and a lookup per reconnect would only cost a round trip.
    private String serial() {
        if (!cachedSerial.isEmpty()) return cachedSerial;
        String value = "";
        try {
            String answer = exec("getprop ro.serialno").trim();
            // When the listener is missing this returns its own sentence instead; a serial number
            // is short and has no spaces, which is enough to tell the two apart.
            if (!answer.isEmpty() && answer.length() <= 32 && answer.indexOf(' ') < 0
                    && !answer.equals("unknown")) {
                value = answer;
            }
        } catch (Throwable noShell) {
            // Fall through to the per-install identifier below.
        }
        if (value.isEmpty()) value = androidId();
        cachedSerial = value;
        return value;
    }

    private String androidId() {
        try {
            return android.provider.Settings.Secure.getString(getContentResolver(),
                    android.provider.Settings.Secure.ANDROID_ID);
        } catch (Throwable unavailable) {
            return "";
        }
    }

    // One line, fields separated by ';' and values percent-encoded, so a model name with a space
    // in it cannot be mistaken for the end of the greeting.
    private static void appendField(StringBuilder text, String name, String value) {
        if (text.length() > 0) text.append(';');
        text.append(name).append('=');
        try {
            text.append(java.net.URLEncoder.encode(value == null ? "" : value, "UTF-8"));
        } catch (java.io.UnsupportedEncodingException impossible) {
            // UTF-8 is always present; leaving the value out beats sending a broken field.
        }
    }

    // One command at a time, through the shell listener a single adb command started
    // (toybox nc -L -p 18081 sh). It runs as uid 2000 - the same identity adb gives - so
    // run-as, am, input and setprop debug.* behave exactly as they do over adb, and nothing
    // here needs Shizuku at all.
    private String exec(String command) {
        try (java.net.Socket socket = new java.net.Socket()) {
            socket.connect(new java.net.InetSocketAddress("127.0.0.1", SHELL_PORT), 3000);
            socket.setSoTimeout(120000);
            java.io.OutputStream out = socket.getOutputStream();
            out.write((command + "\nexit\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
            java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
            java.io.InputStream in = socket.getInputStream();
            byte[] chunk = new byte[8192];
            int n;
            while ((n = in.read(chunk)) > 0) buffer.write(chunk, 0, n);
            return buffer.toString("UTF-8");
        } catch (Exception failed) {
            return "本机 shell 服务没有响应（需要先用 adb 跑一次启动命令）: "
                    + failed.getClass().getSimpleName() + "\n";
        }
    }

    // The same path the console uses, for the one button that checks it from the screen.
    static String probe(String command) {
        try (java.net.Socket socket = new java.net.Socket()) {
            socket.connect(new java.net.InetSocketAddress("127.0.0.1", SHELL_PORT), 3000);
            socket.setSoTimeout(15000);
            socket.getOutputStream().write((command + "\nexit\n").getBytes(StandardCharsets.UTF_8));
            socket.getOutputStream().flush();
            java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
            java.io.InputStream in = socket.getInputStream();
            byte[] chunk = new byte[8192];
            int n;
            while ((n = in.read(chunk)) > 0) buffer.write(chunk, 0, n);
            return buffer.toString("UTF-8").trim();
        } catch (Exception failed) {
            return "本机 shell 服务没响应：" + failed.getClass().getSimpleName();
        }
    }

    private static void drain(InputStream in, StringBuilder into) {
        byte[] buffer = new byte[8192];
        try {
            int n;
            while ((n = in.read(buffer)) > 0) into.append(new String(buffer, 0, n, StandardCharsets.UTF_8));
        } catch (IOException ignored) {
        }
    }

    private static void write(OutputStream out, String text) throws IOException {
        out.write(text.getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n') return line.toString("UTF-8");
            line.write(c);
            if (line.size() > 4096) throw new IOException("line too long");
        }
        return line.size() == 0 ? null : line.toString("UTF-8");
    }

    private static void readFully(InputStream in, byte[] into) throws IOException {
        int at = 0;
        while (at < into.length) {
            int n = in.read(into, at, into.length - at);
            if (n < 0) throw new IOException("closed");
            at += n;
        }
    }

    private static void sleep(long millis) {
        try { Thread.sleep(millis); } catch (InterruptedException ignored) { }
    }

    // Android 17 drops packets to private addresses for an app targeting 37 without
    // ACCESS_LOCAL_NETWORK. The only visible sign is a timeout on a LAN address while loopback
    // and public addresses keep working, so name the cause instead of leaving it to be guessed.
    private boolean needsLocalNetwork(String host) {
        if (Build.VERSION.SDK_INT < 37) return false;
        if (!isPrivateAddress(host)) return false;
        return checkSelfPermission(LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED;
    }

    private static boolean isPrivateAddress(String host) {
        if (host == null) return false;
        String[] parts = host.split("\\.");
        if (parts.length != 4) return false;
        try {
            int a = Integer.parseInt(parts[0]);
            int b = Integer.parseInt(parts[1]);
            return a == 10 || (a == 192 && b == 168) || (a == 172 && b >= 16 && b <= 31)
                    || (a == 169 && b == 254);
        } catch (NumberFormatException notAV4Address) {
            return false;
        }
    }

    @Override public void onDestroy() {
        running = false;
        if (worker != null) worker.interrupt();
        worker = null;
        super.onDestroy();
    }
}
