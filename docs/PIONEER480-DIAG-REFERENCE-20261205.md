# Pioneer 4.8.0 DIAG 与双卡参考

分析日期：2026-12-05。工作目录：`D:/wsm-b184b126-wt`。

## 结论

可以增加“确认 DIAG 选卡”，核验共享开关所选的 Android 订阅、物理卡槽与基带订阅映射，以及该路是否实际收到新的信号测量。入口已加入信令页菜单。

本次没有确认一条可用于现代高通平台、能强制让待机副卡持续输出 DIAG 测量的 Pioneer 命令。处理器选择、QMI 客户端绑定和切换系统默认数据卡是不同操作，不能互相替代。

## 分析材料

- 用户提供：`C:/Users/Administrator/Downloads/pioneer-4.8.0.apk`。
- SHA-256：`362b85bc2534731a6124962c749e298cb4525e7ca66aeaaf5161ebee6d52b8c5`。
- 包名：`com.walktour.gui`；版本：`4.8.0.231221`；minSdk 19 / targetSdk 22。
- APK 334,175,603 字节；6 个 DEX；原生库目录只有 `armeabi-v7a`。
- 与之前的 `Pioneer Tools_version_261019_1142(x64-wifi)_release.apk` 是不同的软件构建。
- 仅静态分析，没有安装或执行 APK 内的原生程序。
- 提取文件、按类反编译结果和 Ghidra 输出位于忽略目录 `.temp/pioneer480-research/`。

## 已确认的实现

### 通道适配

`assets/config/config_deviceinfo.xml` 明确区分：

- `tracepath`：设备端口路径，例如 `/dev/diag`，以及其他设备节点。
- `ipcdiag`：是否以独立进程执行日志掩码相关操作。
- `devdiagtype`：直接端口方式与 S7/API 动态库方式。
- `TraceOffset`、`chipvendor`、`logmask`、`interval` 等设备适配参数。

这支持按能力与通道组织适配，而不是只凭机型名称套用一组固定参数。当前项目已有 DCI helper、router 和 QMI 分离，适合继续补充能力探测与错误原因，不能直接用旧配置覆盖现代设备。

### DCI 处理器与订阅边界

在 `libDevDiag_s7.so` 中用 Ghidra 核对：

| 函数 | ELF 地址 | 确认的行为 |
| --- | --- | --- |
| `CDiagLsmImp::RegisterClient` | `0x4c3bc` | 调用 `CreateClient(..., 0)` |
| `CDiagLsmImp::CreateClient` | `0x4c410` | 将参数交给 DCI 注册及处理器支持查询；按 0/1 分支注册 MSM/MDM 回调 |
| `process_dci_log_stream_MSM` | `0x4c0cc` | 将数据送入 `AddDciBuffer(..., 0)` |
| `process_dci_log_stream_MDM` | `0x4c13c` | 将数据送入 `AddDciBuffer(..., 1)` |
| `CDevDiag::WritePort2` | `0x4a1f8` | 直接返回 `-5` |
| `CDevDiag::WritePortExt` | `0x4a1fe` | 直接返回 `-1` |
| `CDevDiag::DevDiagConfig` | `0x49aa4` | 设备、日志掩码及文件配置；已读分支未发现 SIM 订阅绑定 |
| `CDiagLsmImp::get_health_stats_proc` | `0x4cc34` | 读取 DCI 健康计数 |

本次 Ghidra 导入的地址比 ELF 地址多 `0x10000`。原始输出：

- `.temp/pioneer480-research/devdiag-functions.log`
- `.temp/pioneer480-research/devdiag-clients.log`

MSM/MDM 在此属于 DCI 处理器通道，不能据此把 0/1 当成物理卡 1/2。已读 S7 后端的扩展写端口接口也没有可直接采用的实现。

`libQMISerControl.so` 可见 NAS reset/detach、DMS reset/time、认证请求等接口，本次没有还原出选卡后切换 DCI 测量来源的调用链。

`com.dinglicom.ADB.DevDiag` 加载的是 `HuaweiDiag`，类名带 Diag 不代表它就是高通双卡入口。`DiagSoLib.startDLDiag` 则加载 `ipcDevDiagSo`，提供独立采集程序的启动/停止接口。

### 采集负载与缓冲

`assets/config/config_acquisition.xml` 分别配置调度、RLC/MAC/PDCP、L3、DCI、CSI 等采集项；多数高频细项默认关闭。参数采样间隔独立设置，LTE/NR Cell Info 配置为 200 ms，其他多项为 500 ms。

`CDiagLsmImp::AddDciBuffer` 使用交换缓冲，并按累计数量或时间条件交接。这可作为批处理设计参考，但本次没有验证其运行时性能、线程安全或现代机型适配。

当前项目已有高低优先级队列、累计统计合并和 UI 发布节流，因此应先测量现有瓶颈，再决定细项是否按需求订阅。不能简单把其 200 ms 配置搬过来提升界面刷新频率。

## 本次落地

### 确认 DIAG 选卡

- 入口：信令页右上角菜单 → 确认 DIAG 选卡。
- 沿用全局共享 SIM 选择，重新执行只读的 `qmi_probe sim-map`。
- 手动检查与周期映射查询共用互斥锁，避免两个映射查询重叠。
- 映射完成后，最多等待 8 秒，要求所选基带订阅有检查开始后的有效服务小区 RSRP。
- 只有报文、只有 paging/身份、旧测量、另一张卡的测量，都不会报为实时信号确认成功。
- 区分：测量确认、只有报文、暂无数据、映射不可用、缺少分卡标记、无有效订阅、未监听、检查期间选卡或订阅变化。
- 关闭弹窗会取消此次等待。检查过程中不执行模式/频段写入、不重启采集、不切系统数据卡。
- 诊断日志新增 `sim_selection_verification`，记录结果、卡槽、订阅、代次和数据龄期；不附带原始信令载荷。

该功能核验采集归属，不能承诺让原本不输出持续测量的待机基带开始上报。小米 13 的对照日志已经显示，持续 B97F 测量跟随数据卡角色，详见 `XIAOMI13-DUAL-SIM-20261205.md`。

### IMS 来源重复记录

相同采集会话内，按来源比较完整状态；未变化的 `ims_provider` 最多每分钟记录一次，变化立即记录。新采集会话保留首次状态。相同状态不再单独触发能力状态发布。

这减少诊断日志占用和无效状态发布；没有实机帧数据前，不宣称已经改善帧率。

## 仍值得继续处理

1. NAS 会话按已验证的物理卡及 Android 订阅保存，在数据卡变化后重新验证映射，再恢复对应缓存。当前直接清空会丢失先前 IMS/数据会话；不能简单保留旧 DCI 源编号。
2. 研究只读的已建立会话快照，补齐“采集启动前已经建立”的会话。需要验证客户端绑定和返回会话归属。
3. 按页面和录制需求控制高频细项，但保持实时信号、邻区与信令的基础订阅；变更前后用队列丢包、解码耗时、JSON 体积和长帧数据对比。
4. B970、B825 等未验证版本继续保留布局探针与原始样本，不能用第三方库名字或字符串推导字段偏移。

本 APK 的 32 位原生库不能直接供当前 arm64 进程加载，本次未将其库或反编译代码加入产品。

## 验证

- `:networksurvey:testCdrDebugUnitTest` 定向回归共 122 项通过，失败及错误均为 0；包含 API 30/33 的选卡证据判定，以及 API 30/34 的采集会话回归。
- 覆盖映射反转、相同 PCI/频点的两张卡、只有 paging/报文、旧测量、缓存记录、订阅代次变化、缺少分卡标记和采集未启动。
- IMS 来源回归覆盖重复状态合并、状态变化立即保留、新采集会话首次状态保留。
- Kotlin/Java 及界面资源编译通过，`git diff --check` 通过。
- 尚未在故障真机验证此入口，本轮未生成新 APK 或推送 GitHub。
