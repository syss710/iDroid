// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.remote;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

// The process Shizuku starts for this app. It inherits the shell identity adb has, so run-as,
// am, input and setprop debug.* behave exactly as they do over adb. Only this app's own binder
// reaches it - the service is not exported.
public final class RemoteUserService extends IRemoteService.Stub {
    @Override public String run(String command) {
        StringBuilder output = new StringBuilder();
        Process process = null;
        try {
            process = Runtime.getRuntime().exec(new String[]{"sh", "-c", command});
            final Process held = process;
            final StringBuilder errors = new StringBuilder();
            Thread spew = new Thread(() -> drain(held.getErrorStream(), errors), "remote-stderr");
            spew.setDaemon(true);
            spew.start();
            drain(process.getInputStream(), output);
            if (!process.waitFor(180, TimeUnit.SECONDS)) {
                process.destroy();
                output.append("\n[超时]");
            }
            spew.join(2000);
            if (errors.length() > 0) output.append(errors);
        } catch (Exception failed) {
            output.append("执行失败: ").append(failed.getClass().getSimpleName())
                    .append(": ").append(failed.getMessage()).append('\n');
        } finally {
            if (process != null) process.destroy();
        }
        return output.toString();
    }

    private static void drain(InputStream in, StringBuilder into) {
        byte[] buffer = new byte[8192];
        try {
            int n;
            while ((n = in.read(buffer)) > 0) into.append(new String(buffer, 0, n, StandardCharsets.UTF_8));
        } catch (IOException ignored) {
        }
    }
}
