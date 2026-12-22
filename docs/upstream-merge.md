# 合并 upstream/main 到 fork（2026-12-21 快照）

## 0. 重新验证（依据 CP 主线最新结论）

> 2026-12-21 17:5x 复核。冲突的结构数据（447/103 提交、27 文件、63 块）是文本事实，不受影响；
> 但**取舍判断有三处要改，另有一个缺口必须单列进方案**。

**改一：A 类不再是"取上游骨 + 移植 RFCOMM"，而是"保住我们的蓝牙栈、放弃上游 #3271"。**

依据：
- 两边各是一整套平行实现，不是一个文件：我们是 25 个 panel 文件约 3800 行（`Radio` 972、`ClassicSdp` 441、`GattLink` 438、`IncomingRfcomm` 320、`IncomingIap` 264、`Rfcomm` 206、`IapSdp` 93…），上游是 10 个文件 2465 行。
- 上游 #3271 全仓库 **0 处** `RFCOMM`/`BluetoothServerSocket`/`iAP2`/`deafdecacafe`。
- HyperCar 成功日志证明这个盒子**首次建立就是走经典蓝牙进来的**：`BT: SDP 监听已注册 … uuid=00000000-deca-fade-deca-deafdecacafe` → `BT-ACCEPT … peer=…` → `BT-S: 车机已连入 name=smartBox-71BB，开始 iAP2 发送端会话`。这条承载只有我们的 `ClassicSdp`/`IapSdp`/`IncomingIap`/`IncomingRfcomm`/`Rfcomm` 有。
- 反过来丢上游 #3271 的连带代价很小：上游输入栈（`Keyboard`/`Mouse`/`Gamepad*`/`MacControls`）对 `BluetoothLink` 的代码引用是 **0**（逐个 grep 过，只出现在注释里），真正要跟着改回我们形态的只有 `Kernel.java`（`--bluetooth-socket` 参数）和 `MainActivity.java`（`BluetoothPower.PERMISSION`/`ENABLE`/`BluetoothPairing.DISCOVERABLE` 回调）两处。

⇒ 这笔取舍记为**故意背离上游**，等 CarPlay 通了再决定要不要第二次融合。

**改二：C 类 `wifi.cpp` 从"回归闸门"降级为"保住即可"。**

`0x4301` 注入不是这个盒子的通路——HyperCar 日志 `IAP2_PARAMETERS:wifiCredentials=true endpoint=false` 且 `车机未声明会发 0x4301——跳过等待`，盒子走的是「手机发布 `_carplay-ctrl._tcp` → 盒子 TCP 连进来发邀请」。所以那段 link 下/上过渡补发仍然要保住（它是让客体 configd 重启 mDNSResponder 的唯一手段，而 mDNSResponder 不起来就发不出 `_carplay-ctrl`），但**不再拿 DiPlay 复测当合并验收标准**。

**改三：必须单列一个缺口——我们没有发布 `_carplay-ctrl._tcp`。**

`app/src/dev/idroid/panel/AccessoryDiscovery.java:27-28` 现在明确写着：

```java
// The head unit advertises AirPlay. The phone's separate _carplay-ctrl._tcp
// service requires a live guest control endpoint and is not advertised here.
```

这是我们主动放弃的能力，而它正好是盒子通路的必要条件。按 §0 改一，第 4 步不再换成上游的 `BluetoothLink`，所以这段注释本轮不会被覆盖掉——但这正是危险之处：缺口留在原地，下次谁把它当成"已知限制"读过去，就会继续在 `0x4301` 上打转。

panel 侧目前只有 `NsdManager` 的**发现**能力（`AccessoryDiscovery`），没有响应器；但 `NsdManager.registerService` 本身就能发布服务，所以"先只把 `_carplay-ctrl` 广播出去、看盒子会不会连进来"是一个低成本的判定实验，不需要先做完 AirPlay 发送端。

## 1. 现状数据

| 项 | 值 |
|---|---|
| 我们的分支 | `cp/upstream-0.11`，HEAD `dd114dbe` |
| 上游 tip | `upstream/main` = `2a991cbc` |
| 共同祖先 | `10075dd9`（kernel: optimize constrained workqueue…） |
| 上游新增 | **447 个提交 / 814 个文件** |
| 我们新增 | **103 个提交 / 124 个文件**（其中 CarPlay 相关 65 个） |
| 两侧都动的文件 | 51 个 |
| **实际冲突** | **27 个文件 / 63 个冲突块** |
| 唯一重复提交 | `51eef440`(#3292) vs `d435e7b3`、`42605e37`(#3100) vs `f05a43e9`：文件清单一致、patch-id 不同，合并时自动收敛（`macnet.go` 等已无冲突） |

冲突是用 `git worktree add --detach /tmp/idroid-merge dd114dbe` + `git merge upstream/main` 实测得到的，不是估算。当前工作区（cp181–cp193 未提交改动）没有参与，未受影响。

## 2. 冲突分四类

### A 类：架构碰撞——两边各自实现了同一层

| 文件 | 冲突 | 说明 |
|---|---|---|
| `kernel/bluetooth.cpp` | **add/add**，4 块，最大一块 ours 1007L / theirs 754L | 上游 #3271 与我们的虚拟 HCI 控制器是同一层 |
| `kernel/bluetooth.h` | add/add，1 块 | 接口不同：我们 `closing(fd)` + `open_endpoint(path,flags)`；上游 `supported()` + `open_endpoint(bool commands,flags)` + `socket_path`/`kCommands`/`kEvents`/`kTransport` |
| `app/…/panel/BluetoothLink.java` | add/add，2 块，ours 68L / theirs 392L | 我们 77L 的薄壳 vs 上游 410L 完整栈 |
| `kernel/bsd.cpp` | 1 块 | bluetoothd 的 H4 传输打开点：我们 `IDROID_BT_CONTROLLER`/`-bt-in`/`-bt-out`，上游 `bluetooth::socket_path` |
| `kernel/proc.cpp` | 1 块 | 同上，`BT_HCI_TRANSPORT=` 环境变量 vs `bluetooth::kTransport` |
| `kernel/bsd_sysctl.cpp` | 1 块 | `kern.hv_vmm_present` 的判断依据：`bluetooth::enabled()` vs `bluetooth::socket_path` |
| `kernel/main.cpp` | 2 块 | `--android-bluetooth`/`--usb-bluetooth` vs `--bluetooth-socket`/`--direct-lookup` |

**能力对比（这是决定取舍的关键）**

- 上游 #3271 有：发现/配对/耳机播放/GATT + 10 个 panel 类共 2465L（`BluetoothGattClient`、`BluetoothInquiry`、`BluetoothPairing`、`BluetoothSink`、`BluetoothSbc`…）。
- 上游**完全没有**：`RFCOMM`、`BluetoothServerSocket`、`iAP2` —— 全仓库 0 处命中。
- 我们独有：`ClassicSdp`(441L) + `IapSdp`(93L) + `IncomingIap`(264L) + `Rfcomm`(206L) + `IncomingRfcomm`(320L)，一条完整的「无线 iAP2 SDP 记录 → RFCOMM DLC → iAP2 链路」链，**对端即车机主动连进来的那条承载**（HyperCar 日志的 `BT-ACCEPT … uuid=…cafe` 已证实）。

⇒ 这是两套平行栈，不是"两个文件二选一"。**见 §0 改一：本轮回退为保住我们这套、拒绝上游 #3271**，因为盒子通路必需 iAP2 over BT，而上游没有；上游那套（GATT 键鼠/耳机播放/配对 UI）对本轮目标不是必需能力。

### B 类：机制被上游重写

| 文件 | 冲突 | 说明 |
|---|---|---|
| `kernel/iokit.cpp` | **9 块** | 我们把 `HidService` 拆成 `hid_at()` + `HidHold` 并加了 `notify_key`（按 key 唤醒队列读者）；上游重构成 `g_hid` 数组 + `g_hid_lock` + `HidService{node,usage_page,usage,queue,notify_port,owner,input_time,pointer_buttons}`，唤醒走 `data_queue_put(..., d.notify_port, ...)` |
| `kernel/ipc.cpp` | 3 块 | 我们加 `port_key_of_name`/`kernel_send_key`；上游加 `log_message_strings`、`MACH_RCV_INVALID_DATA`、`serve_kobject_message`、qlimit 重写 |
| `kernel/bsd_net.cpp` | 5 块 | 我们的 `note_accessory_send`（车机网络凭"有包发出"判定在用）vs 上游 `tcp_endpoints`、NECP 重试 watch |

上游**没有** `port_key_of_name` / `kernel_send_key` / `HidHold` / `hid_at`（已逐个 grep 确认）。我们的按 key 唤醒是为了"写者不持有该端口名下发送权也能唤醒读者"，这一能力上游仍缺，需要在新结构上重做，或先退回 `notify_port` 看是否够用。

### C 类：语义移植（不能简单取任一侧）

| 文件 | 冲突 | 说明 |
|---|---|---|
| `kernel/wifi.cpp` | 3 块 | **我们 `95513236` 的"车机命名网络时拼出一次 link 下/上过渡"被上游 `push_transition_locked()` 吸收**，但上游那版**没有**我们加的 `if (now_assoc && link_changed)` 重发段（这段是让客体 configd 重启 mDNSResponder 的）→ 必须把它塞进 `push_transition_locked()` |
| `kernel/wifi.h` | 1 块 | 我们的 `Join` 记录 / `stage_ssid` / `queue_join` 整块要保留，但 `kEn0Mac` 已被上游移到 `device_id::mac_wifi()`（#2902）→ 删掉我们这行，改引用 |
| `kernel/bsd_if.cpp` | 2 块 | 我们的 `accessory_link()` 接管 `net_if_info()` 要保留；`kEn0Mac` 同样改 `device_id::mac_wifi()` |

`kEn0Mac` 另有引用点：`kernel/iokit.cpp:802/833/858/891/913`（`mac-address-wifi0`、`IOMACAddress`）也要一并改成 `device_id::mac_wifi()`。

### D 类：机械并集（16 个文件，直接取并集/取上游）

`tools/fwprep/launchd.go`（`launchdPruneVersion` v30→v37、`com.apple.carkitd` 两侧都加了 → 并集）、`fwprep/macos.go`（mac-13→mac-14）、`fwprep/registry.go`（17→18）、`fwprep/launchd_test.go`、`kernel/gpu.cpp`、`kernel/iosurface.cpp`、`app/…/BootStats.java`、`app/…/Kernel.java`（3 块）、`app/…/MainActivity.java`、`scripts/build-apk.sh`（保留我们的 `IDROID_APP_ID` 分叉包名 + 上游 `$AAPT2` 重构）、`scripts/test-host.sh`（5 块，测试清单并集 + `device_id.o` 链接项）、`tests/host/{fileporttest,msgtest,socktest}.cpp`（`g_exe_path` + 上游新 stub 并集）。

## 3. 执行顺序

不要一次性 `git merge` 然后逐块解。按下面顺序做，每步能单独构建、单独回退。

### 第 0 步：把 WIP 落地（必须先做）

当前 13 个文件未提交（cp181–cp193 的全部成果）。合并前必须提交，否则解冲突时 `git checkout --` 会把这些一起冲掉。

```
git add -A && git commit -m "carplay: the wireless session's discovery, ports and Wi-Fi state as cp193 leaves them"
```

### 第 1 步：开分支，先拿"干净的一半"

```
git switch -c cp/upstream-0.12
git merge upstream/main        # 停在冲突
```

先只解 D 类 16 个文件（纯并集，不需要理解语义），解完 `git add`。此时不要构建——A/B/C 还没动。

### 第 2 步：C 类（CarPlay 主线的语义移植，最优先）

`kernel/wifi.h` → `kernel/wifi.cpp` → `kernel/bsd_if.cpp` → 扫 `kEn0Mac` 全部引用点。

`wifi.cpp` 的判据：解完后 `push_transition_locked()` 里必须有我们那段"车机命名网络 → 补一次 `kKevDlLinkOff`/`kKevInetAddrDeleted`/`kKevDlLinkOn`/`kKevInetNewAddr`"，否则客体 configd 不会重启 mDNSResponder（cp… 那次修复会白丢）。**注意它服务的是客体 mDNS 起来，不是 `0x4301` 注入能通——见 §0 改二。**

**第 2 步做完就构建 + 装 DiPlay 环境复测**——确认 DiPlay 那条已验证通路没被合并打破（它不是 smartBox 的验收标准，但它是唯一在手的成功基线，退步了必须先修）。

### 第 3 步：B 类（HID/IPC/网络）

`kernel/iokit.cpp` 9 块 → `kernel/ipc.cpp` 3 块 → `kernel/bsd_net.cpp` 5 块。

处置原则：**以上游结构为准**，把我们的增量按新结构重写，而不是把上游改回我们的结构。`iokit.cpp` 每一块都要判断"这是机制（随上游）还是 CarPlay 的车机 HID 设备模型（必须留）"——`4b1aa269`/`c16be3ff`/`2930a509`/`2b8a8ed3`/`3f4942b7` 这几个提交带来的车机触摸屏、每个 contact 都上报、运行时发布服务，属于必须保留的部分。

### 第 4 步：A 类（蓝牙栈）

按 §0 改一执行：**整块取我们这边，拒绝上游 #3271**。

1. `kernel/bluetooth.cpp`/`.h` → 保留我们的（不取上游）。
2. `kernel/bsd.cpp`、`kernel/proc.cpp`、`kernel/bsd_sysctl.cpp`、`kernel/main.cpp` 的蓝牙块 → 保留我们的 `IDROID_BT_CONTROLLER` / `BT_HCI_TRANSPORT=` / `--android-bluetooth`；`main.cpp` 里上游新增的 `--direct-lookup` 等**非蓝牙**参数照收。
3. `app/…/panel/BluetoothLink.java` → 保留我们那份；上游 10 个 `Bluetooth*` 新文件在本次合并里**不引入**（引入即需同时改 `Kernel`/`MainActivity`/`MacControls` 的接线）。
4. `app/…/Kernel.java` 冲突 → 取我们的 `--android-bluetooth`，同时收下上游的 `--dynamic-island`/`--home-cores`/`--adaptive-phase`/`--no-frame-pace` 等参数。
5. `app/…/MainActivity.java` 冲突 → 取我们的，去掉上游 `BluetoothPower.PERMISSION`/`ENABLE`/`BluetoothPairing.DISCOVERABLE` 回调。

这一步现在**不是风险最高的一步**，而是最机械的一步（全是"取我们这边"）。代价是：以后每次跟上上游都要重复这个取舍，直到两套栈融合。

### 第 5 步：构建与验证

```
cd /home/elowendusk/git/iDroid && . $HOME/idroid-toolchain/toolchain.sh && \
VERSION_CODE=NNN VERSION_NAME=0.10-umNNN IDROID_APP_ID=dev.idroid.panel.fork sh scripts/build-apk.sh
```

- `sh scripts/test-host.sh`（上游新增了 `diskimagetest`/`dirstatstest`/`qosnicetest`/`stacklayouttest` 等，要能全绿）
- `sh scripts/test-guest.sh`（`device_id` 那条 `#3253` 要求 guest 测试也过）
- 装 DiPlay 复测（**回归基线，非 smartBox 验收**）：`airplayd connect <ip>:7000` → `pair-setup` → 出画面
- 装 smartBox 复测，判据换成盒子通路的三件事，不再看 `0x4301`/`-72205`：
  1. 客体或 panel 有没有发出 `_carplay-ctrl`（快照里 grep `_carplay-ctrl`，现在是 0 次）
  2. 有没有 `CTRL-TCP accept peer=192.168.1.101`（对应 HyperCar 的 `CTRL_TCP_ACCEPTED`）
  3. 有没有收到 HTTP 控制邀请（`CTRL_INVITE_HEAD` → `CTRL_INVITED`）

## 4. 上游对 CarPlay 主线有用的增量

| 提交 | 作用 |
|---|---|
| `b222364a` identity #2902 | 持久化 per-installation 身份（serial/MLB/UUID/ECID/**wifi+bt+eth MAC**）。我们 `files/carplay-pk` 那个手搓持久化还在，但 en0 MAC 不该再由我们硬编 02:d2:7a:00:00:01 |
| `c5dd7fe5` #3550 | 客体的 WLAN 开关真正生效（`SIOCSA80211` POWER 以前只应答不执行）。跟 `0x4300 CarPlayAvailability` 有交互，需实测 |
| `2be2a42b` #3271 | 上游蓝牙主干——**本轮不采用**（见 §0 改一）；`3ea4b016` #937 的键鼠/手柄不依赖它，可单独收 |
| `d435e7b3` #3292 | 把 Android Wi-Fi 状态镜像给 macOS 客体（我们已 cherry-pick 过，重复提交） |
| `f05a43e9` #3100 | 路由带出实测传输与代价（同上，重复提交） |
| `3ea4b016` #937 | 外接键鼠/手柄（触摸路径相关） |
| `e2aa2361` #2808 | 主屏时钟每秒 tick（我们 `vt:` 帧节奏相关） |

## 5. 明确不做的

- 不 rebase 103 个提交：历史里有 merge commit（`0794d397`）且 WIP 未提交，rebase 会反复重解同样的冲突。用 merge。
- 不为了少解冲突而丢 CarPlay 提交：65 个提交是这条线的全部工作。
- 不删 `docs/carplay-*.md`：合并后它们仍是本分支唯一的过程记录。

## 6. 风险

1. **最大风险已从 A 类转到"两套栈的长期背离"**：拒绝 #3271 后，上游每碰一次蓝牙（`Kernel`/`MainActivity`/`MacControls`/`bsd.cpp`）我们都要手工挡回去。这是可接受的短期代价，但必须写在这里，别下次合并时忘了为什么。
2. `iokit.cpp` 的 `HidHold`/`notify_key` 如果上游 `notify_port` 路径在新结构下够用，可以整块放弃，省掉 9 块里的大半；反之要按 `g_hid` 重做。
3. `wifi.cpp` 的 `push_transition_locked` 若漏掉我们的补发段，客体 configd 就不会重启 mDNSResponder，"客体不发布 `_carplay-ctrl`"这个卡点会和合并缺陷叠在一起，症状更难分离。
4. **合并不解决 CarPlay 本身**。合完最多回到 cp193 的状态；`_carplay-ctrl` 发布（§0 改三）是独立的一件事，别指望合并顺手带出来。

## 7. 执行结果（2026-12-21 18:4x）

合并已落在 `cp/upstream-0.12`，提交 `04a763fe`，793 个文件、+120551/−7705。

| 检查 | 结果 |
|---|---|
| `ikernel`（aarch64 android 目标） | **编译通过** |
| `fwprep` Go 全量测试（经 `with-apfs.sh`） | **全绿** |
| Java（`build-apk.sh` 的 javac） | **通过** |
| APK | `dev.idroid.panel.fork` 1194 `0.10-cp194-um1`，33.8 MB |
| `test-host.sh` 的 `local` 目标 | **本机跑不了**：内核是 aarch64 专用（`trap.h`/`signals.h` 的 `mcontext_t` 布局、`counter.cpp` 的 `mrs cntvct_el0`），x86_64 主机上连编译都不过，与本次合并无关 |

### 合并过程中发现的既有缺陷

1. **`scripts/test-host.sh` 自 avctest 段起缺 `fi`**，`sh -n` 直接报语法错——这个脚本在我们 fork 里一直没跑起来过，`accessoryroutetest`/`avctest` 从未执行。已修。
2. 我们的 `fwprep/image.go` 依赖 `go-apfs` 的补丁版 API（`ModTime`/`UID`/`GID`/`Xattrs`），必须经 `tools/fwprep/with-apfs.sh` 构建；直接 `go test ./...` 会失败，不是代码错。
3. 多个主机测试缺 `g_exe_path`/`logf`/`g_log_mask` 桩与 `net_accessory_group_address`、`port_key_of_name`、`kernel_send_key`、`iosurface::note_touch` 桩，是上面第 1 条把它们一起藏住了。

### APK 打包的两个前置

- `build/gpu/host/LICENSES.txt` 是上游新加的打包门槛；本机 `build/gpu/dist` 不存在，需 `bash scripts/build-gpu.sh lib host`（要 `~/.cargo/bin` 在 PATH，且 `RUSTUP_TOOLCHAIN` 显式指定，默认工具链没配）。
- 该命令还会先要求 GPU 工作副本与 `gpu/patches/` 对齐：`scripts/gpu-sources.sh` 会把 `reims-vgpu`/`metal2vulkan`/`mesa` 的补丁系列重新应用一遍。合并带进来的 `reims-vgpu-c-use-jemalloc-on-Android.patch` 之前没应用，`lib_notices` 因此在找 `tikv-jemalloc-sys` 时找不到（`aarch64-linux-android` 下该依赖由补丁的 cfg 引入）。

### 仍然缺的可选件

`build-gamepad.sh` 与 `build/guest-installer/idroid-mac-input` 没构建，APK 里没有手柄反馈与 macOS 输入注入。iOS + CarPlay 的回归不需要它们。

## 8. 第二次合并（2026-12-23，`upstream/main` = `248d7c4d`）

从 `5f902f64` 分出 `cp/upstream-0.13`，先落地 `docs/carplay-smartbox-plan.md`（`589ba70c`），
再合并 `upstream/main 248d7c4d`（`bf842933`），随后 `ec4a28d7` 修内核。
2026-12-23：`cp/upstream-0.13` 已**快进合并进 `main`**（现 `ea33ae68`，已推送 `origin/main`）。

### 8.0 分支清理（同日）

本地 10 → 6、远端（fork）38 → 6。删掉的是：本地 `cp/upstream-0.13`/`cp/upstream-0.11`/`bt/carplay`/`bt/hci`
（内容都已在 `main`），以及 fork 上 **32 个与 `upstream` 同名分支字节一致的镜像分支**（当初 mirror 推送带上去的，
上游本身都有，删了不丢内容）。保留 `main`、`cp/upstream-0.12`（基线 `5f902f64`），以及仍有独有提交的
`bt/pr1370-fork`、`pr1370`/`sf-wireless-carplay`（同一提交 `3e2105e7`）、`sf-guest-bluetooth`、`perf/cpu-render-wq-60fps`。
这些带独有提交的分支决定暂时保留；本地 6 个分支已全部推送，fork 上现有 9 个分支。

| 项 | 值 |
|---|---|
| 上游新增 | **122 个提交 / 668 文件**（`+41522 −22383`） |
| 本侧新增 | 110 个提交 |
| 两侧都动的文件 | 46 个 |
| **实际冲突** | **23 个文件 / 30 个冲突块**（上次 27/63） |
| 合并结果 | 651 文件，`+39087 −22431` |

### 8.1 三条必须记住的决定

1. **`kCmdJoin` 重编号为 4**。两边都占了 2：我方 `kCmdJoin`，上游 `kCmdLeaveCarPlay`。
   `wifi.h` / `hostlink.cpp` / `WifiLink.java` / `wifitest.cpp` 必须同版本一起动，否则客体发出的
   入网请求会被面板当成"撤销 CarPlay"。
2. **不采用上游 #4291 的 Java 层**（`BluetoothHandoff`/`CarPlay`/`CarPlayRoute`/
   `BluetoothRfcommClient`/`BluetoothCarPlay`/`BluetoothRfcomm`，连带 `tests/android` 两个测试）。
   它建在我们要丢弃的上游蓝牙栈上，且只在完整 `0x4301` 时入网——对只发 `0x5703` 的盒子无效。
   `Kernel.java` 不传 `--carplay`/`--carplay-bluetooth`，`GuestFiles` 不向 fwprep 要 `-carplay`
   （我方 launchd 列表已让 `carkitd`/`caraccessoryd` 按需）。`g_carplay=false` 时上游内核侧
   `carplay_link()`/`bind_carplay_socket()` 全部惰性，不影响我方两条入网路径。
3. **`WifiLink` 报告里上游那两个 CarPlay 字继续写 0**（`carplay_peer`/`carplay_session`），
   所以内核的审批协议永不启动。

### 8.2 冲突处置

| 类别 | 文件 | 处置 |
|---|---|---|
| CarPlay 语义 | `kernel/wifi.h`、`kernel/wifi.cpp`、`WifiLink.java`、`kernel/bsd_net.cpp` | 保我方 join 链路；accessory 路由重写到上游 `iovs`/`bind_guest` |
| HID | `kernel/iokit.cpp`（5 块） | 保 `HidTable`/`HidHold`/`hid_at` 与 `carplaytouch` 虚拟屏；**并从自动合并区域摘掉**上游 `g_car_touch` 节点、shm 触屏队列、`create_car_touch`/`close_user_device`，避免两套路径重复投递触点 |
| 蓝牙 | `kernel/bluetooth.{cpp,h}`、`BluetoothLink.java`、7 个 modify/delete | 全取我方；上游 `Bluetooth*` 不引入 |
| 机械 | `main.cpp`、`bsd.cpp`、`Kernel.java`、`MainActivity.java`、`test-host.sh`、`wifitest.cpp`、`cache.go`、`registry.go` | 并集：收上游 `--rcv-spin`、`range_in_guest` 校验、tv 分支、`--wrap=fopen`；`phoneCachePatchVersion` 升 `phone-13`（上游 HEVC 限速 + 我方编码器适配器/关键帧请求，地址不重叠） |

### 8.3 合并暴露的既有缺陷（已修）

- **`gp<T>()` 残留**：上游把它换成 `copy_in/copy_out`，我方 20 处调用（`bsd_net.cpp` 2 处、
  `wifi.cpp` 6 处，另有多处随区域被替换）导致 ikernel 编译失败。改为 `trap::copy_in` 读入宿主
  副本，顺带消除"校验后 guest 解除映射"的时间窗。
- **`TestCarPlayJobs` 断言与 fork 策略相反**：上游要求不传 `-carplay` 时禁用 `carkitd`/
  `caraccessoryd`，我方自 `2dff27f2` 起始终按需。测试改为断言我方策略。
- **`syncRestoredJobs` 反复重写缓存**：把"本就按需"的标签当成缺失、每次从 `.orig` 回填，
  导致 `-carplay` 每次启动都重写 launchd 缓存。已让这类标签记为已有（只剥残留 eager 键）。

### 8.4 验证

| 检查 | 结果 |
|---|---|
| ikernel（aarch64 android） | 通过（修 `gp` 后） |
| fwprep（Go 全量，经 `with-apfs.sh`） | 全绿（54s） |
| 6 个 guest 组件 + airplay | 通过 |
| GPU 序列 `gpu-sources.sh` | `reims-vgpu`/`metal2vulkan` 均 `matches` |
| lib/bundle/host | 通过 |
| Turnip（`PANVK=none`） | 通过 |
| Java（build-apk 的 javac） | 通过 |
| 宿主机 Python 测试（wifi_link/carplay_request/bluetooth_inquiry） | 通过 |
| APK | `dev.idroid.panel.fork` `0.12.0-149-gec4a28d7`(1647)，39.9 MB，无缺件警告 |
| 装机 | 通过：`0.12.0-150-gb00dc8ba`(1648) 装到 2410DPN6CC / Android 17；启动无崩溃，客体 iOS 渲染正常（设置→蓝牙页，蓝牙开关可用），`carplaytouch` 等 HID 服务被 backboardd 接上，Wi-Fi 桥有报告 |

### 8.5 仍然故意背离上游

蓝牙栈（iHCI 传输 + iAP2 over RFCOMM）、HID arena、`_carplay-ctrl` 未发布、上游无线 CarPlay
的 Java 层与内核 CarPlay 审批协议。代价：上游每碰这些区域，下次合并仍要手工挡回去。
