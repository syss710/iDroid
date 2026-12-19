// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.content.Context;
import android.util.Log;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.util.Locale;

// A car only tries once, and logcat rotates away exactly those lines: the buffer is shared with
// the whole system and a boot plus one CarPlay attempt is enough to lose them. The same lines are
// therefore kept in the app's own directory, rotated by hand, and small enough to pull whole.
final class RadioLog {
  private static final long LIMIT = 1L << 21;
  private static File file;

  private RadioLog() {}

  static synchronized void init(Context context) {
    if (file == null && context != null)
      file = new File(Kernel.home(context), "radio.log");
  }

  static void log(String tag, String message) {
    Log.i(tag, message);
    write(message);
  }

  static synchronized void write(String message) {
    if (file == null)
      return;
    try {
      if (file.length() > LIMIT) {
        File old = new File(file.getParentFile(), "radio.old.log");
        //noinspection ResultOfMethodCallIgnored
        old.delete();
        //noinspection ResultOfMethodCallIgnored
        file.renameTo(old);
      }
      String stamp = String.format(Locale.ROOT, "%1$tH:%1$tM:%1$tS.%1$tL ",
          System.currentTimeMillis());
      try (FileWriter out = new FileWriter(file, true)) {
        out.write(stamp + message + "\n");
      }
    } catch (IOException unwritable) {
      file = null;
    }
  }
}
