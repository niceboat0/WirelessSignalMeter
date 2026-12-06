# Pioneer 4.8.0 测试任务与开始测试研究

研究始于 2026-12-05。工作目录：`D:/wsm-b184b126-wt`。

## 范围与结论

按本轮要求，停止继续研究副卡持续测量。本篇研究用户提供的
`C:/Users/Administrator/Downloads/pioneer-4.8.0.apk` 的任务配置、
开始测试、执行调度、暂停结束和文件关联，并与本项目当前源码比较。

最值得借鉴的是把“可复用的测试计划”和“一次实际执行”分开：
先配置并勾选项目，再由开始测试统一安排业务、录制和结果归档。
本项目已经有任务 ID、事件、地图、录制和 HTTP/FTP/WebDAV 测速，
可以在这些基础上补执行层，无需替换现有 DIAG 采集链。

2026-12-05 的研究阶段仅新增文档。2026-12-06 开始实施第一批功能，
范围与限制见文末“第一批实现”；前面的 Pioneer 证据和后续建议仍保留原貌。
后续测试计划、开始测试与分卷续研见
[TEST-PLAN-RECORDING-SEGMENTS-20261206.md](TEST-PLAN-RECORDING-SEGMENTS-20261206.md)。
DCF、DT/CQT 采集及本项目落盘差异续研见
[PIONEER480-DCF-DT-CQT-STORAGE.md](PIONEER480-DCF-DT-CQT-STORAGE.md)。
下方“与本项目当前实现比较”记录的是第一批实施前的基线，
如今的实际能力以文末第一批实现和续研中的基线核对为准。
第二批已继续接入录制就绪、按大小分卷及会话清单，实施与验证记录见续研文末；
下方第一批的“未包含”仅表示该批交付时的范围。

## 材料与证据边界

- APK 包名 `com.walktour.gui`，版本 `4.8.0.231221`，minSdk 19 / targetSdk 22。
- SHA-256：`362b85bc2534731a6124962c749e298cb4525e7ca66aeaaf5161ebee6d52b8c5`。
- Java 静态反编译与 APK 内置手册交叉核对；没有安装或运行该软件。
- 仅有界面类或业务枚举不足以证明设备实际支持该业务。执行代码还检查测试授权；
  本篇不把其所有项目都当成所有设备可用的能力。
- 原始提取、反编译结果保存在忽略目录 `.temp/pioneer480-research/`，
  不提交对方反编译源码和私有库。
- 内置手册部分内容较旧。顺序执行、参数和启动流程同时核对了实际 Java 代码；
  未将手册示例服务器、账号或旧协议配置用作本项目默认值。

### 主要入口

| 证据 | 核对内容 |
| --- | --- |
| `assets/help/help_doc.zip/content7.html` | Idle、通话、FTP 项目配置 |
| 同 ZIP 的 `content9.html`、`content11.html` | Ping、测速、DNS 的参数说明 |
| 同 ZIP 的 `content12.html` | 任务导入导出、工程保存、并发业务 |
| 同 ZIP 的 `content13.html` | 按勾选顺序开始测试；DT/CQT、外循环、测试人员和地点 |
| `assets/config/single_station_task_list.xml` | 计划、任务组、项目、重复数、顺序、间隔和业务配置结构 |
| `assets/tasksetting/datatests.ini` | 按业务类型配置执行模块 |
| `com.walktour.gui.task.Task` | 项目编辑、勾选、拖动排序和计划管理 |
| `com.walktour.gui.task.t.a` | 任务计划管理；本地文件名 `tasklistx.xml` |
| `com.walktour.gui.StartDialog` | 开始参数、校验、立即/定时启动 |
| `com.walktour.service.TestInterfaceService` | 开始请求、防重复、非空检查、任务组调度 |
| `com.walktour.service.TestService` | 外循环、单项重复、业务服务、暂停、停止和分卷 |
| `com.walktour.service.test.TestTaskService` | 单项服务公共层、结束原因和业务参数接收 |
| `com.walktour.service.DatasetRecordService` | 数据集初始化及文件操作的独立服务 |

## Pioneer 已确认的工作方式

### 1. 测试任务是可编辑的计划

`Task` 使用 `DragSortListView`，拖动结束后重新写入各项顺序并交给
计划管理器保存。`com.walktour.gui.task.t.a.p()/u()` 收集已勾选项目，
据此判断是否存在可执行任务；`a(int)` 返回指定组内启用的项目。

任务对象包含 ID、名称、顺序、是否执行、重复数、间隔以及具体业务参数。
XML 还包含任务组重复数、组间隔、时间窗口和并行开始条件。部分组时间条件
受 `WalktourApplication.e()` 分支控制，不能据此认定普通手动模式全部开放。

已确认的业务配置包括：

| 项目 | 参数示例 | 对我们项目的价值 |
| --- | --- | --- |
| Idle | 持续时间 | 纯采集或业务之间的静默观测段 |
| Ping | 目标、包长、超时、重复数、间隔 | 时延、丢包与无线事件对照 |
| DNS | 目标域名、超时、重复数、间隔 | 连接可用性排查 |
| HTTP/FTP 下载 | 地址、持续时间或文件、并发数、无数据超时 | 复用现有测速引擎 |
| 上传 | 文件或按时长、并发数、超时 | 复用现有 FTP/WebDAV 上传能力 |
| Speed Test | 服务器、重复数、间隔 | 与现有测速较接近 |
| iPerf、通话、MOS、OTT、Multi-RAB | 各自的业务参数和依赖 | 后续独立评估，不适合第一批全部引入 |

`TaskModelBase.java` 对应的 `com.walktour.gui.task.t.c.h.c.q()` 会复制
任务对象，`TestService` 在开始执行项目时调用该方法。可以确认其有执行时
复制项目的做法；没有据此证明整个计划在启动瞬间就获得了完整不可变快照。

### 2. 开始测试统一确定一次运行的参数

`StartDialog` 收集 DT/CQT、外循环次数、外循环间隔、不同任务间隔、
文件分卷设置、测试地点、人员、楼层以及保存/抓包相关选项。

确认后发送应用包内的 `com.walktour.start.test` 广播。配置了定时时间窗时，
转交 `ScheduledService`，否则立即请求执行并打开测试信息界面。

已核对的开始检查：

- `WalkTour` 检查正在停止、已有运行、采集初始化及是否选中任务。
- `TestInterfaceService` 收到开始请求后再次拒绝已有运行和空任务列表。
- `StartDialog` 检查对应场景需要的楼层、自动打点设备、输入参数等。
- 只有包含 OTT 任务时才检查其自动化服务；相关评分依赖也按任务条件检查。
- `TestService` 执行单项时检查该测试类型的授权。

这是按所选任务和场景检查依赖的依据，不意味着应把对方每项检查搬进本项目。
尤其不能让无 Root 的普通采集任务因为 DIAG 不可用而无法开始。

### 3. 执行与页面分离

核对后的调用关系：

```text
Task / TaskAll
  -> 保存计划、选择项目、排序
StartDialog
  -> com.walktour.start.test
TestInterfaceService
  -> 校验并遍历任务组
  -> 启动并绑定 TestService
TestService
  -> 外循环
  -> 按顺序取项目
  -> 项目内部重复
  -> 生成业务 Intent，启动并绑定单项 Service
  -> 等待结果，处理间隔，再进入下一项
单项 TestTaskService 子类
  -> 回调状态和结果
```

具体依据：

- `TestInterfaceService.h.run()` 遍历任务组、设置 `test_group_index`，
  等待一组完成后进入下一组。
- `TestService.onStartCommand()` 读取外循环、间隔、DT/CQT 和文件参数。
- `TestService.k` 的执行代码包含外循环和项目遍历。
- `TestService.k.b.run()` 控制单个项目的重复次数。
- 启动单项时先生成业务 Intent，再 `startService`、`bindService`，
  保存连接并监测服务；失败分支会清理执行对象。

Manifest 中 HTTP、FTP、Ping、DNS、SpeedTest 等若干业务服务还使用独立进程。
这一点可供故障隔离研究，但本项目第一版不必为每个业务新建进程或服务。
其旧 targetSdk 22 的启动方式也不能直接作为我们 targetSdk 37 的实现。

### 4. 暂停、继续、停止有不同语义

`WalkTour` 分别发送 `com.walktour.TestPuase`、`com.walktour.TestContinue`
和 `com.walktour.TestInterrupt`。其中 `TestPuase` 是对方实际使用的拼写。

`TestService` 在暂停时设置状态，根据配置决定是否停止当前业务、
是否暂停数据写入、是否关闭当前文件；继续时可以重开文件并唤醒执行等待。
停止则终止业务、解绑服务、关闭文件、归档结果，再发送完成通知。

因此不能简单复制一个“暂停”按钮，却让它同时停止实时 DIAG 监听、
业务测试、轨迹和录制。本项目应先确定暂停影响的对象，再实现状态机。

### 5. 长时间录制与结果有共同归属

`TestService` 支持按时间或文件大小判断分卷，并递增分段编号。
测试记录包含 `record_id`、`task_no`、`file_split_id`、起止时间、
项目类型、项目配置和执行时间；不是只在 UI 上拼接一个文件名。

单项服务公共层区分 `Normal`、`Timeout`、`No Data`、`PPP Drop`、
`Out of Service`、`User Stop` 等结束原因。这说明其调度和结果模型有区分
正常结束、失败及用户停止的基础，但本次没有验证所有私有业务的 KPI 算法。

## 与本项目当前实现比较

以下以当前 D 盘工作区源码为准；旧 `docs/TASK-EVENT-MAP.md` 包含历史阶段
说明，不能直接代表如今的后台采集行为。

| 能力 | 我们当前情况 | 补齐方向 |
| --- | --- | --- |
| 任务保存 | `SurveyTaskStore` 保存一次采集会话及事件；没有可执行的项目列表 | 另存可复用计划，保留现有任务 ID 作为一次运行的关联基础 |
| 开始任务 | `SurveyTaskBar` 直接调用 `store.start()`；可以选择 DT/CQT、needLog 和格式 | 增加准备状态及所选依赖检查，确认执行条件后才进入运行 |
| 测试业务 | HTTP(S) 下载、FTP/WebDAV 下载上传、按时长/大小、多连接、重复和间隔已有实现 | 先复用 `SpeedTransport`，再补 Idle、Ping 等项目 |
| 执行寿命 | `SpeedTestScreen` 使用页面 `rememberCoroutineScope`；页面退出会取消该执行协程 | 将计划执行放到页面之外，由 UI 订阅状态 |
| 双卡归属 | 无线观测共用 SIM 选择；测速事件明确记为默认网络路由 | 保存观测卡和实际业务网络，不把观察卡当成测速绑定卡 |
| 实时监听与录制 | `DiagRecordingPolicy` 已分开；needLog/格式决定自动录制 | 保留现有分离方式，任务开始不应重复重建 DIAG 通道 |
| 长录制 | C helper 单段上限 128 MiB，触限结束；VM 对 Limited 阻止该任务自动重开 | 增加明确的分卷接续协议和总量/空间边界 |
| 运行状态 | 任务只有开始/结束时间；QMDL 有自己的 Starting/Recording/Stopping 等状态 | 独立记录准备、运行、等待间隔、暂停、收尾、完成、失败 |
| 结果 | 测速成功记录、开始/完成/失败/取消事件已有；没有统一的逐项目执行表 | 保存每项每次的结果和原因，关联原始记录与事件 |
| 地图与回放 | 已有 task_id、Mission 关联、事件时间线、DT/CQT 和定位 sidecar | 让每个项目的开始/结束事件直接复用这些关联 |
| 导出 | 测速服务器配置、任务事件、轨迹和原始记录分别导出 | 后续增加一次运行的文件清单及汇总，不先重写全部导出 |

### 已确认的几个限制

1. `SurveyTaskStore.start()` 会结束旧任务再创建新任务，`finish()` 只结束
   会话；它们没有控制独立测速协程。现有测速会捕获启动时的 task_id，
   避免结果被新任务抢走。这一点应保留，新增执行器后再明确“结束测试”
   如何停止在途业务及等待归档。
2. `SurveyTaskBar` 的开始按钮没有等待录制确认。VM 观察到 active task 后
   才根据采集状态、格式和导出状态请求录制。因此“任务已运行”与
   “原始录制已成功”当前是两个状态，不能在新界面中合并成一个成功提示。
3. `SpeedTransport` 已有连接/读写超时、首字节及总执行期限，不应称为
   “完全没有超时”。可补的是统一计划层的无数据原因、重试上限和结果分类。
4. 原始录制触限时，本地已有片段仍可导出；问题是没有自动接续，不是
   达到上限就丢掉此前所有数据。
5. `ForegroundMapTrack`、`RecordingLocationCoordinator` 和前台采集服务
   已有位置/后台相关实现，不能把新工作描述成从零增加后台 DIAG。

## 建议落地顺序

### 第一批：可靠地开始和结束

先把一次运行的状态与页面分开，增加启动防重复、依赖准备、停止及归档确认。
复用现有 `SurveyTaskStore`、录制策略、前台采集服务和事件存储。
执行器与 UI 分离，但不用把所有职责继续塞回 `RootDiagViewModel`。

拟议状态：

```text
准备 -> 运行 -> 等待间隔 -> 下一项/下一次
          |                    |
          +------ 暂停/继续 ----+
          |
          +-> 停止中/收尾 -> 已完成/已停止/失败
```

- 检查所选项目参数、存储可写、剩余空间及实际需要的网络/录制能力。
- 普通观测不强制需要 Root；DT 无新定位时保留位置未知，不能伪造轨迹。
- 选择原始录制时，等待录制确认或给出失败原因，不能一直显示正在开始。
  当前确认仅代表 helper 已打开文件，不代表额外日志已被基带接受或已有首包；
  订阅与首包就绪仍需按续研方案补齐。
- 正常打开信号/信令页继续实时监听，不自动开启测试或录制。
- 点击结束先取消业务、关闭连接，再请求录制收尾并关联文件；使用有界等待，
  收尾失败保留可恢复片段和明确结果。
- 进程被终止后，先标记中断及恢复已有文件，不自动重复上传或其他在途业务。

### 第二批：可复用的顺序计划

建议先做 Idle、现有下载/上传以及 Ping，支持启用、调整顺序、每项次数、
间隔和计划循环。DNS、iPerf、并发业务、定时启动可排在后面。

例如：

```text
静默观测 30 秒
-> Ping 指定目标 10 次
-> HTTP 下载 30 秒
-> 静默观测 10 秒
-> 整组重复 3 次
```

Idle 段不产生测试流量；是否保存原始记录沿用本次运行的录制选择。
Ping 必须清楚区分真实 ICMP 与 TCP/HTTP 探测，不能将连接耗时冒称为 ICMP RTT。
业务失败可选停止或继续下一项，自动重试必须有上限，并保存每次尝试。

计划是可编辑模板；开始时保存计划快照，运行期间编辑模板只影响下一次运行。
不能直接把 Pioneer 的对象序列化复制方式或 XML 结构照搬到本项目。

### 第三批：长录制和统一结果

- 分卷后继续同一 task_id，使用递增 segment_id，记录切段边界、原因和缺口。
- 保留当前段上限保护；自动分卷要在 helper 层确认切换，不能通过反复重启
  DIAG 实现，也不能先停后开却宣称零丢包。
- 每个执行项目保存 item_run_id、尝试号、时间、字节数、结果、结束原因和
  实际网络；成功、失败、超时、取消分别汇总。
- 结果页关联信令、无线事件、地图、QMDL/DLF 和定位 sidecar。
- 支持计划模板导入导出，以及一次运行的文件清单；服务器密码默认不随
  模板导出，沿用现有服务器导出的显式选择边界。

## 双卡与开始测试的边界

继续使用信号页的共享 SIM 开关，不在任务、信令和地图再增加一组互相独立的选卡。

开始时至少分别保存：

- 计划观察的订阅/卡槽；
- 当前默认数据订阅及实际取得的业务网络；
- 执行中默认网络、观察订阅或采集会话发生变化的事件。

本项目当前测速没有指定 SIM 的 Network/socket 绑定。第一批可继续使用
默认网络并准确记录；将来增加指定卡业务时，必须确认实际取得对应网络，
无法取得时明确失败，不能静默回退后仍称为指定卡测试。

副卡持续输出 DIAG 测量不作为此任务的依赖。

## 页面建议

仍集中在“测试任务”页，不给信号、信令或地图再加开始任务栏。

1. 顶部显示本次运行名称、状态、一个明确的开始/停止操作。
2. 计划区用项目卡片显示类型、关键参数和启用开关；编辑、排序和更多操作
   使用现有图标与菜单，运行时不允许修改当前快照。
3. 开始面板放名称、DT/CQT、循环、原始录制开关和格式，其他设置按需展开。
4. 运行时显示当前项目和次数，历史/结果另有入口；状态变化用已有控件表达，
   不堆叠解释性小字。
5. 暂停建议定义为暂停业务调度，实时无线监听继续；原始文件如何分段另行
   明确，不能把信令页暂停采集直接当作测试暂停使用。

## 实现前后的验证清单

以下是分批验收场景，并非全部已经实现：

- 连点开始只创建一次运行；空计划不能误报已开始。
- 不需录制的普通采集在无 Root 时可开始；需录制但不可用时有明确结果。
- 测试时离开页面、切到信号/信令/地图、锁屏后，计划仍按约定执行。
- 停止发生在连接、传输、间隔或录制启动阶段时，都有一致且有界的收尾。
- 逐次失败不会被最后一次成功覆盖；结束后结果仍归原 task_id。
- 运行期间切共享 SIM 或默认网络，保存真实变化，不误配测速归属。
- 超过单段上限后接续记录，导出清单能找到所有片段及对应位置数据。
- 低存储、文件写入失败、DIAG 断流和业务服务失败，分别记录原因。
- 升级不丢现有任务、地图和测速历史；进程重启不自动重复有副作用的业务。

## 本项目源码索引

- `networksurvey/src/main/java/com/craxiom/networksurvey/ui/SurveyTaskBar.kt`
- `networksurvey/src/main/java/com/craxiom/networksurvey/db/SurveyTaskStore.kt`
- `networksurvey/src/main/java/com/craxiom/networksurvey/model/SurveyEvent.kt`
- `networksurvey/src/main/java/com/craxiom/networksurvey/ui/speedtest/SpeedTestScreen.kt`
- `networksurvey/src/main/java/com/craxiom/networksurvey/ui/speedtest/SpeedTransport.kt`
- `networksurvey/src/main/java/com/craxiom/networksurvey/ui/rootdiag/DiagRecordingPolicy.kt`
- `networksurvey/src/main/java/com/craxiom/networksurvey/ui/rootdiag/RootDiagViewModel.kt`
- `networksurvey/src/main/java/com/craxiom/networksurvey/ui/rootdiag/RootDiagScreens.kt`
- `networksurvey/src/main/java/com/craxiom/networksurvey/ui/rootdiag/RecordingLocationFeed.kt`
- `networksurvey/src/main/java/com/craxiom/networksurvey/ui/cellular/baidumap/ForegroundMapTrack.kt`
- `networksurvey/src/main/java/com/craxiom/networksurvey/ui/cellular/baidumap/RoadCoverageScreen.kt`
- `networksurvey/src/main/java/com/craxiom/networksurvey/services/RootDiagCollectorService.kt`
- `networksurvey/src/main/cpp/root_diag.c`

## 第一批实现（2026-12-06）

- 入口位于“测试任务 → 测试计划”，不在信号、信令或地图页添加任务栏。
- 可保存多份计划；项目支持 HTTP(S)/WebDAV/FTP 下载和 WebDAV/FTP 定时上传。
  可启停、编辑、上下排序、设置每项次数和间隔、整组循环、失败后停止或继续。
- 沿用测速服务器配置和传输引擎。计划与运行快照中的服务器凭据使用
  Android Keystore 加密，不放入 Intent、明文日志或任务导出。
- 开始时复制配置，之后编辑或删除模板不改变本次执行。独立前台服务持有
  执行协程和 WakeLock；不是页面的 rememberCoroutineScope。
- 每次运行创建原有 survey task，每次尝试先写入“进行中”，随后更新为
  完成、失败、取消或中断。任务页有运行状态与历史项目结果。
- 基带录制可选 QMDL/DLF；需要录制时等到 helper 文件打开确认才开始业务。执行中录制
  中断会取消传输。停止顺序为关闭网络连接、请求录制停止、等待归档、结束任务。
  录制启动等待 20 秒，收尾等待 15 秒；超时保留恢复能力并报告失败。
  此确认不检查额外日志订阅结果或首包；这两项是下一批准备逻辑的补齐范围。
- 与原采集服务共享一条通知；测试服务退出不移除仍在使用的 DIAG/采集通知。
- survey_tasks 数据库升级到 v3，新增运行所有权标记；覆盖“任务已写入但
  运行快照尚未写入”时进程被终止的窗口。旧手动采集任务不受中断恢复影响。
- 进程重启只标记中断和恢复既有文件，不重新执行测试流量。
- 测试计划事件沿用任务事件时间线和地图关联，只关联设备位置，不将共享
  观察 SIM 冒称为业务实际使用的 SIM。保存开始项目时的默认网络快照，
  诊断日志分别记录观察订阅和默认数据订阅。

### 未包含

- Idle、Ping、DNS、iPerf、并发项目和定时启动。
- 暂停/继续（目前提供可靠停止，避免“暂停”语义与采集暂停混淆）。
- 自动录制分卷：仍保留原 128 MiB 单段保护，达到上限报告中断，不伪装为连续录制。
- 指定业务 SIM/Network 的绑定、连续默认网络变化监听、模板导入导出。
- 不重新研究副卡持续测量；已有只读 DIAG 选卡验证入口继续保留。

### 验证范围

新增测试覆盖调度顺序、计划快照、失败策略、连接/传输/等待/准备阶段取消、
录制 ACK 与归档等待、重复启动、防止收尾期间再次启动、三服务通知停止顺序、
加密边界、旧数据库升级和进程中断恢复。主机测试不等同于真机锁屏及基带验证。

本轮最终验证：

- 15 个测试套件，共 175 项 JVM/Robolectric/本地传输回归，0 失败、0 错误。
- 主机 SQLite 测试 4 项通过；旧任务数据库 v1/v2 到 v3 的迁移另有 Robolectric 覆盖。
- `assembleCdrRelease`（使用本地 dev 初始化脚本）成功，R8 与资源压缩已开启。
- DEX 检查：1 个 DEX，54,002 个方法，最大方法 5,423 code units，小于 16,383 阈值。
- APK：`WirelessSignalMeter-1.2.1-test-plans-r8-dev-arm64-v8a-20261206.apk`，
  24,254,633 字节，包名 `com.wireless.signalmeter.new.dev`，versionCode 121002，
  minSdk 30 / targetSdk 37，arm64-v8a。测试签名 `CN=Android Debug`，v2 签名验证通过。
- APK SHA-256：`1347bb0539a87e6506a8d5b1e48cd9bc5528021df3f6d3f9c54a6e717fee6566`。
- 交付文件位于 `C:/Users/Administrator/Desktop/`；不是正式发布签名包。
- `adb devices` 没有连接设备，尚未验证真机锁屏、OEM 后台限制、真实服务器和基带组合。
- 上述测试包构建时尚未提交或推送 GitHub；之后第一批功能已随
  `2ebb0e0` 提交并同步主线。
