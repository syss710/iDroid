// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.app.Activity;
import android.app.AlertDialog;
import android.text.InputType;
import android.widget.EditText;
import android.widget.Toast;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Locale;

/**
 * The Bluetooth address this phone presents to the guest.
 *
 * <p>Android redacts the radio's own address, so the panel cannot read it. The guest's virtual
 * controller publishes the address provisioned here instead, which keeps one radio: a device
 * that paired with the host addresses the same address inside iOS. Unset, the controller keeps
 * the model address it was built with.
 */
final class RadioAddress {
  private static final String NAME = "bluetooth-address";
  // The CarPlay work used this file for the same address; keep reading it.
  private static final String LEGACY = "carplay-phone";

  static String normalize(String text) {
    String s = text.trim().toUpperCase(Locale.ROOT);
    if (!s.matches("[0-9A-F]{12}|[0-9A-F]{2}([:-])[0-9A-F]{2}(?:\\1[0-9A-F]{2}){4}"))
      return null;
    s = s.replace(":", "").replace("-", "");
    return s.equals("000000000000") || s.equals("FFFFFFFFFFFF") || s.equals("020000000000") ? null : s;
  }

  static String read(File home) {
    String found = readFile(new File(home, NAME), 20);
    return found != null ? found : readFile(new File(home, LEGACY), 20);
  }

  private static String readFile(File file, long limit) {
    if (!file.isFile() || file.length() > limit) return null;
    try {
      return normalize(new String(Files.readAllBytes(file.toPath()), StandardCharsets.US_ASCII));
    } catch (IOException unavailable) {
      return null;
    }
  }

  /** Writes the address atomically, or clears it when {@code value} is null. */
  static boolean write(File home, String value) throws IOException {
    File file = new File(home, NAME);
    if (value == null) {
      Files.deleteIfExists(file.toPath());
      return true;
    }
    String address = normalize(value);
    if (address == null) return false;
    File temp = File.createTempFile(NAME, ".tmp", home);
    try {
      Files.write(temp.toPath(), address.getBytes(StandardCharsets.US_ASCII));
      Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE,
          StandardCopyOption.REPLACE_EXISTING);
    } finally {
      temp.delete();
    }
    return true;
  }

  /** The address as one row's detail: what the guest will present, or that it is unset. */
  static String summary(File home) {
    String address = read(home);
    return address == null ? null : format(address);
  }

  static String format(String digits) {
    StringBuilder out = new StringBuilder(17);
    for (int i = 0; i < digits.length(); i += 2) {
      if (i > 0) out.append(':');
      out.append(digits, i, i + 2);
    }
    return out.toString();
  }

  /** Asks for the address; {@code refresh} runs after it is saved or cleared. */
  static void show(Activity activity, Runnable refresh) {
    File home = Kernel.home(activity);
    EditText input = new EditText(activity);
    input.setSingleLine();
    input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
    input.setHint("AA:BB:CC:DD:EE:FF");
    String old = read(home);
    if (old != null) input.setText(format(old));
    AlertDialog.Builder builder = new AlertDialog.Builder(activity)
        .setTitle(R.string.bluetooth_address)
        .setMessage(R.string.bluetooth_address_detail)
        .setView(input)
        .setNegativeButton(android.R.string.cancel, null)
        .setPositiveButton(R.string.save, null);
    if (old != null) builder.setNeutralButton(R.string.clear, null);
    AlertDialog dialog = builder.show();
    android.view.View.OnClickListener update = button -> {
      boolean clear = button == dialog.getButton(AlertDialog.BUTTON_NEUTRAL);
      if (!clear && normalize(input.getText().toString()) == null) {
        input.setError(activity.getString(R.string.bluetooth_address_invalid));
        return;
      }
      try {
        write(home, clear ? null : input.getText().toString());
      } catch (IOException failure) {
        input.setError(activity.getString(R.string.bluetooth_address_failed));
        return;
      }
      dialog.dismiss();
      refresh.run();
      Toast.makeText(activity, R.string.bluetooth_address_restart, Toast.LENGTH_SHORT).show();
    };
    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(update);
    if (dialog.getButton(AlertDialog.BUTTON_NEUTRAL) != null)
      dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(update);
  }

  private RadioAddress() {}
}
