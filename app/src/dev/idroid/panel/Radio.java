// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.bluetooth.*;
import android.bluetooth.le.ScanResult;
import android.content.*;
import android.net.wifi.WifiManager;
import android.os.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;

// H4 event formats from Bluetooth Core Vol 4 Part E, 7.7.38 and 7.7.65.2.
// Only the authenticated controller can start this session.
final class Radio extends BroadcastReceiver implements BluetoothScan.Listener {
  private final Context context;
  private final BluetoothAdapter adapter;
  private final Handler main = new Handler(Looper.getMainLooper());
  private final BluetoothScan scan = new BluetoothScan();
  private final BlockingQueue<byte[]> events = new ArrayBlockingQueue<>(256);
  private final BluetoothReports.Advertisements last = new BluetoothReports.Advertisements();
  private final Map<String, BluetoothDevice> devices = new LinkedHashMap<>();
  private final GattLink link = new GattLink(events);
  private boolean running, owned, inquiry, registered;
  private boolean discovering;
  private String panelName;
  private String carplayVehicle;
  private final BluetoothReports.Inquiry found = new BluetoothReports.Inquiry();
  private final Runnable stopDiscovery = this::stopDiscovery;
  private final Runnable replay = () -> {
    if (!inquiry)
      return;
    found.replay(SystemClock.elapsedRealtime(), events);
  };

  Radio(Context context) {
    this.context = context;
    current = this;
    adapter = context.getSystemService(BluetoothManager.class).getAdapter();
    // The controller answers AVDTP in plain Java; this is where its negotiation shows up.
    if (android.util.Log.isLoggable("iDroidBLE", android.util.Log.INFO))
      Avdtp.trace = line -> android.util.Log.i("iDroidBLE", line);
  }

  // The instance whose link the guest is on. There is one radio and one session, and the panel's
  // other classes reach it through here to speak a message of their own on that link.
  private static Radio current;

  // A message for the guest alone, spoken in the middle of the accessory's own stream: the same
  // channel onData() forwards the car's bytes on. inject(), not data(): the latter is also the
  // panel's own reader of this link, and a frame put through it comes back as the car's.
  // The car's own Bluetooth address, which a start session names as its third parameter. Taken
  // from the device that dialled iAP2 in, not from this phone: the message describes the car.
  static String peerAddress() {
    Radio radio = current;
    if (radio == null || radio.iapPeer == null) return null;
    try {
      return radio.iapPeer.getAddress();
    } catch (RuntimeException gone) {
      return null;
    }
  }

  static boolean injectToGuest(byte[] frame) {
    Radio radio = current;
    if (radio == null || radio.incomingMux == null || !radio.incomingMux.ready()
        || frame == null) return false;
    radio.incomingMux.inject(frame);
    return true;
  }

  void run(InputStream in, OutputStream out) throws IOException, InterruptedException {
    Thread writer = new Thread(() -> {
      try {
        while (!Thread.interrupted()) out.write(events.take());
      } catch (InterruptedException | IOException end) {
        try {
          in.close();
        } catch (IOException ignored) {
        }
      }
    }, "radio-events");
    writer.start();
    RadioLog.init(context);
    carplayVehicle = carplayVehicle();
    try {
      int state;
      while ((state = in.read()) >= 0) {
        if (state == 13) {
          main.post(this::listenIap);
          continue;
        }
        if (state == 14 || state == 15) {
          byte[] answer = new byte[7];
          new DataInputStream(in).readFully(answer);
          boolean accepted = state == 14;
          main.post(() -> answerIap(answer, accepted));
          continue;
        }
        if (state == 17) {
          // Classic presence: scan enable, then the guest's local name.
          byte[] frame = new byte[2];
          new DataInputStream(in).readFully(frame);
          byte[] text = new byte[frame[1] & 255];
          new DataInputStream(in).readFully(text);
          int enable = frame[0] & 255;
          main.post(() -> present(enable, new String(text, StandardCharsets.UTF_8)));
          continue;
        }
        if (state == 4) {
          byte[] peer = new byte[7];
          new DataInputStream(in).readFully(peer);
          main.post(() -> {
            StringBuilder key = new StringBuilder();
            for (int i = 6; i > 0; i--) {
              if (i != 6)
                key.append(':');
              key.append(String.format(Locale.ROOT, "%02X", peer[i] & 255));
            }
            link.connect(context, devices.get(key.toString()), peer);
          });
          continue;
        }
        if (state == 5) {
          main.post(() -> link.close(true));
          continue;
        }
        if (state == 6) {
          int n = in.read();
          if (n < 1)
            break;
          byte[] att = new byte[n];
          new DataInputStream(in).readFully(att);
          main.post(() -> link.request(att));
          continue;
        }
        if (state == 7) {
          byte[] peer = new byte[6];
          new DataInputStream(in).readFully(peer);
          main.post(() -> openClassic(peer));
          continue;
        }
        if (state == 8) {
          main.post(this::authenticate);
          continue;
        }
        if (state == 11 || state == 12) {
          int size = in.read();
          if (state == 12)
            size |= in.read() << 8;
          if (size < 5 || size > 1012)
            break;
          byte[] packet = new byte[size];
          new DataInputStream(in).readFully(packet);
          main.post(() -> {
            if (up) {
              if (incomingMux != null) incomingMux.receive(packet, this::otherPacket);
              else otherPacket(packet);
            }
          });
          continue;
        }
        if (state == 10) {
          main.post(() -> {
            if (encrypted)
              encryption(0);
            else if (Build.VERSION.SDK_INT < 36)
              encryption(17);
            else {
              waitingEncryption = true;
              main.removeCallbacks(encryptionTimeout);
              main.postDelayed(encryptionTimeout, 5000);
            }
          });
          continue;
        }
        if (state == 9) {
          main.post(() -> endClassic(up ? 22 : 2));
          continue;
        }
        if (state > 3)
          break;
        final int request = state;
        main.post(() -> update(request));
      }
    } finally {
      writer.interrupt();
      main.post(() -> {
        releaseMulticast();
        restore();
        if (incoming != null) incoming.stop();
        update(0);
        stopDiscovery();
        endClassic(22);
        link.close(false);
      });
    }
  }

  // Classic sessions follow Android's actual BR/EDR ACL broadcasts. SDP opens
  // the physical link. Authentication is only requested by HCI Authentication
  // Requested; Android owns user confirmation and the link key.
  private IncomingIap incoming;
  // Allow Wi-Fi mDNS
  // only for the opted-in incoming iAP session, never for idle listening.
  private WifiManager.MulticastLock multicast;
  private void acquireMulticast() {
    if (multicast != null) return;
    try {
      WifiManager wifi = context.getApplicationContext().getSystemService(WifiManager.class);
      if (wifi == null) return;
      WifiManager.MulticastLock lock = wifi.createMulticastLock("iDroid:iAP");
      lock.setReferenceCounted(false);
      lock.acquire();
      multicast = lock;
      android.util.Log.i("iDroidBLE", "Incoming iAP multicast enabled");
    } catch (RuntimeException unavailable) {
      android.util.Log.w("iDroidBLE", "Incoming iAP multicast unavailable");
    }
  }

  private void releaseMulticast() {
    if (multicast == null) return;
    try {
      multicast.release();
      multicast = null;
      android.util.Log.i("iDroidBLE", "Incoming iAP multicast released");
    } catch (RuntimeException unavailable) {
      android.util.Log.w("iDroidBLE", "Incoming iAP multicast release failed");
    }
  }

  private IncomingRfcomm incomingMux;
  // The head unit's network is held for its traffic, not for the Bluetooth link: keep checking
  // until the session lets go of it.
  private final Runnable releaseCarplay = new Runnable() {
    @Override public void run() {
      if (!AccessoryJoin.releaseIfIdle(45000)) main.postDelayed(this, 15000);
    }
  };
  private IapSdp discovery;
  private BluetoothDevice iapPeer;
  private byte[] pendingAddress;
  private boolean inboundAcl;
  private final ByteArrayOutputStream early = new ByteArrayOutputStream();
  private final Runnable iapTimeout = () -> {
    if (incoming != null && iapPeer != null && (incomingMux == null || !incomingMux.ready()))
      incoming.disconnect();
  };

  // Report a connected accessory to the guest as the CarPlay vehicle it announced itself to be over
  // iAP2, with the 128-bit UUID the car keeps in its own advertisement (which Android never hands
  // over) added to what the radio could offer.
  private void announceVehicle(BluetoothDevice peer) {
    try {
      final long now = SystemClock.elapsedRealtime();
      final String mac = peer.getAddress();
      String name = peer.getName();
      int cod = 0x1f00;
      BluetoothClass cls = peer.getBluetoothClass();
      if (cls != null && cls.getDeviceClass() != 0) cod = cls.getDeviceClass();
      ParcelUuid[] cache = peer.getUuids();
      // The car may already advertise the CarPlay vehicle UUID itself; a second copy in the EIR
      // is not a second service, so offer the list without it and add it once.
      java.util.List<UUID> offered = new java.util.ArrayList<>((cache == null ? 0 : cache.length) + 1);
      for (int i = 0; cache != null && i < cache.length; ++i) {
        UUID id = cache[i].getUuid();
        if (BluetoothReports.CARPLAY_VEHICLE.equals(id) || offered.contains(id))
          continue;
        offered.add(id);
      }
      offered.add(BluetoothReports.CARPLAY_VEHICLE);
      UUID[] ids = offered.toArray(new UUID[0]);
      found.seen(mac, -50, now);
      found.metadata(mac, cod, name, ids, now, events);
      RadioLog.log("iDroidBLE", "carplay announce " + mac + " " + name
          + " ids=" + Arrays.toString(ids));
    } catch (RuntimeException ignored) {
    }
  }

  private void otherPacket(byte[] packet) {
    if (discovery == null || !discovery.receive(packet)) sdp.receive(packet);
  }

  private void listenIap() {
    if (incoming != null) return;
    incoming = new IncomingIap(adapter, main, new IncomingIap.Listener() {
      public boolean onConnected(BluetoothDevice peer) {
        RadioLog.log("iDroidBLE", "iAP2 from " + peer.getAddress() + " " + peer.getName());
        // A device this phone is already connected to never appears in a scan, so the guest would
        // never see the car's CarPlay ability - and it is that sighting which starts carkitd. An
        // accessory that has just spoken iAP2 to us is announced here instead of waiting for a scan
        // that cannot happen.
        announceVehicle(peer);
        if (iapPeer != null || (address != null && (!up || !peer.equals(classic)))) return false;
        iapPeer = peer;
        early.reset();
        acquireMulticast();
        beginIncoming(peer);
        return true;
      }
      public void onData(byte[] bytes) {
        if (incomingMux != null) incomingMux.data(bytes);
        else if (early.size()+bytes.length<=8192) early.write(bytes,0,bytes.length);
        else incoming.disconnect();
      }
      public void onDisconnected() {
        releaseMulticast();
        main.removeCallbacks(iapTimeout);
        // The head unit closes this link itself once the Wi-Fi handoff is done, so its loss is
        // not the end of the session; only an accessory nobody is reaching is let go.
        main.removeCallbacks(releaseCarplay);
        main.postDelayed(releaseCarplay, 45000);
        iapPeer=null;
        early.reset();
        discovery=null;
        IncomingRfcomm old=incomingMux;
        incomingMux=null;
        if (old!=null) old.close();
        if (pendingAddress!=null) {
          byte[] failed={4,3,11,4,1,0,0,0,0,0,0,0,1,0};
          System.arraycopy(pendingAddress,0,failed,6,6);
          events.offer(failed);
          pendingAddress=null;
        }
        if (inboundAcl) endClassic(19);
      }
    });
    incoming.start();
    if (carplayVehicle != null) {
      // A car recognises an iPhone by the Apple side of wireless CarPlay. Android builds the SRDB
      // from the records this process creates, so that UUID is published as a service that is
      // never dialled - the car's own query is what sees it.
      incoming.announce(IncomingIap.PHONE_WIRELESS);
    }
  }

  private void answerIap(byte[] answer, boolean accepted) {
    if (pendingAddress==null || !Arrays.equals(pendingAddress, Arrays.copyOf(answer,6))) return;
    byte[] peer=pendingAddress;
    pendingAddress=null;
    android.util.Log.i("iDroidBLE","Incoming HCI accepted="+accepted);
    if (!accepted) { incoming.disconnect(); return; }
    inboundAcl=true;
    openClassic(peer);
    if (classic!=null && !up) connectedClassic();
    if (up && iapPeer!=null) startPhoneDiscovery();
  }

  private void beginIncoming(BluetoothDevice peer) {
    if (iapPeer != peer || incoming == null) return;
    if (up) {
      startPhoneDiscovery();
      return;
    }
    byte[] request = {4,4,10,0,0,0,0,0,0,0,0,0,1};
    String[] parts = peer.getAddress().split(":");
    for (int i=0;i<6;i++) request[3+i]=(byte)Integer.parseInt(parts[5-i],16);
    BluetoothClass cls = peer.getBluetoothClass();
    int device = cls == null ? 0 : cls.getDeviceClass();
    request[9]=(byte)device;
    request[10]=(byte)(device>>8);
    pendingAddress=Arrays.copyOfRange(request,3,9);
    if (events.offer(request)) return;
    pendingAddress=null;
    incoming.disconnect();
  }

  private void startPhoneDiscovery() {
    main.postDelayed(iapTimeout, 8000);
    discovery=new IapSdp(events, channel -> {
      android.util.Log.i("iDroidBLE","Incoming SDP channel="+channel);
      if(channel==0){incoming.disconnect();return;}
      incomingMux=new IncomingRfcomm(channel,events,bytes -> incoming.write(bytes),
          bytes -> AccessoryStart.feed(context,bytes), incoming::disconnect);
      incomingMux.start();
      if(early.size()!=0 && incomingMux!=null) incomingMux.data(early.toByteArray());
      early.reset();
    });
    discovery.start();
  }

  private final ClassicSdp sdp =
      new ClassicSdp(events, new SerialPort(ClassicSdp.HF), new SerialPort(BluetoothReports.IAP_ACCESSORY));
  private final class SerialPort implements Rfcomm.Port {
    private final UUID service;
    SerialPort(UUID service) {
      this.service = service;
    }
    private BluetoothSocket current;
    private ArrayBlockingQueue<byte[]> writes;
    public void open(Rfcomm.Channel owner) {
      close();
      if (!up || classic == null) {
        owner.connected(false);
        return;
      }
      try {
        // Only relay a previously paired accessory. The Android socket
        // negotiates link security. iOS and the peer own iAP2 authentication.
        if (service.equals(BluetoothReports.IAP_ACCESSORY)
            && classic.getBondState() != BluetoothDevice.BOND_BONDED) {
          owner.connected(false);
          return;
        }
        BluetoothSocket socket = classic.createRfcommSocketToServiceRecord(service);
        current = socket;
        ArrayBlockingQueue<byte[]> queue = new ArrayBlockingQueue<>(32);
        writes = queue;
        main.postDelayed(() -> {
          if (current == socket && !socket.isConnected())
            owner.lost();
        }, 30000);
        new Thread(() -> {
          Thread writer = new Thread(() -> {
            try {
              OutputStream stream = socket.getOutputStream();
              while (!Thread.interrupted()) stream.write(queue.take());
            } catch (IOException | InterruptedException end) {
              try {
                socket.close();
              } catch (IOException ignored) {
              }
            }
          }, "bt-rfcomm-out");
          try {
            socket.connect();
            android.util.Log.i("iDroidBLE", "RFCOMM socket connected");
            main.post(() -> {
              if (current == socket)
                owner.connected(true);
            });
            writer.start();
            InputStream stream = socket.getInputStream();
            byte[] buffer = new byte[512];
            for (int n; (n = stream.read(buffer)) > 0;) {
              byte[] copy = Arrays.copyOf(buffer, n);
              main.post(() -> {
                if (current == socket)
                  owner.data(copy);
              });
            }
          } catch (IOException | SecurityException end) {
            android.util.Log.w("iDroidBLE", "RFCOMM session ended");
          } finally {
            writer.interrupt();
            try {
              socket.close();
            } catch (IOException ignored) {
            }
            main.post(() -> {
              if (current == socket) {
                current = null;
                owner.lost();
              }
            });
          }
        }, "bt-rfcomm-in").start();
      } catch (IOException | SecurityException e) {
        owner.connected(false);
      }
    }
    public void write(byte[] data) {
      if (current != null && !writes.offer(data)) {
        try {
          current.close();
        } catch (IOException ignored) {
        }
      }
    }
    public void close() {
      BluetoothSocket socket = current;
      current = null;
      if (socket != null)
        try {
          socket.close();
        } catch (IOException ignored) {
        }
    }
  }
  private BluetoothDevice classic;
  private byte[] address;
  private boolean up, authenticating, encrypted, waitingEncryption, keySent;
  // The bond notification already offered to the guest, kept so a later pairing request
  // can be answered with the same key even if the radio no longer reports encryption.
  private byte[] bondPacket;
  // Public API 37, looked up at runtime to keep the Android 36 build working.
  private Object classicStatus(String method) {
    return statusFor(classic, method);
  }
  private static Object statusFor(BluetoothDevice device, String method) {
    if (Build.VERSION.SDK_INT < 37 || device == null)
      return null;
    try {
      return BluetoothDevice.class.getMethod(method, int.class)
          .invoke(device, BluetoothDevice.TRANSPORT_BREDR);
    } catch (ReflectiveOperationException | SecurityException e) {
      return null;
    }
  }
  private static int field(Object status, String name) {
    if (status == null)
      return 0;
    try {
      return (Integer) status.getClass().getMethod(name).invoke(status);
    } catch (ReflectiveOperationException | SecurityException e) {
      return 0;
    }
  }
  private int algorithm, keySize;
  private void refreshSecurity() {
    Object status = classicStatus("getEncryptionStatus");
    int mode = field(status, "getAlgorithm"), size = field(status, "getKeySize");
    if ((mode == 1 || mode == 2) && size > 0 && size <= 16) {
      algorithm = mode;
      keySize = size;
      encrypted = true;
    }
  }
  private void connectedClassic() {
    RadioLog.log("iDroidBLE", "classic up "
        + (classic == null ? "?" : classic.getAddress() + " " + classic.getName()
            + " bond=" + classic.getBondState()));
    up = true;
    main.removeCallbacks(expiry);
    completeClassic(0);
    refreshSecurity();
    if (encrypted)
      encryption(0);
    // The encryption state is queried, not delivered: Android sends no change for a link
    // that comes up already encrypted, so ask again a few times as the link settles.
    for (int delay : new int[] {200, 600, 1500, 3000}) {
      final int at = delay;
      main.postDelayed(() -> {
        if (!up || keySent) return;
        refreshSecurity();
        handOverKey();
        if (!keySent && at == 3000)
          RadioLog.log("iDroidBLE", "no key: bond=" + (classic == null ? -1 : classic.getBondState())
              + " encrypted=" + encrypted + " size=" + keySize + " alg=" + algorithm);
      }, at);
    }
  }
  // The guest's bluetoothd authenticates only when it asks to (Authentication_Requested),
  // and for a device it has never seen it does not ask: the link comes up connected and
  // stays unpaired in iOS while Android already holds the key. The link's encryption is
  // what tells this side the key exists, and that arrives after the connection, so every
  // event that can complete it asks again; the key is handed over once.
  private void handOverKey() {
    if (keySent || !up || classic == null || classic.getBondState() != BluetoothDevice.BOND_BONDED)
      return;
    refreshSecurity();
    // The bond is what matters: the guest is told the link is encrypted with the key this
    // controller keeps for it. Android's own encryption figures only refine the report.
    if (!encrypted) {
      encrypted = true;
      if (keySize < 7 || keySize > 16) keySize = 16;
      if (algorithm == 0) algorithm = 1;
    }
    if (!notifyBond())
      return;
    keySent = true;
    if (!waitingEncryption) encryption(0);
    RadioLog.log("iDroidBLE", "link key handed to the guest");
  }
  private final Runnable encryptionTimeout = () -> encryption(5);
  private void encryption(int status) {
    main.removeCallbacks(encryptionTimeout);
    waitingEncryption = false;
    if (status == 0 && encrypted)
      refreshSecurity();
    if (authenticating && encrypted && classic.getBondState() == BluetoothDevice.BOND_BONDED)
      authenticated(0);
    events.offer(new byte[] {
        4, 89, 5, (byte) status, 1, 0, (byte) (encrypted ? algorithm : 0), (byte) (encrypted ? keySize : 0)});
  }
  private final Runnable expiry = () -> {
    if (authenticating)
      authenticated(16);
    else if (!up)
      endClassic(4);
  };
  private final BroadcastReceiver acl = new BroadcastReceiver() {
    @Override
    public void onReceive(Context c, Intent i) {
      if (classic == null || !classic.equals(i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE))
          || i.getIntExtra(BluetoothDevice.EXTRA_TRANSPORT, 0) == BluetoothDevice.TRANSPORT_LE)
        return;
      String a = i.getAction();
      if (BluetoothDevice.ACTION_UUID.equals(a)) {
        try {
          ParcelUuid[] ids = classic.getUuids();
          if (ids != null) {
            UUID[] services = new UUID[ids.length];
            for (int index = 0; index < ids.length; index++) services[index] = ids[index].getUuid();
            sdp.services(services);
            android.util.Log.i("iDroidBLE", "SDP service count=" + ids.length);
          }
        } catch (SecurityException denied) {
          endClassic(19);
        }
        return;
      }
      if (BluetoothDevice.ACTION_ACL_CONNECTED.equals(a) && !up) {
        connectedClassic();
        if (classic.getBondState() != BluetoothDevice.BOND_BONDED) pairNow(classic);
      } else if (BluetoothDevice.ACTION_ACL_DISCONNECTED.equals(a))
        endClassic(19);
      else if (Build.VERSION.SDK_INT >= 36 && BluetoothDevice.ACTION_ENCRYPTION_CHANGE.equals(a) && up) {
        int status = i.getIntExtra(BluetoothDevice.EXTRA_ENCRYPTION_STATUS, 5);
        boolean previous = encrypted;
        encrypted = status == 0 && i.getBooleanExtra(BluetoothDevice.EXTRA_ENCRYPTION_ENABLED, false);
        if (!encrypted)
          { sdp.accessoryLost(); if (incoming!=null) incoming.disconnect(); }
        algorithm = i.getIntExtra(BluetoothDevice.EXTRA_ENCRYPTION_ALGORITHM, 0);
        keySize = i.getIntExtra(BluetoothDevice.EXTRA_KEY_SIZE, 0);
        if (waitingEncryption || previous != encrypted)
          encryption(status);
        if (encrypted)
          handOverKey();
      } else if (BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(a)) {
        int bond = i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1);
        if (bond == BluetoothDevice.BOND_NONE)
          { sdp.accessoryLost(); if (incoming!=null) incoming.disconnect(); }
        if (bond == BluetoothDevice.BOND_NONE || bond == BluetoothDevice.BOND_BONDING)
          context.getSharedPreferences("classic-bonds", Context.MODE_PRIVATE)
              .edit()
              .remove(classic.getAddress())
              .apply();
        RadioLog.log("iDroidBLE", "bond " + classic.getAddress() + " state=" + bond);
        if (bond == BluetoothDevice.BOND_BONDED)
          handOverKey();
        if (!authenticating)
          return;
        if (bond == BluetoothDevice.BOND_BONDED)
          authenticated(0);
        else if (bond == BluetoothDevice.BOND_NONE)
          authenticated(5);
      }
    }
  };
  // The guest's pairing cannot reach Android: bluetoothd's own Authentication_Requested is
  // what drives authenticate(), and for a device it has never seen it only connects and
  // then drops the link ("the accessory terminated the connection"). A speaker or headset
  // with no key on this phone therefore has to be paired here, on the link its connection
  // opened — the physical radio holds the key, and the bridge only carries bytes.
  private void pairNow(BluetoothDevice device) {
    try {
      if (device.getBondState() == BluetoothDevice.BOND_NONE && device.createBond())
        RadioLog.log("iDroidBLE", "pairing " + device.getAddress());
    } catch (SecurityException denied) {
      android.util.Log.w("iDroidBLE", "cannot pair " + device.getAddress(), denied);
    }
  }
  private void completeClassic(int status) {
    byte[] e = {4, 3, 11, (byte) status, 1, 0, 0, 0, 0, 0, 0, 0, 1, 0};
    System.arraycopy(address, 0, e, 6, 6);
    events.offer(e);
  }
  private void endClassic(int reason) {
    inboundAcl=false;
    if (incoming!=null && iapPeer!=null && pendingAddress==null) incoming.disconnect();
    if (address == null)
      return;
    main.removeCallbacks(expiry);
    if (classic != null)
      context.unregisterReceiver(acl);
    if (up)
      events.offer(new byte[] {4, 5, 4, 0, 1, 0, (byte) reason});
    else
      completeClassic(reason);
    main.removeCallbacks(encryptionTimeout);
    up = authenticating = encrypted = waitingEncryption = keySent = false;
    algorithm = keySize = 0;
    bondPacket = null;
    sdp.reset();
    classic = null;
    address = null;
  }
  // The controller has its own namespace. The virtual key identifies a
  // platform bond, never authenticates a radio connection on its own.
  // Issue it only for a live, encrypted, bonded BR/EDR connection.
  private boolean notifyBond() {
    if (!up || !encrypted || keySize < 7 || keySize > 16 || classic == null
        || classic.getBondState() != BluetoothDevice.BOND_BONDED)
      return false;
    Object bond = classicStatus("getBondStatus");
    int variant = field(bond, "getPairingVariant");
    int pairing = field(bond, "getPairingAlgorithm");
    if (bond != null && pairing != 1 && pairing != 2 && pairing != 3)
      return false;
    boolean sc = pairing == 3 && algorithm == 2;
    int type = (sc ? 7 : 4) + (variant == BluetoothDevice.PAIRING_VARIANT_PASSKEY_CONFIRMATION ? 1 : 0);
    SharedPreferences store = context.getSharedPreferences("classic-bonds", Context.MODE_PRIVATE);
    String id = classic.getAddress();
    String saved = store.getString(id, null);
    byte[] token;
    if (saved == null) {
      token = new byte[16];
      new java.security.SecureRandom().nextBytes(token);
      store.edit().putString(id, Base64.getEncoder().encodeToString(token)).apply();
    } else
      token = Base64.getDecoder().decode(saved);
    if (token.length != 16)
      return false;
    byte[] packet = new byte[26];
    packet[0] = 4;
    packet[1] = 24;
    packet[2] = 23;
    System.arraycopy(address, 0, packet, 3, 6);
    System.arraycopy(token, 0, packet, 9, 16);
    packet[25] = (byte) type;
    if (!events.offer(packet))
      return false;
    bondPacket = packet;
    return true;
  }
  private void authenticated(int status) {
    if (status == 0) {
      refreshSecurity();
      boolean announced = notifyBond();
      if (!announced && up && bondPacket != null) {
        // The link is already bonded on the radio and the guest accepted this same key
        // earlier in the session. Answering with nothing leaves bluetoothd waiting on a
        // pairing request that never completes, and carkitd retries it every few seconds.
        announced = events.offer(bondPacket.clone());
        if (announced)
          RadioLog.log("iDroidBLE", "link key re-offered to the guest");
      }
      if (!announced) {
        android.util.Log.i("iDroidBLE", "no link key to hand over yet");
        if (!authenticating) {
          authenticating = true;
          main.postDelayed(expiry, 10000);
        }
        return;
      }
    }
    main.removeCallbacks(expiry);
    authenticating = false;
    events.offer(new byte[] {4, 6, 3, (byte) status, 1, 0});
  }
  private void authenticate() {
    if (!up) {
      authenticated(2);
      return;
    }
    if (authenticating)
      return;
    try {
      int bond = classic.getBondState();
      if (bond == BluetoothDevice.BOND_BONDED) {
        authenticated(0);
        return;
      }
      if (bond == BluetoothDevice.BOND_BONDING || classic.createBond()) {
        authenticating = true;
        main.postDelayed(expiry, 30000);
        return;
      }
    } catch (SecurityException ignored) {
    }
    authenticated(5);
  }
  private void openClassic(byte[] peer) {
    address = peer;
    byte[] mac = new byte[6];
    for (int i = 0; i < 6; i++) mac[i] = peer[5 - i];
    try {
      BluetoothDevice target = adapter.getRemoteDevice(mac);
      if (target.getBondState() != BluetoothDevice.BOND_BONDED
          && !found.recent(target.getAddress(), SystemClock.elapsedRealtime())) {
        endClassic(4);
        return;
      }
      if (owned)
        adapter.cancelDiscovery();
      IntentFilter f = new IntentFilter(BluetoothDevice.ACTION_ACL_CONNECTED);
      f.addAction(BluetoothDevice.ACTION_UUID);
      f.addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED);
      if (Build.VERSION.SDK_INT >= 36)
        f.addAction(BluetoothDevice.ACTION_ENCRYPTION_CHANGE);
      f.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
      context.registerReceiver(acl, f, Context.RECEIVER_EXPORTED);
      classic = target;
      sdp.output(
          new MediaSink(context.getSystemService(android.media.AudioManager.class), target.getAddress()));
      if (target.getBondState() == BluetoothDevice.BOND_BONDED
          && (inboundAcl || Boolean.TRUE.equals(classicStatus("isConnected")))) {
        connectedClassic();
        ParcelUuid[] cached = target.getUuids();
        if (cached != null) {
          UUID[] ids = new UUID[cached.length];
          for (int j = 0; j < cached.length; j++) ids[j] = cached[j].getUuid();
          sdp.services(ids);
        } else
          target.fetchUuidsWithSdp();
        return;
      }
      if (target.fetchUuidsWithSdp()) {
        main.postDelayed(expiry, 12000);
        return;
      }
    } catch (SecurityException ignored) {
    }
    endClassic(4);
  }

  // Android owns the one radio that is on air. A car finds this phone only if the guest's own
  // name is applied here: the local name becomes the adapter name (restored when the session ends),
  // so the car's paired-device list shows the guest rather than this phone's model name.
  // Scan enable cannot follow: setScanMode became SystemApi in API 33 and is gone from API 37, so a
  // car can only pair while the phone is made discoverable from Bluetooth settings.
  // A wireless dongle is listed by iOS from a field of its own EIR that Android never hands over.
  // debug.idroid.carplay_vehicle names the prefix of the peers that get that field back
  // (lowercase, e.g. "smartbox"); empty leaves every report as the radio sent it.
  private static String carplayVehicle() {
    try {
      java.lang.Process p =
          new ProcessBuilder("/system/bin/getprop", "debug.idroid.carplay_vehicle").start();
      try (BufferedReader r = new BufferedReader
               (new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
        String line = r.readLine();
        p.destroy();
        if (line == null)
          return null;
        line = line.trim().toLowerCase(Locale.ROOT);
        return line.isEmpty() ? null : line;
      }
    } catch (IOException noProperty) {
      return null;
    }
  }

  private void present(int enable, String name) {
    try {
      if (adapter == null) return;
      if (!name.isEmpty() && !name.equals(adapter.getName())) {
        if (panelName == null) panelName = adapter.getName();
        adapter.setName(name);
      }
      android.util.Log.i("iDroidBLE",
          "guest presence scan-enable=" + enable + " name=" + name + " panel=" + adapter.getScanMode());
    } catch (SecurityException denied) {
      failed(253);
    }
  }

  private void restore() {
    try {
      if (adapter != null && panelName != null) adapter.setName(panelName);
    } catch (SecurityException ignored) {
      // Permission revoked or radio switched off while the session ended.
    }
    panelName = null;
  }

  private void update(int state) {
    boolean le = (state & 1) != 0;
    boolean previous = inquiry;
    inquiry = (state & 2) != 0;
    if (le != running) {
      running = le;
      if (le)
        scan.start(context, this);
      else {
        scan.close();
        last.clear();
      }
    }
    if (previous == inquiry)
      return;
    main.removeCallbacks(stopDiscovery);
    main.removeCallbacks(replay);
    if (!inquiry) {
      // A new HCI inquiry often follows immediately. Do not repeatedly cancel
      // Android before it resolves names. Never send events between inquiries.
      main.postDelayed(stopDiscovery, 1200);
      return;
    }
    main.postDelayed(replay, 900);
    if (!registered) {
      IntentFilter filter = new IntentFilter(BluetoothDevice.ACTION_FOUND);
      filter.addAction(BluetoothDevice.ACTION_NAME_CHANGED);
      filter.addAction(BluetoothDevice.ACTION_CLASS_CHANGED);
      filter.addAction(BluetoothDevice.ACTION_UUID);
      filter.addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED);
      context.registerReceiver(this, filter, Context.RECEIVER_EXPORTED);
      registered = true;
    }
    // A connected accessory normally stops responding to inquiry. Include
    // only live BR links previously authorized through this controller.
    if (Build.VERSION.SDK_INT >= 37 && adapter != null) {
      SharedPreferences bonds = context.getSharedPreferences("classic-bonds", Context.MODE_PRIVATE);
      try {
        for (BluetoothDevice peer : adapter.getBondedDevices()) {
          if (!bonds.contains(peer.getAddress()) || !Boolean.TRUE.equals(statusFor(peer, "isConnected")))
            continue;
          found.seen(peer.getAddress(), 127, SystemClock.elapsedRealtime());
          onReceive(
              context, new Intent(BluetoothDevice.ACTION_UUID).putExtra(BluetoothDevice.EXTRA_DEVICE, peer));
        }
      } catch (SecurityException denied) {
        failed(253);
      }
    }
    if (!discovering)
      startDiscovery();
  }

  private void startDiscovery() {
    if (!inquiry || adapter == null)
      return;
    try {
      owned = !adapter.isDiscovering() && adapter.startDiscovery();
      discovering = owned || adapter.isDiscovering();
      if (!discovering)
        failed(254);
    } catch (SecurityException denied) {
      failed(253);
    }
  }

  private void stopDiscovery() {
    main.removeCallbacks(stopDiscovery);
    main.removeCallbacks(replay);
    if (registered)
      context.unregisterReceiver(this);
    registered = false;
    try {
      if (owned)
        adapter.cancelDiscovery();
    } catch (SecurityException denied) {
      failed(253);
    }
    owned = discovering = false;
    found.clear();
  }
  public void failed(int code) {
    android.util.Log.w("iDroidBLE", "Radio scan failed " + code);
  }

  @Override
  public void onReceive(Context c, Intent intent) {
    if (!registered)
      return;
    String action = intent.getAction();
    if (BluetoothAdapter.ACTION_DISCOVERY_FINISHED.equals(action)) {
      owned = discovering = false;
      // One physical inquiry at a time. The next iOS inquiry can restart it.
      return;
    }
    BluetoothDevice d = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
    if (d == null)
      return;
    try {
      String mac = d.getAddress();
      long now = SystemClock.elapsedRealtime();
      if (BluetoothDevice.ACTION_FOUND.equals(action)) {
        if (d.getType() == BluetoothDevice.DEVICE_TYPE_LE
            || intent.getIntExtra(BluetoothDevice.EXTRA_TRANSPORT, 0) == BluetoothDevice.TRANSPORT_LE)
          return;
        found.seen(mac, intent.getShortExtra(BluetoothDevice.EXTRA_RSSI, (short) 127), now);
      }
      // Metadata callbacks are global. Only update peers seen during this inquiry.
      if (!found.recent(mac, now))
        return;
      BluetoothClass cls = intent.getParcelableExtra(BluetoothDevice.EXTRA_CLASS);
      if (cls == null)
        cls = d.getBluetoothClass();
      int cod = cls == null ? 0x1f00 : cls.getDeviceClass();
      if (cls != null)
        for (int bit = 13; bit <= 23; ++bit)
          if (cls.hasService(1 << bit))
            cod |= 1 << bit;
      String name = intent.getStringExtra(BluetoothDevice.EXTRA_NAME);
      if (name == null || name.isEmpty())
        name = d.getName();
      ParcelUuid[] cache = d.getUuids();
      UUID[] ids = new UUID[cache == null ? 0 : cache.length];
      for (int i = 0; i < ids.length; ++i) ids[i] = cache[i].getUuid();
      if (carplayVehicle != null && name != null
          && name.toLowerCase(Locale.ROOT).startsWith(carplayVehicle)) {
        UUID[] offered = Arrays.copyOf(ids, ids.length + 1);
        offered[ids.length] = BluetoothReports.CARPLAY_VEHICLE;
        RadioLog.log("iDroidBLE",
            "carplay vehicle " + mac + " " + name + " sdp=" + Arrays.toString(ids));
        ids = offered;
      }
      found.metadata(mac, cod, name, ids, now, inquiry ? events : null);
    } catch (SecurityException denied) {
      failed(253);
    }
  }
  @Override
  public void report(ScanResult r) {
    if (!running)
      return;
    String mac = r.getDevice().getAddress();
    if (r.isConnectable()) {
      devices.remove(mac);
      if (devices.size() >= 512)
        devices.remove(devices.keySet().iterator().next());
      devices.put(mac, r.getDevice());
    }
    long now = SystemClock.elapsedRealtime();
    // Leave space for connection and ATT responses during a burst of reports.
    if (events.remainingCapacity() < 32)
      return;
    byte[] raw = r.getScanRecord().getBytes();
    if (!last.accept(mac, raw, r.isConnectable(), now))
      return;
    try {
      boolean random = Build.VERSION.SDK_INT >= 35 && r.getDevice().getAddressType() == 1;
      for (byte[] p : BluetoothReports.le(mac, random, r.isConnectable(), r.getRssi(), raw))
        if (p != null)
          events.offer(p);
    } catch (SecurityException denied) {
      failed(253);
    }
  }
}
