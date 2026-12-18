# iOS 蓝牙控制器

## 这一份来自哪里

上游的无线 CarPlay 分支（PR #1370，未合并）实现了一个完整的虚拟蓝牙控制器。这里只把其中的**蓝牙子系统**抽出来接到主线：`kernel/bluetooth.cpp` 与两个协议头文件、应用侧的 `Radio`/`BluetoothLink` 一套、以及分布在 `main.cpp`、`proc.cpp`、`bsd_sysctl.cpp`、`iokit.cpp`、`bsd.cpp`、`ipc.cpp` 里的接线。CarPlay、AirPlay、Wi-Fi、AVC 编码、Skywalk 跨进程音频和 `--ble-bridge` 调试桥都没有搬过来，主线自己的 `kernel/wifi.cpp` 保持不动。

## 它做什么

iPhone14,7 的 24B156 上，系统设置和 CoreBluetooth 用的是原生 `bluetoothd`。它启动时做两件事：先看 `kern.hv_vmm_present` 判断"这台机器有没有芯片"，再从环境变量 `BT_HCI_TRANSPORT` 取传输入口。没有控制器时它报 "chip boot failure" 退出，launchd 再把它拉起来，如此循环；`kernel/bsd_sysctl.cpp` 原来就是靠回答 1 让它停在 idle。

现在两处都按是否配置了控制器分别回答：

| 部件 | 作用 |
| --- | --- |
| `bsd_sysctl.cpp` | 没有控制器时 `kern.hv_vmm_present`=1（保持 idle）；有控制器时回答 0，让它去初始化 |
| `proc.cpp` | 给 `/usr/sbin/bluetoothd` 加 `BT_HCI_TRANSPORT=VIRT:VIRT:/dev/idroid-bt` |
| `bsd.cpp` | 只有 `bluetoothd` 能打开 `/dev/idroid-bt-in`、`/dev/idroid-bt-out`（H4 命令进、事件出） |
| `iokit.cpp` | 发布 `AppleOLYHAL`（BCM4387C2/Koa/USI）、`AppleBluetoothModule`、`AppleConvergedIPCOLYBTControl` 和 rom/hci 两条 `AppleConvergedIPCInterface`；把设备树里的 `mac-address-bluetooth0` 换成配置的地址 |
| `bluetooth.cpp` | 虚拟控制器本体：H4 命令解析、LE 广播/扫描报告、经典蓝牙查询、SDP/ATT 分片、ACP 连接请求 |
| 应用侧 `Radio` 等 | 同一 UID 的 `LocalServerSocket`（`dev.idroid.panel.radio.<uid>`）把内核的请求转给 Android 的 `BluetoothAdapter`/`BluetoothGatt` |

内核不伪装设备：普通广播不会被编造成耳机或键盘，设备列表来自 Android 真实扫到的东西。

## 启动

```sh
--android-bluetooth    # 用面板自己这台手机的 Android 电台（Kernel.java 在 PHONE 上自动加）
--usb-bluetooth        # 用一只独立授权的 USB 蓝牙适配器
```

应用侧由 `BluetoothLink` 负责：`MainActivity` 启动时开一个本地服务线程，并按需申请 `BLUETOOTH_SCAN`/`BLUETOOTH_CONNECT`。Android 会把本机蓝牙地址抹掉，所以要在**设置 → 硬件与权限 → 蓝牙地址**里填一次本机地址（`AA:BB:CC:DD:EE:FF`，或直接写 `<应用文件目录>/bluetooth-address`），内核会把它当成虚拟控制器的地址——这样在 iOS 里配对的设备和在 Android 里配对的是同一个地址。不写就用模型默认地址，重启 iDroid 后生效。

## 配对由这台手机完成

iOS 的 `bluetoothd` 只对**它已经知道密钥的设备**发 `Authentication_Requested`。对一台从没连过的音箱，它只会建链路、查服务，然后放弃——界面上表现为转圈之后「配对不成功」，而链路本身是通的。

所以配对必须发生在这台手机的网络栈里：经典链路一建立且设备未绑定时，`Radio` 直接 `createBond()`，配对框由 Android 弹出、密钥留在 Android。链路一旦处于已绑定状态，控制器就把自己的虚拟密钥交给 iOS（`Link Key Notification` 加 `Encryption Change`），这才是 iOS 记录「已配对」的依据。

实测（JBL Go 3）：第一次点击 iOS 弹出的是 Android 的配对框；Android 配对完成后密钥尚未能交接（绑定还在进行中，`bond state=11`）；第二次点击时链路一建立就命中已绑定，`bt-radio BR platform bond type=4` 出现，iOS 里随即显示已连接。

## 验证

用主应用启动后：

```sh
adb shell "run-as <应用 id> cat files/ikernel.log" | grep -E 'bt-hci open|bt-hci op=|bt-radio|bt-xpc'
```

| 日志 | 说明 |
| --- | --- |
| `bt-hci open /dev/idroid-bt-in flags=101` / `-out flags=900` | bluetoothd 已经取到 H4 传输 |
| `bt-hci op=0c03 ... status=0` 等 | 控制器初始化命令有应答 |
| `bt-radio connected=1` | 内核连上了面板的 Android 电台 |
| `bt-radio LE report` / `bt-radio classic report` | Android 扫描结果已经过控制器回来 |
| `bt-xpc request ... kCBMsgIdDiscoveryAgentStartScanMsg` | 有客户端（设置页）请求了扫描 |

`files/ikernel.args` 里写两行 `--log`、`bluetooth` 可以打开这些日志。

协议回归测试不碰手机、也不改电脑蓝牙设置：

```sh
javac --release 8 -encoding UTF-8 -d build/bt-tests \
  app/src/dev/idroid/panel/{BluetoothReports,ClassicSdp,Rfcomm,Avdtp,AttRead,AttWrite}.java \
  tests/android/{BluetoothReportsTest,AttReadTest,AttWriteTest,ClassicTest}.java
java -cp build/bt-tests dev.idroid.panel.BluetoothReportsTest
java -cp build/bt-tests dev.idroid.panel.AttReadTest
java -cp build/bt-tests dev.idroid.panel.AttWriteTest
java -cp build/bt-tests dev.idroid.panel.ClassicTest
python3 tests/android/test_gatt_link.py
clang++ -std=c++20 -fsyntax-only tests/host/bluetooth_acl_test.cpp
```

最后一行是 `AttAssembler` 的 `static_assert`（`scripts/test-host.sh` 每次编译时跑一遍）。`tests/android/test_hci_interop.py` 需要 PyAV 才能解码 SBC，默认不跑。

## BLE 数据通道

ikernel 在连接句柄 1 上重组固定 ATT 通道的 ACL 分片：单个 L2CAP 包含头最多 251 字节，向 iOS 返回时遵守主机报告的单包长度上限，当前 ATT MTU 上限 185。长读取复用 Android 返回的属性快照（只对同一句柄的连续 Read Blob 有效）。长写入支持从偏移零开始、按顺序替换一个可写特征，最多 512 字节；取消、跨句柄、越界和不连续偏移都不提交已缓存的前缀。Execute Write 提交时发起一次 Android 写入并等回调。Android 操作超过 25 秒未返回则断开，防止旧回调完成新请求。

当前只有单条 BLE 中央角色连接：服务表由 Android 查询，虚拟句柄只在本次连接内有效。未实现多连接、BLE 外设模式和完整的 LE 安全管理。

## 经典蓝牙与音频

Android 返回已发现配件的 Wireless iAP [服务 UUID](https://wiomoc.de/misc/posts/mfi_iap.html) 时，控制器在 EIR 和 SDP 里带上该 128 位 UUID（配件尾缀 CAFF，手机 CAFE）。iOS 可通过虚拟 RFCOMM 服务通道 2 发起连接，HFP 用通道 1，两者流控与队列独立。配件连接要求 Android 已绑定，真实通道由 Android 按 UUID 解析安全 RFCOMM；桥接层只转发字节，不模拟 iAP2 协商或认证。

A2DP 走 `Avdtp` + `MediaSink`：只有对应设备是 Android 当前立体声输出时才解码播放，解码器是 BlueZ 的 SBC（`libidroidsbc.so`）。`AudioNexus`（`bluetooth_nexus.h`）只向 `bluetoothd` 提供本进程的通道注册与空闲环映射，没有实现与 coreaudiod 的跨进程 Skywalk 数据交换。

**同一个音箱有两条路，只能走一条。** iOS 的「iPhone 扬声器」把音频交给面板通道，Android 再用自己的 A2DP 送给音箱——这条路实测出声。iOS 的「音箱」输出则要求虚拟控制器再走一遍 A2DP：解码 SBC 后塞回 Android 的同一只音箱。这只音箱的物理 A2DP 链路已经在 Android 手里，第二条逻辑链路会和它争用同一个出口，实测无声（AVDTP 能协商到 Open，媒体通道始终没有数据）。

因此 `ClassicSdp.A2DP_SINK_OFFERED` 为 `false`：控制器不向 iOS 宣告 A2DP sink，iOS 只提供「iPhone 扬声器」一个输出，音频统一走面板通道。`Avdtp` 与 `MediaSink` 仍留在树里，`Avdtp.configure()` 的 joint stereo 修正在这条开关打开后即可生效。

### 与 CarPlay 的关系

CarPlay 的音频**不经过面板通道**，因此不存在上面这个争用问题。真实车机的音频由 `carkitd` 经 ACC 专用通路直达 USB/Wi‑Fi 接口，既不碰 `Avdtp`/`MediaSink`，也不碰 Android 的 `AudioTrack`。两部分因此互不干扰：普通蓝牙设备（音箱、耳机）走面板 → Android A2DP；CarPlay 车机走 ACC → 车机硬件。CarPlay 的**连接侧**（守护进程、车机 Wi‑Fi、`accessory_route.h`）在 [无线 CarPlay](carplay.md) 里，会话音视频仍未移植。

构建前把 BlueZ [sbc-2.1](https://www.kernel.org/pub/linux/bluetooth/sbc-2.1.tar.xz) 解压到 `work/bt/sbc-2.1`（SHA256 `426633cabd7c798236443516dfa8335b47e004b0ef37ff107e0c7ead3299fcc2`），`scripts/build-apk.sh` 会调用 `scripts/build-bluetooth-sbc.sh` 编译它并附带许可文件。没有这份源码时构建会明确报错，不会静默跳过。

## 实测状态

在 Xiaomi 15 Pro 上对 JBL Go 3 验证过：

| 项 | 状态 |
| --- | --- |
| 设置页列出附近设备 | ✅ |
| 配对（Android 弹框，二次点击后 iOS 连上） | ✅ |
| iOS 重启后配对状态保留 | ✅ |
| 音箱关机再开，Android 回连后 iOS 点一下即连 | ✅ |
| 音频：「iPhone 扬声器」输出从音箱出声 | ✅ |
| 音频：iOS 直接选音箱输出 | 不提供（`A2DP_SINK_OFFERED = false`），见上 |
| 麦克风 | ✅ 设置里打开「麦克风输入」并授权后，语音备忘录可录到声音 |
| 通话 / HFP、入耳检测、电量、降噪、空间音频 | 未验证 |

## 主机可见性：名称与扫描状态

空口上的那台设备是 Android 的适配器，不是虚拟控制器。客体自己写好的本地名称与 `Set Scan Enable` 只能这样反映过来：

| 客体命令 | 内核行为 | 面板行为 |
| --- | --- | --- |
| `Write Local Name`（`0x0c13`） | 存下 248 字节名称 | 把适配器名改成它，会话结束时改回原值 |
| `Write Scan Enable`（`0x0c1a`） | 存下 0–3，非零时保持电台会话不关闭 | 只记录，原因见下 |
| `Write Extended Inquiry Response`（`0x0c52`） | 存下；首字节是 FEC 标志，EIR 结构从第二字节起 | 无 |

推给面板的帧是 `{17, scan-enable, 名称长度, 名称}`，日志里是 `bt-radio presence=<scan-enable> name=<name>`。EIR 另有一条 `bt-hci extended-inquiry=` 的十六进制转储，用来核对客体把自己标成了什么——实测它带 `{{ACCOUNT_7kj52vucl}}-E14D451C-88BC-7301ABEA291A`，见 `docs/carplay-test.md` 第 8 节。

`Set Scan Enable` 只做记录：`BluetoothAdapter.setScanMode` 从 API 33 起是 SystemApi，API 37 的公开接口里连符号都没了（只剩 `getScanMode()`）。面板因此停在 `SCAN_MODE_CONNECTABLE`——可被连接，不可被发现。需要配对时要在系统蓝牙设置里临时把本机设为可被发现；配好之后按已知地址连接就不需要了。

同理，客体的 EIR 上不了空口：Android 的 EIR 由它按名称、CoD 和 SDP 里的 16 位 UUID 自己生成，注入不了任意的 128 位 UUID。

## 已知限制

- 一条活动链路。`ClassicSdp`、`Rfcomm`、`Avdtp` 只处理有限的服务与信令。
- 通话、麦克风、入耳检测、电量、降噪、空间音频、弹窗和跨设备切换都没有实机验收。
- 自动回连、从 Android 未连接状态直接唤起耳机未验证。
- 蓝牙状态依赖 Android 侧：Android 服务被冻结或强制停止时链路会中断。
- 虚拟控制器的 LMP 能力只描述桥接端支持的功能，不导出蓝牙控制器的物理密钥；本地虚拟凭据只在实际链路已绑定并加密时签发。
- USB 适配器模式（`--usb-bluetooth`）的语音通道限一条同步连接，未支持 LE ISO，未在真实适配器上验证过配对、音频和通话。
