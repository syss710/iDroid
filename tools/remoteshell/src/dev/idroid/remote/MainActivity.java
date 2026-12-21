// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.remote;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.InputType;
import android.text.style.ForegroundColorSpan;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import rikka.shizuku.Shizuku;

// The whole interface: where the console is, the token it was started with, and whether the
// shell behind this app has been granted. Everything else is the foreground service.
//
// Drawn in code with platform views only - the toolchain here is aapt2 + javac, with no Gradle
// and therefore no Material Components - so the shape of every card and button below is a
// GradientDrawable rather than a style.
public final class MainActivity extends Activity implements Shizuku.OnRequestPermissionResultListener {
    private static final int REQUEST = 1001;
    private static final int REQUEST_LOCAL = 1002;
    // Spelled out rather than taken from Manifest.permission: this file is compiled against
    // whatever platform jar the toolchain happens to hold, and an older one has no such field.
    private static final String LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK";

    private final Handler main = new Handler(Looper.getMainLooper());
    private EditText lan, host, port, token;
    private TextView badge, targetView, detailView;
    private LinearLayout recentBox;
    private int lastRecentVersion = -1;
    private int lastTint = 0;
    // The last thing this screen said. The service line below only speaks while nothing else
    // does, so a refused permission stays readable instead of being overwritten every second.
    private String note = "";

    private float density;
    private int pageBg, cardBg, fieldBg, ink, inkSoft, hairline, accent, okColor, errColor;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        density = getResources().getDisplayMetrics().density;
        boolean night = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        if (night) {
            pageBg = 0xFF0F1216; cardBg = 0xFF171C22; fieldBg = 0xFF10151A;
            ink = 0xFFECEEF2; inkSoft = 0xFF98A2B3; hairline = 0xFF262D36;
            accent = 0xFF4C8DFF; okColor = 0xFF3DD68C; errColor = 0xFFFF6B6B;
        } else {
            pageBg = 0xFFF4F6F8; cardBg = 0xFFFFFFFF; fieldBg = 0xFFF8FAFC;
            ink = 0xFF10151A; inkSoft = 0xFF6B7280; hairline = 0xFFE4E7EC;
            accent = 0xFF2563EB; okColor = 0xFF12A150; errColor = 0xFFD92D20;
        }
        paintSystemBars(night);

        ScrollView page = new ScrollView(this);
        page.setBackgroundColor(pageBg);
        page.setFillViewport(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int statusBar = 0;
        int statusId = getResources().getIdentifier("status_bar_height", "dimen", "android");
        if (statusId > 0) statusBar = getResources().getDimensionPixelSize(statusId);
        root.setPadding(dp(18), dp(20) + statusBar, dp(18), dp(28));
        page.addView(root, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        root.addView(heading("调试通道", 24, Typeface.BOLD, ink, 0));
        root.addView(heading("手机主动连出，控制台在另一头；不需要公网能访问到手机", 13, Typeface.NORMAL, inkSoft, 6));

        SharedPreferences prefs = getSharedPreferences("remote", MODE_PRIVATE);

        LinearLayout connect = card(inkSoft);
        connect.addView(caption("局域网地址"));
        lan = input(prefs.getString("lan", ""), "例如 192.168.31.8，留空则只走公网",
                InputType.TYPE_CLASS_TEXT);
        connect.addView(lan);
        connect.addView(caption("公网地址"));
        host = input(prefs.getString("host", ""), "例如 idroid.syss.top",
                InputType.TYPE_TEXT_VARIATION_URI);
        connect.addView(host);

        // One field per row. Two columns looked tidier on paper, but they only line up while both
        // captions and both boxes measure the same, and a horizontal LinearLayout aligns the pair
        // by baseline - so a label that is one line taller silently drags the whole column down.
        connect.addView(caption("端口"));
        port = input(String.valueOf(prefs.getInt("port", 18080)), "18080", InputType.TYPE_CLASS_NUMBER);
        connect.addView(port);
        connect.addView(caption("令牌"));
        token = input(prefs.getString("token", ""), "控制台启动时打印的令牌", InputType.TYPE_CLASS_TEXT);
        connect.addView(token);
        root.addView(connect);

        Button start = filled("启动通道");
        start.setOnClickListener(v -> {
            save();
            // Ask before dialling, not after: the service can only report a timeout, and a
            // timeout is exactly what a missing local-network grant looks like.
            requestLocalNetwork();
            startForegroundService(new Intent(this, ShellService.class));
            note = "已请求启动";
            // Hand the line back to the service once it has had a moment to say something. A note
            // that never clears hides every later state: the screen kept showing "已请求启动"
            // while the service had already moved on to reporting each attempt.
            main.postDelayed(() -> note = "", 2500);
        });
        root.addView(start);

        Button stop = outlined("停止通道");
        stop.setOnClickListener(v -> {
            stopService(new Intent(this, ShellService.class));
            note = "已停止";
            main.postDelayed(() -> note = "", 2500);
        });
        root.addView(stop);

        // A status panel rather than a status line: a tinted badge for the phase, the address it
        // applies to, one line of context, and the last few things that happened. A single line
        // can only ever say one of those at once, which is why a failure always hid the address.
        LinearLayout state = card(inkSoft);
        TextView stateTitle = heading("通道状态", 11, Typeface.NORMAL, inkSoft, 12);
        stateTitle.setLetterSpacing(0.08f);
        state.addView(stateTitle);

        badge = new TextView(this);
        badge.setTextSize(12);
        badge.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        badge.setPadding(dp(10), dp(4), dp(10), dp(4));
        LinearLayout.LayoutParams badgeParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        badgeParams.topMargin = dp(10);
        state.addView(badge, badgeParams);

        targetView = new TextView(this);
        targetView.setTextSize(16);
        targetView.setTextColor(ink);
        targetView.setTypeface(Typeface.MONOSPACE);
        targetView.setTextIsSelectable(true);
        LinearLayout.LayoutParams targetParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        targetParams.topMargin = dp(9);
        state.addView(targetView, targetParams);

        detailView = new TextView(this);
        detailView.setTextSize(12);
        detailView.setTextColor(inkSoft);
        LinearLayout.LayoutParams detailParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        detailParams.topMargin = dp(5);
        state.addView(detailView, detailParams);

        View divider = new View(this);
        divider.setBackgroundColor(hairline);
        LinearLayout.LayoutParams dividerParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1)));
        dividerParams.topMargin = dp(14);
        state.addView(divider, dividerParams);

        recentBox = new LinearLayout(this);
        recentBox.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams recentParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        recentParams.topMargin = dp(10);
        state.addView(recentBox, recentParams);
        root.addView(state);

        Button grant = outlined("申请 Shizuku 权限");
        grant.setTextSize(13);
        grant.setOnClickListener(v -> requestShizuku());
        // No weight here: this list stacks vertically, where a zero width collapses the button
        // instead of stretching it.
        root.addView(grant);

        Button probe = outlined("测试本机 shell");
        probe.setTextSize(13);
        probe.setOnClickListener(v -> {
            note = "测试中…";
            new Thread(() -> {
                final String result = ShellService.probe("id");
                main.post(() -> {
                    note = "shell: " + result.trim();
                    main.postDelayed(() -> note = "", 5000);
                });
            }).start();
        });
        root.addView(probe);

        // What the console will see, so nobody has to walk over to it to find out whether the
        // handset actually reported a model or fell back to "未知机型".
        root.addView(heading(localIdentity(), 12, Typeface.NORMAL, inkSoft, 16));
        root.addView(heading("两项地址都填时先试局域网，不通自动换公网；断线后每 5 秒重连一次",
                12, Typeface.NORMAL, inkSoft, 6));

        setContentView(page);
        // Shizuku's binder may not be there yet (its app not running, or not installed): the
        // listener is optional and must not take the app down with it.
        try { Shizuku.addRequestPermissionResultListener(this); } catch (Throwable ignored) { }
        requestLocalNetwork();
        tick();
    }

    // --- drawing helpers ----------------------------------------------------------------

    private int dp(int value) {
        return Math.round(value * density);
    }

    // The theme is the light one (there is no DayNight NoActionBar in the platform, and this
    // build has no res/ to inherit a style from), so the bars are coloured here instead. Without
    // this the status bar keeps dark icons on the dark background and the clock disappears.
    private void paintSystemBars(boolean night) {
        getWindow().setStatusBarColor(pageBg);
        getWindow().setNavigationBarColor(pageBg);
        View decor = getWindow().getDecorView();
        if (Build.VERSION.SDK_INT >= 30) {
            android.view.WindowInsetsController bars = getWindow().getInsetsController();
            if (bars == null) return;
            int light = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                    | android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            bars.setSystemBarsAppearance(night ? 0 : light, light);
        } else {
            int flags = decor.getSystemUiVisibility();
            flags = night ? (flags & ~(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                    | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR))
                    : (flags | View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                    | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
            decor.setSystemUiVisibility(flags);
        }
    }

    private GradientDrawable round(int fill, int stroke, int radiusDp) {
        GradientDrawable shape = new GradientDrawable();
        shape.setShape(GradientDrawable.RECTANGLE);
        shape.setCornerRadius(dp(radiusDp));
        shape.setColor(fill);
        if (stroke != 0) shape.setStroke(dp(1), stroke);
        return shape;
    }

    private LinearLayout.LayoutParams weight(int topMargin, float weight) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, weight);
        params.topMargin = topMargin;
        return params;
    }

    private TextView heading(String text, int size, int style, int color, int topMargin) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setTypeface(Typeface.DEFAULT, style);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(topMargin);
        view.setLayoutParams(params);
        return view;
    }

    private TextView caption(String text) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(12);
        view.setTextColor(inkSoft);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(12);
        params.bottomMargin = dp(6);
        view.setLayoutParams(params);
        return view;
    }

    // A card: rounded panel, hairline border, the only grouping this layout needs.
    private LinearLayout card(int border) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(4), dp(16), dp(16));
        box.setBackground(round(cardBg, border == inkSoft ? hairline : border, 18));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(18);
        box.setLayoutParams(params);
        return box;
    }

    // The platform's own underline and hint colours are unreadable on this background, and a
    // field nobody can see is a field nobody fills: draw the box instead and colour the focus.
    private EditText input(String value, String hint, int type) {
        EditText edit = new EditText(this);
        edit.setText(value);
        edit.setHint(hint);
        edit.setTextSize(15);
        edit.setTextColor(ink);
        edit.setHintTextColor(inkSoft);
        edit.setInputType(type);
        edit.setSingleLine(true);
        edit.setPadding(dp(13), dp(12), dp(13), dp(12));
        final GradientDrawable shape = round(fieldBg, hairline, 12);
        edit.setBackground(shape);
        edit.setOnFocusChangeListener((v, focused) -> shape.setStroke(dp(1), focused ? accent : hairline));
        return edit;
    }

    private Button filled(String text) {
        Button button = baseButton(text, 0xFFFFFFFF);
        GradientDrawable shape = round(accent, 0, 14);
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x40FFFFFF), shape, null));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(18);
        button.setLayoutParams(params);
        return button;
    }

    private Button outlined(String text) {
        Button button = baseButton(text, ink);
        GradientDrawable shape = round(cardBg, hairline, 14);
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x22000000), shape, null));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(10);
        button.setLayoutParams(params);
        return button;
    }

    private Button baseButton(String text, int color) {
        Button button = new Button(this);
        button.setText(text);
        button.setTextSize(16);
        button.setTextColor(color);
        button.setAllCaps(false);
        button.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        button.setPadding(dp(14), dp(14), dp(14), dp(14));
        button.setMinimumWidth(0);
        button.setMinimumHeight(0);
        button.setStateListAnimator(null);
        return button;
    }

    // --- state --------------------------------------------------------------------------

    private void save() {
        int number;
        try {
            number = Integer.parseInt(port.getText().toString().trim());
        } catch (NumberFormatException notANumber) {
            number = 0;
        }
        getSharedPreferences("remote", MODE_PRIVATE).edit()
                .putString("lan", lan.getText().toString().trim())
                .putString("host", host.getText().toString().trim())
                .putInt("port", number)
                .putString("token", token.getText().toString().trim())
                .apply();
    }

    // Android 17 drops traffic to private addresses for apps that target it without this grant.
    // Only loopback and public addresses keep working, so a console on the same LAN is the one
    // thing that breaks. Asking here is what makes the channel usable at all on a LAN.
    private void requestLocalNetwork() {
        if (Build.VERSION.SDK_INT < 37) return;
        try {
            if (checkSelfPermission(LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED) return;
            requestPermissions(new String[]{LOCAL_NETWORK}, REQUEST_LOCAL);
        } catch (Throwable failed) {
            note = "本地网络权限不可用: " + failed.getClass().getSimpleName();
        }
    }

    @Override public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        if (code == REQUEST_LOCAL) {
            boolean granted = results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED;
            note = granted ? "本地网络权限已授予" : "本地网络权限被拒绝：局域网地址会一直超时";
            main.postDelayed(() -> note = "", 6000);
            return;
        }
        super.onRequestPermissionsResult(code, permissions, results);
    }

    private void requestShizuku() {
        // Shizuku's provider does not ask for the binder itself; it waits for the manager to hand
        // it over, and a freshly installed app is simply never handed one. Asking here is what
        // makes this app visible to it at all.
        if (!askBinder()) {
            note = "Shizuku 服务没有回应（binder 拿不到）";
            return;
        }
        try {
            if (Shizuku.isPreV11()) {
                note = "Shizuku 版本过低（需 v11+）";
                return;
            }
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                note = "Shizuku 已授权";
                return;
            }
            Shizuku.requestPermission(REQUEST);
        } catch (Throwable failed) {
            note = "Shizuku 不可用：" + failed.getClass().getSimpleName() + " " + failed.getMessage();
        }
    }

    // Ask the manager for the binder directly and hand it to the library. True when it answered.
    private boolean askBinder() {
        try {
            android.os.Bundle answer = getContentResolver().call(
                    android.net.Uri.parse("content://moe.shizuku.privileged.api.shizuku"), "getBinder", null, null);
            android.util.Log.i("iDroidRemote", "askBinder bundle=" + (answer == null ? "null" : answer.keySet()));
            if (answer == null) return false;
            android.os.IBinder binder = answer.getBinder("moe.shizuku.privileged.api.intent.extra.BINDER");
            if (binder == null) return false;
            Shizuku.onBinderReceived(binder, null);
            return true;
        } catch (Throwable failed) {
            android.util.Log.e("iDroidRemote", "askBinder failed", failed);
            note = "取 binder 失败: " + failed;
            return false;
        }
    }

    @Override public void onRequestPermissionResult(int requestCode, int grantResult) {
        note = grantResult == PackageManager.PERMISSION_GRANTED ? "Shizuku 已授权" : "Shizuku 被拒绝";
    }

    private void tick() {
        boolean custom = !note.isEmpty();
        int phase = custom ? -1 : ShellService.phase;
        String word;
        int tint;
        if (custom) {
            word = "提示";
            tint = inkSoft;
        } else if (phase == 2) {
            word = "已连接";
            tint = okColor;
        } else if (phase == 3) {
            word = "连接失败";
            tint = errColor;
        } else if (phase == 1) {
            word = "连接中";
            tint = inkSoft;
        } else {
            word = "未启动";
            tint = inkSoft;
        }
        if (tint != lastTint) {
            lastTint = tint;
            badge.setTextColor(tint);
            badge.setBackground(round(Color.argb(26, Color.red(tint), Color.green(tint),
                    Color.blue(tint)), 0, 100));
        }
        badge.setText(word);
        if (custom) {
            targetView.setText("—");
            detailView.setText(note);
        } else if (phase == 2) {
            targetView.setText(ShellService.target);
            detailView.setText(ShellService.route + " · 第 " + ShellService.attempt
                    + " 次 · 已保持 " + duration(ShellService.connectedAt));
        } else if (phase == 3) {
            targetView.setText(ShellService.target.isEmpty() ? "—" : ShellService.target);
            detailView.setText((ShellService.route.isEmpty() ? "" : ShellService.route + " · ")
                    + ShellService.lastError);
        } else if (phase == 1) {
            targetView.setText(ShellService.target);
            detailView.setText("正在连接 · " + ShellService.route);
        } else {
            targetView.setText("—");
            detailView.setText("点「启动通道」开始");
        }
        renderRecent();
        main.postDelayed(this::tick, 1000);
    }

    // Rebuilt only when the service has appended something: the once-a-second repaint above
    // changes the duration, and that must not rebuild a list whose contents did not move.
    private void renderRecent() {
        if (ShellService.recentVersion == lastRecentVersion) return;
        lastRecentVersion = ShellService.recentVersion;
        recentBox.removeAllViews();
        TextView title = new TextView(this);
        title.setText("最近");
        title.setTextSize(11);
        title.setTextColor(inkSoft);
        title.setLetterSpacing(0.08f);
        recentBox.addView(title);
        String[] lines = ShellService.recent();
        if (lines.length == 0) {
            TextView empty = new TextView(this);
            empty.setText("还没有记录");
            empty.setTextSize(12);
            empty.setTextColor(inkSoft);
            empty.setPadding(0, dp(5), 0, 0);
            recentBox.addView(empty);
            return;
        }
        for (String line : lines) {
            TextView row = new TextView(this);
            row.setText(line);
            row.setTextSize(12);
            row.setTextColor(inkSoft);
            row.setTypeface(Typeface.MONOSPACE);
            row.setPadding(0, dp(5), 0, 0);
            recentBox.addView(row);
        }
    }

    private static String duration(long since) {
        if (since <= 0) return "—";
        long seconds = Math.max(0, (System.currentTimeMillis() - since) / 1000);
        if (seconds < 60) return seconds + " 秒";
        if (seconds < 3600) return (seconds / 60) + " 分 " + (seconds % 60) + " 秒";
        return (seconds / 3600) + " 时 " + ((seconds % 3600) / 60) + " 分";
    }

    // Mirrors what ShellService puts in the greeting, in the form a person reads.
    private String localIdentity() {
        String id = "";
        try {
            id = android.provider.Settings.Secure.getString(getContentResolver(),
                    android.provider.Settings.Secure.ANDROID_ID);
        } catch (Throwable unavailable) {
            // A device without a readable identifier simply shows the model alone.
        }
        String model = (Build.MANUFACTURER + " " + Build.MODEL).trim();
        return "本机  " + model + " · Android " + Build.VERSION.RELEASE
                + (id == null || id.isEmpty() ? "" : " · " + id.substring(0, Math.min(8, id.length())));
    }

    @Override protected void onDestroy() {
        try { Shizuku.removeRequestPermissionResultListener(this); } catch (Throwable ignored) { }
        main.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
}
