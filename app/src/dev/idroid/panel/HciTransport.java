// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.*;
import java.util.Arrays;

// Bluetooth Core vol 4 parts A, B and E. A USB endpoint omits the H4 type
// byte. Keep the physical controller's handles, credits and security events.
final class HciTransport {
    interface Sink {
        void packet(byte[] h4) throws IOException;
    }

    private final Sink device, guest;
    private boolean scanning;
    private int scanStage;
    private byte[] scanRequest;

    HciTransport(Sink device, Sink guest) {
        this.device = device;
        this.guest = guest;
    }

    static int headerSize(int type) throws IOException {
        switch (type) {
            case 1: case 3: return 3;
            case 2: case 5: return 4;
            case 4: return 2;
            default: throw new IOException("Invalid H4 packet type");
        }
    }

    static int word(byte[] data, int at) {
        return (data[at]&255) | ((data[at+1]&255)<<8);
    }

    private static int length(byte[] p) throws IOException {
        int header = headerSize(p[0]);
        int size = p[0]==2 ? word(p,3) : p[0]==5 ? word(p,3)&0x3fff : p[header]&255;
        return 1+header+size;
    }

    static byte[] read(DataInputStream in) throws IOException {
        int type = in.readUnsignedByte();
        byte[] head = new byte[1+headerSize(type)];
        head[0] = (byte)type;
        in.readFully(head,1,head.length-1);
        byte[] frame = Arrays.copyOf(head,length(head));
        in.readFully(frame,head.length,frame.length-head.length);
        return frame;
    }

    // An interrupt or bulk transfer may end in the middle of a packet, or
    // contain several packets. Keep independent state for each endpoint.
    static final class Decoder {
        private final int header;
        private final byte[] frame;
        private int used=1, target;
        Decoder(int type) throws IOException {
            header=1+headerSize(type);
            frame=new byte[header+(type==2?65535:255)];
            frame[0]=(byte)type;
            target=header;
        }
        void feed(byte[] data,int count,Sink sink) throws IOException {
            for (int i=0;i<count;) {
                int n=Math.min(count-i,target-used);
                System.arraycopy(data,i,frame,used,n);
                used+=n;
                i+=n;
                if (used==header) target=length(frame);
                if (used==target) {
                    sink.packet(Arrays.copyOf(frame,used));
                    used=1;
                    target=header;
                }
            }
        }
    }

    private void complete(byte[] cmd,int status,byte[] result) throws IOException {
        byte[] p=new byte[7+result.length];
        p[0]=4; p[1]=14; p[2]=(byte)(4+result.length); p[3]=1;
        p[4]=cmd[1]; p[5]=cmd[2]; p[6]=(byte)status;
        System.arraycopy(result,0,p,7,result.length);
        guest.packet(p);
    }

    private void enableScan(boolean on) throws IOException {
        scanStage=0x200c;
        device.packet(new byte[]{1,12,32,2,(byte)(on?1:0),0});
    }

    synchronized void fromGuest(byte[] p) throws IOException {
        if (p[0]==2 || p[0]==3) { device.packet(p); return; }
        if (p[0]!=1) throw new IOException("USB transport has no synchronous endpoint");
        int op=word(p,1);
        if (op==0x0c03) {
            scanning=false;
            scanStage=0;
            scanRequest=null;
        }
        if ((op>>10)!=63) {
            device.packet(p);
            return;
        }
        // Only emulate the 24B156 chipset setup observed in bluetoothd.
        // Never write Apple firmware, vendor commands or addresses to a dongle.
        int size=p.length-4;
        int status=0;
        byte[] result=new byte[0];
        switch(op) {
            case 0xfc01: if(size!=6) status=18; break;
            case 0xfe37: if(size!=12) status=18; break;
            case 0xfe3b:
                if(size!=1) status=18;
                else result=new byte[248];
                break;
            case 0xfce2:
                if(size<4 || size>251) status=18;
                else result=Arrays.copyOfRange(p,4,p.length);
                break;
            case 0xfe29:
                if(size!=9 || (p[4]&255)>1) { status=18; break; }
                if(scanStage!=0) { status=12; break; }
                if((p[4]!=0)==scanning) break;
                scanRequest=p;
                if(p[4]==0) enableScan(false);
                else {
                    // Standard active LE scan, 30 ms window in a 40 ms interval.
                    scanStage=0x200b;
                    device.packet(new byte[]{1,11,32,7,1,64,0,48,0,0,0});
                }
                return;
            default: status=1;
        }
        complete(p,status,result);
    }

    synchronized void fromDevice(byte[] p) throws IOException {
        if(p[0]==4 && p.length>=7 && p[1]==14) {
            int op=word(p,4);
            if(scanStage!=0 && op==scanStage) {
                if(op==0x200b && p[6]==0) { enableScan(true); return; }
                if(p[6]==0) scanning=scanRequest[4]!=0;
                byte[] cmd=scanRequest;
                scanStage=0;
                scanRequest=null;
                complete(cmd,p[6]&255,new byte[0]);
                return;
            }
        }
        guest.packet(p);
    }
}
