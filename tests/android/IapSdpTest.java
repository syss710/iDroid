// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.util.ArrayDeque;
import java.util.Queue;

public final class IapSdpTest {
  static void check(boolean value) { if (!value) throw new AssertionError(); }
  public static void main(String[] args) {
    Queue<byte[]> out = new ArrayDeque<>();
    int[] channel = {-1};
    IapSdp s = new IapSdp(out, n -> channel[0] = n);
    s.start();
    check(out.remove()[9] == 2);
    check(s.receive(new byte[]{12,0,1,0,3,75,8,0,72,0,69,0,0,0,0,0}));
    check(out.remove()[9] == 4);
    check(s.receive(new byte[]{8,0,1,0,4,55,4,0,69,0,0,0}));
    check(out.remove()[9] == 5);
    check(s.receive(new byte[]{10,0,1,0,5,76,6,0,69,0,0,0,0,0}));
    byte[] query=out.remove();
    check(query[7]==72 && query[9]==6 && query.length==41);
    byte[] reply={19,0,69,0,7,0,1,0,14,0,11,53,9,53,7,53,5,25,0,3,8,12,0};
    check(s.receive(reply) && channel[0]==12 && out.remove()[9]==6);
    reply[21]=31;
    check(IapSdp.parse(reply)==0);
    System.out.println("iAP SDP query, response and invalid channel passed");
  }
}
