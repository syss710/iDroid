# SPDX-License-Identifier: GPL-3.0-or-later
"""Exercise the real GattLink on a desktop JVM with deterministic Android callbacks."""
from pathlib import Path
import subprocess
import tempfile

PANEL = Path(__file__).resolve().parents[2] / "app/src/dev/idroid/panel"
STUBS = {
    "content.Context": "",
    "util.Log": "public static int i(String tag, String text) {return 0;}",
    "os.Looper": "public static Looper getMainLooper(){return null;}",
    "os.Handler": """
        public static Runnable timer;
        public Handler(Looper looper){}
        public void post(Runnable r){r.run();}
        public void postDelayed(Runnable r,long delay){timer=r;}
        public void removeCallbacks(Runnable r){if(timer==r)timer=null;}
    """,
    "bluetooth.BluetoothProfile": "public static final int STATE_CONNECTED=2;",
    "bluetooth.BluetoothDevice": """
        public static final int TRANSPORT_LE=2;
        public BluetoothGatt link;
        public BluetoothGatt connectGatt(android.content.Context c,boolean auto,BluetoothGattCallback cb,int mode){
            return link=new BluetoothGatt();
        }
    """,
    "bluetooth.BluetoothGattCallback": """
        public void onConnectionStateChange(BluetoothGatt g,int code,int state){}
        public void onServicesDiscovered(BluetoothGatt g,int code){}
        public void onDescriptorRead(BluetoothGatt g,BluetoothGattDescriptor d,int code){}
        public void onDescriptorWrite(BluetoothGatt g,BluetoothGattDescriptor d,int code){}
        public void onCharacteristicRead(BluetoothGatt g,BluetoothGattCharacteristic c,int code){}
        public void onCharacteristicWrite(BluetoothGatt g,BluetoothGattCharacteristic c,int code){}
        public void onCharacteristicChanged(BluetoothGatt g,BluetoothGattCharacteristic c){}
    """,
    "bluetooth.BluetoothGatt": """
        public BluetoothGattService service=new BluetoothGattService();
        public int reads, writes;
        public boolean closed;
        public void close(){closed=true;}
        public boolean discoverServices(){return true;}
        public List<BluetoothGattService> getServices(){return Collections.singletonList(service);}
        public boolean readCharacteristic(BluetoothGattCharacteristic c){reads++;return true;}
        public boolean writeCharacteristic(BluetoothGattCharacteristic c){writes++;return true;}
        public boolean readDescriptor(BluetoothGattDescriptor d){return true;}
        public boolean writeDescriptor(BluetoothGattDescriptor d){return true;}
        public boolean setCharacteristicNotification(BluetoothGattCharacteristic c,boolean value){return true;}
    """,
    "bluetooth.BluetoothGattService": """
        public BluetoothGattCharacteristic c=new BluetoothGattCharacteristic();
        public int getType(){return 0;}
        public UUID getUuid(){return UUID.fromString("55a1ba27-8d11-4049-9ec8-3c90631b563e");}
        public List<BluetoothGattCharacteristic> getCharacteristics(){return Collections.singletonList(c);}
    """,
    "bluetooth.BluetoothGattCharacteristic": """
        public static final int PROPERTY_WRITE=8, PROPERTY_WRITE_NO_RESPONSE=4;
        public static final int WRITE_TYPE_DEFAULT=2, WRITE_TYPE_NO_RESPONSE=1;
        public byte[] data;
        public BluetoothGattDescriptor descriptor=new BluetoothGattDescriptor(this);
        public UUID getUuid(){return UUID.fromString("55a1ba28-8d11-4049-9ec8-3c90631b563e");}
        public int getProperties(){return 30;}
        public List<BluetoothGattDescriptor> getDescriptors(){return Collections.singletonList(descriptor);}
        public void setWriteType(int t){}
        public boolean setValue(byte[] b){data=b;return true;}
        public byte[] getValue(){return data;}
    """,
    "bluetooth.BluetoothGattDescriptor": """
        BluetoothGattCharacteristic owner;
        byte[] value;
        public BluetoothGattDescriptor(BluetoothGattCharacteristic c){owner=c;}
        public UUID getUuid(){return UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");}
        public BluetoothGattCharacteristic getCharacteristic(){return owner;}
        public boolean setValue(byte[] b){value=b;return true;}
        public byte[] getValue(){return value;}
    """,
}

TEST = """
package dev.idroid.panel;
import android.bluetooth.*;
import java.util.*;
import java.util.concurrent.*;

public class LinkTest {
    static BlockingQueue<byte[]> events=new ArrayBlockingQueue<>(64);
    static GattLink link=new GattLink(events);
    static void check(boolean b){if(!b)throw new AssertionError();}
    static void send(int... request){
        byte[] p=new byte[request.length];
        for(int i=0;i<p.length;i++)p[i]=(byte)request[i];
        link.request(p);
    }
    static byte[] response(int op){
        byte[] f=events.remove();
        check(f[0]==2 && f[1]==1 && f[2]==32 && (f[3]&255)==f.length-5);
        check(f[7]==4 && (f[5]&255)==f.length-9 && f[9]==op);
        return Arrays.copyOfRange(f,9,f.length);
    }
    static BluetoothGatt open(){
        BluetoothDevice d=new BluetoothDevice();
        link.connect(null,d,new byte[7]);
        link.onConnectionStateChange(d.link,0,2);
        check(events.isEmpty());
        link.onServicesDiscovered(d.link,0);
        check(events.remove()[4]==0);
        return d.link;
    }
    public static void main(String[] args){
        BluetoothGatt g=open();
        BluetoothGattCharacteristic c=g.service.c;
        send(16,1,0,255,255,0,40);
        check(response(17)[4]==4);
        send(8,1,0,4,0,3,40);
        check(response(9)[5]==3);
        c.data=new byte[50];
        for(int i=0;i<50;i++)c.data[i]=(byte)i;
        send(10,3,0);
        check(events.isEmpty());
        link.onCharacteristicRead(g,c,0);
        check(response(11)[22]==21);
        send(12,3,0,22,0);
        check(response(13)[1]==22);
        send(12,3,0,44,0);
        check(response(13)[6]==49 && g.reads==1);
        send(22,3,0,0,0,11,12);response(23);
        send(24,0);response(25);
        check(g.writes==0);
        send(22,3,0,0,0,1,2);response(23);
        send(22,3,0,2,0,3,4);response(23);
        send(24,1);
        check(events.isEmpty() && g.writes==1 && Arrays.equals(c.data,new byte[]{1,2,3,4}));
        link.onCharacteristicWrite(g,new BluetoothGattCharacteristic(),0);
        check(events.isEmpty());
        link.onCharacteristicWrite(g,c,0);response(25);
        send(18,3,0,5);link.onCharacteristicWrite(g,c,3);
        check(response(1)[4]==3);
        send(18,4,0,1,0);link.onDescriptorWrite(g,c.descriptor,0);response(19);
        link.onCharacteristicChanged(g,c);
        check(response(27)[3]==5);
        send(10,3,0);
        android.os.Handler.timer.run();
        check(g.closed && events.remove()[1]==5);
        BluetoothGatt g2=open();
        send(10,3,0);
        link.onCharacteristicRead(g,c,0);
        check(events.isEmpty());
        link.onCharacteristicRead(g2,g2.service.c,2);
        check(response(1)[4]==2 && events.isEmpty());
        System.out.println("GattLink desktop callbacks passed");
    }
}
"""


def test_gatt_link():
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        for key, body in STUBS.items():
            package, name = key.split(".")
            source = f"package android.{package}; import java.util.*; public class {name} {{ {body} }}"
            (root / f"{name}.java").write_text(source, encoding="utf-8")
        (root / "LinkTest.java").write_text(TEST, encoding="utf-8")
        production = [PANEL / name for name in ("GattLink.java", "AttRead.java", "AttWrite.java")]
        subprocess.run(["javac", "--release", "8", "-Xlint:-options", "-d", tmp,
                        *root.glob("*.java"), *production], check=True)
        subprocess.run(["java", "-cp", tmp, "dev.idroid.panel.LinkTest"], check=True)


if __name__ == "__main__":
    test_gatt_link()
