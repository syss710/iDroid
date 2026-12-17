// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.*;
import java.util.*;

public final class HciTransportTest {
  static void check(boolean ok) { if(!ok) throw new AssertionError(); }

  public static void main(String[] args) throws IOException {
    Queue<byte[]> device=new ArrayDeque<>(), host=new ArrayDeque<>();
    HciTransport hci=new HciTransport(device::add,host::add);
    for (int n : new int[]{0, 30, 48, 60, 255}) {
      byte[] packet=new byte[n+4];
      packet[0]=3; packet[1]=1; packet[3]=(byte)n;
      for(int i=4;i<packet.length;i++) packet[i]=(byte)i;
      hci.fromGuest(HciTransport.read(new DataInputStream(new ByteArrayInputStream(packet))));
      check(Arrays.equals(device.remove(),packet));
      for(int mtu : new int[]{1,17,63}) {
        HciTransport.Decoder d=new HciTransport.Decoder(3);
        for(int i=1;i<packet.length;i+=mtu) {
          int count=Math.min(mtu,packet.length-i);
          d.feed(Arrays.copyOfRange(packet,i,i+count),count,hci::fromDevice);
        }
        check(Arrays.equals(host.remove(),packet));
      }
    }
    for(int op : new int[]{0xfc01,0xfcff,0xfe37,0xfe3b,0xfce2}) {
      hci.fromGuest(new byte[]{1,(byte)op,(byte)(op>>8),0});
      check(device.isEmpty() && host.remove()[6]!=0);
    }
    byte[] enable={1,41,(byte)254,9,1,0,0,0,0,0,0,0,0};
    for (int status : new int[]{12,0}) {
      hci.fromGuest(enable);
      check(HciTransport.word(device.remove(),1)==0x200b);
      hci.fromDevice(new byte[]{4,14,4,1,11,32,(byte)status});
      if(status==0) {
        check(HciTransport.word(device.remove(),1)==0x200c);
        hci.fromDevice(new byte[]{4,14,4,1,12,32,0});
      }
      byte[] reply=host.remove();
      check(HciTransport.word(reply,4)==0xfe29 && reply[6]==status);
    }
    check(device.isEmpty() && host.isEmpty());
    System.out.println("SCO framing, vendor isolation and scan transitions passed");
  }
}
