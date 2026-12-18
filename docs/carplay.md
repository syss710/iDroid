# 无线 CarPlay 的连接侧

## 这一份来自哪里

与 [蓝牙控制器](bluetooth.md) 同源：上游的无线 CarPlay 分支（PR #1370，未合并）。蓝牙那一段已经进了主线，这里搬的是**手机这一侧把链路接通**的部分——车机守护进程的启用、车机自己那张 Wi‑Fi 网、以及该网络上 AirPlay 服务的发现与单端点收紧。上游同一组提交里的视频与音频桥（`guest/vt_bridge.c`、`app/hw_avc.*`、`gpu/host/carplay_*`）、`CarPlayPhone` 设置页和 WinPlay 伴侣应用都没有搬过来，见下面的「还没做的」。

## 一条无线 CarPlay 会话的几段

按 Apple [开发无线 CarPlay 系统](https://developer.apple.com/videos/wwdc2017/717/) 描述的首次配对流程：

| 段 | 由谁做 | 本分支 |
| --- | --- | --- |
| 蓝牙：车机发现手机、iAP2 认证 | `Radio`/`ClassicSdp`/`Rfcomm` 把客体的控制器桥到本机射频 | 已有，见 [蓝牙](bluetooth.md) |
| 用户确认后手机加入车机热点 | Android `WifiNetworkSpecifier`（仅本机用）或已连接的 Wi‑Fi | 本分支 |
| Bonjour：车机公布 `_airplay._tcp`，手机解析 | `AccessoryDiscovery` 只在车机那张网络上浏览并解析 | 本分支 |
| 会话控制与音视频 | iOS 自己发起；车机侧实现 AirPlay 接收 | **不在本分支** |
| 车机显示 CarPlay 画面 | 客体把界面渲染到副屏，手机编码后发给车机 | **不在本分支** |

前四段接通之后，iOS 能发现车机、能解析到它的 AirPlay 端点、能把去往该端点的 TCP 连接放到车机那张网络上。画面与声音仍然出不去：没有上面最后一段，车机屏幕不会亮。

## 启动与用法

守护进程由 fwprep 在准备固件时处理，不需要手动操作：`com.apple.caraccessoryd` 与 `com.apple.carkitd` 从禁用列表移出，和其它按需服务一样保留 Mach 服务、去掉 `RunAtLoad`/`KeepAlive`/`LaunchEvents`。已有的数据卷在下一次 `fwprep data` 时按新的 prune 版本重新裁剪，`disabled.plist` 里的旧记录同时清除。手表（watchOS 根）继续禁用这两项，它没有车机可描述。

### 自动：iOS 自己要求加入

这是正常路径，不需要人操作。车机在蓝牙 iAP2 里把热点名称与口令发给 iPhone，iOS 的 `wifid` 于是要加入这张网络：它先把 SSID 写入 `SIOCSA80211`，再写口令，再发 `ASSOCIATE`。这三步以前都落空——内核只是镜像 Android 的状态，`ASSOCIATE` 回的是手机当前那张网，没有任何东西真的去连。

现在它们被暂存并成对交给 App：一条 `kCmdJoin` 命令加一条 `IDWJ` 记录（SSID、口令）。Android 拥有射频，所以由 App 用 `WifiNetworkSpecifier` 申请一张**仅供本机使用**的网络——手机的上网流量继续走原来的默认网络。加入成功后，App 把车机这张网上公布的那个 AirPlay 端点自动发布给客体；iOS 从随后上行的 `Report` 得知关联完成，因此不会在网络真正连上之前就被告知成功。

口令从不写日志。固件给口令用的私有 ioctl 编号逐版本变化，所以按"形状"（8–63 个可见 ASCII）保留，而不是猜一个编号。

### 手动：设置里的入口

入口在**设置 → 硬件与权限 → 车机 Wi‑Fi**，需要 Android 14 或更高版本（`NsdManager` 接受 `Network` 的 `discoverServices` 重载从 14 开始）。车机没有按上面的流程走、或要连的是"手机本来就在的那个局域网"时用它。点开后有两条路：

1. **使用已连接的 Wi‑Fi**：手机上已经在车机热点或与车机同一局域网时选这一条，只做监测，不要求重新关联。
2. **另连车机热点**：填车机热点的 SSID 与 WPA2 密码。这条路用 `WifiNetworkSpecifier` 申请一张**仅供本机使用**的网络（去掉 `NET_CAPABILITY_INTERNET`），因此不必把车机热点设成默认网络，手机上网继续走原来的默认网络。首次使用需要授予「附近的设备」。

选好网络后，列表里出现该网络上解析到的 AirPlay 候选。**只选择你确认的那一个**——普通电脑、音箱也可能出现在列表里。选中后 `AccessoryRoute` 把这一个 TCP 端点写进 `files/accessory-route` 并在抽象命名空间上开一个服务；此后客体连这个地址时，内核在 `connect` 之前把 socket 交给它，由 `Network.bindSocket` 把 socket 绑定到车机那张网络，绑定成功才放行。按「断开」撤回。

任何时刻默认网络发生切换、车机网络丢失或接口地址变化，会话都会停止并说明原因，不会静默改走别的网络。

## 网络边界

收紧的粒度是**一个端点**：

- 只对"这一次会话选定的那个 IP:端口"生效（自动路径上是车机那张网上唯一的 AirPlay 接收者，手动路径上是用户点选的）。其它地址、其它端口、UDP socket、回环地址一律原样通过。
- 已发布但交不出去（服务不在、认证不符、绑定失败）时，`connect` 以 `ENETUNREACH` 失败，而不是退回默认路由——去往车机的字节不会悄悄从手机普通网络上出去。
- 撤回后（记录里接口索引为 0）该端点保持拒绝，直到重新建立会话。
- 抽象命名空间那一端校验 `SO_PEERCRED`，只有同一 UID 才拿得到客体的 socket。
- 不修改 Android 的默认网络，不对整个进程绑定网络。

## 还没做的

- **会话音视频与画面**。上游的做法是：`guest/vt_bridge.c` 用 NDK 的 clang 交叉编译成 arm64 代码，由 fwprep 补进 `dyld_shared_cache_arm64e`（`tools/gen_vt_bridge.py` → `tools/fwprep/vt_bridge_generated.go`），把客体的 `VTCompressionSession` 帧经 `kernel/vt_bridge.h` 送到 Android 的 `MediaCodec`（`app/hw_avc.cpp`、`app/jni/avc_service.cpp`）；副屏另有 `gpu/host/carplay_encoder.hpp` 与 display‑1 的 GPU bundle 补丁。这块在 Linux 上可编（`lib` 与 `host` 目标，见 [gpu/README.md](../gpu/README.md)），需要 rustup 与 `scripts/gpu-sources.sh` 拉源码；只有客体部件与 Metal bundle 需要 Xcode。
- `CarPlayPhone` 设置页与 WinPlay 伴侣应用；本分支用现有的蓝牙地址行（`RadioAddress`）就够了。
- 车机侧的行车状态、定位回传、Siri 与旋钮输入。

## 实测状态

| 项 | 状态 |
| --- | --- |
| fwprep：两个守护进程启用、手表仍禁用、旧数据卷重新裁剪 | ✅ 单元测试（`TestCarPlayDaemonsReenabled`） |
| 内核：端点收紧、其它地址不受影响、撤回与交不出去时拒绝 | ✅ `tests/host/accessory_route_test.cpp`，主机与设备均通过 |
| 内核与 APK 构建 | ✅（`scripts/build.sh`、`scripts/build-apk.sh`，989 / `0.10-cp1`） |
| 设置页出现「车机 Wi‑Fi」入口 | 装上了，界面未逐项点验 |
| 自动加入：`kCmdJoin` 命令与 `IDWJ` 记录、iOS 未经确认不会被告知成功 | ✅ `tests/host/wifitest.cpp` 的 `test_join`，主机与设备均通过 |
| 与真实车机连接 | ❌ 未验证（没有车机可测） |

## 已知限制

- 一次只有一个已确认端点；换车机或换服务需要先断开。
- 只在 IPv4/IPv6 单播 TCP 上收紧；车机若要求多播（Bonjour 之外的发现）仍走默认网络。
- `AccessoryDiscovery` 依赖 `_airplay._tcp` 的解析结果；未实现把 iOS 原生 Bonjour 服务公布到车机链路上，因此车机能否主动发现手机取决于它自己的流程。
- 车机网络上的入站连接仍受限：客体只接受本机到访的 TCP，车机不能像普通局域网那样访问 iOS 的服务。
