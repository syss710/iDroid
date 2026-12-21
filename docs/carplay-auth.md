# 无线 CarPlay 的认证流程

本文回答一个问题：从车机发起蓝牙到画面出帧，**中间到底有几次"认证"，各自验证谁，缺哪一步会怎样**。基线取宝马 MGU-55（iDrive 8.5，HyperCar 档案 `bmw_id85`）——它同时走旧式 `0x5703` 与新式 `0x4301` 两条凭据路径、有两条独立的 iAP2 链路、还有屏幕资源生命周期，是现有证据里覆盖最全的一台车机。

与 [连接侧](carplay.md)（链路怎么接）、[实测记录](carplay-test.md)（现场怎么量）互补：这里只讲认证与凭据的时序、判据和失败面。

## 0. 一句话结论

**"无线 CarPlay 认证"不是一次握手，而是四次互相独立的认证加两次凭据交换。** 每一次失败都不会给车机报错，只表现为"车机不动了"：

| # | 层 | 谁验证谁 | 载体 | 失败表现 | iDroid 里由谁做 |
|---|---|---|---|---|---|
| 1 | iAP2 识别 | 双方交换能力清单（不涉及密码学） | 蓝牙 RFCOMM 上的 `0x1D00/0x1D01/0x1D02` | 车机停在"正在连接"，不索要证书 | 客体 iOS（`carkitd`） |
| 2 | MFi 认证（蓝牙链路） | **手机验证车机的认证 IC** | `0xAA00`→`AA01`→`AA02`→`AA03`→`AA05` | 认证不过则无线能力不置位，车机不发凭据 | 客体 iOS |
| 3 | 无线凭据交换 | 车机把热点与端点告诉手机（凭据在已配对的蓝牙链路上明文传递） | `0x4300/0x4301` 或 `0x5702/0x5703`，`0x4E0D/0x4E0E` | 认证过了但没入网 / 入网了但没端点 | **面板**（客体 `wifid` 加不了网） |
| 4 | AirPlay 配对与会话 | 双方互验（pair-verify）+ **手机再验一次车机的 MFi 身份**（`/auth-setup` 的 SAP） | TCP 7000 上的 `pair-setup` / `pair-verify` / `auth-setup` | 控制连接被对端 1 毫秒关掉，或 SETUP 空体 400 | 客体 iOS（`airplayd`） |
| 5 | MFi 认证（Wi-Fi 链路） | 同 2，但对**另一条** iAP2 链路重新做一遍 | Wi-Fi 上的 Detect/SYN + `0x1D00`/`0xAA0x` | 屏幕能出、媒体与状态订阅不工作 | 客体 iOS |

由此得到 iDroid 最重要的两条工程结论：

- **不要试图实现密码学。** 客体就是真 iOS，Apple 的信任锚、`carkitd`/`caraccessoryd`、`airplayd` 的 SRP/Curve25519/MFi-SAP 都在固件里。HyperCar 是纯 Android 手机端，所以它必须自己写 `Mfi3AccessoryVerifier`；iDroid 不需要，也不应该抄那部分。
- **iDroid 的"认证工作"是搬字节与补消息。** 桥接层把 RFCOMM 的流控/ACK 搬坏、把 iAP2 的一帧拆断、把该由车机说的一句话漏掉，表现和"认证失败"完全一样。§4–§8 按层给出判据，就是为了把这两类问题分开。

## 1. 角色与信任模型

- **手机是 host，车机是 MFi accessory。** 需要过 MFi 认证计划的是车机（它必须带 Apple 的认证 IC），手机侧不需要——iDroid 与 HyperCar 都在扮演 Apple 设备。
- **车机证明自己的方式**：把认证 IC 里那张 Apple 签发的证书链发出来（`0xAA01`），再对手机给的挑战签名（`0xAA03`）。整个过程对车机固件是透明的，IC 自己做。Apple 的公开说明见 [Verifying accessories for Apple devices and services](https://support.apple.com/en-cn/guide/security/sec70a4f377d/web)。
- **两层信任互相独立**：iAP2 的 `0xAA0x` 只解决"这条链路的对端是不是认证过"，AirPlay 的 pair-verify 解决"这条控制通道的加密密钥"，`/auth-setup` 的 SAP 是**再一次**验证接收端的 MFi 身份并派生流密钥。任何一层通过都不代表下一层会通过——HyperCar 现场就出现过 `certificate_parse` 通过、`AA04` 已写出、挑战还没发的情形（HyperCar 的 `docs/HANDSHAKE-DIAGNOSTICS.md` 记的 #345）。
- **认证 IC 的代数决定报文尺寸**：MFi 3.0（EC P-256）给 32 字节挑战对 64 字节签名；MFi 2.0（RSA-1024）是另一组尺寸。宝马 MGU 的样本落在前者：盒子的 `AA01/AA02/AA03` 离线验签通过 Apple Accessories CA `00000002`，64 字节签名对应本轮 32 字节挑战。

## 2. 报文速查

链路层（与认证无关，但决定认证帧能不能到）：

| 形状 | 含义 |
|---|---|
| `FF 55 02 00 EE 10` | Detect：先发 6 字节，对端回同样 6 字节才继续 |
| `FF 5A` + 2 字节长度 + 2 字节头 + 2 字节负载长 + 负载 | 链路分帧；负载是"2 字节消息 ID + 参数" |
| `40 40` + 长度 + 消息 ID | 参数段起点，一帧里可有多个 CSM 消息 |
| SYN / ACK / EAK | 窗口、序号、累计确认、选择性确认（重传与窗口语义见 HyperCar 的 `Iap2LinkEngine`） |

控制消息（只列认证与凭据相关）：

| ID | 名字 | 方向 | 参数 | 备注 |
|---|---|---|---|---|
| `0x1D00` | StartIdentification | 手机 → 配件 | 无 | 认证前与认证后各可能来一次 |
| `0x1D01` | IdentificationInformation | 配件 → 手机 | 名称、型号、能力清单（可收/可发消息 ID、HID 组件、EA 协议） | 车机的"我会什么"全在这 |
| `0x1D02` | IdentificationAccepted | 手机 → 配件 | 无 | 必须对应本轮 `0x1D00` 的 ACK；晚到/未确认的清单只能回 `0x1D02` |
| `0x1D03` | IdentificationRejected | 手机 → 配件 | 出错字段 | 出现即本轮结束 |
| `0xAA00` | RequestAuthenticationCertificate | 手机 → 配件 | 空，或"空参数 0" | 对端声明 `0xAA06` 时才带空参数 0（盒子固件 `0x60a74/0x634b8`） |
| `0xAA01` | AuthenticationCertificate | 配件 → 手机 | 参数 0 = 证书（PKCS#7 或裸 DER） | 可能后跟零填充/全 FF 尾巴，不能按长度裁剪后当原文 |
| `0xAA02` | RequestAuthenticationChallengeResponse | 手机 → 配件 | 参数 0 = 挑战 | 长度由证书公钥类型决定 |
| `0xAA03` | AuthenticationResponse | 配件 → 手机 | 参数 0 = 签名 | **必须 ACK 到 `0xAA02` 那一帧**（见 §5） |
| `0xAA04` | AuthenticationFailed | 手机 → 配件 | — | 手机拒了证书或签名 |
| `0xAA05` | AuthenticationSucceeded | 手机 → 配件 | 无 | 之后才允许业务消息 |
| `0xAA06` | AccessoryAuthenticationSerialNumber | 配件 → 手机 | 序列号 | 只影响 `0xAA00` 的形状 |
| `0x4300` | CarPlayAvailability | 手机 → 配件 | 有线/无线两组传输声明 | 声明"我能无线 CarPlay" |
| `0x4301` | CarPlayStartSession | 配件 → 手机 | 参数 1（子参数 0 SSID、1 口令、2 信道、3 车机地址、4 安全类型）+ 参数 2（AirPlay 端口，u32 大端） | 新式路径，一次给全 |
| `0x5702` | RequestAccessoryWiFiConfigurationInformation | 手机 → 配件 | 无 | 旧式路径 |
| `0x5703` | AccessoryWiFiConfigurationInformation | 配件 → 手机 | SSID/口令/加密/信道（**三种写法**，见 §6） | 只有热点参数，**没有端点** |
| `0x4E0C` | DeviceUUIDUpdate | 手机 → 配件 | 关联同一设备的多条 iAP2 传输 | 蓝牙与 Wi-Fi 两条链靠它对上 |
| `0x4E0D` | WirelessCarPlayUpdate | 手机 → 配件 | 单字节 1 | MGU 成功样本以"对端可收"为前提 |
| `0x4E0E` | DeviceTransportIdentifier | 手机 → 配件 | 蓝牙/有线标识 | `bmw_id85` 的 `sendTransportIdentifier` |
| `0x4E09 / 0x4E0A / 0x4E0B` | 设备名 / 语言 / 时间 | 手机 → 配件 | — | 真 iPhone 在 `0xAA05` 之后突发的一批 |
| `0x6800 / 0x6802` | StartHID / AccessoryHIDReport | 配件 → 手机 | 组件、报告 | 触摸与旋钮 |
| `0xEA00 / 0xEA03` | EA 开/停会话、会话状态 | 手机 → 配件 / 配件 → 手机 | 协议名 | `openEaSessions` |
| `0xAE00 / 0xAE01` | 电源状态订阅 / 上报 | 配件 → 手机 / 手机 → 配件 | 字段 4/5/6 | 不回复会被当死链 |
| `0xA100 / 0xA101` | 车辆状态订阅 / 上报 | 配件 → 手机 / 手机 → 配件 | 里程、温度、续航 | 仪表与 HUD 相关 |
| `0x5000 / 0x5001` | 正在播放订阅 / 上报 | 配件 → 手机 / 手机 → 配件 | 标题、时长、封面 | 附件里的封面走文件传输 |

## 3. 一次成功会话的八段（MGU-55 时间轴）

盒子（代表手机侧内容源）二次上车的原始日志，单位秒：

| 时刻 | 段 | 报文 |
|---:|---|---|
| 34.541 | 预置 | 盒子发 `AT-LK1` 准备接入 |
| 48.695 | 1 链路 | 车机用已有 link key 发起 ACL，随后 SDP、RFCOMM |
| 49.419 → 49.470 | 2→3 认证与凭据 | `0x5702` → `0x5703`（认证已在更早的链上完成） |
| 49.772 → 49.990 | 3 入网与发现 | Wi-Fi 就绪，发布控制服务，发现 `_airplay._tcp` |
| 51.598 → 51.606 | 4 AirPlay 配对 | 收到新 HTTP 控制邀请，连端点，`pair-verify` |
| 52.102 → 52.231 | 4 会话 | 会话 SETUP 与 RECORD |
| 52.308 → 52.329 | 4 画面 | 主屏归属变为 controller，屏幕 SETUP 拿到 dataPort，连视频 TCP |
| 52.351 → 52.899 | 5 第二条链 | 车机发 WLAN Detect，Wi-Fi iAP2 独立认证并开始媒体订阅；随后蓝牙断开 |

同车另一轮（085004）的链路细节：早期控制 v1 链在 17.821 s 请求证书，18.292 s 连发 `AA05`、`1D00`，18.319 s 发 `1D02`，之后才有 `AE00`、`4C00`、`4C03`；真正用于交接的 v2 链在 329.356 s 才出现。

**这张表就是排障的顺序**：先找"最后一条成立的报文"，它后面那一段就是缺口所在。

### 3.1 十分钟走查

```sh
# 1. 车机那侧的 iAP2 逐帧（面板自己落盘，logcat 会冲掉）
adb exec-out "run-as dev.idroid.panel.fork cat files/radio.log" | tail -n 300
# 2. 客体在车机网上做了什么（只留 missing 类别，开销小）
adb shell run-as dev.idroid.panel.fork grep -a -E 'accessory (send|route)|airplay' files/ikernel.log | tail -n 60
# 3. 编码链有没有被调用（0 = 会话没起来）
adb shell run-as dev.idroid.panel.fork grep -a -c 'vt:' files/ikernel.log
```

看到 `1d00→1d01→1d02` 就往下找 `aa00..aa05`；看到 `aa05` 再找凭据（`carplay start:` / `carplay wifi:`）；凭据之后是 `en0 follows the car`，再之后才是 `airplayd` 的 `POST /pair-verify`。缺哪一行，缺的就是那一段。

## 4. 链路与识别（第 1 层）

- **谁先动**：MGU 由车机发起（`allowOutboundIap2=false`）。手机只监听 iAP2 的 RFCOMM 通道，等车机拨入。iDroid 这一侧的门是 `IDROID_IAP_IN`——历史上它没被设置，于是 SDP 里没有 iAP2 服务、车机"找不到 iPhone"，通道建立后立刻被本机断开（`local disconnect reason=19`）。现由面板蓝牙随启动设置（`app/src/dev/idroid/panel/Kernel.java:318`）。
- **控制版本**：iAP2 控制通道有 v1/v2 之分，两者的**起始报文不同**。盒子固件 `iAP2BtLinkConnected`（`0x4d9d4`）在 `0x4db24` 处：v1 以空参数 `AA00` 请求证书，v2 先发 `1D00`。iPhone/IDC23 的两轮会话表只有控制 v2 与 EA v1，两次首条控制消息都是 `1D00`。**先认证还是先识别，取决于对端声明的控制版本，不能写死。**
- **识别判据**：`0x1D01` 必须带完整能力清单，且 `0x1D02` 只能回应本轮 `0x1D00`（按 ACK 序号确认，不是"收到就算"）。清单里的"可收消息 ID"决定后面能发什么：`bmw_id85` 的问候会按这份清单逐项筛，缺失就跳过。
- **iDroid 的现状**：这一层完全在客体里，面板只搬字节。要看的证据是 `files/radio.log` 里的 `1d00 / 1d01 / 1d02`（[实测记录](carplay-test.md) §15 的盒子日志就是这三行的原样）。

## 5. MFi 认证：手机验证车机（第 2 层）

### 5.1 应该是这个顺序

```
0xAA00 (手机→车机)  请求证书；对端声明 AA06 时带一个空参数 0
0xAA01 (车机→手机)  证书链；手机侧验链（Apple Accessories CA）与有效期/策略
0xAA02 (手机→车机)  挑战（P-256 为 32 字节）
0xAA03 (车机→手机)  签名（P-256 为 64 字节）
0xAA05 (手机→车机)  认证成功，之后才进业务
```

失败分支只有两条：手机侧拒（`0xAA04`）与车机侧拒（`1D03` 或不再应答）。**成功的标志只有 `0xAA05`**，`0xAA01` 解析成功、`0xAA03` 到达都不能算。

### 5.2 宝马的两个现场坑

1. **`0xAA03` 必须 ACK 到 `0xAA02` 那一帧。** 车机在挑战还没被确认时回的签名，会被当作上一轮重传；HyperCar 的判据是"`0xAA03` 的累计 ACK 覆盖了 `0xAA02` 的序号"，否则丢掉并等重传（`WifiIap2Protocol.kt` 的 `responseAcknowledgesChallenge`）。iDroid 侧对应的是**桥接层不能把 ACK 拆走或延后**：RFCOMM 的 credit/ACK 语义由面板与 Android 栈共同维持（`IncomingRfcomm` 的 `creditMode`/`credits`）。
2. **无线标志在认证过程中置位。** 盒子固件 `0x5e22c/0x65e14` 在模式 3 收到 `AA01/AA02` 之后才置无线标志并调用 `CarplayStart`。也就是说：**认证不做完，车机不会发 `0x5703`/`0x4301`**，看起来像"卡在配对"。

### 5.3 超时与拒绝

HyperCar 用三档：证书 10 s、挑战 10 s、识别 15 s；超时按"本阶段失败"处理，不跨阶段重试。证书结构异常、DER 尾巴、链过期、签名编码缺前导零，都会走到 `0xAA04`。这些细节对 iDroid 的意义只有两条：**`0xAA04` 只说明客体拒了车机的证书或签名**，先查车机证书有效期与客体的系统时间（iDroid 的客体时间取自面板，时钟没同步同样会拒），再查 `0xAA03` 的 ACK 时序；桥接层能造成的只有「晚到」和「被当成重传」。

## 6. 无线能力与凭据（第 3 层）

认证通过后，两边用两套并行存在的方式交换"去哪张网、找哪个端点"：

### 6.1 新式：`0x4300` / `0x4301` / `0x4E0D` / `0x4E0E`

- 手机发 `0x4300` 声明有线与无线两组能力；车机的清单里能收 `0x4300`、能发 `0x4301` 时，这一对才用得上。
- 车机回 `0x4301`，一次给全：SSID、口令、信道、**车机自己的地址**、安全类型，外加 AirPlay 端口（实测 7000）。DiPlay 走的这套。
- 手机侧还要发 `0x4E0D`（无线可用性）与 `0x4E0E`（蓝牙/有线标识）。盒子的成功样本是 `AA05、4E0C、4E0D、4E0A、4E09、4E0B` 之后约 100 ms 才发 `0x5702`——**MGU 的顺序以"对端能收 `0x4E0D`"为前提**。
- `0x4301` 会重发。DiPlay 约每 35 秒重建热点并重发一次，地址在 IPv4 与 `fe80::` 之间换。收到重发只能**更新端点**，不能重新申请网络（否则自己把自己顶掉，见 §11 的 bug 1）。

### 6.2 旧式：`0x5702` / `0x5703`

- 手机问、车机答。`0x5703` 只有热点参数，**没有任何端点**；旧协议里"加入这个热点"是手机自己的事。
- `0x5703` 的报文体有三种写法（参数列表 / 单层 TLV / 带长度前缀的平铺），现场只能依次试——iDroid 面板已经是这么做的（`AccessoryStart.java` 的 `wifi()`）。
- 关键差别：**新式给端点，旧式不给**。旧式下 iOS 把"加入这张网"做完就停了：`mDNSResponder` 只查 `_companion-link`/`_rdlink`，不会自己去找 `_airplay._tcp`，于是永远不发起 AirPlay 的 TCP。这就是 iDroid 现在在面板里补一句话的原因：由面板按 `0x4301` 的形状构造一帧，走 `IncomingRfcomm.inject()` 只交给客体、不回环给车机（`AccessoryStartSession.java`）。

### 6.3 判定规则

- 有效 `0x5703` 之前暂不接受 `0x4301`；`0x5703` 之后到了 `0x4301`，以 `0x4301` 为准（它带端点）。
- 车机改报新式清单时，接受新清单后立即探测 `0x4300`，忽略改报后迟到的旧 `0x5703`。
- 端口缺失时按档案兜底：`bmw_id85` 是 `7000 / 7001 / 7100 / 17000`。

## 7. AirPlay 的配对与 SAP（第 4 层）

连上 7000 之后，真 iPhone 的动作顺序是固定的：

| 步 | 请求 | 作用 | 判据 |
|---|---|---|---|
| 1 | `POST /pair-verify` | 用已有长期密钥建控制通道加密（Curve25519） | 200 且控制通道后续可读 |
| 1' | （仅首次或换钥）`POST /pair-setup` | SRP + PIN 注册配对，交换长期公钥（M1–M6，Ed25519 验签） | 已配对的车机不出现这一步；出现即说明身份要重写 |
| 3 | `POST /auth-setup` | MFi-SAP：接收端**再证明一次**自己是认证过的配件，并派生流密钥 | 200 且回包能被本机用 MFi 证书验签 |
| 4 | `GET /info` | 读能力（显示器、资源、HEVC、音频格式） | 返回 plist |
| 5 | `SETUP`（会话）/ `SETUP`（屏幕 type 110、音频 type 100/101/102） | 建流、拿 dataPort/controlPort | 200 且业务 status 正常 |
| 6 | `RECORD` | 启动会话 | 200 |

### 7.1 SAP 的信封（HyperCar 的 `auth_setup.rs` 是现成的对照）

- 请求 33 字节：`version=1` + 32 字节 X25519 公钥。
- 回包：`32 字节对端公钥` + `u32 证书长` + 证书 + `u32 签名长` + 签名（签名本身用派生密钥做过 AES-128-CTR 加密）。
- 密钥派生：`SHA1("AES-KEY" ‖ shared)[:16]` 与 `SHA1("AES-IV" ‖ shared)[:16]`。
- 签名覆盖的是 64 字节 transcript（对端公钥 ‖ 本机公钥），用证书里的公钥验。
- Apple 的口径是：AirPlay 音频与 CarPlay 视频流用 MFi-SAP，AES-128-CTR，ECDH Curve25519 换临时密钥，认证 IC 的 1024 位 RSA 密钥在 STS 里签名。

### 7.2 MFi-SAP 与 FairPlay 不是一回事

`docs/carplay-test.md` §9 的「第四层：FairPlay」曾经判断"没有 SEP 就没有 FairPlay，所以投屏和 CarPlay 都到不了"。后续实测把这个判断推翻了一半：**CarPlay 这条路上出画、出声、触摸都成立**，iDroid 日志里 `POST /auth-setup → 200 … 711（mfi local signature）` 说明客体自己完成了一次 SAP，没有用到 SEP 的 DRM。剩下的一半仍然成立：`fairplayd` 一类依赖 SEP 的 DRM 服务在 fwprep 里是禁用的，与 CarPlay 的镜像无关。以后再把"没画面"归到 FairPlay 之前，先看 `airplayd` 有没有发出 `POST /pair-setup`。

### 7.3 车机可以不要 SAP，但盒子会要

HyperCar 的策略是：`pair-verify` 已认证的连接允许缺 `auth-setup`（404/501 可容忍），未认证的连接不允许；无线转接盒与部分车机则必须走 SAP，否则 SETUP 被拒。客体是 iOS，天然会发，所以这条对 iDroid 只是"别拦"。

## 8. Wi-Fi 上的第二条 iAP2（第 5 层）

- 车机在入网后发 **WLAN Detect**，然后在 Wi-Fi 上重建一条 iAP2：Detect → SYN → `0x1D00`/`0x1D01` → **又一次** `0xAA00..0xAA05` → 业务。两轮成功摘要的 40 条非 ACK 消息顺序一致，认证后开头是 `AA05、4E0C、A100、4E0A、4E09、4E0B`，随后有 `AE00/AE01`、`4154/4155`、`4157/4158`、`4170/4171`。
- 这条链的承载是 AirPlay 的 `/command`（HTTP 或 RTSP 形式的空体请求），盒子固件 `eventCommand (0x45df4)` 按 `HTTP`/`RTSP` 决定回哪种格式。
- **视频链路与 WLAN 认证可以并行**：成功段里 39.605 s 已开屏幕，39.853 s 才收到 Wi-Fi `AA03`。所以"Wi-Fi iAP2 没起来"不等于"画面不会出"，反之亦然——两件事要分开记。
- 对 iDroid：这是客体自己的第二条链，要求只有两条——**那条网上的入站/出站字节都要通**（`accessory_route` 只钉端点，事件端口曾经漏钉，见 §11 的 bug 2），以及**两条链的 `0x4E0C` 能对上同一台设备**。

## 9. 主机侧能验到哪一步

这台机器不接车机也能覆盖一半：

```sh
sh scripts/build.sh && sh scripts/build-fwprep.sh
scripts/test-host.sh                               # 含 accessory_route_test、wifitest
IDROID_TARGET=local scripts/test-guest.sh          # 无设备，在 arm64 Linux 主机上跑
```

| 能力 | 主机/单元测试 | 必须真车 |
|---|---|---|
| 端点钉选、撤回、交不出去时 ENETUNREACH | `tests/host/accessory_route_test.cpp` | 车机真实地址族 |
| `kCmdJoin` 与 `IDWJ` 成对、未经确认不告知成功 | `tests/host/wifitest.cpp` 的 `test_join` | 车机热点是否允许本机独占加入 |
| 编码链（`VTCompressionSession` → MediaCodec） | `avctest`（单独喂帧） | 真会话里的帧率与首帧 |
| 两个守护进程启用、旧数据卷重裁 | `TestCarPlayDaemonsReenabled` | 车机是否因此被列出 |
| **iAP2 识别 / MFi 认证 / SAP** | 无（客体内部） | 只能用真车 + 真 iPhone 对照 |

认证这一段没有替身：它的输入是车机的证书与签名，输出是客体的 `0xAA05`。可做的是把**证据链**做扎实——`files/radio.log`（面板自己落的 iAP2 逐帧日志，2 MB 轮转）加 `files/ikernel.log` 的 `accessory send …` 行，两边时间戳对得上就够定位。

## 10. 验收清单（宝马 ID8.5 / MGU）

按顺序做，每项都要能指出"哪条报文成立"。缺一项就不要往下走。

| # | 项 | 触发 | 通过判据 | 证据 |
|---|---|---|---|---|
| 1 | 车机能发现手机 | 车机「移动设备 → 连接新设备」 | 列表里出现手机名 | 车机界面；面板须临时可被发现（`setScanMode` 已是 SystemApi，见 [实测记录](carplay-test.md) §8） |
| 2 | 经典链路与 SDP | 点选手机 | `HCI Connection Request`、SDP 查询、RFCOMM accept | `radio.log` 的 `iap-accept`、`Incoming RFCOMM listening` |
| 3 | Detect 与 SYN | 自动 | 双向 6 字节 Detect、SYN/ACK 协商 | `radio.log` 前几行 |
| 4 | 识别 | 自动 | `1D00 → 1D01 → 1D02` | `radio.log` |
| 5 | MFi 认证（蓝牙） | 自动 | `AA00 → AA01 → AA02 → AA03 → AA05` | `radio.log`；证书指纹可选记 |
| 6 | 无线能力 | 自动 | `4E0D`（及 `4E0E`）被车机 ACK | `radio.log` |
| 7 | 凭据 | 自动 | 收到 `0x4301`，或 `5702 → 5703` | `AccessoryStart` 的 `carplay start:` / `carplay wifi:` |
| 8 | 入网 | 自动 | 面板加入该 SSID，客体 `en0` 指向车机网段 | `carplay en0 follows the car: …`；`cmd wifi status` 显示 `Ephemeral=true` |
| 9 | 发现 | 自动 | 车机 `_airplay._tcp` 被解析出候选 | `accessory-route` 文件、候选列表 |
| 10 | 控制邀请 | 自动 | `GET /ctrl-int/1/connect` 到达并回 200 | `CTRL-TCP`、`ctrl-invitation` |
| 11 | pair-verify | 自动 | 200，控制通道加密可用 | `airplayd` 的 `POST /pair-verify` |
| 12 | SAP | 自动 | 200，回包验签通过 | `POST /auth-setup → 200 …（mfi local signature）` |
| 13 | 会话与画面 | 自动 | SETUP、RECORD 200；主屏 dataPort；视频 TCP 建起 | `airplay TCP accepted`、`vt:` 行、车机侧 `tcpAccepted=1` |
| 14 | 触摸 | 点图标 | 一次命中（按画面尺寸归一化） | `vt: car's contacts read in its picture WxH`、车机截图 |
| 15 | 音频 | 播放音乐 | 车机收到包且出声 | `ss -un` 源地址是车机网段；车机 `AudioStats rx=` |
| 16 | 第二条 iAP2 | 自动 | Wi-Fi 上 `AA05` 后再有订阅 | `radio.log` 的 WLAN 段 |
| 17 | 蓝牙退场 | 自动 | 车机发 `disableBluetooth` 后链路有序断开，画面不断 | `radio.log`、会话持续 |
| 18 | 重连 | 熄火再上电 | 复用配对与热点，跳过 pair-setup | 第二轮无 `pair-setup`；有 `pair-verify` |
| 19 | 换钥重配 | 车机侧删除手机后重配 | `pair-verify` 失败 → `pair-setup` → 新钥写入 | `pin pending` → `stage=pin_recovered`（HyperCar 的日志词） |
| 20 | 5 GHz | 车机热点在 5 GHz | 会话帧率与码率余量明显高于 2.4 GHz | 车机 `VideoStats` |

## 11. 失败矩阵

先定位"最后一条成立的报文"，再按这张表查。左列都是 iDroid 现场真实出现过的。

| 症状 | 最早缺的段 | 查什么 | 根因（已确认的） |
|---|---|---|---|
| 车机"找不到 iPhone" | 2 | SDP 里有没有 iAP2 服务 | `IDROID_IAP_IN` 没设置，面板不监听、SDP 无记录 |
| 通道建起即断（`reason=19`） | 2 | 谁断的 | 同上；另有 HyperCar 抢同一个 UUID 时的 1 毫秒断链，测试期 `am force-stop io.github.hypercar` |
| 认证报文齐全但车机不发凭据 | 5 | 车机侧收到的 `AA03` 是否 ACK 了 `AA02` | 挑战未被确认，签名被当重传 |
| `AA04` 已发 | 5 | 证书有效期、机身时间 | 证书链/时钟/签名编码；桥接层无责 |
| 收到 `5703` 但没有后续 | 7 | 有没有端点 | 旧协议无端点；`mDNSResponder` 不查 `_airplay` |
| 入网成功但客体不连 7000 | 7–9 | 客体是否有"开始会话"的指令 | 缺 `0x4301`；面板补帧（`AccessoryStartSession`） |
| 连上 7000 立刻 `peer EOF` | 10 | 客体第一个请求 | 非阻塞 `connect()` 的复查被当成新路由请求 → `ENETUNREACH`（已修） |
| `pair-setup` 200 之后事件端口连不上 | 12 | 事件端口有没有被钉到车机网 | `accessory-route` 只钉了 7000 一个端口（已改为该地址任意端口） |
| 有画面没声音 | 15 | `ss -un` 的源地址 | 连接态数据报从蜂窝出去（已改为按 `getpeername()` 判定） |
| 每半分钟掉一次会话 | 7 | `0x4301` 是否重发 | 重发被当成新请求，把正在用的网络拆了（已修：只看手上租约） |
| 能连但 iOS 内 App 无网 | 8 | 三处配对残留 | 手机、车机、客体、车机 App 四处的旧配对/旧 CarPlay 记录 |
| 车机列表里没有这台车 | 1 | 车机是否在 EIR 里看到 CarPlay UUID | Android 不把远端 EIR 交给应用；本机 EIR 也改不了（见 §12） |

## 12. iDroid 还缺什么

按"会不会挡住认证"排序：

1. **车机侧的 CarPlay 列表可见性。** 两个 128 位 UUID 都只写在 EIR 里：一个让手机在列表里看到车机，一个让车机认出"这是支持无线 CarPlay 的 Apple 设备"。面板只能拿到 Android 的 SDP 缓存，拿不到远端 EIR；本机 EIR 也注入不了任意 UUID。现有折中是给客体补一条"该设备带 CarPlay UUID"的扫描结果（`debug.idroid.carplay_vehicle`），彻底做法是 USB 蓝牙网卡让客体自己的 EIR 上空口——未在真实适配器上验证。
2. **旧式盒子的端点。** `0x5703`-only 的转接盒必须由面板补 `0x4301`；补帧的头 5 字节要从车机自己的帧里抄，不能自造（`AccessoryStart.lastHeader`）。
3. **旋钮/方向盘、Siri、定位回传。** `0x6800/0x6802` 的 HID 组件与 `0xFFFA/0xFFFB` 定位都在客体的 `carkitd` 里，但主机侧要保证 HID 报告与触摸坐标的尺寸一致（已按画面尺寸归一化）。
4. **GPU 直编。** 现在走 CPU 读回 NV12，2.4 GHz 上够用，5 GHz 想上更高码率才需要。
5. **重连与冷启动的稳定性。** 配对残留会伪装成"网络不通"（§11 最后两行），验收时先清四处状态再判定。
6. **认证失败的可观测性。** 车机侧拒认证时不给原因；建议在 `radio.log` 里固定记录 `AA0x` 的方向、长度与本轮 `AA02` 的序号/ACK，别记证书与挑战原文。

## 13. 与 HyperCar 档案字段的对应

`bmw_id85`（`profiles/headunits.json`，覆盖需 schema 12，当前 13）的每个开关，落到 iDroid 就是"由谁负责"：

| 字段 | 值 | 含义 | iDroid 里对应 |
|---|---|---|---|
| `allowOutboundIap2` | false | 只等车机拨入 | `IncomingRfcomm` 监听 `IDROID_IAP_IN` |
| `sendCarPlayAvailability` | true | 认证后发 `0x4300` | 客体自动发；面板不拦 |
| `openEaSessions` | true | 开 EA 会话 | 客体 `carkitd` |
| `sendTransportIdentifier` | true | 发 `0x4E0E` | 客体自动发 |
| `replyPowerUpdates` | true | 回 `AE01` | 客体自动回；桥接层不能丢 |
| `requireAirplayActivation` | true | 必须由本轮邀请激活 | 客体 `airplayd`；面板只提供端点 |
| `useScreenResourceLifecycle` | true | 主屏 Take/Untake | 客体；编码链跟着 dataPort |
| `fallbackAirplayPorts` | 7000/7001/7100/17000 | 端口兜底 | 面板 `AccessoryDiscovery` 的候选筛选 |
| `preferMdnsAirplay` | true | 优先 Bonjour 发现 | `AccessoryDiscovery`（`_airplay._tcp`） |
| `validatesDeviceId` | false | 不强制校验车机 deviceID | 面板不比对 `0x4301` 里的身份字段 |

## 14. 出处

- HyperCar（`fw867/hypercar`）：`docs/BMW-BOX-CARPLAY-FLOW.md`（MGU-55 盒子时间轴、`0x5703` 时序、认证标志位）、`docs/CARPLAY-REFERENCE-FLOW.md`（R14G17 对照、pair/SAP 各阶段）、`docs/HANDSHAKE-DIAGNOSTICS.md`（MFi 证书诊断字段）、`docs/HEADUNIT-PROFILES.md`、`profiles/headunits.json` 的 `bmw_id85`；实现见 `app/src/main/java/io/github/hypercar/iap2/{Iap2Messages,Iap2SenderSession,WifiIap2Protocol,Mfi3AccessoryVerifier}.kt`、`rust-core/src/{airplay,auth_setup}.rs`。
- iDroid：`docs/carplay.md`（连接侧与边界）、`docs/carplay-test.md`（§8 DiPlay 对照、§14 EIR、§15 `0x5703`、§16 Wi-Fi Direct 与四个真 bug）、`docs/bluetooth.md`（`IDROID_IAP_IN`、EIR 与 SDP 的可改/不可改）、`app/src/dev/idroid/panel/{AccessoryStart,AccessoryStartSession,AccessoryJoin,AccessoryDiscovery,IncomingRfcomm}.java`、`kernel/{accessory_route.h,bluetooth.cpp,wifi.cpp}`、`tools/fwprep/launchd.go`（`caraccessoryd`/`carkitd` 与 `fairplayd` 的启用/禁用）。
- 上游 PR：[tiann/iDroid #1370](https://github.com/tiann/iDroid/pull/1370)（未合并、已关闭）——客体蓝牙控制器、Wi-Fi 状态与端点路由、AVC 硬件编码、CarPlay 发现与会话路由的原始实现；本文引用的连接层就是它的延续。
- 协议与信任模型：Apple [Verifying accessories for Apple devices and services](https://support.apple.com/en-cn/guide/security/sec70a4f377d/web)（MFi 认证与 MFi-SAP 的公开口径）；iAP2 认证报文名称与方向的公开整理，例如 [iap2 的认证消息说明](https://deepwiki.com/wiomoc/iap2/3.2-authentication-messages)。
