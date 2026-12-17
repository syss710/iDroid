# SPDX-License-Identifier: GPL-3.0-or-later
"""Offline radios. JDK 11+, Python 3.11+, bumble==0.0.236, av==18.1.1."""
import asyncio
import math
import struct
import subprocess
import tempfile
from pathlib import Path
import av
from bumble import a2dp, avc, avdtp, avrcp, core, gatt, hci, hfp, pairing, rfcomm
from bumble.controller import Controller
from bumble.device import Device, Peer
from bumble.link import LocalLink

HERE = Path(__file__).resolve().parent
SRC = HERE.parents[1] / "app/src/dev/idroid/panel"


class Pipe:
    def __init__(self, proc, side):
        self.proc = proc
        self.side = side

    def set_packet_sink(self, sink):
        self.sink = sink

    def on_packet(self, packet):
        self.proc.stdin.write(bytes([self.side]) + packet)


async def route(proc, ports):
    while True:
        side, kind = await proc.stdout.readexactly(2)
        header = await proc.stdout.readexactly({1: 3, 2: 4, 4: 2}[kind])
        length = int.from_bytes(header[2:], "little") if kind == 2 else header[-1]
        packet = bytes([kind]) + header + await proc.stdout.readexactly(length)
        ports[side].sink.on_packet(packet)


async def media_test(receiver, classic):
    controls = asyncio.Queue()
    class Remote(avrcp.Delegate):
        async def on_key_event(self, key, pressed, data):
            controls.put_nowait((key,pressed))
    target = avrcp.Protocol(Remote())
    target.listen(receiver)
    controller = avrcp.Protocol()
    await controller.connect(classic)
    key = avc.PassThroughFrame.OperationId.PLAY
    for pressed in (True,False):
        await controller.send_key_event(key,pressed)
        assert await asyncio.wait_for(controls.get(),2)==(key,pressed)
    print("AVRCP play press/release passed")
    sbc = a2dp.SbcMediaCodecInformation
    config = sbc(sbc.SamplingFrequency.SF_48000, sbc.ChannelMode.MONO, sbc.BlockLength.BL_16,
                 sbc.Subbands.S_8, sbc.AllocationMethod.LOUDNESS, 2, 32)
    caps = avdtp.MediaCodecCapabilities(avdtp.MediaType.AUDIO,a2dp.CodecType.SBC,config)
    listener = avdtp.Listener.for_device(receiver)
    packets = asyncio.Queue()
    def on_stream(proto):
        sink = proto.add_sink(caps)
        sink.on(sink.EVENT_RTP_PACKET,packets.put_nowait)
    listener.on(listener.EVENT_CONNECTION,on_stream)
    proto = await avdtp.Protocol.connect(classic)
    async def silent():
        await asyncio.sleep(30)
        yield None
    source = proto.add_source(caps,avdtp.MediaPacketPump(silent()))
    endpoints = list(await proto.discover_remote_endpoints())
    stream = await proto.create_stream(source,endpoints[0])
    await stream.start()
    enc = av.CodecContext.create("sbc","w")
    enc.sample_rate, enc.layout, enc.format, enc.bit_rate = 48000,"mono","s16",128000
    enc.open()
    dec = av.CodecContext.create("sbc","r")
    dec.sample_rate, dec.layout = 48000,"mono"
    dec.open()
    samples = []
    for i in range(10):
        frames = []
        for j in range(4):
            audio = av.AudioFrame(format="s16",layout="mono",samples=128)
            audio.sample_rate = 48000
            pcm = [int(12000*math.sin(math.tau*(i*512+j*128+n)/48)) for n in range(128)]
            audio.planes[0].update(struct.pack("<128h",*pcm))
            frames.append(bytes(enc.encode(audio)[0]))
        payload = bytes([4])+b"".join(frames)
        stream.send_media_packet(avdtp.MediaPacket(2,0,0,0,i,512*i,1,[],96,payload))
        packet = await asyncio.wait_for(packets.get(),2)
        assert packet.payload==payload and packet.sequence_number==i
        pos = 1
        for frame in frames:
            decoded = dec.decode(av.Packet(packet.payload[pos:pos+len(frame)]))[0]
            samples.extend(struct.unpack("<128h",bytes(decoded.planes[0])[:256]))
            pos += len(frame)
    crossings = sum(x<0<=y for x,y in zip(samples[512:],samples[513:]))
    assert len(samples)==5120 and max(samples)>8000 and abs(crossings-96)<=1
    await stream.stop()
    await stream.close()
    print("A2DP: 5120 samples, 1 kHz SBC encode, RTP transfer, decode and suspend/close passed")


async def handsfree_test(mux,server):
    incoming = asyncio.Queue()
    channel = server.listen(incoming.put_nowait)
    client = await mux.open_dlc(channel)
    remote = await asyncio.wait_for(incoming.get(),2)
    state = hfp.AgIndicatorState
    indicators = [state.service(),state.call(),state.callsetup(),state.callheld(),
                  state.signal(),state.roam(),state.battchg()]
    codecs = [hfp.AudioCodec.CVSD]
    gateway = hfp.AgProtocol(client,hfp.AgConfiguration([],indicators,[],[],codecs))
    headset = hfp.HfProtocol(remote,hfp.HfConfiguration([],[],codecs))
    await asyncio.wait_for(headset.initiate_slc(),3)
    print("HFP service level connection passed (no SCO audio)")
    await client.disconnect()


async def exercise(proc):
    link = LocalLink()
    host, radio = Pipe(proc, 0), Pipe(proc, 1)
    controller = Controller("A", host_source=radio, host_sink=radio, link=link,
                            public_address="12:34:56:78:90:01")
    other = Controller("B", link=link, public_address="12:34:56:78:90:02")
    a = Device.with_hci("A", hci.Address("C0:00:00:00:00:01"), host, host)
    b = Device.with_hci("B", hci.Address("C0:00:00:00:00:02"), other, other)
    pump = asyncio.create_task(route(proc, (host, radio)))
    try:
        for node in (a,b):
            node.classic_enabled = True
            node.pairing_config_factory = lambda _: pairing.PairingConfig(mitm=False)
            await node.power_on()
        char = gatt.Characteristic("FF02", 0x1a, "READABLE,WRITEABLE", b"abc")
        b.add_service(gatt.Service("FF01",[char]))
        await b.start_advertising()
        conn = await a.connect(b.random_address, timeout=4)
        print("LE connection established")
        await conn.pair()
        assert conn.is_encrypted
        print("SMP pairing and LE encryption event passed")
        peer = Peer(conn)
        service = next(s for s in await peer.discover_services() if s.uuid==core.UUID("FF01"))
        value = (await peer.discover_characteristics(service=service))[0]
        assert await peer.read_value(value)==b"abc"
        await peer.write_value(value,b"changed",with_response=True)
        assert await peer.read_value(value)==b"changed"
        notify = asyncio.Queue()
        await peer.subscribe(value, notify.put_nowait)
        await b.notify_subscribers(char, b"update")
        assert await asyncio.wait_for(notify.get(),2)==b"update"
        print("GATT read, write, notify passed")
        await b.set_connectable(True)
        server = rfcomm.Server(b)
        incoming = asyncio.Queue()
        channel = server.listen(incoming.put_nowait)
        uid = core.UUID("1101")
        b.sdp_service_records[0x10001] = rfcomm.make_service_sdp_records(0x10001,channel,uid)
        classic = await a.connect(b.public_address, transport=core.PhysicalTransport.BR_EDR,timeout=4)
        print("Concurrent BR/EDR + LE connection established")
        assert await rfcomm.find_rfcomm_channel_with_uuid(classic,uid)==channel
        mux = await rfcomm.Client(classic).start()
        client = await mux.open_dlc(channel)
        remote = await asyncio.wait_for(incoming.get(),2)
        chunks = asyncio.Queue()
        remote.sink = chunks.put_nowait
        payload = bytes(range(256))*12
        client.write(payload)
        result = bytearray()
        while len(result)<len(payload):
            result.extend(await asyncio.wait_for(chunks.get(),2))
        assert bytes(result)==payload
        assert await peer.read_value(value)==b"changed"
        print("Classic SDP, L2CAP, RFCOMM 3072 bytes + concurrent GATT passed")
        await client.disconnect()
        await handsfree_test(mux,server)
        await media_test(b,classic)
        await classic.disconnect()
        await conn.disconnect()
    finally:
        pump.cancel()
        await asyncio.gather(pump,return_exceptions=True)


async def run(classes):
    proc = await asyncio.create_subprocess_exec("java","-cp",classes,"dev.idroid.panel.HciPipe",
        stdin=asyncio.subprocess.PIPE,stdout=asyncio.subprocess.PIPE)
    try:
        await asyncio.wait_for(exercise(proc),20)
    finally:
        proc.stdin.close()
        await asyncio.wait_for(proc.wait(),3)


def test_interop():
    with tempfile.TemporaryDirectory() as classes:
        subprocess.run(["javac","-d",classes,SRC/"HciTransport.java",HERE/"HciPipe.java"],check=True)
        asyncio.run(run(classes))


if __name__=="__main__":
    test_interop()
