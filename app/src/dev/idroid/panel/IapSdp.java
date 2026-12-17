// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.util.Queue;
import java.util.function.IntConsumer;

// Bluetooth Core Vol 3 A/B. Query the guest's ProtocolDescriptorList for
// the Wireless iAP phone service before opening a virtual RFCOMM channel.
final class IapSdp {
  private static final int LOCAL = 69;
  private final Queue<byte[]> events;
  private final IntConsumer found;
  private int remote;
  private boolean configured, acknowledged, queried, done;
  IapSdp(Queue<byte[]> events, IntConsumer found) {
    this.events = events;
    this.found = found;
  }
  void start() { signal(2, 75, 1, LOCAL); }
  private static int le(byte[] p, int i) { return (p[i]&255) | (p[i+1]&255)<<8; }
  private void send(int cid, byte[] data) {
    byte[] p = new byte[data.length+9];
    p[0]=2; p[1]=1; p[2]=32; p[3]=(byte)(data.length+4);
    p[5]=(byte)data.length; p[7]=(byte)cid; p[8]=(byte)(cid>>8);
    System.arraycopy(data,0,p,9,data.length);
    if (!events.offer(p)) finish(0);
  }
  private void signal(int code, int id, int... args) {
    byte[] data=new byte[4+2*args.length];
    data[0]=(byte)code; data[1]=(byte)id; data[2]=(byte)(args.length*2);
    for(int i=0;i<args.length;i++){
      data[4+2*i]=(byte)args[i]; data[5+2*i]=(byte)(args[i]>>8);
    }
    send(1,data);
  }
  private void finish(int channel) {
    if(done)return;
    done=true;
    if(remote!=0)signal(6,77,remote,LOCAL);
    found.accept(channel);
  }
  boolean receive(byte[] p) {
    if(done || p.length<5 || le(p,0)!=p.length-4)return false;
    int cid=le(p,2);
    if(cid==LOCAL && queried) {
      finish(parse(p));
      return true;
    }
    if(cid!=1)return false;
    boolean handled=false;
    for(int i=4;i+4<=p.length;i+=4+le(p,i+2)){
      int code=p[i]&255,id=p[i+1]&255,n=le(p,i+2);
      if(i+4+n>p.length || n<4)break;
      int a=le(p,i+4),b=le(p,i+6);
      if(code==3 && id==75 && b==LOCAL && n==8){
        handled=true;
        int result=le(p,i+8);
        if(result==1)continue;
        if(result!=0 || a<64){finish(0);return true;}
        remote=a;
        signal(4,76,remote,0,0x0201,1008);
      }else if(code==4 && a==LOCAL && remote!=0){
        handled=true;
        signal(5,id,remote,0,0);
        configured=true;
      }else if(code==5 && id==76 && n>=6 && a==LOCAL){
        handled=true;
        if(le(p,i+8)!=0){finish(0);return true;}
        acknowledged=true;
      }else if(code==6 && a==LOCAL){
        signal(7,id,a,b);remote=0;finish(0);return true;
      }
    }
    if(configured && acknowledged && !queried){
      queried=true;
      // ServiceSearchAttributeRequest, UUID 00000000-deca-fade-deca-deafdecacafe.
      send(remote,new byte[]{6,0,1,0,27,0x35,17,0x1c,0,0,0,0,
          -34,-54,-6,-34,-34,-54,-34,-81,-34,-54,-54,-2,
          3,-64,0x35,3,9,0,4,0});
    }
    return handled;
  }
  static int parse(byte[] p){
    if(p.length<12 || p[4]!=7 || p[5]!=0 || p[6]!=1 || p[p.length-1]!=0)return 0;
    int bytes=(p[9]&255)*256+(p[10]&255);
    if(bytes!=p.length-12 || (p[7]&255)*256+(p[8]&255)!=bytes+3)return 0;
    for(int i=11;i+6<p.length-1;i++){
      if(p[i]==0x35 && p[i+1]==5 && p[i+2]==0x19 && p[i+3]==0 &&
          p[i+4]==3 && p[i+5]==8 && p[i+6]>0 && p[i+6]<=30)return p[i+6];
    }
    return 0;
  }
}
