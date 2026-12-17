// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.hardware.usb.*;
import java.io.IOException;
import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;

// Bluetooth Core Vol 4 B, table 2.1. An independent USB open keeps the
// isochronous completion queue separate from UsbRequest on interface zero.
final class UsbVoice implements AutoCloseable {
    private final UsbManager manager;
    private final UsbDevice device;
    private final HciTransport.Sink guest;
    private volatile Stream active;

    UsbVoice(UsbManager manager,UsbDevice device,HciTransport.Sink guest) {
        this.manager=manager;
        this.device=device;
        this.guest=guest;
    }

    void send(byte[] p) throws IOException {
        Stream current=active;
        if(current==null || (HciTransport.word(p,1)&0xfff)!=current.handle)
            throw new IOException("No matching USB voice link");
        if(!current.out.offer(Arrays.copyOfRange(p,1,p.length)))
            throw new IOException("USB voice output queue full");
    }

    void event(byte[] p) throws IOException {
        if(p[0]!=4) return;
        if(p[1]==5 && p.length==7 && p[3]==0) {
            Stream current=active;
            if(current!=null && current.handle==HciTransport.word(p,4)) close();
        } else if(p[1]==44 && p.length==20 && p[3]==0) {
            start(HciTransport.word(p,4),p[19]==3?6:2);
        } else if(p[1]==3 && p.length==14 && p[3]==0 && p[12]==0) {
            start(HciTransport.word(p,4),2);
        }
    }

    private synchronized void start(int handle,int alt) throws IOException {
        if(active!=null) throw new IOException("Only one USB voice link supported");
        UsbInterface selected=null, idle=null;
        for(int i=0;i<device.getInterfaceCount();i++) {
            UsbInterface item=device.getInterface(i);
            if(item.getId()!=1 || item.getInterfaceClass()!=224) continue;
            if(item.getAlternateSetting()==alt) selected=item;
            if(item.getAlternateSetting()==0) idle=item;
        }
        if(selected==null || idle==null) throw new IOException("USB voice alternate setting unavailable");
        int rx=0,tx=0,mtu=alt==6?63:17;
        for(int i=0;i<selected.getEndpointCount();i++) {
            UsbEndpoint e=selected.getEndpoint(i);
            if(e.getType()!=UsbConstants.USB_ENDPOINT_XFER_ISOC || e.getMaxPacketSize()!=mtu) continue;
            if(e.getDirection()==UsbConstants.USB_DIR_IN) rx=e.getAddress(); else tx=e.getAddress();
        }
        if(rx==0 || tx==0) throw new IOException("Missing USB voice endpoints");
        try { System.loadLibrary("idroidvoice"); }
        catch(UnsatisfiedLinkError e) { throw new IOException("USB voice library unavailable",e); }
        UsbDeviceConnection conn=manager.openDevice(device);
        if(conn==null) throw new IOException("Cannot open voice interface");
        if(!conn.claimInterface(idle,false) || !conn.setInterface(selected)) {
            conn.close();
            throw new IOException("Cannot select USB voice interface");
        }
        active=new Stream(handle,conn,idle,rx,tx,mtu);
        active.start();
    }

    @Override public synchronized void close() {
        Stream old=active;
        active=null;
        if(old!=null) old.interrupt();
    }

    private final class Stream extends Thread {
        final int handle,rx,tx,mtu;
        final UsbDeviceConnection conn;
        final UsbInterface idle;
        final ArrayBlockingQueue<byte[]> out=new ArrayBlockingQueue<>(16);
        final HciTransport.Decoder decoder;

        Stream(int handle,UsbDeviceConnection conn,UsbInterface idle,int rx,int tx,int mtu) throws IOException {
            super("usb-sco");
            this.handle=handle; this.conn=conn; this.idle=idle;
            this.rx=rx; this.tx=tx; this.mtu=mtu;
            decoder=new HciTransport.Decoder(3);
        }

        private native int pump(int fd,int rx,int tx,int mtu) throws IOException;
        private boolean running() { return active==this && !isInterrupted(); }
        private byte[] nextPacket() { return out.poll(); }
        private void receive(byte[] bytes) throws IOException {
            decoder.feed(bytes,bytes.length,p -> {
                if(running() && (HciTransport.word(p,1)&0xfff)==handle) guest.packet(p);
            });
        }
        @Override public void run() {
            try {
                int error=pump(conn.getFileDescriptor(),rx,tx,mtu);
                if(error!=0 && running()) android.util.Log.e("iDroidBLE","USB voice error "+error);
            } catch(IOException e) {
                if(running()) android.util.Log.e("iDroidBLE","USB voice delivery failed",e);
            } finally {
                synchronized(UsbVoice.this) {
                    if(active==this) active=null;
                }
                try { conn.setInterface(idle); conn.releaseInterface(idle); }
                finally { conn.close(); }
            }
        }
    }
}
