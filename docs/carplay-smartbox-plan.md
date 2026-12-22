# smartBox 无线 CarPlay：结论复核与下一步方案

日期：2026-12-23 · 分支：`cp/upstream-0.12`（tip `5f902f64`）

资料来源：HyperCar 0.1.0.709（`bmw_id85` 档案）连接 smartBox 的成功日志、DiPlay 源码、
iDroid 9 份现场快照（cp178–cp188 与 4 份 DiPlay 基线）、上游 `tiann/iDroid` 的 PR、`iamr0s/iDroid`。

---

## 0. 一句话结论

smartBox **不发 `0x4301`**，只发旧式 `0x5703`，并且它**主动查询并连接手机的
`_carplay-ctrl._tcp`（43621）发邀请**；iDroid 客体侧真正卡住的是"客体的 Wi‑Fi 不是客体自己
扫描/关联的"——面板在 carkitd 发出"车内网络"指令后约 1 秒就报了 `assoc=1` + 车机 SSID，wifid
因此不扫描、不关联，已知网络列表为空，airplayd 在 `APConnectivityHelperCopyCurrentWiFiNetworkInfo`
上以 `-72205` 放弃。仓库里**已经有**为此准备的开关 `files/carplay-guest-joins`（注释写的就是这个
因果），但它只在 DiPlay 上试过（并因此回滚），**从未在盒子上测过**。

---

## 1. 对上一轮结论的复核

| 上一轮结论 | 复核结果 | 依据 |
| --- | --- | --- |
| smartBox 走的是"手机发布 `_carplay-ctrl._tcp` 等盒子连进来"（HyperCar 已验证） | **机制成立，但当前 iDroid 做不到**：内核把客体监听套接字强制绑到 `lo`，`accept()` 拒绝非回环对端 | HyperCar 日志；`kernel/bsd_net.cpp:2623-2645` |
| 失败点固定在"当前 Wi‑Fi 网络信息"（`-72205`），`_airplay` 查询 0 次 | **现象成立** | cp188 `ikernel.log:150439-150452` |
| 嫌疑是那三个未实现的 Apple80211 GET（`type=387`、`type=552`、`type=563`） | **不成立**：DiPlay 成功现场同样有这三个；`iamr0s` 只把 `type=552` 与 `type=563` 零填充，`type=387` 也没实现 | cp179 计数；`iamr0s` `kernel/bsd_net.cpp:3094` |
| `pk` / `srcvers` 不是杠杆 | **成立，且更强**：盒子 `_airplay._tcp` 的 TXT 只有 `srcvers=475.8`，配对前 `/info` 返回 401，盒子**根本不发布 pk** | HyperCar 日志 221/233、286–295 |
| cp196–198 的守卫加错入口，cp200 修好 P2P 端点 | 成立（会话内已连续两次实测） | `docs/carplay-test.md` §16.17 |
| 面板必须代理 AirPlay 握手 | 不成立（客体自己做 pair-setup / pair-verify） | §16.13；cp179 `ikernel.log:20660` |
| 面板替车机补 `0x4301` 这条路是对的 | 方向对，但**只解决"谁告诉 airplayd 端点"**，不解决"airplayd 肯不肯拨" | cp188：注入成功（`carplay start session injected … ok`）后 airplayd 仍 0 次 connect |

**本轮新增的修正**：上一轮隐含"DiPlay 能通是因为客体自己入网"。实测**不准确**——DiPlay 现场客体
也没有发起入网（全快照只有一次 `wifi associate: staged=0 current=1`，即没有暂存请求），但它
**先扫描过**；smartBox 现场客体连扫描都没有（0 次 SET ioctl）。差别是"扫描/关联有没有发生"，
不是"谁发起的入网"。

---

## 2. 实证（可逐条复核）

### 2.1 HyperCar + `bmw_id85` 连 smartBox 的完整时序（device 侧标准答案）

来源：`hypercar-709-smartbox-ok.log`（行号为该文件行号）。

| 行 | 事实 |
| --- | --- |
| 88–93 | 盒子 `0x1D01` 清单：可收 `0x5702`、会发 `0x5703`；**`CarPlayStartSession(0x4301)=不发`**；可收清单里**没有 `0x4300`** |
| 152–162 | HyperCar 发 `0x5702` → 收 `0x5703`：`ssid=smartBox-71BB channel=36 security=2 psk=***` |
| 164–172 | 档案 `bmw_id85` 要求发 `0x4300` → 照发；`0x4301` 未到 → **跳过等待**（"上层可用 mDNS/网关兜底"） |
| 182–198 | 用 `WifiNetworkSpecifier` 加入盒子热点，拿到 `192.168.1.102/24` |
| 203 | 注册 `_carplay-ctrl._tcp`：name=`iPhone 14`、port=**43621**、`srcvers=770.8.1`、`id=<手机 MAC>` |
| 215/221/233 | 盒子自己宣告 `smartbox-71bb._carplay-ctrl._tcp`（port 50721，`srcvers=566.25.21`）与 `carplay (2)._airplay._tcp`（port **7000**，TXT **只有** `srcvers=475.8`） |
| 602 | **盒子主动查询** `_carplay-ctrl._tcp.local`（PTR） |
| 236–243 | 盒子从 `192.168.1.101:41150` 连入 43621：`GET /ctrl-int/1/connect HTTP/1.1`，`User-Agent: AirPlay/475.8`，`AirPlay-Receiver-Device-ID: …` → HyperCar 回 200 |
| 250 | 端点来自 ctrl 邀请（`192.168.1.101`），**跳过 mDNS** |
| 286–298 | 配对前 `GET/POST /info` 均 `401 Unauthorized`（`server=AirTunes/475.8`）→ `info_pk=unavailable` → 用**已保存配对**走 pair-verify 快路径 |
| 299–305 | pair-verify 通过（receiver signature verified / M4 accepted） |
| 321–325 | 会话内 `/info` 成功，800×480，`features=0x6104040280` |
| 8–13 | 六次尝试：**只有 `invite=true` 的 #2–#6 出了画面**；#1（`invite=false`）22 秒无会话 |

> 结论：盒子以"手机发布 ctrl 服务 + 盒子连进来邀请"为会话触发；HyperCar 从不依赖 `0x4301`。

### 2.2 DiPlay 源码事实

- `0x4301` 字段（`Iap2Endpoint.kt:300-340`）：`0` wired 组、`1` wireless 组
  （SSID / passphrase / channel / wirelessIP* / securityType）、`2` airPlayPort(u32)、
  `3` deviceIdentifier、`4` publicKey、`5` sourceVersion、`6` SDKVersion、`7` clusterAsset 组、
  **`8` mutualAuth(u8)**。
- DiPlay 也**探测手机的 ctrl 服务**：`CarPlayBonjour.kt` 的 `connectProbeRequest()` 构造
  `GET /ctrl-int/1/connect`（带 `User-Agent: AirPlay/<srcvers>`、`AirPlay-Receiver-Device-ID`），
  并有 discovery/resolve/probe 事件；只是不依赖它（iDroid 客体从不发布 ctrl 服务，DiPlay 仍能通）。
- DiPlay 的 `_airplay._tcp` TXT（`airPlayTxtRecords`）：deviceid / features / flags / model /
  srcvers / protovers / pi / **pk**——与盒子只有 `srcvers` 形成鲜明对比。
- 一次会话成立的判据（`WirelessAirPlayHandshake.kt`）：已发 `0x4301` + 已接受手机 TCP + 收到会话 SETUP。

### 2.3 客体侧对照：cp179（DiPlay 成功）vs cp188（smartBox）

| 项 | cp179（DiPlay 成功） | cp188（smartBox） |
| --- | --- | --- |
| 80211 ioctl 总数 | **795**（GET 515 + SET 280；SET 类型 47/383/470–582 等） | **13**（全是 GET：387×5、552×3、563×5） |
| 最终会话窗口内 ioctl | 101 | — |
| `wifi associate:` 行 | 1（`staged=0 current=1`） | **0** |
| carkitd 事件存储 | 含 `Basic assoc completed`、`WPA HS completed`、`CARAirPlayEndpointSelected` | 无 assoc / WPA 事件 |
| WiFiManager 已知网络记录 | 完整扫描记录（BSSID / IE / RATES / RSSI / CAPABILITIES / CARPLAY_UUID） | **合成记录**（仅 SSID / CHANNEL / RSN_IE / WPA_IE，`addedAt` = 保存凭据时刻） |
| airplayd | 直接 `connect 10.25.162.245:7000`（`ikernel.log:20310-20311`）→ `POST /pair-setup`（20660） | 建 3 个 helper 会话（149979–150090）→ `APConnectivityHelperCopyCurrentWiFiNetworkInfo` `-72205`（150439–150452）；`_airplay` 0 次、connect 0 次 |
| 面板报告时序 | `0x4301` 12:17:51.265 到达 → 宿主 12:17:53–54 才入网（客体先扫描） | carkitd"车内网络"指令（`138859-138961`，16:40:15.9）→ **约 1 秒后**面板报 `assoc=1 ssid=smartBox-71BB`（`145959`） |
| 客体是否发布 ctrl 服务 | 否（无 43621 / `listen`） | 否 |
| 客体启动时刻 | 早已启动 | 16:40:04 启动，16:40:15 就收到车内指令（**启动后 12 秒**，是混杂因素） |

cp188 里 carkitd 的原话：

```
CarPlay connection request startSessionProperties: { CHANNEL = 36; "SSID_STR" = "smartBox-71BB";
  deviceID = <盒子蓝牙 MAC>; passphrase = <已脱敏>; port = 7000; publicKey = ad12e7fc…;
  securityType = 2; sourceVersion = "950.7.1"; wiredIPAddresses = ( ); wirelessIPAddresses = ( "192.168.1.101" ); }
starting wireless session with mutual auth disabled (supportsMutualAuth absent, defaulting to NO); HU may reject the session.
airplayd [APBrowserCarSessionHelper] Created APCarPlayHelperSession: [Bonjour/USB] / [Bonjour/WiFi] / [Session/WiFi/USB] (timeout 40 s)
_APConnectivityHelperPopulateCurrentWiFiNetworkInfo:4013: false condition
APConnectivityHelperCopyCurrentWiFiNetworkInfo:1236: got error -72205/0xFFFEE5F3
```

### 2.4 iDroid 现状（内核 / 面板）

- **客体不能接受外部连接**：`kernel/bsd_net.cpp:2623 listen_socket()` 把 AF_INET/AF_INET6 监听套接字
  `SO_BINDTODEVICE lo`；`2633 accept_socket()` 对非回环对端 `close(conn)` + `ECONNABORTED`。
  → 盒子**无法**连到客体的 43621，"等盒子邀请"这条路今天走不通。
- **客体驱动的入网已经实现**，只是默认关闭：
  - `AccessoryJoin.java:738 guestJoins()`（读 `files/carplay-guest-joins`），其注释已写明
    "wifid 只记录它自己加入的网络，而 `APConnectivityHelperCopyCurrentWiFiNetworkInfo` 读的就是
    这份已知网络列表……面板代为入网会让 airplayd 以 -72205 放弃"；
  - `AccessoryStart.java:259-262`：开关打开时收到 `0x5703` 不自己入网，只 `armOnGuestJoin()`；
  - `WifiLink.java:591`：`associated = !guestJoins()`；`WifiLink.java:1007`：收到 `kCmdJoin` →
    `AccessoryJoin.begin(app, ssid, psk)`；
  - `kernel/wifi.h:75 kCmdJoin`；`kernel/wifi.cpp:1042`：`staged_association() && !same_network()` →
    `queue_join()`；`same_network()`（`wifi.cpp:848`）要求 `r.associated` 才算同网。
- 面板注入的 `0x4301` 只带 param 1–5（**没有 6 SDKVersion / 8 mutualAuth**）；DiPlay 自己的
  `0x4301` 也只带 1–5（cp179 面板日志 `params=[1,2,3,4,5]`），所以 mutualAuth 不是与 DiPlay 的差异。
- 客体 mDNS：**发送**有日志（`mdns send len=…`）并标记走车机网（`accessory send route`）；
  **接收**路径既无日志也未验证（`kernel/bsd_net.cpp:4780` 只记发送）。
- 面板"接收端公钥"必然是自造的（`AccessoryJoin.receiverKey()` 落盘 `files/carplay-pk`），
  因为盒子不发布 pk；cp189 的持久化只是让自造值稳定，不构成杠杆。

### 2.5 上游现状（2026-12-23 查询）

- **PR #1370 已于 2026-12-15 关闭（未合并）**，head `3e2105e7` 正是本 fork 的基础；维护者要求
  拆成 #1684 / #1685 / #1686 + Discussion #1690，并提示 GPU 补丁序列已变（需重跑
  `scripts/gpu-sources.sh`）。#1684（蓝牙桥接）存在；#1685/#1686 查不到。
- **2026-12-22 上游合并了自己的无线 CarPlay：#4291**（"carplay: connect an iPhone guest to a paired
  wireless receiver and stream the display"，50 文件 +3879/−161），配套 #4213（Wireless iAP 蓝牙传输）、
  #4136（AirPlay 镜像）、#4217/#4288（触控）、#4186（扫描表）、#4398（wifi copy_in/copy_out）。
  **本 fork 落后 `upstream/main` 116 个提交。**
  > 2026-12-23 更新：已合并到 `cp/upstream-0.13`（`upstream/main 248d7c4d`，实际 122 个提交）。
  > 该系列的 Java 层**未采用**（建在我们要丢弃的蓝牙栈上），内核侧 `g_carplay=false` 时惰性，
  > 详见 `docs/upstream-merge.md` §8。本文 Track C 的判断不变。
- #4291 的设计与本卡点直接相关：
  - `BluetoothHandoff.java` 只解析 `0x5703`/`0x4301`，**只有完整的 `0x4301`（带 host+port）才触发入网**：
    "Only CarPlayStartSession has a complete endpoint. An earlier Wi-Fi configuration alone must not
    trigger association or grant a subnet." → **对只发 `0x5703` 的盒子，上游实现不会动作**。
  - `CarPlay.java`：用 `WifiNetworkSpecifier` 请求"本地网络"（去掉 `NET_CAPABILITY_INTERNET`），
    必须先由内核发 `kCmdApproveCarPlay(session)` 才 `requestNetwork`；45 秒内拿到与对端同链路的
    IPv4 才发布 link（`Head unit network ready`）。
  - `kernel/wifi.h`：`Report` 增加 `carplay_peer` / `carplay_session`；新增 `kCmdLeaveCarPlay` /
    `kCmdApproveCarPlay`；`carplay_link()`、`bind_carplay_socket()`（只对 `/usr/libexec/airplayd`）、
    `watch_carplay_socket()`（会话消失即撤销）。
  - `kernel/bsd_if.cpp`：CarPlay 链路存在时把它的 IPv4 作为 **en0 的第一个地址**暴露
    （"so CoreUtils SocketGetInterfaceInfo matches sockets bound to wlan0"），同时保留默认路由地址。
  - 编码器改为 VideoToolbox 插件 `H264H7.videoencoder`（ftvc），不再用 DYLD 注入。
  - 验证环境：Galaxy S25+ / Android 16 / iPhone14,7 24B156 / 小米电视 `xcertplay`（DiPlay 类接收端）；
    工厂车机与无线音频未验证。

### 2.6 `iamr0s/iDroid`

- 该仓库只有 **`v0.6.0-carplay`** 一个 release/tag（2026-12-13）。用户提到的
  `0.9-carplay-trace-iamr0s` **在 releases/tags 里找不到**，出处待确认（可能是他人重打包）。
- `v0.6.0-carplay` 内容：Shizuku 免 root 桥接系统 Wi‑Fi/蓝牙（`HostShizuku` / `HostWifi` /
  `HostBluetooth`）、Apple80211 ioctl 在 ikernel 内对接、VideoToolbox H.264 卸载、`IOHIDUserDevice`
  触控、**CarPlay 协议追踪**（FSM `S0_IDLE`→`S10_TEARDOWN`，宿主 + 内核双层 JSONL，一键导出）。
- 其 `kernel/bsd_net.cpp` 的 Apple80211 覆盖比本 fork 的 `kernel/wifi.cpp` 广
  （SCAN_RESULT 11、ASSOCIATE 20、ASSOCIATE_RESULT 21、CURRENT_NETWORK 103、VIRTUAL_IF_*、
  CHANNELS_INFO 207、HW_SUPPORTED_CHANNELS 254、LQM 337、COUNTRY_BAND 423、BLOCKED_BANDS 516 …），
  并把 **552/563 零填充返回成功**（本 fork 返回 `EOPNOTSUPP`）；387 两边都没实现。
- 可借鉴：FSM 追踪器（我们每份现场都缺"阶段"视角）、552/563 零填充。

---

## 3. 下一步方案（按成本排序）

### Track A —— 让客体真的扫描/关联（治 `-72205`）

**A0. 对照实验（必须先做，约 10 分钟，零改动）**
用与 cp188 **相同**的 `ikernel.args`（至少 `--log trap`）跑一次 **DiPlay 成功**会话并保存快照。要回答：
DiPlay 成功时 airplayd 是否也建 3 个 helper 会话？是否也调用 `APConnectivityHelperCopyCurrentWiFiNetworkInfo`？
若它在 DiPlay 下也报 -72205 却仍能连上，则"Wi‑Fi 信息"根本不是杠杆，本文结论要整体改写。
> 没有这份对照，所有"smartBox 特有"的判断都缺基线（现有 6 份 DiPlay 快照的 carkitd/airplayd 日志数为 0）。

**A1. 在 smartBox 上打开 `files/carplay-guest-joins` 重测**（开关已实现）

```sh
adb shell run-as dev.idroid.panel.fork touch files/carplay-guest-joins
```

判据（按顺序，前两条是硬门槛）：
1. 客体出现 SET ioctl（1/3 暂存 SSID/PSK、10/86 扫描、20 ASSOCIATE）；内核出现
   `wifi associate: join queued seq=N`；
2. 面板收到 `kCmdJoin` 并入网 —— **`WifiLink.java:1007` 目前没有日志，先加一行**
   （如 `carplay guest asked to join <ssid>`）再测；
3. 客体 `wifi.plist` 里 smartBox 记录变成带 BSSID/IE/RSSI 的扫描记录，carkitd 事件出现 assoc/WPA；
4. airplayd 不再 -72205：直接 `connect …:7000`，或开始 browse `_airplay`。

风险与对策：DiPlay 上打开该开关曾导致 `endpoint=-`、CarPlay 不建（上一轮 turn 329/330）。原因是
面板不再主动入网，**若客体不发起 `kCmdJoin`，全链路停摆**——所以判据 1/2 是硬门槛；不满足就转 A2。

**A2. 若客体仍不扫描/不暂存：把面板的 `assoc=1 + 车机 SSID` 报告延后**
让 wifid 像 DiPlay 那样先扫描再关联：面板自己加入车机网络后，先报 `associated=0`（或不报车机 SSID），
直到客体发出第一次扫描请求或超过 N 秒。改动点：`WifiLink` 报告组装处的
`associated` / `ssidBytes`。注意 `kernel/wifi.cpp:848 same_network()` 要求 `r.associated` 才算同网，
所以只要报 `associated=0`，内核就会把暂存的入网请求转给面板（`kCmdJoin`），不会卡死。

**A3. 若 airplayd 改走 browse：先验证客体能否收到车机网的 mDNS 应答**
当前内核只记录发送。验证：宿主 `tcpdump -i wlan0 -nn udp port 5353` 看盒子应答是否到达；
给 `recvfrom/recvmsg`（目的端口 5353）加一行日志。若收不到，需要面板把车机网组播转发进客体，
或把客体的 mDNS socket 绑到车机网络。

### Track B —— 盒子的 ctrl 邀请（治"盒子等邀请"）

**B1. 面板代答邀请（纯面板，最快可试）**
在车机网络上用 `NsdManager` 注册 `_carplay-ctrl._tcp`（实例名用客体设备名、端口 43621、
TXT `srcvers=770.8.1` + `id=<手机 MAC>`，照 HyperCar），用绑到车机网络的 `ServerSocket(43621)`
接受连接，读到 `GET /ctrl-int/1/connect` 后回 `HTTP/1.1 200 OK`，**用邀请的源地址作为 AirPlay 端点**，
再走现有 `AccessoryJoin.injectStart()` 注入 `0x4301`。
- 不需要内核改动；同时顺带回答"盒子是否接受无邀请直连 7000"（HyperCar ATTEMPT#1 无邀请 22 秒无会话）。
- 面板已有"端点不在这条链路上就用 AP 自身地址"的兜底，可与邀请源地址交叉校验。

**B2. 内核入站（真正的 iPhone 路径，工作量大）**
允许客体在车机网络上监听并接受外部连接：镜像 `kernel/accessory_route.h` 的做法——客体 `listen()`
时若已有 accessory 链路，向面板发布"accessory listener"记录；面板在车机网络 `accept()` 后把 fd 经
抽象套接字（SCM_RIGHTS）交回内核，内核注入客体监听套接字的 accept 队列。
风险：`listen_socket()` / `accept_socket()` 的回环限制是**有意为之**（防止 launchd 的 62078 等
暴露到宿主 Wi‑Fi），只能对"已发布的 accessory 监听端口"开口。

**B3. 确认客体是否会发布 `_carplay-ctrl._tcp`**
DiPlay 成功现场与 smartBox 现场客体都没发布（无 43621 / `listen`）。即使 A 轨打通也要重新确认
（可能在会话建立后、或 `caraccessoryd` 运行时才发布）。若始终不发布，B1/B2 里"让盒子看到 ctrl 服务"
这一步要由面板代做。

### Track C —— 与上游对齐（中期）

**C1. 评估合并上游 #4291 系列**（落后 116 个提交；**2026-12-23 已合并内核侧，Java 层未采用**）。可借鉴 / 需小心：
- 借鉴：`Report.carplay_peer/carplay_session` + `kCmdApproveCarPlay`/`kCmdLeaveCarPlay` 的
  "请求代数 + 客体可取消"协议；`bind_carplay_socket()` 只对 airplayd 生效并随会话撤销；
  `bsd_if` 把 CarPlay 链路地址作为 en0 第一个地址；`H264H7.videoencoder` 插件式编码器。
- 不要照搬：`BluetoothHandoff` 只在完整 `0x4301` 时入网——对只发 `0x5703` 的盒子无效，
  我们的注入路径必须保留。
- 合并前先跑 `scripts/gpu-sources.sh`（#1370 维护者提示 GPU 补丁序列已变）。

**C2. 小补丁 / 工具**：`iamr0s` 的 552/563 零填充；CarPlay FSM 追踪器（每份现场自动标阶段）。

### Track D —— 配对与握手细节（A/B 有进展后）

- **D1 首次配对**：客体从未与盒子完成 AirPlay 配对；HyperCar 用的是**已保存**配对
  （`source=saved_pin`），盒子 `/info` 配对前 401、无 pk。若客体发起 pair-setup，要观察 PIN 流程
  （谁显示、谁输入）。`mutual auth disabled (supportsMutualAuth absent…)` 提示可在注入的 `0x4301`
  里加 param 8 做一次对照（DiPlay 自己也没有，优先级低）。
- **D2 公钥**：面板注入的 `publicKey` 必然自造。若客体要求与接收端一致，需改为从盒子
  `/info`（配对后）或 pair-verify M2 取真实公钥，或让客体走 pair-setup。

### Track E —— 其它已知问题（不阻塞）

- P2P/热点下客体 DNS（`assigned DNS service -- (null)`）：需改 `idroid-dns`（Xcode 构建）写到
  configd 正在使用的 Wi‑Fi 服务上。
- 接收端无法区分（DiPlay / smartBox）：接一次 smartBox 后抓 `com.apple.carplay.plist` 的
  `pairings/<UUID>`，判断是新增一条还是原地覆盖。

---

## 4. 每轮现场要采的东西

- 面板：`adb exec-out "run-as dev.idroid.panel.fork cat files/radio.log"`；
  `files/accessory-route`、`files/network-v4`、`files/network-dns`、`files/carplay-pk`、
  `files/carplay-guest-joins` 是否存在。
- 客体：`ikernel.log`（带 `--log trap,missing`）、`wifi.plist`（WiFiManager 已知网络）、
  `carkitd.plist`（事件存储）、`sockets.txt`、`versions.txt`。
- 计数判据：
  ```sh
  grep -o "SIOC[GS]A80211 type=[0-9]*" ikernel.log | sort | uniq -c
  grep -n "wifi associate" ikernel.log
  grep -n "APConnectivityHelper\|APBrowserCarSessionHelper\|airplayd connect\|pair-setup\|mdns send" ikernel.log
  ```
- 宿主：`tcpdump -i wlan0 -nn 'udp port 5353 or tcp port 43621 or tcp port 7000'`（盒子是否连 43621、
  客体 mDNS 是否双向）。
- 盒子侧（若有）：与 HyperCar 同款的 ctrl/mDNS 观察日志。

---

## 5. 未决问题

1. DiPlay 成功时 airplayd 是否也报 -72205（**A0** 解决；这是所有结论的基线）。
2. 客体为何在 smartBox 现场完全不扫描：面板报告时序（最可能）还是客体刚启动
   （cp188 客体 16:40:04 启动、16:40:15 收到车内指令）。
3. 客体 mDNS 接收是否可用（A3）。
4. 盒子是否接受"无邀请直接连 7000"（B1 顺带回答）。
5. 首次 pair-setup 的 PIN 流程（D1）。
6. `0.9-carplay-trace-iamr0s` 的出处（`iamr0s/iDroid` 只有 `v0.6.0-carplay`）。
7. cp189 / cp190 的现场不在共享目录，无法复核"pk/srcvers 不是杠杆"的原始日志（本轮用
   盒子不发布 pk 这一事实补强）。

---

## 6. 资料位置

- 本机分析副本：`~/code/idroid-analysis/`
  （`snapshots/` 9 份现场、`hypercar/hypercar-709-smartbox-ok.log`、`src/hypercar/`、`src/diplay/`、
  `remote-docs/`、`upstream/`）
- 远程 `192.168.31.8`：`/mnt/fnos/Shared/iDroid/{snapshots,hypercar,archive}`、
  `~/git/{iDroid,hypercar,diplay,idroid-pr1370}`
- 会话历史：`~/code/idroid-session-history/`（`transcript.txt`、`assistant_texts.txt`）
- 既有文档：`docs/carplay-test.md`（§14 / §15 / §16）、`docs/carplay-auth.md`、`docs/upstream-merge.md`
