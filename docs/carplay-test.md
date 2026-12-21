# 无线 CarPlay 测试流程

这份文档是给"手上没有车机、用另一台 Android 手机当车机/显示端"的人准备的。按顺序做，每一步都写了**成功的判据**和**失败时看哪里**。

现状：连接层（蓝牙配对、iAP2、车机热点加入、Bonjour 发现、端点收紧）已完成并有测试；编码链已接线但**尚未在真实会话里跑过**——这条路径只有出现 CarPlay/AirPlay 会话时才会被触发，所以本次测试同时是它的第一次验证。判据见第 5 节的 `vt:` 日志行。

## 0. 你要准备的东西

| 角色 | 需要 |
| --- | --- |
| 手机（跑 iDroid） | Xiaomi 15 Pro 或同类，Android 14 以上；已装本分支的 fork 包 |
| 显示端 | 另一台 Android 手机，跑一个 AirPlay 接收端应用（或 WinPlay 这类接收端） |
| 网络 | 两台机器在同一个能互通的局域网上；由其中一台开热点，另一台加入 |
| 工具 | `adb`（看日志）；可选 `python3`（预览编码前画面） |

Android 14 是硬要求：`NsdManager.discoverServices(TYPE, PROTOCOL_DNS_SD, network, …)` 这个带 `Network` 的重载从 14 才有。

## 1. 装包

```sh
export JAVA_HOME=$HOME/idroid-toolchain/jdk17
export ANDROID_HOME=$HOME/idroid-toolchain/sdk
export ANDROID_NDK=$HOME/idroid-toolchain/android-ndk-r29
export PATH=$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$HOME/idroid-toolchain/go126/bin:$PATH
export GOPROXY=https://goproxy.cn,direct GOSUMDB=off

sh scripts/build.sh                       # 内核
sh scripts/build-fwprep.sh                # fwprep（两个守护进程 + 屏幕编码适配器都在这里）
sh scripts/guest-payloads-from-apk.sh ~/idroid-toolchain/ref/official.apk
VERSION_CODE=<比已装的大> VERSION_NAME=0.10-cp5 IDROID_APP_ID=dev.idroid.panel.fork sh scripts/build-apk.sh
adb install -r build/apk/idroid.apk
```

判据：`dumpsys package dev.idroid.panel.fork | grep versionCode` 是新号码。

**装完新包要重启一次 iDroid**，让 fwprep 把新改动补到已有的固件根上。固件不是装好就能启动的：第一次准备时 fwprep 裁剪了 `launchd.plist`（禁掉上百个在这台机器上无意义或会崩溃的守护进程）、写了 `disabled.plist`、给 `dyld_shared_cache_arm64e` 打了代码补丁，这些都留在数据卷里，之后不再重做——除非版本号变了。

两个版本号决定要不要重做：`launchdPruneVersion`（裁剪规则）与 `phoneCachePatchVersion`（缓存代码补丁）。每次启动 `fwprep job` 都会比对它们，对不上就补。本版要启用 `caraccessoryd`/`carkitd`，并把屏幕编码适配器写进缓存，所以**升级后重启一次即可**，不必清数据或重装固件。

判据：

```sh
adb shell run-as dev.idroid.panel.fork cat files/root/System/Library/Caches/idroid/cache-patches.version
adb shell run-as dev.idroid.panel.fork cat files/root/private/var/db/com.apple.xpc.launchd/disabled.plist | strings | grep car
```
第一条应是 `phone-12`（本版带入适配器补丁与它的关键帧修正）。第二条用**精确标签**查，应为 `0`：

```sh
R=files/root
adb shell run-as dev.idroid.panel.fork cat $R/private/var/db/com.apple.xpc.launchd/disabled.plist \
  | strings | grep -c com.apple.caraccessoryd
adb shell run-as dev.idroid.panel.fork cat $R/System/Library/xpc/launchd.plist \
  | strings | grep -c com.apple.carkitd
```

第二条应大于 `0`（守护进程在，按需启动）。别用 `grep car` 粗查：`disabled.plist` 里本来就有 `com.apple.nand.aspcarry`、`com.apple.usbsmartcardreaderd`；也别用 `grep 'a\|b'`，Android 的 busybox grep 按基本正则解释，`\|` 不成立。

## 2. 起蓝牙

在 iDroid 设置里，**硬件与权限 → 蓝牙地址**填这台手机的真实蓝牙地址（`设置 → 关于手机 → 全部参数 → 蓝牙地址`），然后重启 iDroid。

判据：iOS 内「设置 → 蓝牙」能列出附近设备。之前那条链已验证过：能配对、能回连、音频走面板。

## 3. 让显示端出现

在显示端那台 Android 手机上：

1. 开热点，或用它与手机共同加入的同一个局域网；
2. 打开 AirPlay 接收端应用，让它开始广播。

判据：在**装有 iDroid 的手机**上，用别的方式确认能看见它——例如

```sh
adb shell cmd mdns services          # 需要系统支持；没有就看显示端自己的界面
```

接收端应用自己的界面通常会显示"已就绪/等待连接"以及它广播的服务名。

## 4. 让 iOS 加入那张网

正常路径（模拟车机）：**iOS 侧发起**。iOS 的 `wifid` 把 SSID 与口令写给内核，内核转给 App，App 用 `WifiNetworkSpecifier` 以"仅本机使用"的方式加入——手机的上网流量仍走原来的默认网络。

没有车机时用设置页手动触发同样的链路：

**设置 → 硬件与权限 → 车机 Wi‑Fi** → 选择网络

- 手机已经在显示端那张网里 → 选「使用已连接的 Wi‑Fi」；
- 不在 → 选「另连车机热点」，填 SSID 与 WPA2 口令。

判据（三条都要）：

```sh
adb shell run-as dev.idroid.panel.fork ls -l files/accessory-route
adb shell run-as dev.idroid.panel.fork wc -l files/ikernel.log
```

1. `files/accessory-route` 存在，63 字节；
2. 内核日志里出现该网络上的 AirPlay 候选：`adb shell run-as dev.idroid.panel.fork tail -n 40 files/ikernel.log`，应当有 `accessory` / `airplay` 相关行；
3. 界面上列出候选后**点选你要的那一个**（普通电脑、音箱也会出现在同网段的列表里）。

点选后 `AccessoryRoute` 把这个端点写进 `files/accessory-route`。此后客体连这个地址时，内核在 `connect` 之前把 socket 交给 App，由 `Network.bindSocket` 绑到那张网，绑定成功才放行。

## 5. 现在能看到什么

| 阶段 | 预期 |
| --- | --- |
| iOS 内 Wi‑Fi 状态 | 显示已连到车机那张网（`Settings → Wi-Fi` 的当前网络名称即显示端热点名） |
| CarPlay 车载页 | 「通用 → CarPlay 车载」不再空白；能否列出会话取决于 `carkitd` 是否已被拉起 |
| 显示端 | 连接建立（TCP 可达）。画面取决于编码链是否跑通，见下 |

判断"连接层通了"的关键证据是第 4 步的三条判据都成立。判断"编码链通了"则看内核日志里是否出现 `vt:` 行（只有真实会话会触发）：

```sh
adb shell run-as dev.idroid.panel.fork grep -c "vt:" files/ikernel.log
```

- `0`：编码链没被调用，会话还没起来，或 `airplayd`/`backboardd` 没走到这条路径。
- 大于 `0`：适配器已把帧交给内核，接着看有没有 `failed` 字样（那表示退回了软件编码）。

再确认编码服务在监听：`adb shell cat /proc/net/unix | grep idroid-avc` 应当有一行。

```sh
adb shell run-as dev.idroid.panel.fork grep -E "accessory|carplay|airplay" files/ikernel.log | tail -20
```

## 6. 出问题时看哪里

| 现象 | 先查 |
| --- | --- |
| 设置里没有「车机 Wi‑Fi」这一行 | Android 低于 14；或 `Build.VERSION.SDK_INT >= 34` 的判断没过 |
| 选网络后一直"正在检查" | 没授予「附近的设备」；或车机热点是有互联网能力的热点（本实现按"仅本机"申请） |
| 列表为空 | 显示端没广播 `_airplay._tcp`；或显示端与手机不在同一网段；或 Android 14 以下 |
| 点选后 `accessory-route` 没生成 | 该端点不在链路网段上（`AccessoryRoute.onLink` 会拒） |
| iOS 里 Wi‑Fi 显示的还是手机原来那张网 | App 没有持有车机 Network（`AccessoryJoin.linkOf()` 为 null）；看 `adb logcat -s iDroidBLE` |
| CarPlay 页仍然空白 | 固件没重新裁剪，见第 1 步判据 |

### 编码服务本身的自检

`vt:` 那几行只有在真实会话里才会出现，一旦没有就分不清是"没会话"还是"内核这一段坏了"。`tests/host/avctest.cpp` 把内核这一段单独跑起来：它连着 App 里的编码服务，编两帧 1920×1080 的 NV12，再按 `vt::Stream` 的做法转成 AVCC。首帧必须带 SPS、PPS 和 IDR 切片，新会话必须重新从关键帧开始。

```sh
scripts/test-host.sh          # 会跑到 avctest；没有 App 时它自己报 SKIP
```

跳过说明 App 没在跑，或者测试进程读不到它的 `IDROID_AVC`；那时设上 `IDROID_AVC=<名字>` 再单独跑一次 `build/host/avctest` 即可。这条通了，就只剩客体里的适配器和真实会话两步。

## 7. 还没做的：画面与音频

显示端要出画面，还差三段，全部在 `bt/carplay` 之后的工作里：

1. **副屏渲染**：客体把 CarPlay 界面渲染到 display 1。这一段的库已经重编好——`gpu/patches/reims-vgpu/0024`、`0025` 两个补丁已编进 `build/gpu/dist/lib/libreims_vgpu.so`（`scripts/build-gpu.sh lib host`），并随 992 版打进 APK。
2. **硬件编码**：客体的 `VTCompressionSession` 经 `kernel/vt_bridge.h` → `app/hw_avc.cpp` → Android `MediaCodec`。这一段已经接上：适配器在固件缓存里，App 侧服务是 `libidroidavc.so`，内核在 `0x7f10` 这个调用上把帧交给它，走的是"读回客体平面 → MediaCodec"这条路。**GPU 快路径**（直接从 GPU 画好的 surface 编码、不做读回）还需要宿主侧的 export/encode 调用，尚未移植，所以 `gpu::carplay_enabled()` 现在返回 `false`。
3. **回传给车机**：编码后的帧由 iOS 自己的 `airplayd` 发给显示端——这一段是 iOS 原生行为，不需要我们再写，但需要前两段先成立。

第 1、2 两段已具备，第 3 段是 iOS 自己的事。所以现在的预期是**有可能出画面**，但第一次跑需要看日志确认编码链是否真的被调用。第 2 段的内核部分可以用第 6 节的 `avctest` 先单独验掉，剩下的未知只有客体里的适配器与真实会话本身。

## 8. 用 DiPlay 当车机（实测记录）

DiPlay（`com.shihab.diplay.cn`）能配真实 iPhone 13，是一个可靠的对照端。2026-12-18 在这台 Xiaomi 15 Pro 上联调的结果：

**已修好的真问题**：`kernel/bluetooth.cpp` 读 `IDROID_IAP_IN` 决定是否监听配件的入站 iAP2 通道，但全仓库没有任何地方设置它——所有构建里这道门都是关的。车机按 iAP2 连过来时，L2CAP 通道建立（`bt-radio BR channel=64 code=4`）后立刻被本机断开（`local disconnect reason=19`）。现在随面板蓝牙一起设置，`iap-accept` 线程与 `Incoming RFCOMM listening` 都出现在日志里。

**「找不到 iPhone」那次尝试**：选中后显示「正在连接 iPhone…」，随后「暂时找不到 iPhone」。它的日志每次尝试都是：

```
phase=WIRELESS teardown resource=AirPlay service / Bonjour / wireless hotspot
elapsedMs=4010
```

也就是它先起热点、AirPlay 服务与 Bonjour，然后等连接，4 秒超时拆除。而这台手机侧内核**没有任何 BR 活动**。

### DiPlay 到底等什么（读源码得知，2026-12-18）

早先的判断是「DiPlay 要用 BLE 找到 iPhone，所以 iDroid 得补 LE 外设广播」。**这个判断是错的**，DiPlay 从不用 BLE 扫手机。它的源码（`shihabal3amri/DiPlay`，`common/src/main/java/com/shilapi/xcertplay/`）写得很清楚：

| 文件 | 行为 |
| --- | --- |
| `StartupPhonePicker.kt` | 只从**车机自己已配对**的设备里挑：设备缓存的 SDP 里有 iAP2 服务 `00000000-deca-fade-deca-deafdecacafe` 就当 iPhone，没有缓存时回落到「设备类是不是手机」。注释写明 `CarPlayController` 自己用 RFCOMM 打开这个服务 |
| `PhoneBluetoothReceiver.kt` | 监听 `ACTION_ACL_CONNECTED`，注释是 "Optional Bluetooth wake-up path for the iPhone the user selected" |
| `DiPlayBluetooth.kt` | 只用来读本机地址 |

所以方向是**车机主动连手机**：它挑一个已配对的地址，用 iAP2 的 UUID 建 RFCOMM。那 4 秒超时里真正缺的是手机这边的 SDP 记录——`IDROID_IAP_IN` 没设置时 `IncomingRfcomm` 不监听，Android 的 SDP 里就没有这个服务，车机查不到，于是「找不到 iPhone」。这与上一节修掉的是同一个 bug。

### 客体本来就把自己标成 Apple 设备

内核把客体的 EIR 打出来（`bt-hci extended-inquiry=`）可以看到，`bluetoothd` 写了两次：名字 `iPhone`、7 个 16 位 UUID（`0x110A/110C/111F/112F/1132…` 整套 Apple 经典服务），第二份里还多了 16 字节 `1a29eaab0173bc881c454de166248d2d`，即 `{{ACCOUNT_7kj52vucl}}-E14D451C-88BC-7301ABEA291A` 的小端序——**这正是「支持无线 CarPlay 的 Apple 设备」在 EIR 里该带的 UUID**。客体还会执行 `Set Scan Enable = 2`（可被询问 + 可被连接）。

但这套 EIR **上不了空口**：空口用的是 Android 自己的 EIR（名称、CoD、SDP 里的 16 位 UUID），我们改不了它。所以任何依赖「在 EIR 里看到 Apple UUID 才认这是 iPhone」的车机都不会认这台设备。DiPlay 不属于此类（它看 SDP 里的 iAP2 服务），别的车机可能属于。

### 现在补上的：名称与在线状态

客体说「我叫 iPhone、我可被发现」时，内核把这些推给面板（`bt-radio presence=<scan-enable> name=<name>`），面板把适配器名改成客体的名字，会话结束再改回去。实测：

```sh
adb shell dumpsys bluetooth_manager | grep -i '^  Name'
#   Name: iPhone
```

**改不了的那一半**：`scan-enable=2` 无法跟随。`BluetoothAdapter.setScanMode` 在 API 33 已是 SystemApi，API 37 里连符号都没了（只剩 `getScanMode()`），所以面板只能读到自己停在 `21`（`SCAN_MODE_CONNECTABLE`，可连接但不可被发现）。车机第一次配对时，仍需在系统蓝牙设置里把本机临时设为可被发现；配对之后车机按已知地址连接，不再需要可发现。

### 真机对照：iAP2 全通，卡在 Wi-Fi 加入

用一台跑 DiPlay 的真我 GT7 Pro 当车机、一台真 iPhone 13 当对照，同一份日志里两边依次是：

| 环节 | 真 iPhone 13 | 客体（24B156） |
| --- | --- | --- |
| `0x1d00` → `0x1d01` | 接受 | 接受（`0x1d02 IdentificationAccepted`） |
| MFi 认证 | 成功 | **成功**（`0xaa05 AuthenticationSucceeded`） |
| 车机发的 `0x4301` | 200 字节 / 5 参数 | **逐字节相同**（同 SSID、密码、`fe80::` 地址、7000 端口） |
| 之后 | **1.4 秒**连上 TCP，`sessionActive=true` | 30 秒 `tcpAccepted=0`，车机拆会话 |

所以**认证不是卡点**，车机对两边的行为完全一致。客体的 Wi-Fi 侧其实也走了很远：`private/var/preferences/SystemConfiguration/com.apple.wifi.plist` 里能查到它把热点登记成了 CarPlay 网络——

```
CARPLAY_NETWORK = True      CARPLAY_UUID = ...      AP_MODE = 2
IsCarplayNetwork = True     PRIVATE_MAC_ADDRESS_TYPE = 3
```

但真正「加入这个网络」的两个 ioctl 一次都没到过 Wi-Fi 桥：`SIOCSA80211` 的 `type 1`（暂存 SSID）与 `type 20`（ASSOCIATE）计数都是 0。日志里出现的是另一批我们不认识、只回 `ok` 什么都不做的类型：`25`、`47`、`365`、`382`、`383`（4104 字节，载荷以 `<?xml` 开头）、`470`–`485`、`571/572`、`582`。连 `SCAN_REQ`（`type 10`）与 `SCAN_RESULT`（`type 11`）也是 0 次——iOS 26 压根不用我们实现的那套接口。

结论：`kernel/wifi.cpp` 那段对 iOS 26 事实上是个**桩**——客体能上网是因为面板直接把宿主 en0 的关联状态报给它，不需要真的扫描或加入。走驱动这条路要把上面那批未知类型的语义都还原出来，属于重新对齐一整套契约。

### 换一条路：面板自己做那次加入

不必走驱动。车机把「加哪张网」写在 iAP2 里，从头到尾都在我们手上——**`0x4301 CarPlayStartSession`**，车机在收到客体说「CarPlay 可用」之后立刻发的一帧。字段结构（对着 DiPlay 自己的解码日志对出来的，参数是「大端 u16 长度 + u16 id」，长度**包含**自己那四字节头）：

| 参数 | 内容 |
| --- | --- |
| `1` → `0` | SSID（NUL 结尾） |
| `1` → `1` | passphrase |
| `1` → `2` | channel（0 = auto） |
| `1` → `3` | 车机自己的地址（IPv4 或 IPv6 链路本地，两者都见过） |
| `1` → `4` | securityType（2 = WPA2） |
| `2` | airPlayPort（u32 大端，实测 7000） |

于是面板（`AccessoryStart`）在收到的入站 iAP2 字节流里认出这一帧，直接：

1. 用 `AccessoryJoin` 加入这张网（`WifiNetworkSpecifier`，仅本机使用）；
2. 把车机点名的端点发布成 `accessory-route`，客体的 `connect` 因此被 scope 到那张网；
3. 让 `WifiLink` 把该网的关联状态报给客体，`wifid` 于是看到「已在车机网络上」。

这次加入按**独占**处理：这台机器报 `isStaConcurrencyForLocalOnlyConnectionsSupported() == false`，也就是加入车机热点时手机自己的 Wi-Fi 会断（真 iPhone 连 CarPlay 时同样如此）。车机蓝牙链路一断就释放，手机自己回到原网络。

注意 iAP2 帧可能比 RFCOMM 的 MTU 长，一帧会分成几段到达，转储时要跨段重组，否则会当成不完整而跳过。

### 又一个真 bug：重复 `connect()` 被当成新的路由请求

通了 Wi-Fi 之后的表现是「车机侧 `airplay TCP accepted`，然后 1 毫秒 `peer EOF`」，客体一个字节都不发。`--log missing,trap --only airplayd` 才看见真相：

```
[18446] connect(0x7, …) = errno 0x24     ← EINPROGRESS，非阻塞 connect
  … kevent 报告可写 …
[18446] connect(0x7, …) = errno 0x33     ← 本该是 EISCONN，却成了 ENETUNREACH
```

iOS 非阻塞连接之后会**再调一次 `connect()` 取结果**。内核当时把这次调用当成新的路由请求，又把已连接的 socket 交给 App 去 `Network.bindSocket`——对已连接的 socket 必然失败，失败被当成「连接失败」回 `ENETUNREACH`，airplayd 于是把它关掉。修法是让已连接的 socket 直接放行，由宿主回 `EISCONN`。

### 现在的位置

修完之后整条链路的实测：iAP2 报文序列与真 iPhone 13 **逐条一致**，车机侧 `airplay TCP accepted`，客体真的连上了车机。剩下的墙在 AirPlay 协议本身：

| 环节 | 真 iPhone 13 | 客体 |
| --- | --- | --- |
| 连上 7000 后第一个动作 | 立刻 `POST /pair-setup` | 连上、查 `SO_ERROR`、`getpeername`/`getsockname`、**关掉**，2 秒后重试 |

另外为排除 Bonjour：客体确实在发 mDNS，但只查 `_companion-link._tcp.local`（Continuity），**从来没查过 `_airplay._tcp`**。所以卡点不是记录解析不到，而是 airplayd 拿不到「开始这次 AirPlay 会话」的指令，或者拿到后在做前置检查时放弃。

诊断这几段用的观测点都在 `missing` 类别里，不必开 `trap`：

```
accessory route: /usr/libexec/airplayd fd 6 port 7000 -> index 23 scoped
accessory route: /usr/libexec/airplayd fd 6 already connected
accessory send …: <客体在这个 socket 上写的前 48 字节>
mdns send len=58: …_companion-link._tcp.local…
```

要看某个守护进程自己的系统调用与 stderr，把 `files/ikernel.args` 改成 `--log bluetooth,missing,wifi,trap` 加 `--only airplayd,carkitd`：`--only` 只影响 `trap/enter/vm/path` 这些细粒度类别，`missing` 仍然全局；客体写到 fd 2 的内容也会被记进 `ikernel.log`（`carkitd` 的 `#ExternalAccessory` 日志就是这么看到的）。

顺带两条踩坑记录：`io.github.hypercar` 在本机也监听同一个 iAP2 UUID（`00000000-deca-fade-deca-deafdecacafe`），SDP 解析会随机选中它的记录，表现为车机连上后被对方 1 毫秒断掉；测试期间须 `am force-stop io.github.hypercar`。另外 `BluetoothAdapter.setScanMode` 已移除，见上一节。

## 9. 屏幕镜像为什么一直转圈

控制中心点「屏幕镜像」只会显示「正在加载…」，列表里什么都没有。查下来 Bonjour 第一个环节确实坏了（已修），后面还压着两处，其中第二处曾经被误判成丢包。

### 第一层：Bonjour 的服务被 DNS 桥拿走了

`tools/fwprep/launchd.go` 的 `ownJobs` 让 `idroid-dns` 接管 `com.apple.dnssd.service`（为让 libc 的 `getaddrinfo` 走 Android 的解析器，issue #210）。但 `idroid-dns` 只实现了**名称解析**，没有实现**服务浏览**：控制中心要浏览 `_airplay._tcp` 时连的是它，拿不到结果，于是一直转圈。

修法不是停掉 `dev.idroid.dns`（那样 iOS 会拿不到上游 DNS 服务器，`preferences.plist` 里是空的），而是让它继续随系统启动、继续发布 en0 的解析器，**只是不再声明这个 Mach 服务**：`com.apple.dnssd.service` 回到 `mDNSResponder`。判据是改完之后立刻出现 `_airplay`/`_raop` 查询，在那之前一条都没有。缓存里的归属这样看：

```sh
adb shell run-as dev.idroid.panel.fork cat files/root/System/Library/xpc/launchd.plist \
  > /tmp/launchd.plist   # 再用 plistlib 看两个 job 的 MachServices
```

`com.apple.mDNSResponder.plist` 里应当有 `com.apple.mDNSResponder.control`、`.log_utility` 和 `com.apple.dnssd.service` 三项；`dev.idroid.dns` 只有 `Label`/`ProgramArguments`/`RunAtLoad`/`KeepAlive`。

本次改动同时把 `ownJobsStampVersion` 提到 `own-v2`：`ensureOwnJobs` 在 stamp 一致时直接跳过，不提高版本号，已经准备好的固件根不会重写，服务仍旧留在 DNS 桥手里。

### 第二层：曾经以为的"大响应包收不到"——不成立

一开始的证据是：`_airplay._tcp` 的应答 665 字节、`_raop` 433 字节，而客体的 socket 尺寸分布里最大只有 433，于是判定"接收路径丢大包"。**这个结论是错的**，错在两点：

1. 日志只加在 `socket_message`（`recvmsg`）上。客体的接收改走 `recvfrom` 或 `read` 时一条都不会出现。三条路径都要覆盖：`kernel/bsd_net.cpp` 的 `recvmsg` 与 `recvfrom`，以及 `kernel/bsd.cpp` 里 `B_read` 对 socket 的直接 `read`。
2. 只看尺寸分布无法区分"没收到"和"没发"。

重做一次完整测量（三条路径都记，且用 `cap.c` 在客体外旁听同一时刻的线上流量）之后的事实：

- 客体收到了 **945 字节**的应答（`_airplay._tcp` 那份，比当初的 665 还大），以及 433、336、212——**大包收发正常**
- iOS 确实在点「屏幕镜像」时发出了 `_airplay._tcp.local`、`_airplay-bds._tcp.local`、`_raop` 的查询，**且没有置 QU 位**（DNS 问题类的最高位），所以应答是组播，所有加入组的 socket 都能收到

顺带一个真结论备用：查询**置了 QU 位**时，应答变成到 `5353` 的单播，而 Linux 在多个 socket 绑同一端口时只投给其中一个。实测两个 socket（`SO_REUSEADDR` 与 `SO_REUSEPORT` 各一个）只有一个收到。手机上 `5353` 被多个 uid 绑着（system 1000、1020、10132、app），这张彩票每次都一样，客体不中。真遇到"只有部分应答能收到"时先查这里，别再怀疑包大小。

### 第三层：收到了应答，界面仍然空着

现在的事实是：`mDNSResponder` 发出浏览查询、收到含 `_airplay._tcp` 的应答（945 字节），但控制中心的「屏幕镜像」仍停在「正在加载…」。也就是说卡在**应答之后**——浏览结果没有送到消费者，或消费者拿到了却丢弃。

辅助数据这一环已经查完，**是对的**。给每个 socket 加一次首包日志（`control_to_guest` 的出口）可以看到客体的 mDNS socket 要什么、拿到什么：

```
cmsg out fd=7 mask=0x6 v4=0x6 dst=224.0.0.251 if=4 bytes=64 room=1024
cmsg out fd=8 mask=0x28 v4=0x0 dst=0.0.0.0 if=0 bytes=48 room=1024
```

- `fd=7` 是 IPv4 那个，掩码 `0x6` = 要 `IP_RECVDSTADDR` 和 `IP_RECVIF` 两项
- 目的地址 `224.0.0.251`（mDNS 组播组）、接口 `4`（客体的 `en0`）都正确
- 控制缓冲 1024 字节只用了 64，不存在截断
- **它没要时间戳**（掩码没有 `SO_TIMESTAMP` 那一位），所以时间戳不是这里的原因。不过 `SO_TIMESTAMP` 原先只被"接受"、从不产生记录，这个坑已经补上（见 `net: answer SO_TIMESTAMP`）

剩下的范围：`mDNSResponder` 内部的浏览回调，或消费方（`sharingd` / AirPlay 发现）。查它需要让 `mDNSResponder` 自己开口：`com.apple.mDNSResponder.plist` 加 `-debug` 与 `StandardErrorPath`，然后读它的日志。

### 第四层：FairPlay，还没碰到

发现修好也只是"能列出设备"。AirPlay 会话要加密，iOS 作为发送端需要 FairPlay/MFi 硬件，iDroid 没有 SEP：日志里反复出现的 `com_apple_driver_FairPlayIOKit` 查找全部返回 0。CarPlay 的视频流走同一套加密，所以这一层同样适用——这也是"投屏到 Mac"和"CarPlay 出画面"共同的上限。

## 10. 真机联调：从"能出画"到"能点"（2026-12-19）

车机 Realme GT7 Pro 跑 DiPlay，手机 Xiaomi 15 Pro 跑 iDroid。这一轮的题目是"设置、高德、网易云点不开，点过它们之后其它 App 也要点几次才行"。

### 量法

- 画面与坐标：车机在 adb 上，`adb exec-out screencap -p` 直接截它的屏；走势对照用叠加网格。
- 触摸：客体内核把每一份 HID 报表都记进日志（`virtual touch screen report len=12: …`），按 `[状态][接触位][x 低][x 高][y 低][y 高]` 两指 6 字节解出来，除以设备声明的范围得到归一化坐标——和车机截图上的图标位置一比就知道偏没偏。
- 手感与码流：车机 logcat 的 `DiPlay-VideoStats`（`rx=…fps shown=…fps maxGap=…ms kbps=… touch2frame … decode p50=…`）是唯一能看到"用户实际看到的"数字的地方。

### 一次被推翻的判断

一开始看到"点了完全没反馈、而且点过它们之后别的也要点几次"，怀疑是 SpringBoard 的启动队列卡住或 CarPlay 场景缺失。给内核的 `exec_image` 加了 `--log load` 的 exec 行（pid 与 parent）之后，实锤否掉了这个方向：

```
exec /Applications/Preferences.app/Preferences (pid 228, parent 1)
exec /Applications/Music.app/Music (pid 221, parent 1)
```

设置**是被启动了的**——App 起来了，只是画面上什么都没出现。同时正在播放、电话、信息、音乐都能开，说明不是"缺场景"这一类问题。

### 真正的原因：触摸按错误的尺寸归一化

车机把触摸映射进**它收到的那张画面**，而它的 HID 描述符声明的是另一个尺寸：

| 量 | 值 |
| --- | --- |
| 车机屏幕 | 2780×1264 |
| 车机要的码流（`vt: … requesting AVC`） | 2086×948 = 屏幕 ×0.75 |
| 触摸设备声明的范围（`virtual touch screen 2312x948`） | 2312×948 |

x 差一成（2086 对 2312），y 恰好相等（948 就是画面高度）。于是注入一个落在设置图标中心（1963,270）的点，客人机收到的是 `x=1473`：

```
1473 / 2312 = 0.637      但图标在 0.706
1963 × 0.75 = 1472.6     车机算得没错，是归一化的分母错了
```

误差随 x 线性增大：地图（0.36）偏 40 单位、电话（0.53）偏 110、设置与高德（0.71）偏 150、网易云（0.87）偏 180。图标命中区大约 110 单位宽，所以左边的还能点中、右边的全落进图标之间的空隙——**"右边那三个点不开"和"点一次就开"是同一件事的两面**，所谓"要多点几次"只是手指偶尔偏进了命中区。侧栏在 x≈0.02，一成的误差只有几个点，所以从来没出过问题。

### 改法

`kernel/vt_bridge.h` 在第一次见到一个会话的帧尺寸时记进 `iosurface::screen_width/screen_height`；`kernel/iokit.cpp` 的 `touch_screen_report` 归一化时优先用画面尺寸，与设备声明不一致就打一行 `vt: car's contacts read in its picture 2086x948, not the device's 2312x948`。车机上验证：设置、高德、网易云都能从主屏一次点开。

### 码率：2.4 GHz 的甜点是 3.5 Mbps

同一台车、同一张 2.4 GHz 热点（信道 1、20 MHz、Wi‑Fi 4），`setprop debug.idroid.avc_bitrate` 三档对比：

| 目标 | 车机收到 | 帧率 | 最大帧间隔 | 触摸到出画 |
| --- | --- | --- | --- | --- |
| 2 Mbps | 1980 kbps | 27.8 fps | 166 ms | 61–118 ms |
| **3.5 Mbps** | 3202 kbps | 29.6 fps | 139 ms | 34 ms |
| 5 Mbps | 2680 kbps | 17 fps | 414 ms | — |

5 Mbps 的码流这条链路收不全（收到 2.7 Mbps），帧率掉到 17、间隔 414 ms。默认值因此定成 3.5 Mbps；换 5 GHz 热点可以再往上。

### 工具上的两个坑

- 手机上的 `adb shell input tap` 会让 adbd 连着卡死（截图 0 字节、`shell` 超时），要模拟点击得在车机上做。
- 手机无线 adb 在会话期间会掉（手机加入车机热点后不在原网段）。稳定的接法是把手机插在一台机器上用 USB，再让那台机器的 adb server 对外监听（`adb -a nodaemon server start`），外面用 `ADB_SERVER_SOCKET=tcp:<ip>:5037` 连它——这样 CarPlay 换网也不影响调试。

## 11. 会话期间客体没有互联网（2026-12-19）

现象：CarPlay 连着的时候，客体的 App 上不了网 —— Safari 直接说"尚未接入互联网"，网易云、高德也只能用缓存。

### 根因

`kernel/accessory_route.h` 的 `accessory_send_route()` 对**任何** UDP 目的地都做了 `IP_UNICAST_IF` 到车机接口。原本的想法是"会话期间客体的 Wi-Fi 就是车机那条网，所以它的数据报都从那里出去"，但 DNS 也是数据报：查询被送到一台不回答任何东西的车机，于是会话期间客体解析不到任何域名。

这个坑是我们自己挖的：参考分支（PR #1370）没有把 en0 换成车机接口，所以不会有；但它的 airplayd 也解析不出车机链路的本地地址，会话走不完。我们为了让会话真正建立（`9aa9245`）把 en0 指成车机接口，普通流量才跟着上了车机那条路。

### 改法

只让"属于车机链路"的数据报走车机网络：多播（224/4、239/8、ff00::/8，mDNS 发现靠它）和车机接口自己子网内的地址；其余一律走手机的默认网络。子网用 `getifaddrs` 从宿主视角取，缓存 5 秒。这和真机行为一致：iPhone 连着车机 Wi-Fi 时，只有 AirPlay 那条会话在车上，其它流量走蜂窝。

### 怎么确认

新增了三行日志（都在 `--log missing` 下，各有上限）：

```
net: en0 addr=10.86.151.247 mask=255.255.255.240 router=10.86.151.248 default=1 (network-v4, accessory=23)
net: dns <名字> -> N address bytes via android
net: <程序> outcome <ip>:<端口> -> <errno>
```

第一行是 iOS 判断"网络是否在线"的全部输入；第二行是域名解析走没走通；第三行是连接最终的结果（0 就是成功）。修好之后车上实测：高德、geod 都有 `outcome …:443 -> 0`。

### 一个操作上的坑

`adb install -r` 之后应用进程**不一定**会重启，`am start` 会回答 "delivered to currently running top-most instance"，此时跑的还是旧内核。改完内核要 `am force-stop` 再 `am start`，否则你测的是上一版——这次就因为这一点误判了一轮。

## 12. 切换 App 时画面发糊、越切越糊（2026-12-19）

用户报的现象：从启动器点开高德，画面"从模糊慢慢清晰"；回主屏同样；**不等变清就接着切，模糊会加重**；最初被描述成"顿一下再追上"。

### 结论：三段，全都不是撕裂

1. **糊本身来自客体**。把客体交给编码器的画面按帧落盘（`vtdump/`，1/4 尺寸灰度），算出每帧的水平梯度均值（锐度）。一次切换的曲线是单调整下降/上升：

   ```
   7.09 → 6.65 → 5.78 → 4.92 → 4.17 → 3.34 → 3.19   （6 帧，约 0.2 秒）
   ```

   这是 iOS 自己的 App 切换交叉淡化：启动器和地图叠着，两屏细节混在一起，看起来就是糊。连切三次之后每个平台值都回到同一个数（7.09 / 3.19 / 2.74），**源头不累积**。所以"压得更好"这条路没有意义。

2. **读回不是撕裂源**（第 10 节之后补的两条探针）。编码前先按其它 CPU 读者一样向 device 要一次锁（`cpu_reads`），十秒滑动里 30 帧/秒只有 0–3 次需要等、最长 1.11 ms；同帧前后各拷一份逐行比对，300 帧里 `copies moved = 0`。上一节那个 seed 只在 CPU 写时变，对"device 原地画"是假阴性，别再用它下结论。

3. **会把糊帧"冻"在车机上的是客体自己的启动卡顿**。一次切换期间编码路径只被喂了 `12 frames in 1692 ms`，中间 `gap max 1326 ms`。卡住的瞬间正好停在淡化中间那张糊帧上，车机就一直显示它。连切＝每切一次多冻一张。

### 已经改掉的（都是净收益）

- 关键帧太大：一次切换原本要 327 KB 关键帧 + 248 KB，按 3.5 Mbps（437 KB/s）节流要 ~0.75 秒才发完，车机每个 5 秒窗口都有 `maxGap=683–802 ms`。
- **intra-refresh**（`debug.idroid.avc_intra_refresh`，默认 30 帧）：整屏刷新摊到 30 帧，关键帧 327 KB → 114 KB，窗口内最大停顿降到 162–293 ms。
- **过渡限流**（`debug.idroid.avc_transition_frames` 默认 1、`debug.idroid.avc_transition_div` 默认 2）：只在请求关键帧那一帧用半码率，之后立刻回满。一次切换的总数据量 700 KB → 75 KB 量级。

### 附带查清的

- **发送端就是节流器，不是空中速率**。Wi-Fi `11n / 2412MHz / RSSI -15 / 链路 192Mbps`；把码率设到 8 Mbps，车机只收到 5.9 Mbps 且帧率掉到 24.6 fps，说明发送端按带宽丢帧。所以提高码率只会让关键帧更大、停顿更长（实测 8 Mbps 时 `maxGap` 1070–1302 ms、`touch2frame` 355 ms）。
- 车机日志里 `xcertplay-usb` 那个通道名与链路无关，视频走的是车机 Wi-Fi；它的 `seqForwardGaps=0 / lateOrDuplicate=0` 也说明不丢包不乱序。

## 13. 待查：客体启动 App 卡 0.8–1.3 秒（2026-12-19 记录，未开工）

上面第 12 节剩下的那一半。已知事实：一次 App 切换期间编码路径只被喂了 `12 frames in 1692 ms`，`gap max 1326 ms`，卡住的瞬间画面停在交叉淡化中间的糊帧上；它同时也是「点开 App 慢」和「偶发 `touch2frame` 600 ms」的同一根因，收益比画质大。

入手点：启动瞬间客体进程在等什么——SpringBoard / gpu-host 日志、`--log frames` 的 swap 记录、手机侧 CPU 占用。尚未动手。

## 14. 车上的 smartBox 转接盒连不上（2026-12-19）

车机屏幕上那台 `smartBox-71BB` 不是车厂主机，是把有线 CarPlay 转无线的转接盒。它的提示要求 iPhone 在**设置 → 通用 → 车载 CarPlay** 里看到并点选它（iOS 18 起的流程；旧系统是在蓝牙列表里配对）。DiPlay 能连、它连不上，差在两个 128 位 UUID——按 MFi 规范，两个都只写在 EIR（广播数据）里：

| UUID | 谁写 | 作用 |
| --- | --- | --- |
| `EC884348-CD41-40A2-9727-575D50BF1FD3` | 车机 | 手机在 CarPlay 列表里看到这台车机 |
| `2D8D2466-E14D-451C-88BC7301ABEA291A` | 手机 | 车机据此认出「这是支持无线 CarPlay 的 Apple 设备」 |

iAP2 的 `…DECAFE` / `…DECACAFF` 是另一对，它们同时出现在 EIR **和** SDP 里——DiPlay 只看 SDP 里的 iAP2 服务，所以整条路走得通。

两处都过不去，且都不在我们能改的那一层：

1. **客体看不到车机的 CarPlay UUID**。面板报给客体的「查到了哪些设备」里，UUID 取自 Android 的 SDP 缓存（`Radio.java` 查询回调只有 `getUuids()`），而 Android 不把远端 EIR 交给应用。车机那个 UUID 只在 EIR 里，于是客体的 CarPlay 列表里永远没有 `smartBox-71BB`。
2. **空口上手机不像 iPhone**。客体确实把 `2D8D2466…` 写进自己的 EIR（`bt-hci extended-inquiry=` 能看到），但空口发的是 Android 的 EIR，注入不了任意 128 位 UUID（见 [蓝牙](bluetooth.md) 的「主机可见性」一节）。车机要按规范先看到它，才肯协商 iAP2。

仍然可能的两条路（都未验证）：

- **面板替车机补一条 UUID**：在 `Radio`/`BluetoothReports` 报给客体的元数据里，给名称匹配 `smartBox` 的设备塞进 `EC884348`，看客体是否列出它。便宜，能直接判定车机做不做第二道检查；一旦做了，这条路就死。
- **USB 蓝牙网卡 + `--usb-bluetooth`**（`IDROID_BT_CONTROLLER=panel-usb`）：客体的 H4 原样交给网卡（`kernel/bluetooth.cpp` 的 `open_endpoint`、`UsbRadio`），空口上就是客体自己的 EIR、SDP 与配对，两个 UUID 都真的存在。风险：客体按 Broadcom BCM4387C2 发私有命令，通用网卡可能让它起不来；文档里也写明这条路「未在真实适配器上验证过」。

## 15. 车上的 smartBox 转接盒：旧协议 0x5703（2026-12-19）

第 14 节的门槛修掉之后，盒子被客体列进「设置 → 通用 → 车载 CarPlay」，点选后连上了蓝牙、也建起了 iAP2，但会话没有起来。`files/radio.log`（面板自己落的日志，logcat 会把这些行冲掉）里 4 次尝试逐字相同：

```
1d00 / 1d01 / 1d02          识别通过，盒子自称 iAP2 MediaTransport
aa00 / aa01 / aa02 / aa03   MFi 证书与挑战应答，全部正常
5702                        客体问：你的热点叫什么？      （手机 → 盒子）
5703                        盒子答：SSID/口令/加密/信道     （盒子 → 手机）
                            ← 客体只回 RFCOMM 的 ACK，20 秒后盒子放弃重连
```

`0x5702`/`0x5703` 是**旧版**无线 CarPlay 交换热点凭据的一对消息（新协议是 `0x4300`/`0x4301`，DiPlay 走的就是新的那套）。旧协议里"加入这个热点"是手机自己的事，而客体 join 不了任何热点——iOS 26 的 `wifid` 走的是本分支没有实现的那套接口。所以不是认证、不是配对、也不是发现，而是**凭据到了客体手上却没人去加入**。

改法：面板在入站 iAP2 里也认 `0x5703`，把 SSID / 口令 / 加密方式解出来（报文布局有三种写法，依次试），然后自己做那次加入——和 `0x4301` 走同一条路（`AccessoryJoin`，`required=true`）。旧协议里没有端点，端点靠那张网上的 `_airplay._tcp` 发现；8 秒还没有结果就退到 `网关:7000`。

`debug.idroid.carplay_vehicle` 那个开关仍然决定是否给盒子补 UUID，其余不变。

iAP2 的逐帧日志在 `files/radio.log`（每条前 64 字节、带毫秒时间戳、2 MB 轮转），取法：

```sh
adb exec-out "run-as dev.idroid.panel.fork cat files/radio.log"
```

## 16. DiPlay 的 Wi-Fi Direct：P2P 组、热点形态与 5 GHz（2026-12-19）

把 DiPlay 的连接方式从「车载热点」改成「Wi-Fi Direct」之后，会话时有时无，车机上的网易云音乐不联网。把三次尝试放在一起看就很清楚：

| 时间 | 车机给的头 | 结果 | 依据 |
| --- | --- | --- | --- |
| 18:30 | `UHMLZX-…` | 未加入 | `carplay wifi:` 解出后无后续，手机仍在自家网 |
| 18:34 | `GSMVZJ-…`，IP 192.168.49.106 | **成功** | `cmd wifi status` 显示 `Ephemeral=true`、`Requesting package name=dev.idroid.panel.fork` |
| 18:39 | `DIRECT-dp44fbf1327e80-…` | 未加入 | 手机仍在 `Redmi_7CA0`；`carplay network left: 未找到车机热点或连接已取消` |

**DiPlay 的 Wi-Fi Direct 有两副面孔。** 它先建 Wi-Fi Direct 的 P2P 组（车机自报 `p2pGroup=present owner=true sameGroup=true reportedP2pClients=0`，SSID 以 `DIRECT-` 开头）；这一轮连不上时它自己拆掉换热点形态再来一次（`teardown resource=wireless hotspot completed=true` → `stage=StartingHotspot`）。成功的那次 SSID 不是 `DIRECT-` 开头，说明那是热点形态。所以「有时能连、有时不行」不是随机——取决于这一轮落在哪种形态：热点形态必定能连，P2P 组必定连不上。

**为什么 P2P 组连不上。** 面板的加入只有一条路：`WifiNetworkSpecifier`（把车机当成一个普通 AP 去关联，见 `AccessoryNetwork`）。整个仓库没有 `WifiP2pManager`。真 iPhone 能加 `DIRECT-` 组，是因为 iOS 自己的 Wi-Fi 栈按 P2P 客户端处理。补救有两种，都不急：一是加 `WifiP2pManager.connect`（要先 `discoverPeers` 从设备名认出 GO，DiPlay 只给 SSID 与口令，没有 GO 的设备地址，容易做成猜谜）；二是接受它的回落——实测约 20 秒后自己换成热点形态，代价只是首次连接慢一点。**目前按第二种走**，DiPlay 那边直接选「车载热点」更省事。

**5 GHz 是这条路的好处。** 热点形态那次：`5765 MHz / 信道 149 / 1441 Mbps / RSSI −35`，落在车机的 `192.168.49.0/24` 网段。会话数字（DiPlay 的 `DiPlay-VideoStats`）：`rx=27.0fps shown=27.0fps kbps=3127→4872 maxGap=175→260ms recoveries=0 late=0`、`decode p50=7ms p90=9ms`、`touch2frame avg=47ms`、音频 OPUS 48 kHz `dropped=0 underruns=+0 authFailures=0`。手机侧编码 `mean≈6ms max≈24ms`。

**但那次会话里有一段 1.8 秒没有出帧。** 车机先掉到 `14.8fps / 1133kbps / maxGap=546ms`，再 `18.8fps / maxGap=1788ms`，然后回到 27fps；同一时刻手机 `iDroidAvc … maxGap=1790267us`，而车机 `recoveries=0 late=0`。方向和第 13 节一致：**是客体侧一段没有产出帧，不是链路丢包**。

**码率。** `debug.idroid.avc_bitrate=5000000` 已设上，但 `app/jni/avc_service.cpp` 只在 `reset`（流重建、分辨率变化）时读这个属性，所以必须重连一次会话才生效，日志里会有一行 `iDroidAvc: opened … bitrate=5000000`。5 GHz 上还没测过更高的码率，实测数字待补。

**网易云不联网这条还没结案。** 静态读下来，车机那张网**不会**被当成客体的 en0：`kernel/bsd_if.cpp` 的 `net_if_info()` 用的是**宿主**的 `ipv4_source()`（会话期间就是蜂窝那条），`network-v4` 也由 `NetworkLink` 只发布默认网（VPN / 蜂窝 / 家里的 Wi-Fi），我们申请的车机网去掉了 `NET_CAPABILITY_INTERNET`，进不了这份名单。`AccessoryRoute` 只把 AirPlay 那一个端点钉在车机网上，别的连接照常走宿主默认网。所以按代码看，会话期间客体的普通流量应当走蜂窝。**要确认的是实测**：会话起来时宿主默认网是否真的切到蜂窝、`files/network-v4` 与 `files/network-dns` 是否跟着换成蜂窝的记录、以及客体有没有拿到解析器（`network_v4_matches_source()` 失配时内核干脆不给解析器）。会话在场时取这两条：

```sh
adb exec-out "run-as dev.idroid.panel.fork sh -c 'od -An -tu1 files/network-v4; cat files/network-dns'"
adb exec-out "cmd wifi status"
```

### 16.1 同一局域网模式：SSID 带换行、端点地址不可达（2026-12-19 晚）

当晚把 DiPlay 切到「现有 Wi-Fi / 同一局域网」，仍然是看得到车机、连不上会话。`files/radio.log` 里第一次看清了这条消息的原样：

```
19:09:13.884 carplay start: ssid=Redmi_7CA0
     security=2 port=7000 endpoint=fe80::fc68:daff:febe:2825 passphrase=given
```

两件事同时暴露：

1. **SSID 末尾多了一个换行**。`AccessoryStart.text()` 原来只截到 NUL，于是 `ssid` 实际是 `"Redmi_7CA0\n"`；`AccessoryNetwork.start()` 拿这个名字去申请 `WifiNetworkSpecifier`，而世上没有这个网络，请求永远不成立——日志上表现为 `carplay start:` 一行之后再无动静，车机侧 `tcpAccepted=0` 一直到超时。修法：`text()` 去掉行尾所有 `<= ' '` 的字节（cp90 / 1081）。
2. **端点可能是 IPv6 链路本地**，与车机在 IP 层并不在同一个网上：从手机 `wlan0` 上 `ping6 fe80::fc68:daff:febe:2825` 100% 丢包，而同一台车机的 IPv4 `192.168.31.220` 可达（RTT 110–130 ms，局域网里偏高，原因未查）。车机自己的日志也写着 `wireless AirPlay listener attached bind=fe80::fc68:daff:febe:2825`、`wireless endpoint addressCount=1 family=IPv6`，说明它公布的是自己那张 P2P 组网上的地址。

另外补了一条判断：车机点名的网如果就是手机当前在用的那张，就不该再去申请第二张（否则要么把原来那张顶掉，要么一分钟才回来，而车机早已等超时）。SSID 在 Android 13+ 对非本应用创建的网络会被抹成 `<unknown ssid>`，但面板同时握有 `NEARBY_WIFI_DEVICES` 与 `ACCESS_FINE_LOCATION`，直接用 `WifiManager.getConnectionInfo()` 比就行；因此 `AccessoryJoin` 里现在有两条判据：`alreadyOn(ssid)`（按名字）与 `reaches(endpoint)`（IPv4 端点落在当前网络网段内）。

修完后的日志：

```
19:11:53 carplay wifi: ssid=Redmi_7CA0 … shape=1
19:11:53 carplay network reused: Redmi_7CA0
19:11:53 carplay start: ssid=Redmi_7CA0 security=2 port=7000 endpoint=192.168.31.220
19:11:53 carplay network reused: Redmi_7CA0
19:13    files/accessory-route 更新
```

端点已发布，但**会话仍然没有起来，而且这次不是我们挡住的**：车机一直 `tcpAccepted=0`；手机上 `ss -tan` 没有任何到 `192.168.31.220` 的连接；`files/ikernel.log` 里也搜不到这个地址。也就是**客体根本没有发起 AirPlay 连接**。下一步要么把内核的连接日志打开看清客体到底 open 了什么（`files/ikernel.log` 里目前没有 `net: en0` 那类行，说明那组 `--log` 开关没开），要么补上「把车机的 `_airplay._tcp` 公布给客体」那条没实现的路（见 [连接侧](carplay.md) 的已知限制）。

### 16.2 `DIRECT-` 组为什么加不上，以及系统热点抢接口（2026-12-19 晚）

**系统个人热点开着时，P2P 组根本建不出来。** 真我的「个人热点」把 SoftAP 放在 `wlan2` 上，P2P 拿不到接口：

```
WifiP2pNative: Failed to create P2p iface
WifiP2pService: Interface resource is not available
xcertplay-usb: Wi-Fi P2P create rejected code=2 reason=Wi-Fi P2P is busy
```

关掉个人热点之后立刻好转：`Wi-Fi P2P ready mode=ALIGNED_5_GHZ band=5 GHz channel=153 frequencyMHz=5765 verified=true`、`stage=HotspotReady`，手机也能在扫描结果里看到 `DIRECT-dp44fbf1327e80-ZsT4`（5765 MHz、RSSI −44、WPA2）。

**但 `DIRECT-` 开头的组，`WifiNetworkSpecifier` 加不进去。** 三次尝试（18:30、18:39、19:05）都是：车机 `authenticated=true startRequests=1 tcpAccepted=0`，手机侧请求始终不成立，`reportedP2pClients=0`。而 18:34 那次能连上的 SSID 是 `DIRECT-dp44fbf1327e80-RUy3` —— 不是 `DIRECT-` 开头，形态更像 `WifiManager.startLocalOnlyHotspot` 生成的那套随机凭据（SoftAP），也就是说那次是热点形态而不是 P2P 组。所以「Wi-Fi Direct 能不能用」取决于 DiPlay 这一轮落到哪种后端，而不是 iDroid 这边的参数。

两条出路，按确定性排序：

1. **面板补 `WifiP2pManager` 加入**：`discoverPeers` 按 SSID 里的设备名认出 GO，再 `connect` 成 P2P 客户端。这条路与组叫什么名字无关，是唯一确定能走通的。
2. 让 DiPlay 回到 SoftAP 形态（随机名 SSID 那套），现有 `WifiNetworkSpecifier` 路径直接可用。

### 16.3 Wi-Fi Direct 客户端加入：做到了哪一步（2026-12-19 夜）

面板补了 `AccessoryP2p`：SSID 以 `DIRECT-` 开头时不再走 `WifiNetworkSpecifier`，而是 `WifiP2pManager` 加入成客户端（`discoverPeers` 按 SSID 里的设备名认 GO → `connect`，`groupOwnerIntent=0`），拿到 DHCP 地址后把 `p2p0` 的地址报给客体。**这一步确实成功过一次**：

```
19:44:06 carplay p2p joined iface=p2p0 self=192.168.49.16 owner=192.168.49.1
车机:    reportedP2pClients=1
手机:    p2p0 = 192.168.49.16/24
```

但同一轮里车机 `tcpAccepted=0`、`accessory-seen` 没更新——客体没有发起 AirPlay。为此在 `WifiLink` 里加了一条兜底：P2P 组没有 `LinkProperties` 可交（`LinkAddress` 的构造器在 API 37 是隐藏的），就把 `p2p0` 的 IPv4 与前缀、加上 GO 地址作为网关报给客体，让它的 `wifid` 认为自己已经在车机那张网上。

反复验证时暴露的几件环境事实，值得记住：

- **DiPlay 大约每 35 秒换一个组名重建组**（`DIRECT-dp44fbf1327e80-rUYe` → `-SsfK` → `-yToR` …）。每次重建都会重新发 0x4301，所以面板必须避免"每条新消息就拆掉重来"：现在只要已经在这个组里，后续消息一律忽略（`AccessoryJoin.start` 的 `held.group.joined()` 判断）。
- **缓存 GO 地址立刻 `connect` 有效但不稳**：新建组后马上 connect 有时会与 discoverPeers 抢（`discoverPeers failed reason=2`，P2P busy），所以重试改成 2.5 秒节流而不是一次性。
- **手机蓝牙被重启后，面板必须重启**才会重新注册 SDP（`Incoming RFCOMM listening` / `Published 2d8d2466-…`），否则车机那边一直是 `Bluetooth connect failed … failureClass=BluetoothSocket`。
- 每次重装面板 APK 都会断开与车机的连接，而 DiPlay 不会立刻重试：要在它界面上按一次「连接手机」（或「选择 iPhone」重选一次）才会重新发起。
- same-LAN 模式下 DiPlay 的 Bonjour 仍绑在它自己的 P2P 接口上（`wireless Bonjour services started mode=interface iface=p2p0`、`bind=fe80::fc68:daff:febe:2825`），所以客体的 mDNSResponder 看不到 `_airplay._tcp`；这条与 16.1 里那个不可达的 IPv6 端点是同一个根：它广播的是自己那张组的地址。

### 16.4 P2P 客户端加入已经稳定，剩下的在客体里（2026-12-19 深夜）

`WifiNetworkSuggestion` + 按接口索引钉端点之后，Wi-Fi Direct 那条路**可以稳定复现加入**了：

```
20:06:14 carplay suggest: ssid=DIRECT-… status=0          ← 系统接受建议
20:08:16 carplay p2p connect accepted
20:08:16 carplay p2p joined iface=p2p0 self=192.168.49.16 owner=192.168.49.1 endpoint=192.168.49.1
车机:    reportedP2pClients=1                              ← 它看到我们进组了
```

（顺带纠正一处长期误读：`radio.log` 里 SSID 的中文/占位脱敏让我一度以为见过 `HROOBK-…`、`GSMVZJ-…` 这些"非 DIRECT- 名字"。加了 `carplay route: ssid=… hex=…` 之后按 hex 一解，真名一直是 `DIRECT-<devicename>-<4 字符>`；18:34 那次能连上是因为那次的车机用的是自定义组名（软 AP 形态）。判断分支永远以 hex 为准。）

**但客体仍然不发起。** 此时车机界面停在「设备已连接，正在等待 CarPlay 会话和第一帧画面」，手机侧 `files/ikernel.log` 里 `192.168.49.` 出现次数是 **0**——客体连一个包都没往 P2P 网段发。

两条新事实：

1. **客体的 mDNS 根本不问 `_airplay._tcp`。** 内核本来就有 `mdns send len=…` 日志（只记前 64 字节）。全部 19 条查询都是 `_companion-link._tcp.local` 与 `_rdlink._tcp.local`。所以「合成 `_airplay._tcp` 应答喂给客体」不是缺的那一步，别照这个方向写代码。
2. **`carkitd`/`airplayd` 没有输出。** 用 `files/ikernel.args`（面板的调试入口，每行一个 ikernel 参数，不需要重编）打开 `--stderr-for carkitd,airplayd,caraccessoryd` 后重启，日志里只有 `iokit: HID service 'carplaytouch' attached by /usr/bin/backboardd`，两个守护进程一行都没有——说明它们在这条会话里没有被启动或没有走到需要它们的地方。

下一步的两个方向：查 launchd 里那两个守护进程是否真的被加载（fwprep 的启用/裁剪是否在这台机器上生效，`launchdPruneVersion`），以及在客体的「设置 → 通用 → 车载 CarPlay」里看车机是否被列出——这一步只能在 guest 界面里点，需要能操作 iOS 侧的手。

### 16.5 车载热点也能加入，但客体不启动 CarPlay 守护进程（2026-12-20 上午）

DiPlay 切到「车载热点」后，加入这条路是通的，日志把判断依据也写清楚了：

```
08:43:20 carplay reuse? wanted=真我GT7…-x2qx current=Redmi_7CA0 onIt=false reaches=false
08:43:32 carplay reuse? wanted=真我GT7…-x2qx current=真我GT7…-x2qx onIt=true     ← 手机加入了车机热点
08:49:01 carplay en0 follows the car: 10.64.128.32 26 10.64.128.33               ← en0 跟着车机那张网
```

但会话仍然不起来。三处证据把问题推到最后一步：

1. **客体没有发起任何连接**：内核 `net:` 日志计数 0；车机侧 `ss -tn | grep 7000` 也是 0。
2. **客体的 Wi-Fi 状态是"已关联"**：`files/ikernel.log` 里有 16 条 `wifi: on, associated, sec=3 …`，说明面板的报告送达了（内核 `wifi::report()` 是按客体查询才写的，所以 `wifi report:` 日志少不代表没送）。
3. ~~**客体的 CarPlay 守护进程根本没有在跑**~~：这一条是**误判**，见 16.6。iDroid 把客体进程的 `comm` 统一写成 `libikernel.so`，`ps -A` 里根本不会出现 `carkitd` 这类名字（当时那 1470 个进程里大部分就是客体自己的进程）。判断客体守护进程在不在，要看 `files/ikernel.log` 里的 `accessory send …` 行或客体自己写的 plist（`files/root/private/var/mobile/Library/Preferences/com.apple.internal.carkitd.plist`），不要用 `ps`。

它们按需启动，触发者是"蓝牙侧看到一台具备 CarPlay 能力的设备"。而这台车机的 SDP 只公布 `0000111e`(HFP) 与 `4de17a00-…`(Android Auto)，CarPlay 那个 128 位 UUID 只在它自己的 EIR 里，而 Android 不把远端 EIR 交给应用（见第 14 节）。`debug.idroid.carplay_vehicle` 的注入只在**客体做蓝牙扫描、我们上报结果时**生效——这个 boot 里客体一次都没扫过（`carplay vehicle` 日志最后一条还是昨天 18:07 的 smartBox）。

所以下一步不是再折腾 Wi-Fi，而是让客体"看见"这台车的 CarPlay 能力：

- 低成本：让客体重扫蓝牙（打开 iOS 的「设置 → 蓝牙」即可触发扫描），看 `carplay vehicle … 真我GT7 Pro` 是否出现、`carkitd` 是否随后被拉起；
- 中等成本：面板在会话开始时主动给客体报一条"该设备带 CarPlay UUID"的扫描结果，不等客体自己扫；
- 彻底：走第 14 节记的那条 USB 蓝牙网卡（客体自己的 EIR/SDP 真的存在）。

另外两个环境坑记一下：`adb install` 的**增量安装**在重启后会失效（包在但 Activity 找不到），重装要用 `--no-incremental`；面板重装/重启会让车机断开，而 DiPlay 不会立刻重试，需要它界面上的「连接手机」或「重新连接」，且我在 adb 里 `input tap` 有时对它无效。

### 16.6 两个真 bug：重复的 Start Session 把网顶掉，事件端口没被钉到车机网络上（2026-12-20 上午）

接 16.5。真正的卡点不是"守护进程没起来"，而是两处都在**会话已经在跑的路上了**被我们自己打断。顺着 `--log missing` 打开后的日志一路看，`airplayd` 一直在正常拨号。

**bug 1：车机每半分钟重发的那条消息被当成新请求。** DiPlay 大约每 35 秒重建一次它的热点并重发 0x4301，每次还换着给 `10.25.162.245` 和 `fe80::…` 两个地址。`AccessoryJoin.start()` 原来只在 P2P 组上加"已经在组里就别再申请"的判断，热点这条路没有——于是每条消息都 `stop(null)` 再 `lease.start()` 一次。而**Android 不会给同一个 SSID 同时留两张网**：新请求一来，正在给会话用的那张就被拆了。日志里看得很清楚：

```
09:07:17 carplay en0 follows the car: 10.25.162.223 24 10.25.162.245   ← 已经进网
09:07:52 carplay reuse? current=<unknown ssid> onIt=false …             ← 35 秒后重发
09:07:52 carplay start: … → lease.start() 再申请一次                    ← 自己把自己顶掉
```

`onIt` 判不出来是这个 bug 的伪装：这个厂商把"别的应用建的网"的 SSID 抹成 `<unknown ssid>`，拿名字比永远不成立。改法是不比名字、只看**自己手上还握着的那张租约**（`AccessoryNetwork.holding()`）；重发的消息只更新已公布的端点（`carplay endpoint now … still joined`），链接不动。

**bug 2：只有 7000 这一个端口被钉到车机网络上。** 修完 bug 1，会话推进到完整的 AirPlay 握手：

```
09:11:07 POST /pair-setup   → 200 … 402
09:11:08 POST /pair-verify  → 200 … airplay control encryption enabled
09:11:08 POST /auth-setup   → 200 … 711（mfi local signature）
09:11:09 SETUP              → 200 … 85
```

然后 `airplayd` 去连车机在 SETUP 响应里给的**事件端口**（每次都不同：34255、37365…），连不上，30 秒后自己关掉控制连接（车机侧 `airplay control closing reason=peer EOF activeStreams=[]`）。原因是 `accessory-route` 只公布了一个"地址+端口"的精确端点，内核按地址**和端口**两项比对，端口对不上就当作普通流量——而那张 specifier 网没有 INTERNET 能力，普通流量的默认网是蜂窝，于是这条连接发去了运营商网络，永远不回：

```
09:11:09 accessory route: family 2 port 34255, published port 7000   ← 没被钉住
```

改法：公布的端点改成"**该地址上的任意端口**"（`AccessoryRoute` 里端口 0 为通配，内核 `accessory_route()` 见到 0 就不比端口）。车机自己的地址上不会有别的东西，这个语义比"一个精确端口"更贴近事实。

**修完的结果**（cp118 / 1109，DiPlay 车载热点模式）：

```
09:16:45 carplay en0 follows the car: 10.25.162.223 24 10.25.162.245
车机:    tcpAccepted=1 … firstTcpAfterStartMs=5016
         DiPlay-VideoStats rx=27.4fps shown=27.4fps kbps=3109 maxGap=527ms
                          decode p50=6ms p90=10ms recoveries=0 late=0
```

也就是说：**车载热点这条路现在是通的**，不需要退回 Wi-Fi Direct，也不需要等客体自己扫到蓝牙设备。顺带把 16.5 的第 3 条更正掉——`carkitd` 当时一直在跑，`mDNSResponder` 也在跑（`accessory send route: /usr/sbin/mDNSResponder fd 7 -> index 24`），之前"进程不在"的结论纯粹是 `ps` 看不到客体进程名造成的。

### 16.7 没有声音：已 connect 的数据报从蜂窝走了（2026-12-20 上午）

#### 现象

画面出来了、控制连接也稳住了，但**一点声音都没有**。两边各自的证据：

| 侧 | 证据 | 说明 |
| --- | --- | --- |
| 车机 | `airplay audio stream type=101 accepted=true dataPort=40827` | 音频流**建好了**，端口也给了 |
| 车机 | `Receive: audio type=101 packets=0 bytes=0` | 但一个包都没收到 |
| 手机 | `ss -un`：`10.64.128.32:57836 -> 10.25.162.245:40827` | socket 在发，**源地址是蜂窝**（rmnet），不是车机那张网 |

"流建好了 + 收到 0 包 + 手机在发"三条同时成立，就只指向一件事：包从错的网卡走了。

#### 根因

内核只在一处把数据报钉到车机网络：`sendto()` **且带地址**的时候（`accessory_send_route`）。而 CarPlay 的音频/时钟 socket 是**先 `connect()` 再直接写**的：

- `airplayd` 对音频 socket `connect()` 之后用 `write()` / `writev()`（走 `net_dgram_write`）；
- Network.framework 自己的数据报走 `sendmsg()`，连接态下 `msg_name` 是空的；
- `sendto()` 在连接态下也可以不带地址。

这三条都没有地址可看，于是按**手机自己的路由表**发——会话期间默认网是蜂窝，车机在它自己的 Wi-Fi 上，永远收不到。TCP 的控制连接没这个问题，只是因为它在 `connect()` 时被 `accessory_route()` 交给了面板去 `bindSocket`；数据报走那条分支时被一句 `type != SOCK_STREAM` 直接放过。

一句话：**判据是"这次调用带了什么地址"，而不是"这个 socket 要发给谁"**——连接态下前者是空的。

#### 修法

判据统一成"问这个 socket 的对端是谁"（`accessory_send_route_peer()` → `getpeername()`）：

| 路径 | 原来 | 现在 |
| --- | --- | --- |
| `connect()` 到车机地址的数据报 | 直接放过 | connect 时就钉到公布的接口 |
| `sendto()` 不带地址 | 直接放过 | 查对端，是车机就钉 |
| `sendmsg()` 不带 `msg_name` | 直接放过 | 查对端，是车机就钉 |
| `write()` / `writev()` 到数据报 socket | 直接放过 | 同上（都在 `net_dgram_write` 里） |

对端不是车机时行为完全不变——查一次 `getpeername()` 就返回，普通流量照旧走手机自己的网。

修完（cp119 / 1110）车机侧：

```
airplay audio stream type=102 decrypted=900 authFailures=0
DiPlay-AudioStats codec=AAC_LC sampleRate=48000 rx=234 dropped=0
                 underruns=+0 playing=true writeErrors=0 rebuffers=0
手机:  10.25.162.223:43682 -> 10.25.162.245:42901      ← 源已经是车机那张网
```

#### 避坑

- **"流建好了"不等于"包到了"**。`accepted=true` 只说明 SETUP 握手成功；判断有没有声音只看 `Receive: audio … packets=` 和 `DiPlay-AudioStats rx=`。
- **查音频先看源地址**：`adb shell ss -un | grep <车机 IP>`。目的地址对、源地址是蜂窝，就是路由错了，不必再猜车机。
- **连接态 socket 没有"目的地址"可读**。以后凡是要按目的地做路由决定的代码，连接态必须走 `getpeername()`；只在带地址的调用里判，会漏掉 `connect()` + `write()`、`sendmsg()` 这两类。
- **别用 `type != SOCK_STREAM` 把数据报早退掉**。这条早退原来是"面板只公布一个 TCP 服务"的意思，但它把数据报的所有路由都跳过了；TCP 走 `bindSocket`，数据报只能靠 `IP_UNICAST_IF`。
- 麦克风那一路（`type=101`）本来就是 0：那是**车机 → 手机**的方向，要通话/语音才建流，跟"没声音"不是同一件事。

### 16.8 Wi-Fi Direct 下 Safari 没网：是残留配对，不是路由（2026-12-20 下午）

**现象**：DiPlay 用 Wi-Fi Direct 连上手机，CarPlay 会话能建立，但 iOS 里 Safari、网易云都打不开；有时会话也起不来，车机日志停在 `tcpAccepted=0 waitingFor=WiFi_discovery_or_AirPlay_TCP`。

**根因**：**两端（还加上车机 App）残留了上一轮的配对状态**，不是地址、路由或可达性问题。彻底清掉三处后重新配对一次，Wi-Fi Direct 模式下会话正常、Safari 和 App 都有网：
- 手机：设置 → 蓝牙 → 对车机“取消配对”
- 车机：蓝牙 → 已配对设备 → 删掉 iPhone
- 客体：设置 → 通用 → CarPlay 车载 → 忽略这辆车
- 车机 App：清除 DiPlay 的应用数据

**怎么确认是这个问题**：看车机日志。配对干净时是 `authenticated=true wifiConfigs=2 startRequests=1 tcpAccepted=1 sessionActive=true`；配对残留时 `tcpAccepted=0 firstTcpAfterMsg=none`——车机该发的都发了，**客体就是不发起 AirPlay 的 TCP**。

**走过的弯路（别再走一遍）**：
- 客体的公网连接其实一直成功（源是蜂窝，`outcome -> 0`；`ss` 里没有一条源是组地址），所以“没网”不等于“网络不通”。
- Safari 在内核日志里 **0 条连接**：请求被 iOS 系统层拦下，不是 DNS 或路由坏了。这条一确认，就该往“系统认为这张 Wi-Fi 有没有网”查，而不是继续调 en0。
- `com.apple.wifi.plist` 里组网那张只有 carkitd 写的 `CARPLAY_NETWORK`，没有 `CaptiveNetwork` / `CarPlayInternetCheckState`，而热点那张有=2——但**这也可以是配对残留的表现**，不是独立故障。
- 为了让 iOS 判定“有网”，试过并**全部证伪**：en0 改报手机自己的网、去掉 en0 默认网关（会话直接断，iOS 的默认路由跟着 en0 走）、把组地址做成 en0 附加地址、补一条组网进扫描列表、内核改写 `captive.apple.com` 检测域名（客体的可达性检查走 IPv6，绕过了；日志 0 次触发）。
- `pm clear` 清 DiPlay 在没 root 的车机上会被拒（`SecurityException: does not have permission CLEAR_APP_USER_DATA`），清除动作要在车机界面上做。

**修好后的实测**：车机 `[::ffff:192.168.49.1]:7000` ← `192.168.49.52` ESTAB；`DiPlay-VideoStats rx=20.4fps maxGap=212ms kbps=2551 decode p50=12ms recoveries=0`；`DiPlay-AudioStats dropped=0 underruns=+0 playing=true`。

**避坑**：
- **换版本后两端一起重启**：只重启手机端，车机侧还持有上一轮的组和会话状态，现象会像“新版本把功能改坏了”，实际是配对/会话残留。装完 APK 就把 DiPlay 一起 `force-stop` 再启动。
- **先看车机的 `tcpAccepted`**：它是 0 就说明根本没到网络这一步，别去查路由表。
- 排查顺序应当是：车机 `tcpAccepted` → 客体有没有发起连接 → 才轮到地址和路由。反过来会把几小时花在改内核上。

### 16.9 注入的 `0x4301` 被客体静默丢弃：两处校验和没算（2026-12-21）

旧盒子（只发 `0x5703`）要靠 panel 替它说 `0x4301`。cp166–cp169 把序号、长度、参数都对齐了，客体仍然一个字节都不回：`iAP2 in=` 一条没有，16 秒后盒子 EOF（`rx=1444 tx=263`）。

**原因在帧的两处校验和，代码里一处都没写。**

iAP2 链路层每一帧头尾各带一个字节，作用都是「让它覆盖的那一段字节和 ≡ 0 (mod 256)」：

| 覆盖范围 | 位置 |
| --- | --- |
| `ff 5a` + 帧长 + `40` + 车机序列/a​ck/会话号 | 帧的第 9 字节 |
| `4040` + 载荷长 + 消息 ID + 消息体 | 帧的最后一个字节 |

拿 DiPlay 的两帧（210 / 198 字节）验证，四段和全部为 0。而 `AccessoryStartSession.frame()` 当时：

- 帧长写成 `15 + body`，少了尾部那个校验和字节（应为 `16 + body`）
- 载荷长写成 `2 + body + 3`，多算了 1（应为 `6 + body`，即 `4040`、长度本身、消息 ID、消息体）
- 头部的校验和靠 `next()` 里 `out[4] -= 1` 从车机上一帧**搬**过来——那只在整帧字节不变时成立，而这里的长度和载荷都换掉了

所以客体在链路层就判帧非法，**整帧丢弃，连 ACK 都不产生**——这正是「完全静默」的形态，而不是「收到了但不认」。

**验证方法（可复用）**：按新规则用 DiPlay 的参数重建它的 P2P 帧，输出与真帧 **210 字节逐字节相同**，两个校验和都落在原位。

**第四个参数不是随便生成的**：它是 `pk`，即接收端在 `_airplay._tcp` 里广播的 AirPlay 公钥（32 字节，写成 64 个十六进制字符）。以前注释写「32 字节身份，每会话都不同，含义未知」，于是随机生成——这只能让消息被读，不能把会话开起来：iOS 会把这个值带进 AirPlay 握手，接收端必须持有对应私钥。现在从发现到的 `_airplay._tcp` TXT 记录里取 `pk`（原始 32 字节或 64 位十六进制都接受），取不到才退回随机值。

**教训**：`plen` 与帧长不是「差三个未知字节」的怪癖，而是一个校验和字节。凡是「车机这样写、含义不明、先照抄」的字段，抄的若是**校验和**，换掉载荷就一定失效。

### 16.10 宿主连上了，客体却以为自己在别的网络上（2026-12-21）

cp170 把校验和修好后，注入帧被客体 ACK 了（`iAP2 in=… 9e 59 00 67`，ack 前进到注入帧的 seq），但它仍然不拨号。原因不在 iAP2，在 **Wi-Fi 的上报**。

客体内核里那一行是全貌：

```
wifi report: powered=1 assoc=1 ssid=Android Wi-Fi ip=192.168.1.102 gw=0.0.0.0 en0=10.0.225.190
```

- `ssid` 是 `"Android Wi-Fi"`——`WifiLink` 的兜底值，不是 `smartBox-71BB`
- `ip` 是 `192.168.1.102`，上一轮那个网段的残留
- `gw` 是 `0.0.0.0`
- 只有 `en0` 是对的

DiPlay 成功那几次是四者一致的：

```
wifi report: powered=1 assoc=1 ssid=GGXPDN-sg80jxr7385g33-GOoH ip=10.0.225.190 gw=10.0.225.189 en0=10.0.225.190
```

**所以 `carkitd` 手里是「我在 Android Wi-Fi 上，192.168.1.102」，而 `0x4301` 说「来 smartBox-71BB 的 10.0.225.189:7000」——它不会拨一个自己不认识的网络。**

两个成因：

1. `publish()` 只在 `AccessoryJoin.current` 还活着时才用车机的链路。会话一结束（盒子 20 秒拆链、或车机重发同名消息重建对象），`linkOf()` / `ssidOf()` 返回 null，于是回退去读 Android 的真实网络——那必然是手机自己的网（车机热点没有上行，永远不会是默认网络）。上报里于是同时出现两个网络的名字。
2. `publishLink()` 已经为 en0 补上了网关（注释自己写着「网关是 0.0.0.0 时 CarPlay 侧永远不启动」），**这个修补没跟上 report**。en0 有 `gw 10.0.225.189`，wifid 收到的却是 `0.0.0.0`。

修法（cp172）：`publishLink()` 把 SSID/地址/掩码/网关/安全类型交给 `WifiLink.rememberCar()` 记住，`release()` 时清掉；`publish()` 在会话已不在时用这份记忆，并补上网关。每次记住后立刻重发一次 report。

**教训**：`en0` 和 `wifi report` 是两条独立的通路，改一条不会带动另一条。判别方法就是 `wifi report` 那一行——`ssid` / `ip` / `gw` / `en0` 四者不一致，就是上报和链路脱节。

### 16.11 对照基线：DiPlay 热点能通，缺的是清单里的两个条目（2026-12-21）

cp179 之后用 DiPlay（车载热点模式，宿主未做任何清理）复测，**通了**。客体的 `carkitd.plist` 里出现了一直在等的记录：

```
"iAP CarPlay Start Session Received"
CARConnectionTimeEventStoreKey / CARPreviousSessionInfoKey / SessionUUID
```

smartBox 上这条记录从未出现过。

**同一种连接模式，两个车机的差别只在 iAP2 的声明：**

| | DiPlay 车载热点 | smartBox |
| --- | --- | --- |
| 网络形态 | 车机建 AP，手机作客户端加入 | 同形态 |
| `0x5703` | 发 | 发 |
| `0x1D01` 的 send 列表含 `0x4301` | **是** | **否** |
| `0x1D01` 的 recv 列表含 `0x4300` | **是** | **否** |
| 自己发 `0x4301` | **是**（带地址） | **从不** |
| mDNS 带 `pk` | **是** | 无 |
| 客体发 `0x4300` | 是 | **否** |

DiPlay 的清单实测：

```
send=[aa01,aa03,5000,5002,5200,5203,ae00,ae02,4157,4159,4154,4156,4301,5703]
recv=[aa00,aa02,aa04,aa05,ea00,ea01,5001,5201,5202,5204,ae01,4158,4155,4300,4e0d,4e0e,5702]
```

**因果链**（两个独立实现互相印证）：车机在 `0x1D01` 里声明 `0x4300` 可收、`0x4301` 会发 → 客体随即发出 `0x4300`（CarPlayAvailability）→ 车机回 `0x4301` → 客体拨 `7000`。缺少声明的车机，客体连 `0x4300` 都不会发，此时一条替它说的 `0x4301` 只会被链路层 ACK，然后在上层被丢弃。

另一个必须避开的坑：**车机自己会发 `0x4301` 时不能替它再说一次**。cp178 就是如此，DiPlay 自己 12:12:27.152 发了一条，panel 在 12:12:27.153 又注入一条，同一个会话被请求两次。cp179 起，只有车机未声明 `0x4301` 才注入。

现场：`snapshots/20261221T041844Z-cp179-diplay-hotspot-ok`（成功基线）、`snapshots/20261221T041406Z-cp178-diplay-hotspot`（重复注入那轮）。

**待验证**：cp178 的清单改写 + cp179 的按需注入，用在 smartBox 上是否让它走完同一条链。

### 16.12 smartBox 的 device 侧标准答案，iAP2 已通、卡在 AirPlay（2026-12-21 下午）

用 HyperCar 0.1.0.709 在同一台手机上（`pm disable-user` 停掉 panel）直连 smartBox，**一次成功**：视频 30 fps、音频 47 包/s、`IAP2-MEDIA identified=true authenticated=true`。这给出了一份 device 侧的完整标准序列，日志存在共享目录的 `hypercar/hypercar-709-smartbox-ok.log`。

盒子身份（`0x1D01` 原始体解出，与 panel 侧记录一致）：

```
name=smartBox-71BB  model=Honda Civic  manufacturer=HONDA/09
serial=015c6a5f9c040e02  version=1.F1A6.91  bt=11.11
send(21)=4c00 4c02 4c03 4c05 4c06 4c07 4c08 5000 5002 5003 4157 4159 4154 4156 6800 6802 6803 4e01 4e03 4e05 5703
recv(8) =4c01 4c04 5001 4158 4155 6801 4e04 5702
EA="AP2 Media Playback Remote"；WirelessCarPlayTransport 组件有，com.bmw.carplay=false
```

mDNS `_airplay._tcp` 的 TXT（cp184 打印）：

```
srcvers=475.8  features=0x4040280,0x61  fv=1.0.2  pi=3ba5d574-…  flags=0x4
model=liaoyuan_carplay_2.0  deviceid=<盒子 MAC>
```

`features` 合成 `0x404028000000061`，**bit 38（legacy pairing）= 0**；`flags=0x4` 只有 PIN 位。模块是燎原 CarPlay 2.0。注意这一份**没有 `pk`**，但 HyperCar 同样在 `no pk` 下连上了 7000，所以缺 pk 不是障碍。

device 侧蓝牙段（HyperCar，3.95 秒）：

| 步 | 动作 |
| --- | --- |
| 1 | RFCOMM 建链 → 链路协商 `0x80`/`0xC0`/`0x40`，`peerMaxControl=118` |
| 2 | `0x1D00`(6B 空体) → 收 `0x1D01`(371) → `0x1D02` |
| 3 | MFi `0xAA00` → `0xAA01`(611B 证书) → `0xAA02`(32B 挑战) → `0xAA03`(64B 签名) → `0xAA05` |
| 4 | `0xAA05` 同一毫秒连发 `0x4E0C/4E0D/4E0A/4E09/4E0B` |
| 5 | 判 LEGACY → `0x5702` → 收 `0x5703`（channel=36 security=2） |
| 6 | 发 `0x4300`（日志原话：清单未声明可收也照发） |
| 7 | `0x4301` 不来 → 跳过等待，靠 mDNS 找端点 |
| 8 | 3.95s 后盒子主动断 RFCOMM，切 Wi-Fi |
| 9 | 注册 ctrl 43621 → 盒子连过来发 RTSP 邀请 → 连 7000 → RECORD/SETUP → 出画面 |

**panel 侧实测（cp184）**：iAP2 这一段已经完整，逐帧对齐第 1–6 步——`0x1D00` → `0x1D01`(381) → `0xAA00/AA01/AA03` → `0x5702/0x5703`，与 DiPlay 成功基线同为 `rx=1444 tx=272` 收尾。客体侧 `_airplay`/`raop` 查询 **0 次**、无 `airplayd` 进程，所以断在第 9 步之前。

本轮修掉的四处：

- **cp181**：客体发起配对时 `notifyBond()` 失败就 `return`，`Authentication_Complete` 一条不发，carkitd 每 4 秒 `starting pairing` 死循环。改为复用已推过的 `bondPacket` 兜底应答。
- **cp182**：`AccessoryStartSession.declare()` 只放行“`ff 5a` 开头且完整”的帧，把客体建立链路用的 marker `ff550200ee10` 整包吞掉（`rx=342 tx=0` 就是它）。改为只缓冲“半帧”，其余原样直通。**这一条让 `first tx=6` 首次出现。**
- **cp183**：`carplay report` 的 `assoc=1` 是记忆值，盒子关掉照样报。改为按真实接口判定，并在日志里加 `live=wlan0:192.168.1.102` / `live=none`。
- **cp184**：打印盒子 `_airplay._tcp` 的完整 TXT（`pk` 只打长度），用于判断 legacy 与 pk。

**两个必须记住的坑**：

1. `carplay declare` 计数为 **0** —— cp177/178/180 的“改写 `0x1D01`”从未执行过。它挂在客体→车机方向，而 `0x1D01` 是车机→客体。也就是说客体一直收到的是盒子**原始清单**，改写这一路至今是死代码。
2. panel 在新链接刚建立时就注入 `0x4301`（`AccessoryJoin.injectStart`），此时客体还没识别完。第二轮现场：`out 0x4301` 之后客体发 `0x1d00`，**再没有 `0x1d01` 回应**，每 5 秒重发直到盒子放弃。`startInjected` 每轮只注入一次，接不上。

**待验证**（按成本排序）：

1. panel 用 `NsdManager.getAttributes()` 读 TXT 会在长记录上截断，盒子已登 7 个字段，`pk` 很可能是被截掉的而不是不存在——若真如此，同一份记录 guest 自己 mDNS 能拿到，panel 却拿不到，注入的公钥注定对不上。
2. 关掉 `0x4301` 注入，让客体按实体 iPhone 的路径自己发现端点。
3. 注入时机改到 `0x5703` 之后（客体已识别、已拿凭据），而不是新链路上来就发。


### 16.13 对照三份一手材料复核：客体的端点只来自 `0x4301`（2026-12-21 傍晚）

把 HyperCar 的成功日志、DiPlay 成功快照、penel 注入帧三者对齐后，§16.12 的“待验证”前两条被推翻，并定位到一处真实的解析 bug。

**客体的真实行为（DiPlay 快照 `20261221T041844Z-cp179-diplay-hotspot-ok`）**

```
ikernel.log:20310 accessory route: /usr/libexec/airplayd fd 6 port 7000 -> index 24 scoped
ikernel.log:20311 net: /usr/libexec/airplayd connect 10.25.162.245:7000 -> 36
ikernel.log:20660 accessory send: POST /pair-setup RTSP/1.0 …
```

全快照 `_airplay` 查询 **0 次**、`raop` **0 次**、`_carplay-ctrl` **0 次**、`43621` **0 次**。**客体的 AirPlay 发送端只认 `0x4301` 里的地址，airplayd 直连 7000，不做任何 mDNS 发现。** 所以 §16.12 待验证第 2 条（关掉注入让客体自己发现）是错的，会直接让会话回到零。

**`0x4301` 的 body 结构（DiPlay 真实帧，198 字节，frame=9+188+1）**

| 参数 | 内容 |
|---|---|
| 1 wireless (71) | 0:ssid+NUL 1:passphrase+NUL 2:channel(1B) 3:ip+NUL 4:security(1B) |
| 2 port (8) | 4 字节，7000 |
| 3 carMac (22) | 车机蓝牙地址文本+NUL |
| 4 pk (69) | 64 个 hex 字符 = 32 字节公钥 |
| 5 version (12) | `950.7.1` |

`AccessoryStartSession.frame()` 与 `body()` 逐项一致；`frame[8]` 确实是头部校验和（DiPlay 的 `0x1f` = `ff+5a+00+c6+40+72+06+0a` 的补数），cp185 的注入帧 `ff5a00be 40b3c7012e 4040 00b4 4301 …` 结构、长度、校验和全部正确。

**HyperCar 走的是另一条路（`hypercar-709-smartbox-ok.log`）**

```
203 CTRL: 已监听 :43621，提交广播 _carplay-ctrl._tcp name=iPhone 14 srcvers=770.8.1
236 CTRL-TCP: accept peer=/192.168.1.101:41150        ← 盒子主动连进来
250 MDNS: 端点来自 ctrl 邀请（192.168.1.101）——跳过 mDNS 查询
290 PAIR: source=saved_pin info_pk=unavailable … 走 verify 快路径
292 pair-verify → 200 / receiver signature verified / M4 accepted
```

HyperCar 是**自己广播 `_carplay-ctrl._tcp` 等邀请**，pair-verify 用的是 **iAP2 阶段已建立的身份**，`info_pk=unavailable` 照样通过。**所以 panel 不存在“缺私钥做不了 pair-verify”这回事**；客体在 DiPlay 现场也是自己做 `pair-setup`。§16.12 关于“panel 必须代理 AirPlay 握手”的推论作废。

**真正的断点**

`smb-cp185-deferred/radio.log:12100-12144`：

```
16:12:13.547 carplay identification … declaresStartSession=false
16:12:14.142 iAP2 out=ff5a00be40b3c7012e404000b44301003f…   （190B 注入帧）
16:12:14.143 iAP2 inject 190B ready=true credits=10 left=0 queued=0
16:12:14.144 iAP2 in=ff5a000940c8b300e3                      （链路 ACK，之后静默）
```

同一快照 `ikernel.log` 里 **airplayd 进程活动 0 条**（10 条 `airplay` 全是 `FairPlayIOKit -> 0`），`4301` 出现 **0 次**；对照 DiPlay 快照 113 条含完整 `route→connect→pair-setup→vt: AVC`。

**客体的清单说它不发 `0x4301`，于是照清单把这个消息在链路层 ACK 之后丢掉。** 这正是 cp186 补的条目（`381->385`），而 cp186 一直没实测。

**cp187 修掉的解析 bug**

`AccessoryStart.number()` 原先经由 `text()` 取值，而 `text()` 会剥掉 `<= 0x20` 的尾字节——**这个区间的每一个值都被吃掉**。盒子 `0x5703` 的 wireless 子项 3 写的是 `0x02`（WPA2），日志却一直打 `security=0`（Open）。改为 `locate()` 直接取字节。

同时把 security 接进注入的 `0x4301`：`AccessoryStart.lastWifiSecurity` → `AccessoryJoin.injectStart()` → `AccessoryStartSession.body()`，不再硬编码 2。硬编码这次碰巧等于真值，但一条“重述网络”的消息自己发明 security，和被它描述的那个接入点就不是同一个了。

### 16.14 新会话从不注入：`found()` 先清标志再问（2026-12-21 傍晚）

cp187 实测：识别、清单改写（`381->385`）、`security=2` 都对了，但 **`carplay start session injected` 一行都没有**。

原因是 `AccessoryJoin.found()` 的发布分支：

```java
wantInject = false;      // 先清
onCarSpoke();            // 第一行就是 if (...) return ... || !wantInject ...
```

`onCarSpoke()` 自己就把这条帧挡掉了。cp185 那次能注入，只因为**上一轮已经把 route 发布过**，走的是 `route != null` 的 `(already published)` 分支（`if (wantInject) onCarSpoke();`）。任何**新会话**——端点第一次发现——必然走发布分支，于是：

1. `0x5703` 到达，`armInject()` 置 `wantInject=true`
2. 此时 `discovered` 还是 null（记录比网络消息晚 1-2 秒回答），`onCarSpoke()` 直接返回
3. 记录到达，走发布分支，`wantInject` 被清掉
4. 盒子此后不再说话（HyperCar 日志里 3.95s 就断 RFCOMM），永远等不到第二次

**修复**：发布分支不再清 `wantInject`，发布完直接 `onCarSpoke()`。它用的帧头是车机自己那条 `0x5703` 的 header 步进一次，本来就是车机下一个会用的编号，不存在“编号已过期”的问题——那条顾虑只在车机中途又说过话时成立，而这些盒子说完就不再开口。

### 16.15 cp188 实测：注入及时了，airplayd 起来了，卡在 guest 没有 Wi-Fi 状态（2026-12-21 傍晚）

**cp188 修好了注入时机**：本轮 `carplay discovery hit 192.168.1.101:7000 no pk` 到 `carplay start session injected … ok` 只隔 **67 ms**（cp187 是等到盒子 57 秒后重发 `0x5703` 才补上）。

**guest 的反应也确实变了**（`20261221T084143Z-cp188-helper`）：

```
16:40:19.812 airplayd [APBrowserCarSessionHelper] Created APCarPlayHelperSession: [Bonjour/USB] with session timeout: 40.000000
16:40:19.812 airplayd [APBrowserCarSessionHelper] Created APCarPlayHelperSession: [Bonjour/WiFi] with session timeout: 40.000000
16:40:19.817 airplayd [APBrowserCarSessionHelper] Created APCarPlayHelperSession: [Session/WiFi/USB] with session timeout: 40.000000
16:40:19.819 airplayd APConnectivityHelperCopyCurrentWiFiNetworkInfo:1236: got error -72205/0xFFFEE5F3
```

**这是第一次在 smartBox 场景看到 airplayd 建 CarPlay 会话。** 但它随即在“当前 Wi-Fi 网络信息”上失败，`[Bonjour/WiFi]` 浏览器不发起 browse，`_airplay` 查询仍然是 0 次，40 秒后超时。

**为什么拿不到 Wi-Fi 信息**

```
SIOCGA80211 type=387 len=37 off=0 data=00000000000000000000000000000000000000000000000000000000000000000000000000
```

`type=387` 是“当前 SSID”，返回**全零**。对照快照统计：

| 快照 | `SIOCSA80211`(set) | `SIOCGA80211`(get) |
|---|---|---|
| 全部 DiPlay 快照（6 份） | 267–361 | ~515 |
| 全部 smartBox 快照（cp184/185/188） | **0** | 13 |

DiPlay 那条路上，guest 的 `wifid` 会自己发起加入（大量 `SIOCSA80211`），于是 `wifi.cpp` 的当前网络状态被填上，SSID 查询有值。smartBox 这条路上 **panel 自己把热点加入了**（`carplay report … assoc=true live=wlan0:192.168.1.102`），guest 从不 stage join，`wifi.cpp` 的当前网络一直是空的。

**修的位置**

`kernel/wifi.h` 的 `Report`：`hostlink.cpp:619 valid_wifi_report()` 只校验字段合法（`powered/associated∈{0,1}`、`ssid_len<=32`、`security<=kSecEap`），**不要求先有一次 `kCmdJoin`**，`hostlink.cpp:744` 收到就直接 `wifi::report(reading)`。也就是**未经请求的 association 报告是被接受的**。

panel 侧的发送口在 `WifiLink.java:675`（88 字节小端记录：`u32 'IDWF'` + `wifi::Report`）。

所以下一步：panel 自己加入车机热点后，按 `WifiLink` 的格式补发一条 `associated=1` 的报告（SSID/BSSID/security/channel 用 `0x5703` 里车机声明的值），让 guest 的 `SIOCGA80211` 能回答出真实网络。此后 `APConnectivityHelperCopyCurrentWiFiNetworkInfo` 才有值，`[Bonjour/WiFi]` 才会真正去查 `_airplay`。

**§16.15 的修复方向被自己的实测推翻了**（同日晚些时候）：`wifi report` **本来就送达内核且内容正确**——

```
145959 wifi report: powered=1 assoc=1 ssid=smartBox-71BB ip=192.168.1.102 gw=0.0.0.0 en0=192.168.1.102
146168 SIOCGA80211 type=387 val=0 len=37
```

报告行号在查询之前，`assoc=1` 且 SSID 正确。所以不需要补发 association 报告。

另外两处也一并排除：

1. `type=387/552/563` 三个未实现的 ioctl 命中的是 `wifi.cpp:825` 的 `default` 分支（返回 `EOPNOTSUPP`），日志里那 37 字节零只是 `dump_a80211_payload('G', req)` 原样打出的 buffer，不是内核的回答。**DiPlay 成功现场同样有这三个**（387=10/8、552=12/8、563=10/8），所以它们不是阻塞点。
2. 因此 `APConnectivityHelperCopyCurrentWiFiNetworkInfo -72205` 也不能单独定罪——DiPlay 那轮 airplayd 根本没走这条代码路径。

**尚未解释的核心差异**：DiPlay 现场 airplayd 直接 `connect 10.25.162.245:7000`，**从不创建 `APCarPlayHelperSession`**；smartBox 现场 airplayd 创建三个问候超时的 `APCarPlayHelperSession`（`[Bonjour/USB]`/`[Bonjour/WiFi]`/`[Session/WiFi/USB]`）后转去 Bonjour 找接收端，而 mDNSResponder 只在重复发送既有查询（`Sent a previous IPv4 mDNS query over multicast`），**从未对 `_airplay` 发起任何 browse**。

最可疑的输入差异仍是注入帧第 4 个参数：DiPlay 是接收端自己的 32 字节公钥，penel 给的是 `identity()` 现生成的 Ed25519 点。下一步应针对这一点做对照实验。

### 16.16 cp189/cp190：pk 与 srcvers 都不是杠杆，失败点固定在 Wi-Fi 信息查询（2026-12-21 傍晚）

**cp189**（收端公钥持久化到 `files/carplay-pk`）：`carplay receiver key 2ef5a4dad141667c…… generated` 正常落盘，注入正常，guest 行为不变。

**cp190**（`0x4301` 第 5 参数改用记录里的 `srcvers`，盒子为 `475.8`）：注入正常，guest 行为不变。

两次都复现同一条链（cp190 现场，16:55:42）：

```
16:55:42.552 carplay start session injected 192.168.1.101:7000 ok
16:55:42.620 airplayd[188:3501] [APBrowserCarSessionHelper]
16:55:42.627 airplayd _APConnectivityHelperPopulateCurrentWiFiNetworkInfo:4013: false condition
16:55:42.627 airplayd APConnectivityHelperCopyCurrentWiFiNetworkInfo:1236: got error -72205/0xFFFEE5F3
```

`_airplay` 查询 0 次、`connect 192.168.1.101:7000` 0 次。

**结论**：注入帧的三个可疑字段（security、pk、srcvers）逐个排除后，airplayd 每次都走到同一步——建 `APBrowserCarSessionHelper`，然后在“当前 Wi-Fi 网络信息”上失败，`[Bonjour/WiFi]` 浏览器因此不发起 browse。这解释了为什么 mDNSResponder 只在重复发送既有查询。

**下一步要查的是这一步背后的 API**：`APConnectivityHelper` 拿不到当前网络信息，最可能是 iDroid 没应答 guest 在这个时刻发出的那几个 Apple80211 请求（`type=387/552/563` 全部落到 `wifi.cpp:825` 的 `default` 分支返回 `EOPNOTSUPP`）。DiPlay 成功现场同样有这三个未实现请求，但那轮 airplayd 走的是直连、不需要这个信息，所以从未暴露。

### 16.17 Wi-Fi Direct 时好时坏：车机报的端点有时是链路本地 v6（2026-12-21 晚，cp200）

**症状**：DiPlay 的 DIRECT 组模式下，CarPlay 有时很顺就连上，有时怎么都建不起来；失败时 DiPlay 每隔 30–45 秒重建一个新组（组名一直换），客体侧报 `APCarPlay_connectionPhase = 1`、`failureReason = 1`。

**证据**：同一台车机、同一次开机，`AccessoryStart.start()` 读到的端点交替出现两种：

```
19:42:06 carplay start: … endpoint=fe80::c45b:ddff:fe98:fd15  bytes=208   → 失败
19:42:41 carplay start: … endpoint=192.168.49.1               bytes=195   → 连上
```

失败的那次，客体其实收到了正确内容（carkitd 打出 `"wirelessIPAddresses" = ("192.168.49.1")` 是成功那次），随后：

```
accessory route: [ipv6]:7000 family 10, published port 0
net: /usr/libexec/airplayd connect [ipv6]:7000 -> 36      ← 之后没有下文
```

**原因**：DiPlay 在 iAP2 的网络凭据消息里报自己的端点，可能是组拥有者 IPv4（`192.168.49.1`），也可能是组接口的链路本地 IPv6（`fe80::…`）。我们把它原样写进 `0x4301`；而客体的 en0 是**手机自己的网络**（蜂窝），够不到 P2P 接口上的 fe80::。更糟的是 `en0_ipv6()` 把组接口的 fe80:: 也算进了 en0，iOS 因此认为同链路可达，去试 v6 —— 包从蜂窝出去被丢掉，连接悬挂而不是快速失败，于是不会有 v4 回退。

**修法**（cp200）：

- `AccessoryStart.start()`：DIRECT 组模式下，车机点名的链路本地 v6 直接丢弃（`carplay start: link-local endpoint ignored …`），改用发现到的 IPv4；
- `AccessoryJoin`：`claim()`/`found()`/`injectStart()` 同样拒绝组接口的 fe80::，`lastResort` 优先用记住的 IPv4；
- `kernel/bsd_if.cpp` 的 `en0_ipv6()`：持有 DIRECT 组时不再把组接口的链路本地交出去，让 v6 拨号立刻失败。

**注意**：cp196–cp198 的守卫加在 `AccessoryJoin`（发现链路）上，而真正决定注入地址的是 `AccessoryStart.start()` 读车机消息那条路，所以那三版一次都没触发（日志里 `not injected with v6` 恒为 0）。下次改端点选择要认准这个入口。

**实测**：cp200 上连续两次 DIRECT 连接均正常。

### 16.18 顺带查清的两件事（2026-12-21 晚）

- **客体 DNS**：DIRECT 模式下曾出现 `mDNSResponder: assigned DNS service -- (null)`、`no-dns-service`，Safari 因此无网，但 TCP 正常。已排除“源地址不匹配”（`network-v4` = `10.0.225.190/30 gw 10.0.225.189`，与 `ip route get 192.0.2.1` 一致）、服务器列表为空（`net.idroid.dns4` 交出 2 个）、桥未运行（`idroid-dns` 进程在）。同一份代码重启后该问题消失，`assigned DNS service 1` 正常，倾向是那一轮开机后桥的发布时机陈旧。`kernel/bsd_net.cpp` 已加限流日志：`dns: no servers: publisher=… source=… matched=…` / `dns: N servers from the panel`，下次复现可直接定位。
- **接收端无法区分**：iOS 的列表在 `com.apple.carplay.plist` 的 `pairings/<UUID>`，每条含 `name`、`bluetoothAddress`、`carplayWiFiUUID`。当前只有一条（DiPlay）。待接 smartBox 后复核是“新增一条”还是“原地覆盖”，据此判断身份撞在哪一项。
