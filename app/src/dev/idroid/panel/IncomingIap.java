// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import android.os.Handler;
import android.util.Log;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Semaphore;

// Explicitly enabled, secure phone-side RFCOMM endpoint. All control calls
// and callbacks run on main. Only iOS and the accessory interpret the stream.
final class IncomingIap {
  interface Listener {
    boolean onConnected(BluetoothDevice peer);
    void onData(byte[] data);
    void onDisconnected();
  }

  private static final UUID PHONE = UUID.fromString("00000000-deca-fade-deca-deafdecacafe");
  private static final String TAG = "iDroidBLE";
  private final BluetoothAdapter adapter;
  private final Handler main;
  private final Listener listener;
  private BluetoothServerSocket server;
  private Session active;

  IncomingIap(BluetoothAdapter adapter, Handler main, Listener listener) {
    this.adapter = adapter;
    this.main = main;
    this.listener = listener;
  }

  boolean start() {
    if (server != null)
      return true;
    if (adapter == null)
      return false;
    try {
      BluetoothServerSocket endpoint = adapter.listenUsingRfcommWithServiceRecord("iAP2", PHONE);
      server = endpoint;
      new Thread(() -> accept(endpoint), "iap-accept").start();
      Log.i(TAG, "Incoming RFCOMM listening");
      return true;
    } catch (IOException | SecurityException unavailable) {
      Log.w(TAG, "Incoming RFCOMM unavailable");
      return false;
    }
  }

  private static void close(Closeable socket) {
    try {
      socket.close();
    } catch (IOException | SecurityException ignored) {
    }
  }

  private void accept(BluetoothServerSocket endpoint) {
    Semaphore pending = new Semaphore(1);
    try {
      while (true) {
        BluetoothSocket socket = endpoint.accept();
        if (!pending.tryAcquire()) {
          close(socket);
          continue;
        }
        if (!main.post(() -> {
              pending.release();
              if (server != endpoint || active != null || !bonded(socket.getRemoteDevice())) {
                close(socket);
                return;
              }
              Session session = new Session(socket);
              active = session;
              boolean accepted = listener.onConnected(socket.getRemoteDevice());
              if (active != session)
                return;
              if (!accepted) {
                active = null;
                close(socket);
                Log.i(TAG, "Incoming RFCOMM rejected");
                return;
              }
              Log.i(TAG, "Incoming RFCOMM accepted");
              session.writer.start();
              session.reader.start();
            })) {
          close(socket);
          return;
        }
      }
    } catch (IOException | SecurityException end) {
      main.post(() -> {
        if (server == endpoint) {
          server = null;
          Log.w(TAG, "Incoming RFCOMM listener ended");
        }
      });
    } finally {
      close(endpoint);
    }
  }

  private static boolean bonded(BluetoothDevice peer) {
    try {
      return peer != null && peer.getBondState() == BluetoothDevice.BOND_BONDED;
    } catch (SecurityException denied) {
      return false;
    }
  }

  void stop() {
    BluetoothServerSocket endpoint = server;
    server = null;
    if (endpoint != null)
      close(endpoint);
    disconnect();
  }

  void disconnect() {
    if (active != null)
      active.finish("local");
  }

  // A false result means no bytes were queued. Never truncate the stream.
  boolean write(byte[] bytes) {
    if (active == null || bytes == null || bytes.length > 65535)
      return false;
    if (bytes.length == 0 || active.out.offer(bytes.clone()))
      return true;
    active.finish("queue-full");
    return false;
  }

  private final class Session {
    final BluetoothSocket socket;
    final ArrayBlockingQueue<byte[]> out = new ArrayBlockingQueue<>(32);
    final Semaphore inbound = new Semaphore(16);
    final Thread reader = new Thread(this::readLoop, "iap-in");
    final Thread writer = new Thread(this::writeLoop, "iap-out");
    long received;
    volatile long sent;

    Session(BluetoothSocket socket) {
      this.socket = socket;
    }

    void finish(String reason) {
      if (active != this)
        return;
      active = null;
      reader.interrupt();
      writer.interrupt();
      close(socket);
      Log.i(TAG, "Incoming RFCOMM ended " + reason + " rx=" + received + " tx=" + sent);
      listener.onDisconnected();
    }

    void readLoop() {
      try {
        InputStream input = socket.getInputStream();
        byte[] buffer = new byte[512];
        while (!Thread.currentThread().isInterrupted()) {
          int n = input.read(buffer);
          if (n < 0) {
            main.post(() -> finish("eof"));
            return;
          }
          if (n == 0)
            continue;
          inbound.acquire();
          byte[] data = Arrays.copyOf(buffer, n);
          if (!main.post(() -> {
                inbound.release();
                if (active == this) {
                  if (received == 0)
                    Log.i(TAG, "Incoming RFCOMM first rx=" + data.length);
                  received += data.length;
                  listener.onData(data);
                }
              })) {
            writer.interrupt();
            close(socket);
            return;
          }
        }
      } catch (InterruptedException stopped) {
        Thread.currentThread().interrupt();
      } catch (IOException | SecurityException end) {
        main.post(() -> finish("read"));
      }
    }

    void writeLoop() {
      try {
        OutputStream output = socket.getOutputStream();
        while (!Thread.currentThread().isInterrupted()) {
          byte[] bytes = out.take();
          output.write(bytes);
          if (sent == 0)
            Log.i(TAG, "Incoming RFCOMM first tx=" + bytes.length);
          sent += bytes.length;
        }
      } catch (InterruptedException stopped) {
        Thread.currentThread().interrupt();
      } catch (IOException | SecurityException end) {
        main.post(() -> finish("write"));
      }
    }
  }
}
