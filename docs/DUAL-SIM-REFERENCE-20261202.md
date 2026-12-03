# 双卡采集与切换参考分析

日期：2026-12-02。对照版本：`feat/dual-sim-switch`，`10f0860`。

## 结论

最值得参考的是网络信号大师的 Android 按订阅监听，以及原生层对主/副订阅、默认数据订阅的分别处理。T-Phone 这个 APK 明确提示移除或禁用卡 2，不能把它当作通用双卡切换实现。

分析基线已具备共享选卡、按卡分离部分 DIAG 状态、QMI UIM 卡槽映射，以及映射未就绪时 Android fallback。随后已补订阅变化监听、逐包来源可信度和每张卡的数据可用性判定，实施与验证见文末。不能仅根据全局 `dci_sim_tags=true` 就认定两张卡都能显示 DIAG。

本报告主体记录静态分析阶段的结果，问题描述以 `10f0860` 为基线。随后按用户要求落地前三项，实施与验证见文末及 [Ghidra 分析报告的实施更新](DUAL-SIM-GHIDRA-20261202.md)。没有把第三方源码或库加入项目，也没有连接故障设备，不能据此宣称所有机型的副卡问题已解决。

## 分析材料与边界

用户提供了六个 APK。已有 T-Phone、网络信号大师、Cellular-Pro、PHU 和 Pioneer 解包文件的 `classes.dex` 均与本次 APK 校验一致；Pioneer 额外按类反编译确认。Walktour 主 DEX 只有加固加载器，同时检查了可读资源、原生文件目录及内置 UE 服务插件。

证据级别：

- Java 方法体及调用链：可确认所检查方法的行为，不能推及没有执行过的所有设备。
- JNI 声明、数据模型字段：能确认接口或模型存在，不能证明原生实现和调用顺序。
- 原生字符串：只表示存在相应字符串；有指令引用时能进一步确认代码使用它，仍不等于完整还原协议。
- 未找到入口：表示本次可读范围未确认，不表示软件一定不支持。

原始 APK 位于开发机 `C:/Users/Administrator/Downloads/`。解包及反编译材料保留在忽略目录，没有提交第三方代码。

| APK | SHA-256 |
| --- | --- |
| `tphone.main.MainApp.apk` | `a11113d2fbde9b4345c8c1aedfdc6e33495c133ca256e2514264f28e34183c76` |
| `网络信号大师.apk` | `720573c23b79778bd388c32f1f5a6c93eb4fb7cc91f75b6b844045322169dab5` |
| `Cellular-Pro_2.0.9.1.apk` | `ab59a59e9622bcce2f6e1288c5209181c117388a0605389b710c19fef8dced3b` |
| `PHU9.3.apk` | `7b0e3ef2040d749ae7c10d88587e1e31c73a0831e51873a17c1fa6af9534105e` |
| `walktour.apk` | `11471aead43db3c89697101740d491fbd30217d789184107ab5019137002a3b8` |
| `Pioneer Tools_version_261019_1142(x64-wifi)_release.apk` | `0f897ac1e17fbd89c08bf289d664a8aedd195bbbeb0fd92f6cea497b4d6138a9` |

## 六款软件

### T-Phone：这个版本要求禁用副卡

确认的调用：

- `tphone.main.c4.a(slot)` 使用 `getActiveSubscriptionInfoForSimSlotIndex(slot)`。
- `c4.e(slot)` 获取该槽位的订阅 ID；`c4.c(...)` 再读取订阅信息。
- `g.u.e.C()` 检查 SIM 数量和第二槽位状态；第二张卡满足指定状态时返回 `false`。
- `MainActivity.M()` 在上述检查返回 `false` 时显示 `Tipformultisim`。
- 直接从 APK 资源表确认该提示的中文为“请移除或禁用SIM卡2”，英文也明确要求移除或禁用 SIM2。
- `g.u.e.B(...)` 的 VoNR 控制先调用 `c4.e(0)`，可见该入口固定从第一槽位找订阅。
- SIM 热插拔另有可能导致异常的提示。

可借鉴的是“先从槽位查订阅再执行订阅相关操作”。不能由此推导它已经实现两路 DIAG 同时采集和随意切卡，更不能照搬固定槽位的控制入口。

证据：

- `C:/Users/Administrator/.codex/worktrees/lte-sinr-cellular-pro/NSRebuild/.temp/tphone-jadx/sources/tphone/main/c4.java`
- 同目录下 `sources/g/u/e.java`、`sources/tphone/main/MainActivity.java`
- 原始 APK 的 `string/Tipformultisim`、`string/Tiphotplugsim`，经 `aapt2 dump resources` 核对。

### 网络信号大师：Android 双路监听最有参考价值

确认的 Android 流程：

1. `um0` 注册 `SubscriptionManager.OnSubscriptionsChangedListener`。
2. `qm0.onSubscriptionsChanged()` 查询当前 modem 数量，分别枚举槽位。
3. 每槽先查 `getActiveSubscriptionInfoForSimSlotIndex()`；为空时，还有 `getSubscriptionIds(slot)` 路径。
4. `um0.l(...)` 为查到的订阅调用 `createForSubscriptionId(subId)`，创建独立 `tm0`。
5. 每个 `tm0` 分别保存订阅 ID、槽位、manager、ServiceState 和 SignalStrength。
6. API 29 以上，定时任务经对应订阅的 manager 调用 `requestCellInfoUpdate()`，不是只查询默认 manager。
7. 订阅变化时先关闭旧监听和定时任务，再重建；没有任何有效监听时才使用默认 manager。

旧系统分支还存在拆分默认 manager 小区列表、反射 `PhoneStateListener.mSubId` 的兼容处理。当前项目 API 30 以上不需要照搬这种有歧义的分流方式。

原生层 `libqtrun_arch_jni.so` 中确认存在：

- `dsds.s0.system`、`dsds.s1.system`、`dsds.s%d.`。
- `Primary Subs`、`Secondary Subs`、`Default Data Subscription`。
- `CM SIM Mapping Info Event`。
- 关于双待默认数据订阅及绑定目标订阅的日志。

进一步使用 Ghidra 核对了调用链：`DialogQmi` 相关工具流程先通过 NAS `0x005C` 查询双待配置，再根据默认数据订阅依次绑定 DMS、NAS 和 VOICE。NAS 使用 `0x0045`，但 DMS 与 NAS/VOICE 的订阅参数编号存在差异。尚未确认信号页切卡与这条工具调用链的关系，不能将其直接等同于 DCI 双路切换。

同时从原生描述表找到了 `CM SIM Mapping Info Event`、版本分支和 `PS Map` 枚举。但继续追踪发现所在分支含 MTK/DHL 标记，`0x04E1` 只是描述表键，不能直接当作 Qualcomm 事件号加入 mask。完整地址、请求格式和落地边界见 [Ghidra 深入分析](DUAL-SIM-GHIDRA-20261202.md)。

适合移植的是“每张卡独立监听与缓存、订阅变化重建、主副订阅和默认数据卡分开记录”。需要继续验证的是 SIM Mapping 事件的实际布局，以及原生工具绑定与实时采集之间的关系。

证据：

- `C:/Users/Administrator/.codex/worktrees/lte-sinr-cellular-pro/NSRebuild/.temp/ca-network-signal-master/sources/defpackage/um0.java`
- 同目录下 `qm0.java`、`tm0.java`、`w1.java` 的 `case 26`
- `D:/wsm-b184b126-wt/.temp/nsg-apk/lib/arm64-v8a/libqtrun_arch_jni.so`

### Cellular-Pro：选中卡、数据卡和语音卡分开建模

可确认的数据模型和接口：

- `Slot` 分别保存 `slot_sn`、`is_data_slot`、`is_voice_slot`、主小区、邻区和信号缓存。
- `ViewPagerFragment` 同时暴露 `getSlot()`、`getSubId()`，没有把这两个概念合成一个字段。
- 地图有 `setCurrentSlot(int)`。
- 配置包含 `CurrentSlot` 与 `OnlyLockDataSlot`。
- `zj` 有订阅变化监听器；`SimStateReceiver` 还接收 SIM、服务状态与连接变化。
- 锁网页面暴露 `defaultDataIsSlot1()`、`dataSimIsSlot1()` 等方法。

大量方法已转为 JNI，当前只确认接口、字段和接收的广播，不能确认其内部自动切数据卡的具体行为，也不能推断“选中卡”就等于“DIAG 协议栈”。

适合借鉴的是把三种选择分开：查看哪张卡、业务实际走哪张卡、锁网操作作用于哪张卡。信号页切换查看对象不应附带改变系统默认数据卡。

证据：

- `C:/Users/Administrator/.codex/worktrees/lte-sinr-cellular-pro/NSRebuild/.temp/ca-cellular-pro/sources/make/more/r2d2/cellular/pojo/Slot.java`
- 同目录下 `sources/make/more/r2d2/cellular/SimStateReceiver.java`
- 同目录下 `sources/make/more/r2d2/cellular_pro/fragment/ViewPagerFragment.java`、`FragmentMapBase.java`、`FragmentLock.java`
- 同目录下 `sources/A0B0/zj.java`、`em.java`

### PHU 9.3：可见厂商适配，但未确认通用双路 DIAG 切换

主包及 `assets/plugins/*.jar` 分别检查，避免只看到外层 APK 就下结论。

可读的 `mlab.android.speedvideo.sdk.telephony.impl` 模块包含：

- `PlatformUtils.getSubId(...)` 和 `getSubIdLollipopMR1(...)`，将槽位转换为订阅 ID。
- `HWTelephonyInfo` 使用厂商/旧系统反射读取对应订阅的状态。
- `getPreferredDataSlot(...)` 有根据系统版本、网络类型和数据连接状态判断数据卡的旧兼容分支。

这些是其内置 SDK 的可见实现，不能证明 PHU 主 DIAG 流程也使用同样逻辑。本次在已读主包和插件中，未确认现代 Android 下通用双路 DIAG 切换的完整调用链。

适合借鉴的是按厂商隔离适配。根据网络类型或“是否正在传数据”猜卡槽不适合作为本项目的最终依据：两张卡同制式、同运营商时会产生歧义。

证据：

- `C:/Users/Administrator/.codex/worktrees/lte-sinr-cellular-pro/NSRebuild/.temp/ca-phu/sources/mlab/android/speedvideo/sdk/telephony/impl/PlatformUtils.java`
- 同目录下 `HWTelephonyInfo.java`
- 主 APK 中 `assets/plugins/com.huawei.phu.{cluster,custom,home,ssv,tuning}.jar` 的 DEX 字符串和已有 home 插件反编译材料。

### Walktour：加固限制了本次能确认的内容

主 DEX 只有 `com.qihoo.util.*`、`com.stub.StubApp` 等加载器，无法直接还原业务切卡流程。

可确认有独立的 DIAG 原生模块、`assets/ipc/ipcDevDiag`，以及内置 `ueservice_android_v10.apk`、`ueservice_emui5.apk`。前一个插件可读 DEX 中能看到 `TelephonyUtil`、`QualcommDiagDataManager.PhoneListener` 等入口，但本次未确认完整卡槽映射和切卡调用链。

因此不能用它证明“重启采集就能读副卡”或“所有机型都有两路 DIAG”。这部分暂不作为项目改动的协议依据。

### Pioneer：把物理槽位、数据卡与业务选卡分开

从原始 DEX 按类反编译，确认：

- `com.networkhelper.lib.ba` 通过设备模块 `com.android.device.module.sim.SimModule` 查询 `getActiveSubscriptionInfoForSimSlotIndex()` 和 `getDefaultDataSlotIndex()`。
- `ba.b(slot)` 比较指定槽位是否为默认数据槽位；这与“当前界面看哪张卡”是两个概念。
- `TelephoneUtil.call(..., sim)` 先检查指定槽位是否有活跃订阅，再尝试用 `PhoneAccountHandle` 发起对应业务。
- 默认拨号另有 `callByDefCard()`，不会把默认语音订阅直接当成槽位号。

其厂商设备模块并不是通用 Android 公共接口。本次没有还原出它对双路 DIAG 的全部映射协议，不能直接照搬。

该版本拨号代码还有按账号列表位置选 `PhoneAccountHandle` 的逻辑。此处仅用于识别其架构，不建议本项目采用“账号列表下标等于物理槽位”的假设。

证据保留在：

- `D:/wsm-b184b126-wt/.temp/dual-sim-research/pioneer-networkhelper-ba.java`
- 同目录下 `pioneer-TelephoneUtil.java`

## 与当前项目对比

### 必须分开的编号

| 概念 | 当前项目中的表示 | 不能假设 |
| --- | --- | --- |
| Android 卡槽 | 系统通常从 `0` 开始；`SimTarget.slot` 对用户使用 `1/2` | 列表第一个元素必定是卡 1 |
| Android 订阅 | `subscriptionId`，由系统分配 | 订阅 ID 是 `1/2`，或等于卡槽号 |
| 基带主/副订阅 | 当前 DCI 解码识别 `1/2`；QMI 绑定在线路上使用自己的枚举 | primary 必定对应物理卡 1 |
| 默认数据卡 | 当前系统数据订阅/槽位 | 界面选中卡等于默认数据卡 |
| DIAG 处理器/peripheral | 采集所连接的处理器维度 | peripheral 编号就是 SIM 编号 |

界面选卡应依次解析为真实 Android 订阅和经过验证的基带订阅。Android 读取按前者绑定，DIAG 展示按后者筛选；两条链都保留自己的来源和有效期。

### 已经实现的部分

- `SimSelection` 为信号、信令、地图和锁网共享选择。
- Android 双卡采集为每个活跃订阅创建专属 `TelephonyManager`。
- 当前选择使用物理槽位标签，订阅列表排序后尽量保持原订阅。
- `ModemSimBindings` 使用 QMI UIM card status，将物理卡槽映射到主/副基带订阅。
- 双卡映射不成立时回退 Android 数据，不直接把卡槽号当基带订阅号。
- 原生主小区、MR 配置和若干累计统计按基带订阅分离。

这些改动在 `c187d3c` 和当前工作树中可见。继续研究应补缺口，不应重新退回仅靠列表下标的切卡方式。

### 高优先级：逐包来源不能使用全局能力代替

`root_diag.c:on_log()` 对没有扩展头的普通日志先设置 `sim=0`，随后将它送入第一个解码状态槽。`jb_init()` 又在全局 `g_sim_tags` 成立时输出 `sim=g_cur_sim+1`。

这意味着：即使当前这一个包没有订阅标记，只要扩展头请求曾成功，它也可能被标为第一路基带订阅。这里的“第一路”不是已验证的物理卡 1。`emit_serving_locked()` 同样按全局能力输出订阅编号。

建议：

- 对每个包保存“已确认订阅”与“未知订阅”状态；未知来源不能写进已确认卡的缓存。
- 日志、事件、队列合并、主小区快照、信令导出保持同一套来源语义。
- 对未知订阅值计数并继续解析后续合法帧；不要猜成卡 1，也不要让未知帧截断整个回调中其余包。
- QMDL 保存原始数据的行为与 UI 归属判断分离。

事件路径 `diag_event.h` 已经能把未知扩展订阅保留为未知，可以作为日志路径统一语义的起点。

### 高优先级：订阅变化需要主动监听

当前 `CellularController.initializeCellularScanningResources()` 已经为双卡创建专属 manager，不能说“完全没做按订阅监听”。

缺口在于：本轮检查的 controller 和 fragment 通过 SIM 状态广播刷新，没有网络信号大师那样完整的 `OnSubscriptionsChangedListener` 订阅变化入口。默认数据卡变化、eSIM 切换、开机初期订阅分阶段就绪，应单独核对。

建议：

- 增加订阅变化监听并在相应生命周期注销。
- 合并短时间内重复通知，仅在有效拓扑变化时重建，避免广播风暴造成长帧。
- 旧订阅回调按代次丢弃；当前代码的 wrapper 存活检查可继续保留。
- 数据卡变化作为独立上下文变化，不让界面的选卡跟着默认数据卡来回跳。

### 高优先级：映射成立不等于副卡有 DIAG 数据

`DeviceCapabilities.displayUsesDiag()` 已检查标签和映射；`HomeScreen` 还检查了所选卡是否有可用主小区。因此目前已经存在部分数据可用性保护，不应再添加第二套互相竞争的页面选卡状态。

还需要分别记录：

- 扩展头是否可用。
- 物理槽位与基带订阅是否已映射。
- 所选订阅是否实际收到日志、何时收到。
- 主小区和测量值是否仍新鲜。
- Android 对应订阅是否正常返回数据。

只有第一路持续有 DIAG 包时，另一张卡仍应使用它自己的 Android 测量。不能把主卡记录展示给副卡，也不能为了制造副卡记录而自动切系统数据卡。

### 中优先级：映射来源和有效期

当前 `RootDiagViewModel` 经 `QmiLockRunner` 每 30 秒读取一次 `sim-map`，这是本轮检查中确认的主要映射入口。对应 QMI 服务不可达、卡状态格式不匹配或 root 请求失败，会导致映射未知。

建议保留 QMI 为只读证据，再研究 `CM SIM Mapping Info Event` 等事件作为补充。必须先确认事件编号、载荷布局、版本与实际设备样本，不能根据名称直接写解析器。

映射应绑定采集会话和订阅拓扑；基带重启、采集重连、订阅变化后重新验证。切换界面查看卡时可重用仍有效的映射，避免每次点击都启动一次耗时探测。

不能使用“数据卡一定是 primary”“同运营商所以是同一卡”“PCI/频点相同所以是同一卡”作为最终映射。

### 中优先级：信令中的未知来源

`DiagSubscription.kt:matchesSelectedSim()` 对不带任何卡标识的记录允许全局显示。系统/应用级事件可以这样保留，但未知来源的基带信令不能因此被解释成属于当前卡。

应区分明确全局的记录和来源未知的基带记录，导出保留未知归属。需要按卡展示的 IMS 记录优先使用其真实 `subscription_id` 或 `sim_slot`，不继承最近一个基带包的卡号。

## 现有日志能说明什么

重新检查了用户此前的 `wireless-diag-20261202-122236.jsonl`：

- 该日志的 `signal_mode` 明确记录 `sim_count=1`。
- 最后状态有 `dci_sim1_pkts=44367`、`dci_sim2_pkts=0`。
- 导出记录中出现的 `sim` 均为 `1`。

这是单卡记录，不能拿它证明故障用户的副卡没有基带输出，也不能据此证明双卡映射正确。故障设备需要另外记录订阅数量、所选槽位、映射结果以及两路收包数。

建议新增结构化埋点：选卡前后槽位与订阅、订阅拓扑版本、默认数据/语音订阅、映射来源与耗时、逐订阅最后收包时间、未知标签计数、Android 回调时间、最终显示来源及原因。不需要额外界面小字，也不需要记录 IMSI、ICCID 或电话号码。

## 落地顺序与验收

1. 先修逐包订阅可信度并增加混合已标记/未标记日志、未知订阅值、批量回调的 native 回归测试。
2. 补订阅变化监听、拓扑代次与旧回调隔离；覆盖初始空列表、乱序返回、订阅 ID 变化和仅卡 2 存在。
3. 补逐卡可用性埋点与 fallback 验证，再用真实双卡样本研究映射事件。

真机需要覆盖：两卡不同运营商、两卡同运营商、默认数据卡分别在卡 1/卡 2、只插卡 2、单卡转双卡、eSIM 切换、4G/5G 混合、基带重启。每组检查 SIM1 → SIM2 → SIM1，信号、信令、地图继续使用同一个选择，锁网写操作仍按已验证目标执行。

静态检查不能验证硬件是否持续输出副卡 DIAG。可接受的结果包括：副卡仅显示其自身 Android 数据；不能接受的是空白无诊断信息、卡间串数据，或切换查看时擅自改变系统数据卡。

## 第二、三项实现更新（2026-12-03）

- `CellularController` 增加唯一的 `OnSubscriptionsChangedListener`，SIM 广播与默认数据订阅广播合并到 350 ms 防抖刷新。订阅按槽位和 ID 规范化；列表乱序和重复通知不重建 manager。
- Android 回调携带创建时的代次，并在读取前、发布前校验。销毁时取消待刷新任务、注销订阅监听和广播；对旧回调记录丢弃数量。
- 服务状态监听单独保存“需要监听”的状态，避免尚未执行的注册任务在换卡期间被遗漏，或停止后重新注册。副卡 `STATE_POWER_OFF` 不再被当成整机飞行模式；整机判断读取系统飞行模式开关。
- 页面改为接收采集端完成刷新后的通知，避免在原始 SIM 广播到达时读取旧列表。服务同时更新共享 `SimSelection`，信令和地图不必等待信号页重新打开。
- 拓扑变化和默认数据卡变化都会使映射失效，并增加订阅上下文代次；界面仍保留用户选择的卡。新映射只接受匹配代次的探测结果。仅切换查看另一张卡时复用当前映射。
- 新增逐来源收包状态：未知来源、第一路、第二路分别保存计数、最后增量收包时间、最后记录时间、主小区观测时间。重复的累计计数和主小区快照不能刷新实际收包时间。
- 主小区、CA、邻区测量时间、MR 配置和过程事件的实时缓存随上下文失效清除。信令保留原上下文代次，避免旧卡记录在换卡后被归入新卡。原始录制继续保留。
- `signal_transition` 和采集状态导出增加所选卡槽、Android 订阅、默认数据订阅、基带订阅、上下文代次、逐路收包龄期与回退原因。显示仍使用所选卡自己的新鲜主小区；无副卡数据时使用该卡的 Android 测量，不增加提示小字。
- `android_subscription_callback` 记录真实 Android 订阅、物理卡槽、回调代次、返回小区数与注册小区数。仅卡 2 存在时仍保留真实订阅，和历史记录格式的默认订阅占位值分开；同卡相同数量最多每 10 秒写一次。

本地 Gradle 启动失败已定位到 Windows Java 的 Unix-domain socket 连接。当前验证命令仅在本次进程设置 `jdk.net.unixdomain.tmpdir` 为不存在的任务内目录，让 JDK 自带逻辑回退 TCP；没有修改系统网络、仓库 JVM 参数或签名设置。

尚需真机验证副卡实际输出、eSIM 切换与不同厂商的订阅映射。本地测试不能代替这些设备验证。

### 启动崩溃修复与最终验证（2026-12-03）

- 修复 `AndroidViewBinding` 首帧更新时直接读取尚未创建的 `MainCellularFragment.topBarScroll` 所致空指针。新增 `SignalCellularHost` 管理独立容器、延后初始化和释放，仅在 Fragment 的 View 就绪后交给 Compose 使用。
- 页面释放时清理回调和滚动连接，仅移除本页面持有的 Fragment；覆盖页面交替、View 重建和 Activity 状态恢复。隐藏 Android 详情时仍保留模型供 DIAG 归属匹配与回退使用。
- 最终 66 项定向 JVM/Robolectric 测试全部通过，覆盖订阅乱序、防抖、仅卡 2、订阅替换、默认数据卡改变、迟到回调、排队注册/停止、逐路收包龄期、旧快照失效、采集不中断和上述 Fragment 生命周期。宿主生命周期测试包含 API 33/34 共 12 个用例；API 30 未在本轮执行。
- `assembleCdrDebug` 成功；arm64 原生采集器由当前源码重新编译。APK 签名验证通过，签名为 Android Debug。
- DEX 检查覆盖 22 个文件、306407 个方法，最大方法为 7478 code units，没有超过 16383 的方法。
- 测试包：`C:\Users\Administrator\Desktop\WirelessSignalMeter-1.2.1-dualSIM-v3-startup-fix-20261203-arm64-debug.apk`，版本 `1.2.1 / 121002`，minSdk 33 / targetSdk 37。
- SHA-256：`d3094e6c3438d0a111a0dce50b01b167917f383a86a0ebc33e222e41f1a3b90d`。桌面副本与构建输出一致，已确认包含新宿主实现。
- 工作区为 `D:\wsm-b184b126-wt`，提交目标为 `feat/dual-sim-switch`。按用户要求仅推送分支，等待真机测试确认后再合并；本次不更新 main 或 API 30 分支。
