# Pioneer 4.8.0 DCF、DT/CQT 采集与落盘研究

研究日期：2026-12-06。工作区：`D:/wsm-b184b126-wt`。
本项目比较基线：`2ebb0e0` 加当前未提交的录制分卷、Grant/s 改动。
本轮只新增研究结论，不修改产品采集、录制和界面行为。
后续用户要求补齐后开始实现，当前能力及限制见
[TASK-DATASET-IMPLEMENTATION-20261206.md](TASK-DATASET-IMPLEMENTATION-20261206.md)。
本文的比较表保留研究时的基线，不代表后续实现状态。

## 结论

DCF 是 Pioneer 数据集引擎的一种二进制输出，不是给 QMDL 换扩展名。
DT/CQT 是测试场景及定位、标注方式，不是两种互斥的基带文件格式。
相同数据集引擎按配置生成 DCF、RCU、DTLOG、DLF 等不同产物。

与本项目相比，最值得借鉴的是完整测试数据集：一次运行统一关联无线参数、
信令、业务事件、测试结果、GPS/室内标注、底图和各卷文件，并支持按时间、
采样点及事件查询。不能把 DCF 简化成“一个更好的原始 DIAG 文件”。

本项目已经具备原始录制分卷、会话清单、DT GPX、CQT 底图/打点和任务结果，
主要缺口是全程结构化数据持久化、一次运行的完整导出及完整数据集回放。
建议自行补齐这些能力，保留 QMDL/DLF；没有必要先实现私有 DCF 兼容。

## 材料与证据边界

- 用户提供 APK：`C:/Users/Administrator/Downloads/pioneer-4.8.0.apk`。
- 包名 `com.walktour.gui`；包内标签 Walktour；版本 `4.8.0.231221`。
- SHA-256：`362b85bc2534731a6124962c749e298cb4525e7ca66aeaaf5161ebee6d52b8c5`。
- 本轮继续核对 Java 反编译、资源表及原生导出符号，用 Ghidra 检查 DCF writer。
- 没有运行其 APK、执行其私有库、解密真实文件或验证其授权/服务器。
- 没有真实 DCF 成品，尚不能保证恢复完整格式、验证每类数据实际写入频率、
  断电恢复能力、各卷独立可读性或与桌面分析软件互通。
- 原始提取和反编译只保存在忽略目录 `.temp/pioneer480-research/`，
  没有把对方源码、私有库或密钥加入本项目。
- Ghidra 反编译包含不完整类型及 Thumb/浮点调用约定恢复误差，不能把显示出的
  每个参数或常量直接当作文件规范；以下只使用可交叉验证的流程和数据类别。

## 1. DCF、DTLOG 与 DT/CQT 的关系

| 名称 | 本 APK 中确认的作用 |
| --- | --- |
| DCF / `.dcf` | 数据集输出类型 3；有独立 DCF writer、头部、内容区及扩展索引 |
| RCU / `.org.rcu` / `.rcu` | 另一类数据输出；原始文件保存选项与 DCF 分开 |
| DTLOG | 另有 `.lte`、`.l5g` 等输出和格式处理，不等于测试场景 DT |
| DLF | 可选输出，Java 分别使用 1001/1003 等类型；不能凭扩展名认定各来源封装完全一致 |
| DT | 一次测试的场景分类；关联 GPS/室外轨迹及测试元数据 |
| CQT | 另一测试分类；另外还有 indoor、building、floor、底图与自动打点选项 |

`StartDialog` 分别发送 `walktour.test.indoor` 与 `walktour.test.cqt_checked`。
因此不能写死“CQT 就是室内”，也不能把室内底图当成所有 CQT 的强制依赖。

包内配置中 `dcf=true`、`org_rcu=true`，`dtlog=false`、`5gdtlog=false`。
实际是否启用还受设备能力、授权和当前设置限制，并非所有安装都会同时产出所有文件。
`key_split_file_type` 的默认值是 DCF，表示分卷监测可选择该文件类型，
不能据此推断所有输出总共只写一个文件。

证据：`TestFileConfig.java:248,1061,1069`、`DataSetLib.java:112`、
`StartDialog.java:3387`、`apk/assets/config/config_setting.xml:36`。

## 2. 开始采集、持续写入与结束归档

```text
StartDialog
  -> 本次 DT/CQT、indoor、地点/人员、保存和分卷参数
TestService
  -> 新建 record_id，确定基名、输出目录和运行归属
DatasetManager
  -> 按能力/配置选择输出类型，登记各文件的类型、路径、名称和 GUID
DataSetLib -> CommonServiceCenter JNI
  -> startTest / 原生数据集引擎

基带数据 + 应用业务事件 + GPS/室内信息
  -> 数据集处理及序列化
  -> 各输出 writer，包括 DCF writer

结束或切卷
  -> 文件收尾 / 独立 resetFileCommand
  -> 更新头部、关联文件及大小
  -> 保存测试记录，供文件管理、查询与后续上传使用
```

### 文件创建不是直接在界面里 fopen

`TestService.i(String)` 创建 `BuildTestRecord`，保存 `record_id`、`test_type`、
创建时间、场景与基名，再调用 `DatasetManager`。
`DatasetManager` 给 DCF 登记 `file_type/file_path/file_name/file_guid`，
随后通过 `DataSetLib` 调用原生开始接口。

同一测试可以有多个 `RecordDetail`，不是将所有产物强制塞成单一扩展名。
`BuildTestRecord` 统一关联文件、项目、异常、网络变化和测试附加信息。
结束后 `moveRelativeFiles()` 处理关联文件的命名和路径，再交给本地记录管理层。
这证明其有统一归档关系，不证明其跨文件更新是一个原子事务。

证据：`TestService.java:3982,4002,4072,4085,3392`、
`DatasetManager.java:2136,2348,2372,2573`、`BuildTestRecord.java:21,53,179`。

### 应用事件也进入数据集

`DataSetEventBuilder`（原类 `com.walktour.Utils.m`）构造二进制事件负载，
携带端口、flag、时间、类型及长度，通过广播交给 `TestService`。
`TestService` 再交给 `DatasetManager` 的处理队列；JNI 同时提供 `pushData` 和
`pushCustomEventData`。这里不只是把画面上显示的一行文本写到文件。

GPS 写入有明确入口；`DatasetManager.b()` 将经纬度、高度等组成 GPS 事件，
使用微秒量级的时间参数送入数据集。这里只能确认调用时间单位，不能证明所有
设备上的基带时钟都天然与手机墙钟严格同步。

证据：`DataSetEventBuilder.java:120,135,150,243`、
`TestService.java:345,358,372`、`DatasetManager.java:913,2983`、
`CommonServiceCenter.java:488,490,900`。

## 3. DCF 原生 writer 的实际职责

本轮确认的独立原生模块包括：

- `libDataSetOrignalFileWriter.so`：格式 writer 的工厂与 DCF 写入实现。
- `libCommonDecodeDataSet.so`：数据集查询和处理入口。
- `libCommonDataSetStorage.so`：数据块、索引块、事件等存储相关实现。
- `libDataSetDCFEncrypt.so`、压缩相关符号：存在相应能力，不代表默认必定启用。

关键调用可复查于 `dcf-writer-ghidra.log` 和 `dcf-writer-detail.log`：

| 原生入口 | 已确认的行为 |
| --- | --- |
| `CreateAppointWriter` | 输出类型 3 创建 `CDCFOrignialFileWriter`，与 RCU/Qualcomm writer 分开 |
| `SaveOriginalDataInfo` -> `SaveData` | 交给统一的数据包写入接口，返回写入/文件大小相关信息 |
| `WriteNewDataPackage` | 区分头部、详情和扩展信息，并维护写入阶段 |
| `SaveDCFFileBodyInfo` / `SaveDetailInfo` | 写入已准备好的内容，并更新数据区大小计数 |
| `SaveExtendInfo` / `SaveDCFExtendInfo` | 记录扩展数据的文件位置和长度 |
| `SaveHeaderInfoSecondTime` | 生成结束时头部内容并交给 writer 收尾 |
| `GenDCFHeaderContentInfo` | 汇入累计大小及附加头部信息 |
| `CCommonDataSetFileWriter::WriteDataToFile` | 实际文件 writer 层；存在普通二进制和文件序列化分支及 flush |

原生分类函数还明确区分 DCF 的 handset decoded、GPS decoded、event、indoor、
header、other 信息。JNI 提供按时间找采样点、查询事件/室内图、DCF 时间范围筛选
及合并等入口。这些共同说明它是有索引的数据集容器。

但不能由此断言“DCF 只有解码结果”或“DCF 一定保留全部原始 DIAG 包”：
数据区/扩展区可以携带多种负载，实际范围由配置和上游数据集处理决定。

Java 仅在密钥非空时配置对应加密选项；不能把 DCF 文件可选加密和基带传输加密
混淆。mmap 也有独立选项且包内默认 false，不能说它依靠 mmap 才能持续录制。
本轮没有证明每次 flush 都会 fsync，也没有证明异常退出绝对不丢尾部数据。

## 4. 实际目录与 DT/CQT 附带数据

### 普通路径

包内标签为 Walktour，`StoragePaths` 用外置存储根目录和应用标签创建基础目录。
`TestFileConfig.r()` 默认组合 `data/task`，因此普通场景的路径为：

```text
<external-storage>/Walktour/data/task/<运行基名>.dcf
<external-storage>/Walktour/data/task/<运行基名>.rcu
```

以上仅示例已启用输出，不表示两个文件必定同时存在。
运行文件有 IN/OUT 前缀及时间、标签、端口、卷号等命名分支。
自定义输出目录、室内工程目录或外部控制请求可以覆盖默认目录。

另一个 `Walktour/log` 目录是数据集/解码器自身运行日志，不能把它当作 DCF
测量文件。`tag`、`VpnRequest`、`temp` 等还有独立用途。

证据：`StoragePaths.java:40,94`、`TestFileConfig.java:169,606`、
`TestService.java:4027,4036,3040`；资源 `path_data=data`、`path_task=task`、
`path_log=log`、`path_indoortip=IN`、`path_outindoortip=OUT`。

### DT

测试类型、测试说明、人员和位置等写入测试元数据；GPS 信息经过数据集事件入口。
不能因为地图显示频率是某个值，就认定所有原始测量与 GPS 必定以同样频率落盘。

### CQT / 室内

已确认底图不是只留一个手机本地绝对路径：`TestService.z()` 会在相应分支读取
底图内容，并将比例尺、图片类型、图片名及可用图片字节送入数据集（flag 78）。
另外还把底图作为关联文件登记。图像类型含 BMP/JPG/PNG。

测试说明包括 DT/CQT、楼宇/楼层等。原生查询接口支持室内图与采样点/时间查询。
不过所有手工/自动打点编码、插值、撤销的最终二进制格式尚未完整跟踪，
不能把 `SavedMapData` 的内存栈直接当作已持久化文件内容。

证据：`TestService.java:2966,3689,3769,3799,4094`、
`BuildTestRecord.java:96`、`CommonServiceCenter.java:420,434,476`。

## 5. 与本项目当前实际落盘方式比较

| 项目 | Pioneer 已确认链路 | 本项目当前工作区 |
| --- | --- | --- |
| 原始基带记录 | 多种输出 writer，格式按配置选择 | QMDL/DLF；保留 helper 接收的 LOG 记录，与实时 UI 解码队列分开 |
| 会话与分卷 | task_no、record_id、file_split_id 和各类型 RecordDetail；按大小/时长切段 | task_id、session_id、128 MiB 按完整记录切卷、segments.jsonl 和 manifest.json |
| 测试结果 | 测试记录与各附属文件统一关联 | survey_tasks.db、test_plans.db，保存任务、事件、执行快照与逐次测速结果 |
| DT 位置 | GPS/测试信息进入数据集 | GPX 有 task_id、clock_id、单调时间、定位质量；地图样本另存在 mappoint.db |
| CQT 位置 | 室内数据集/底图入口，比例尺和图片内容可写入 | .cqt.json + .cqt-plan，保存画布坐标、时间、任务和可选 GNSS；尚无物理比例尺/楼层版本模型 |
| 完整信令历史 | 原生数据集具备消息、事件、采样点查询接口；具体覆盖待实测 | 页面最多保留 4,000 条；诊断缓存 400 条，不是整场完整历史档案 |
| 导出 | 通过测试记录关联多个产物 | 原始导出包含各卷、录制清单与位置附件；地图/事件和完整业务结果尚未统一装入同一包 |
| 回放 | 原生数据集查询、按时间定位、室内图及 DCF 过滤/合并接口 | 已有地图/事件回放；没有覆盖整场参数、邻区、CA、信令、业务结果的统一文件回放 |

当前会话结构示例：

```text
<app.noBackupFilesDir>/qmdl/sessions/<session_id>/
  session.json
  segments.jsonl
  manifest.json
  part-000001.qmdl                 # 或 dlf
  part-000002.qmdl
  part-000001.qmdl.gpx             # DT 会话轨迹
  part-000001.qmdl.cqt.json        # 或 CQT 打点
  part-000001.qmdl.cqt-plan        # CQT 可选底图
```

GPX/CQT 是整次会话范围，不是只有第一卷的位置；当前 manifest 标明
`location_scope=session`。文件名挂在首卷只是一种关联方式。

本项目的不足不能用多写一个后缀来解决：

1. `prepareRecordingExport()` 尚未打包 task_metadata、测试项目结果、地图样本和
   全程信令；默认入口还有“导出全部历史原始记录”的语义。
2. 信令页的 4,000 条环形缓存、诊断导出的 400 条缓存会丢弃较早条目。
   原始 LOG 文件保留和完整应用级信令/业务事件归档并不是一回事。
3. CQT `mark()/undo()` 重写整个 JSON；采用直接覆盖，写入失败/突然退出存在
   文件不完整的风险，且打点增多后每次序列化开销随点数增长。
4. GPX/CQT 录制附件及打点绑定目前随原始录制会话开启。
   `needLog=false` 并不等于没有任务/地图数据，但不应把当前实现描述成所有普通
   DT/CQT 测试都有独立完整轨迹/室内打点档案。
5. 原始回调在写 QMDL/DLF 时只传入 LOG 本体，扩展 DCI 的 SIM 外层归属没有
   同步编码进该原始格式。以后做双卡离线分析必须另存归属，不能从显示选卡猜。

本项目证据：`RootDiagViewModel.kt:379,683,881,3187`、`root_diag.c:6549`、
`SegmentedRecordingFiles.kt:38,94`、`RecordingLocationFeed.kt:134`、
`RecordingLocationSidecar.kt:219,235,344`、`TestPlanStore.kt:20`、
`SurveyTaskStore.kt:22`、`RoadCoverageScreen.kt:250`、`MapPointDbHelper.java:31`。

## 6. 建议落地顺序

### 优先一：一次任务一个完整数据包

先使用有版本的公开 JSON/JSONL + 现有原始格式，不先造专有二进制容器。
按 task_id 收集运行元数据、脱敏计划快照、逐次结果、事件、地图/位置、底图、
全部原始卷及缺口说明。相对路径和稳定 ID 关联，后台计算摘要。
不能直接导出 TestPlanStore 的明文快照，其中可能有服务器凭据。

### 优先二：全程结构化数据独立持久化

新增任务级追加式采集流，而不是把 UI 环形缓存当历史数据库。
至少区分参数快照、原始测量、信令、无线事件、业务结果与位置，记录任务/会话、
接收序号、真实来源 SIM、显示选卡、制式及时间基准。
未确认的 SIM 保留 unknown，不把用户选卡反写为采集来源。

持久化使用后台有界队列及批量写入；UI 继续限频/合并，历史记录按各数据类型
明确采样策略。溢出、丢弃和时间缺口可见，不能为追求“全量”拖慢 DIAG 回调。
DT/CQT 结构化采集与是否选择原始录制分开，无 Root 任务也能保存其可获得的数据。

### 优先三：CQT 追加式打点与底图模型

点下、撤销、换图/换楼层分别追加记录，定期生成原子快照。
保存 floor_id、底图版本/摘要、画布尺寸、实际比例尺及变更边界；
不要把室内像素坐标伪装成经纬度。
旧 CQT JSON 继续读取，明确区分人工点、估算插值与实际 GNSS。

### 后续：统一回放及分卷策略

按时间索引联动参数、信令、业务结果、地图和室内图，分页读取。
原始卷顺序读取并保留上下文，不能承诺每卷都可脱离前卷独立解码。
之后再补按时间切卷、手动切卷和开始参数覆盖；不以切卷为由重建 DIAG 通道。

## 下一轮验证材料

若要进一步验证 DCF 内容和最终目录，需一组同次测试完整导出：
短 DT、短 CQT（带底图和几个人工点），各包含原始 DCF 及同目录关联文件，
最好标出开始/结束、切卷和打点时间。单独 APK 不能验证真正生成的文件内容。
不需要提供授权密钥、账号或私人身份信息；分享前应脱敏。
