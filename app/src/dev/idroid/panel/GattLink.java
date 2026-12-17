// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.bluetooth.*;
import android.content.Context;
import android.os.*;
import java.nio.*;
import java.util.*;
import java.util.concurrent.BlockingQueue;

// One Android GATT client. Only the guest sees the local ATT handles.
// Bluetooth Core Vol 3 Part F (ATT), Vol 4 Part E (HCI events).
final class GattLink extends BluetoothGattCallback {
  private final Handler main = new Handler(Looper.getMainLooper());
  private final BlockingQueue<byte[]> events;
  private final ArrayList<Attribute> table = new ArrayList<>();
  private final AttRead reads = new AttRead();
  private final AttWrite writes = new AttWrite();
  private BluetoothGatt gatt;
  private byte[] peer, pending;
  private boolean connected;
  private int mtu = 23;

  GattLink(BlockingQueue<byte[]> events) {
    this.events = events;
  }

  void connect(Context context, BluetoothDevice device, byte[] address) {
    close(false);
    peer = address;
    try {
      if (device != null)
        gatt = device.connectGatt(context, false, this, BluetoothDevice.TRANSPORT_LE);
    } catch (SecurityException ignored) {
    }
    if (gatt == null) {
      complete(0x3e);
      return;
    }
    final BluetoothGatt target = gatt;
    main.postDelayed(() -> {
      if (gatt == target && !connected)
        close(true);
    }, 20000);
  }

  private void complete(int status) {
    byte[] p = {4, 62, 19, 1, (byte) status, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 24, 0, 0, 0, (byte) 200, 0, 0};
    System.arraycopy(peer, 0, p, 8, 7);
    events.offer(p);
    connected = status == 0;
  }

  void close(boolean notify) {
    if (gatt == null)
      return;
    BluetoothGatt old = gatt;
    gatt = null;
    if (notify) {
      if (connected)
        events.offer(new byte[] {4, 5, 4, 0, 1, 0, 19});
      else
        complete(0x3e);
    }
    connected = false;
    clearPending();
    reads.clear();
    writes.clear();
    mtu = 23;
    table.clear();
    try {
      old.close();
    } catch (SecurityException ignored) {
    }
  }

  @Override
  public void onConnectionStateChange(BluetoothGatt g, int code, int state) {
    main.post(() -> {
      if (gatt != g)
        return;
      try {
        if (code == 0 && state == BluetoothProfile.STATE_CONNECTED && g.discoverServices())
          return;
      } catch (SecurityException ignored) {
      }
      close(true);
    });
  }

  private static byte[] uuid(UUID id) {
    long hi = id.getMostSignificantBits(), lo = id.getLeastSignificantBits();
    if (lo == 0x800000805f9b34fbL && (hi & 0xffff0000ffffffffL) == 0x1000L)
      return new byte[] {(byte) (hi >> 32), (byte) (hi >> 40)};
    return ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).putLong(lo).putLong(hi).array();
  }

  private static final class Attribute {
    int handle, end;
    byte[] type, value;
    BluetoothGattCharacteristic target;
    BluetoothGattDescriptor descriptor;
  }

  private Attribute add(byte[] type, byte[] value) {
    Attribute a = new Attribute();
    a.type = type;
    a.value = value;
    a.handle = a.end = table.size() + 1;
    table.add(a);
    return a;
  }

  @Override
  public void onServicesDiscovered(BluetoothGatt g, int code) {
    main.post(() -> {
      if (gatt != g || connected)
        return;
      if (code != 0) {
        close(true);
        return;
      }
      for (BluetoothGattService s : g.getServices()) {
        Attribute service = add(new byte[] {(byte) s.getType(), 40}, uuid(s.getUuid()));
        for (BluetoothGattCharacteristic c : s.getCharacteristics()) {
          byte[] type = uuid(c.getUuid());
          int handle = table.size() + 2;
          byte[] declaration = new byte[3 + type.length];
          declaration[0] = (byte) c.getProperties();
          declaration[1] = (byte) handle;
          declaration[2] = (byte) (handle >> 8);
          System.arraycopy(type, 0, declaration, 3, type.length);
          add(new byte[] {3, 40}, declaration);
          add(type, null).target = c;
          for (BluetoothGattDescriptor d : c.getDescriptors()) add(uuid(d.getUuid()), null).descriptor = d;
        }
        service.end = table.size();
      }
      android.util.Log.i("iDroidBLE", "GATT services " + g.getServices().size());
      complete(0);
    });
  }

  private static int word(byte[] p, int i) {
    return (p[i] & 255) | ((p[i + 1] & 255) << 8);
  }
  private void reply(byte[] att) {
    byte[] frame = new byte[att.length + 9];
    frame[0] = 2;
    frame[1] = 1;
    frame[2] = 32;
    frame[3] = (byte) (att.length + 4);
    frame[5] = (byte) att.length;
    frame[7] = 4;
    System.arraycopy(att, 0, frame, 9, att.length);
    events.offer(frame);
  }
  private void error(byte[] req, int error) {
    if ((req[0] & 64) == 0)
      reply(new byte[] {1, req[0], req.length > 2 ? req[1] : 0, req.length > 2 ? req[2] : 0, (byte) error});
  }

  void request(byte[] p) {
    if (!connected || p.length == 0)
      return;
    int op = p[0] & 255;
    if (op == 30)
      return;
    if ((op != 24 && p.length < 3) || p.length > mtu || (AttRead.isRead(p) && !AttRead.valid(p))) {
      if (op == 22)
        writes.reject(4);
      error(p, 4);
      return;
    }
    if (pending != null) {
      if (op == 22)
        writes.reject(14);
      error(p, 14);
      return;
    }
    byte[] continuation = reads.resume(p, mtu);
    if (continuation != null) {
      reply(continuation);
      return;
    }
    if (op == 24) {
      if (p.length != 2 || (p[1] != 0 && p[1] != 1)) {
        writes.clear();
        error(p, 4);
        return;
      }
      byte[] commit = writes.execute(p[1] == 1);
      if (commit == null)
        error(p, 14);
      else if (commit.length == 0)
        reply(new byte[] {25});
      else
        writeCharacteristic(table.get(word(commit, 1) - 1).target, commit);
      return;
    }
    int start = word(p, 1);
    if (op == 2) {
      mtu = Math.max(23, Math.min(185, start));
      reply(new byte[] {3, (byte) 185, 0});
      return;
    }
    if (start == 0 || start > table.size()) {
      if (op == 22)
        writes.reject(1);
      error(p, op == 22 || op == 18 || AttRead.isRead(p) ? 1 : 10);
      return;
    }
    if (op == 22) {
      BluetoothGattCharacteristic target = table.get(start - 1).target;
      if (target == null || (target.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE) == 0) {
        error(p, writes.reject(3));
        return;
      }
      int code = writes.prepare(p);
      if (code != 0)
        error(p, code);
      else {
        byte[] echo = p.clone();
        echo[0] = 23;
        reply(echo);
      }
      return;
    }
    if (AttRead.isRead(p) || op == 18 || op == 82) {
      Attribute a = table.get(start - 1);
      if (a.descriptor != null) {
        if (op == 82) {
          error(p, 14);
          return;
        }
        BluetoothGattDescriptor d = a.descriptor;
        try {
          if (AttRead.isRead(p) && gatt.readDescriptor(d)) {
            waitForCallback(p);
            return;
          }
          if (op == 18) {
            if (Arrays.equals(a.type, new byte[] {2, 41})) {
              if (p.length != 5 || word(p, 3) > 3) {
                error(p, 13);
                return;
              }
              if (!gatt.setCharacteristicNotification(d.getCharacteristic(), word(p, 3) != 0)) {
                error(p, 14);
                return;
              }
            }
            d.setValue(Arrays.copyOfRange(p, 3, p.length));
            if (gatt.writeDescriptor(d)) {
              waitForCallback(p);
              return;
            }
          }
        } catch (SecurityException ignored) {
        }
        error(p, 14);
        return;
      }
      if (a.target == null) {
        if (AttRead.isRead(p))
          reply(reads.respond(p, a.value, mtu));
        else
          error(p, 3);
        return;
      }
      if (!AttRead.isRead(p)) {
        writeCharacteristic(a.target, p);
        return;
      }
      try {
        if (gatt.readCharacteristic(a.target)) {
          waitForCallback(p);
          return;
        }
      } catch (SecurityException ignored) {
      }
      error(p, 14);
      return;
    }
    if (op != 16 && op != 8 && op != 4 && op != 6) {
      error(p, 6);
      return;
    }
    if (p.length < 5 || (op != 4 && p.length < 7)) {
      error(p, 4);
      return;
    }
    int end = word(p, 3);
    byte[] type = Arrays.copyOfRange(p, 5, op == 6 ? 7 : p.length);
    for (Attribute a : table) {
      if (a.handle < start || a.handle > end || (op != 4 && !Arrays.equals(a.type, type)))
        continue;
      ByteBuffer b = ByteBuffer.allocate(mtu).order(ByteOrder.LITTLE_ENDIAN);
      b.put((byte) (op + 1));
      if (op == 6) {
        if (!Arrays.equals(a.value, Arrays.copyOfRange(p, 7, p.length)))
          continue;
        b.putShort((short) a.handle).putShort((short) a.end);
      } else if (op == 4) {
        b.put((byte) (a.type.length == 2 ? 1 : 2)).putShort((short) a.handle).put(a.type);
      } else {
        if (a.value == null) {
          error(p, 2);
          return;
        }
        b.put((byte) (a.value.length + (op == 16 ? 4 : 2))).putShort((short) a.handle);
        if (op == 16)
          b.putShort((short) a.end);
        b.put(a.value);
      }
      reply(Arrays.copyOf(b.array(), b.position()));
      return;
    }
    error(p, 10);
  }

  // Android callbacks carry no transaction ID. On timeout, retire the link
  // so a late callback cannot complete another request on the same handle.
  private final Runnable timeout = () -> {
    if (pending != null)
      close(true);
  };

  private void waitForCallback(byte[] request) {
    pending = request;
    main.postDelayed(timeout, 25000);
  }

  private void clearPending() {
    main.removeCallbacks(timeout);
    pending = null;
  }

  private void writeCharacteristic(BluetoothGattCharacteristic c, byte[] request) {
    boolean command = request[0] == 82;
    int permission = command ? BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE
                             : BluetoothGattCharacteristic.PROPERTY_WRITE;
    if ((c.getProperties() & permission) == 0) {
      error(request, 3);
      return;
    }
    try {
      c.setWriteType(command ? BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                             : BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
      if (c.setValue(Arrays.copyOfRange(request, 3, request.length)) && gatt.writeCharacteristic(c)) {
        waitForCallback(request);
        return;
      }
    } catch (SecurityException ignored) {
    }
    error(request, 14);
  }

  @Override
  public void onDescriptorRead(BluetoothGatt g, BluetoothGattDescriptor d, int code) {
    byte[] data = d.getValue();
    main.post(() -> {
      if (g != gatt || pending == null || !AttRead.isRead(pending)
          || table.get(word(pending, 1) - 1).descriptor != d)
        return;
      if (code == 0 && data != null)
        reply(reads.respond(pending, data, mtu));
      else
        error(pending, code > 0 && code < 128 ? code : 14);
      clearPending();
    });
  }

  @Override
  public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int code) {
    main.post(() -> {
      if (g != gatt || pending == null || pending[0] != 18 || table.get(word(pending, 1) - 1).descriptor != d)
        return;
      if (code == 0)
        reply(new byte[] {19});
      else
        error(pending, code > 0 && code < 128 ? code : 14);
      clearPending();
    });
  }

  @Override
  public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
    byte[] data = c.getValue();
    if (data == null)
      return;
    main.post(() -> {
      if (g != gatt || !connected)
        return;
      for (Attribute a : table)
        if (a.target == c) {
          byte[] message = new byte[3 + Math.min(data.length, mtu - 3)];
          // Android confirms indications on the physical connection.
          message[0] = 27;
          message[1] = (byte) a.handle;
          message[2] = (byte) (a.handle >> 8);
          System.arraycopy(data, 0, message, 3, message.length - 3);
          reply(message);
          return;
        }
    });
  }

  @Override
  public void onCharacteristicRead(BluetoothGatt g, BluetoothGattCharacteristic c, int code) {
    byte[] data = c.getValue();
    main.post(() -> {
      if (g != gatt || pending == null || !AttRead.isRead(pending)
          || table.get(word(pending, 1) - 1).target != c)
        return;
      if (code == 0 && data != null)
        reply(reads.respond(pending, data, mtu));
      else
        error(pending, code > 0 && code < 128 ? code : 14);
      clearPending();
    });
  }
  @Override
  public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int code) {
    main.post(() -> {
      if (g != gatt || pending == null || AttRead.isRead(pending)
          || table.get(word(pending, 1) - 1).target != c)
        return;
      if (code != 0)
        error(pending, code < 128 ? code : 14);
      else if (pending[0] == 18)
        reply(new byte[] {19});
      else if (pending[0] == 24)
        reply(new byte[] {25});
      clearPending();
    });
  }
}
