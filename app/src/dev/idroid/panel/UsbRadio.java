// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.hardware.usb.*;
import android.os.Build;
import java.io.*;
import java.nio.ByteBuffer;
import java.util.concurrent.TimeoutException;

// Bluetooth Core vol 4 part B, standard USB Bluetooth interface 0, alt 0.
// Never detach a system-owned interface. No chipset-specific firmware loader.
final class UsbRadio {
    private final UsbManager manager;
    private final UsbDevice device;
    private final UsbInterface intf;
    private UsbEndpoint events, rx, tx;

    private UsbRadio(UsbManager manager, UsbDevice device, UsbInterface intf) {
        this.manager=manager;
        this.device=device;
        this.intf=intf;
        for(int i=0;i<intf.getEndpointCount();++i) {
            UsbEndpoint e=intf.getEndpoint(i);
            boolean in=e.getDirection()==UsbConstants.USB_DIR_IN;
            if(e.getType()==UsbConstants.USB_ENDPOINT_XFER_INT && in) events=e;
            if(e.getType()==UsbConstants.USB_ENDPOINT_XFER_BULK) {
                if(in) rx=e; else tx=e;
            }
        }
    }

    static UsbRadio find(Context context) throws IOException {
        UsbManager manager=context.getSystemService(UsbManager.class);
        UsbRadio match=null;
        if(manager!=null && Build.VERSION.SDK_INT>=31) {
            for(UsbDevice device:manager.getDeviceList().values()) {
                for(int j=0;j<device.getInterfaceCount();j++) {
                    UsbInterface i=device.getInterface(j);
                    if(i.getId()!=0 || i.getAlternateSetting()!=0 || i.getInterfaceClass()!=224 ||
                       i.getInterfaceSubclass()!=1 || i.getInterfaceProtocol()!=1) continue;
                    UsbRadio r=new UsbRadio(manager,device,i);
                    if(r.events==null || r.rx==null || r.tx==null) continue;
                    if(match!=null) throw new IOException("Multiple USB Bluetooth adapters");
                    match=r;
                }
            }
        }
        if(match==null) throw new IOException("No standard USB Bluetooth adapter");
        return match;
    }

    void request(Context c) {
        if(manager.hasPermission(device)) return;
        Intent result=new Intent(c.getPackageName()+".USB_RADIO").setPackage(c.getPackageName());
        manager.requestPermission(device,PendingIntent.getBroadcast(c,0,result,PendingIntent.FLAG_IMMUTABLE));
    }

    private void send(UsbDeviceConnection conn, byte[] p) throws IOException {
        int size=p.length-1;
        if(p[0]==1) {
            if(conn.controlTransfer(0x20,0,0,0,p,1,size,2000)!=size)
                throw new IOException("USB HCI command failed");
        } else {
            for(int pos=1;pos<p.length;) {
                int n=conn.bulkTransfer(tx,p,pos,p.length-pos,2000);
                if(n<=0) throw new IOException("USB ACL output failed");
                pos+=n;
            }
        }
    }

    private static final class Reader implements AutoCloseable {
        final UsbRequest request=new UsbRequest();
        final ByteBuffer buffer=ByteBuffer.allocateDirect(4096);
        final byte[] bytes=new byte[4096];
        final HciTransport.Decoder decoder;
        Reader(UsbDeviceConnection conn,UsbEndpoint ep,int type) throws IOException {
            decoder=new HciTransport.Decoder(type);
            if(!request.initialize(conn,ep)) {
                request.close();
                throw new IOException("Cannot initialize USB input");
            }
            request.setClientData(this);
        }
        void queue() throws IOException {
            buffer.clear();
            if(!request.queue(buffer)) throw new IOException("Cannot queue USB input");
        }
        void dispatch(HciTransport hci) throws IOException {
            int length=buffer.position();
            buffer.flip();
            buffer.get(bytes,0,length);
            decoder.feed(bytes,length,hci::fromDevice);
            queue();
        }
        public void close() {
            request.cancel();
            request.close();
        }
    }

    void run(InputStream input, OutputStream output) throws IOException {
        if(!manager.hasPermission(device)) throw new IOException("USB permission required");
        UsbDeviceConnection conn=manager.openDevice(device);
        if(conn==null) throw new IOException("Cannot open USB controller");
        try {
            if(!conn.claimInterface(intf,false))
                throw new IOException("USB controller unavailable or busy");
            HciTransport.Sink guest=p -> { synchronized(output) { output.write(p); } };
            try(Reader interrupt=new Reader(conn,events,4); Reader bulk=new Reader(conn,rx,2);
                UsbVoice voice=new UsbVoice(manager,device,guest)) {
                HciTransport hci=new HciTransport(p -> {
                    if(p[0]==3) voice.send(p);
                    else {
                        if(p[0]==1 && HciTransport.word(p,1)==0x0c03) voice.close();
                        send(conn,p);
                    }
                },p -> { voice.event(p); guest.packet(p); });
                interrupt.queue();
                bulk.queue();
                Thread receive=new Thread(() -> {
                    try {
                        while(!Thread.currentThread().isInterrupted()) {
                            try {
                                UsbRequest request=conn.requestWait(250);
                                if(request==null) break;
                                ((Reader)request.getClientData()).dispatch(hci);
                            } catch(TimeoutException timeout) { /* check shutdown */ }
                        }
                    } catch(IOException | RuntimeException e) {
                        android.util.Log.w("iDroidBLE","USB input stopped",e);
                    } finally {
                        try { input.close(); } catch(IOException ignored) {}
                    }
                },"usb-hci");
                receive.start();
                try {
                    DataInputStream in=new DataInputStream(input);
                    while(true) hci.fromGuest(HciTransport.read(in));
                } finally {
                    receive.interrupt();
                    try { output.close(); } catch(IOException ignored) {}
                    try { receive.join(3000); }
                    catch(InterruptedException e) { Thread.currentThread().interrupt(); }
                }
            } finally {
                conn.releaseInterface(intf);
            }
        } finally {
            conn.close();
        }
    }
}
