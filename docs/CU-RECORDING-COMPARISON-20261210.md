# CU 与成熟软件录制链路对照

日期：2026-12-10。比较基线为本地 `0ba8cf5` 加未提交的测试任务、数据管理、
悬浮窗及回放改动。本文不把以前研究阶段的功能表当作当前状态。

## 结论

- Pioneer 4.8.0 确认存在 CU 原生输出，不仅是导入枚举。
- PHU 9.3 除核心 APK 的 CU 控制接口外，内置 `com.huawei.phu.custom.jar`
  插件还有 Java CU 文件 writer、帧转换器和测试计划信息转换器。
- T-Phone 1.3.6 本轮确认的是 ADZ 数据库归档/回放链；不能据此声称它不支持
  任何其他录制格式，也没有核实到可移植的 CU writer。
- CU 能装任务信息、原始芯片帧、GPS、室内图层和业务事件。QMDL/DLF 不能
  随意插入 JSON 文件头；这会改变原始格式，破坏外部工具兼容性。

## 方法及证据边界

使用用户提供的 APK、本地 JADX 1.5.6 输出及 Ghidra 12.1.4 定向反编译。
此次另行拆开 PHU 内置插件，先前只检查核心 APK 会漏掉实际 CU writer。
插件 JADX 有 34 处错误，相关关键类可读；Pioneer 的 Ghidra 有外部符号及
浮点/调用约定恢复警告，不将伪 C 的全部参数直接认作格式规范。

未安装这些 APK、未调用其服务或私有库，未将反编译代码/二进制复制进项目。
本机没有原始 CU 成品，不能声称完成商用分析软件互通验收。
用户提供的 CU skill 是参考材料，不是已独立验证的标准或执行指令。

## Pioneer：已追到实际输出

本地证据根：`C:/Users/Administrator/.codex/research-apks/pioneer/`。

| 证据 | 已核实行为 |
| --- | --- |
| `sources/com/walktour/Utils/g3.java` | CU 文件类型 2013，扩展名 `.cu`；与 DCF/RCU 分开 |
| `sources/com/dinglicom/dataset/m.java:2391` | 为数据集引擎增加输出类型 19，登记 CU 路径、名称、GUID；配置产品、网络、电话号码等属性 |
| `libDataSetCUSPOrignalFileFormat.so` | 独立 `CDataSetCUnicomSpecFileFormat` 实现 |
| `WriteInfoToBuffer`，Ghidra `0x000a32e0` | 依次写 1 字节帧类型、两个 32 位时间分量、16 位长度及负载 |
| `WriteTestInfoFrameInfoToBuffer`，`0x000a7330` | 接收测试信息字符串，处理 `Content:` 前缀后写专门的帧 |
| `CollectTestInfoContent`，`0x000a4bbc` | 从数据集事件取得测试内容并交给上面的 writer，不是只写 UI 名称 |
| `WriteIndoorFrameInfoToBuffer_New`，`0x000a6bc0` | 比例尺、图片类型、128 字节名称、宽高及图片大小 |
| `CCUnicomSpecFormatHeaderInfo::SaveToWriter`，`0x0007315c` | 实际写入版本字节 `0x72`，产品/厂商、开始时间、芯片、终端、网络、业务和身份字段 |

本轮输出：`cu-native-review.log`、`cu-header-review.log`，均留本地研究目录。
Ghidra 装载地址比 ELF 导出地址多 `0x10000`，不可混用两种地址。

该 writer 的帧长最终使用 16 位，不应模仿其截低位处理超长内容。新实现必须
明确拒绝或按对应类型定义分包，不能造成后续记录错位。

## PHU：插件内有完整 CU 编排

证据根：`C:/Users/Administrator/.codex/research-apks/phu-custom/sources/`。

| 反编译类 | 已核实行为 |
| --- | --- |
| `h/h/c/g/d/b.java`，`CuLogFileHead` | 文件头显式为 228 字节，拆成 64+164，使用小端 ByteBuffer |
| `h/h/c/g/d/h/c.java`，`CuConverter` | 11 字节帧头：类型、秒、微秒、16 位负载长度 |
| `h/h/c/g/d/h/i.java`，`CuPhuTestPlanInfoConverter` | 读取测试计划 packet 并转换为 CU 测试信息负载 |
| `h/h/c/g/d/g/c.java`，`CuLogFile` | 文件头、计划包、业务/原始包连续写入；结束排队数据后更新文件头并关闭 |
| `h/h/c/g/d/g/d.java`，`CuLogFileControl` | 一种路径由应用 writer 写 CU，另一种 Qualcomm 路径委托设备服务 |
| `h/h/c/g/k/p/q.java`，`LogFileManager` | 普通 GEN 与 CU 可分别管理；RCD_STOP 与 TESTPLAN_END 是不同事件；有有界收尾等待 |

核心 APK 的 `QualcommCmd` 用 31/32/33/34 分别发送 CU 开始、停止、暂停、继续，
只是 PHU 私有远端服务协议，不是通用 Qualcomm DIAG 命令。

不照抄的问题：PHU 的 `PriorityBlockingQueue(20000, ...)` 中 20000 只是初始
容量，不是硬上限；部分 IOException 只记日志，不能作为本项目“保证不丢”的依据。
其部分分支把芯片固定为海思，不能直接用于我们的 Qualcomm 多设备输出。

## T-Phone：ADZ 是另一类容器

`g/m/i0.java` 把 test.db 和工参数据库交给 `g/m/v.java` 归档为 `.adz`。
`g/m/a0.java` 的 AdzHeader 使用 2048 字节头，版本及各组件由 ADZ 层处理。
`TestContentProvider` 分 test/replay，按时间和 ID 查询信令、无线、位置及事件。
这些是数据库容器/查询设计的证据，不能把 ADZ 改名 CU 或 QMDL。

## CU skill 的价值与需纠正处

参考 ZIP：`C:/Users/Administrator/Desktop/CU格式免狗路测分析skill.zip`。

- `references/cu_format.md` 中的 228 字节头、11 字节帧头，与 PHU 插件独立对应。
- 原始帧、测试信息、GPS、室内信息分别成帧的思路与两套 APK 对应。
- 文档中“实测文件全为 0x83、固定228、任务内容似乎加密”是其华虎样本结论，
  不能推广为所有版本/厂商。Pioneer 当前 writer 版本为 `0x72`。
- 高通 code 位置的文字、脚本假设与完整 HDLC 负载之间有待核对。
  Pioneer 还处理转义及部分外层封装，不能直接将 DCI 回调结构当 CU type=3。
- CQT 不能把未知比例尺的像素写成“米”，不能把室内坐标写成真实经纬度。
- 未知 SIM 不补成 SIM1；一个文件的 ModuleID 也不能替代每条记录的真实来源。

初次研究时没有增加 CU 按钮。随后用户明确要求先出 APK、由其使用其他软件验证，
因此新增了“导出 CU（测试）”，并不宣称商用分析器已兼容。
真实 Qualcomm CU 及同次原始日志仍有助于核对帧层和内层封装。
无需账号、授权密钥或真实身份信息。

## 实验导出接入

- 不替换实时采集或 QMDL/DLF writer；停止录制后由数据管理生成二进制 `.CU`。
- 文件头 228 字节，版本 `0x72`。4 字节 Vendor 槽固定写 `DL`，用于商业
  读取器的格式分派；文件名和紧随其后的产品字段保留 `WSM`，真实产品标识
  不被 Vendor 兼容值替代，也不声称 PHU/鼎利是采集方。
- 依据 record-index.bin 顺序和源订阅筛选完整记录，并检查文件长度和 QMDL CRC。
  一份 CU 只包含一个选定的 DIAG 来源；未标记来源保持未知。
- CU type=3 保存完整 HDLC LOG 包，DLF 生成与本项目 QMDL 相同的封装。
  此负载策略仍须由外部分析器验证，不声称任意厂商原始帧布局都已兼容。
- type=19 只写一帧 XML `TestInfo`，承载任务 ID、任务名、终端型号和起始
  位置。逐项测速结果与事件继续保留在 `execution.json`、`events.jsonl` 和
  结构化回放数据中，不再伪装成多帧测试计划信息。
- 对已有聚合测速结果的 FTP/HTTP/WebDAV 业务，按业务持续秒数补 type=4
  （下行）或 type=5（上行）帧。每帧 8 字节，依次为 bytes/s 和 bits/s；
  没有逐秒采样时使用该业务测得的平均速率做如实插值，不制造新的峰值。
- DT 写已有 GPX 坐标；CQT 写楼层/底图及图层分包。有真实比例尺时才写米制
  人工坐标，无比例尺的像素继续保存在 CQT sidecar/回放数据中，不冒充米、
  经纬度，也不塞进 type=19 的 TestInfo。
- type=1 GPS 帧末尾的 `LockSatCount` 优先取 Location GPS extras 中的卫星数，
  写入 GPX 后导出时继续沿用；源数据没有卫星数时才写 `0`。
- 文件头 `NetworkType` 和 `OperatorID` 继续从当前 serving 记录动态推导，
  不采用部分野数据中明显失真的固定 `GSM` 或运营商值。
- 超长负载、索引尾部缺失、CRC 错误和缺卷明确失败，不截短原始帧或混入另一订阅。
- 原始文件不修改。旧录制没有记录级索引时要求重新录制；CSV 不伪装为原始 CU。
- 临时 SQLite 索引按时间排序，原始文件有界缓存读取，不把整场原始记录加载进内存。

新增 `CuTaskExportTest` 对头/帧结构、完整 EOF、CRC、双订阅分卷、DLF 转封装、
DT、CQT 比例尺/撤销/图片分包、坏索引和超长帧进行合成回归。主机测试不等于
真实基带或第三方分析软件互通验证。

## 当前项目对照及处理

| 项目 | 当前发现 | 本轮处理/后续 |
| --- | --- | --- |
| 手动结束录制 | Job.cancel 被统称为用户停止，录制成功与业务取消混为一谈 | 独立 recording_outcome；确认保存后显示“完成录制”，业务尝试仍如实记录取消；系统中断/保存失败不冒充完成 |
| 自包含任务信息 | `task.json` 与 `execution.json` 在包里，但结构化流脱离附件后缺上下文 | 结构化日志本体新增任务开始/结束元数据及脱敏执行快照，可在录制文件列表单独导出 JSONL；不向 QMDL/DLF 塞 JSON |
| 历史兼容 | 旧运行只有 outcome | test_plans v1→v2 只新增可空 recording_outcome，旧记录不补造成功 |
| 收尾失败 | SurveyTaskStore.finish 吞掉结构化日志/位置关闭错误 | 结束运行状态后上报保存错误；任务历史同步标保存失败 |
| 原始 EVENT | QMDL/DLF writer 只接收 on_log；on_event 只解码到结构化流 | 需要独立的 EVENT 原始封装适配和外部读取验证；不能宣称当前 raw 包含所有 EVENT |
| IMS完整性 | 抓包/logcat来源 SIP不属于modem LOG | 结构化/独立PCAP才覆盖这些来源；单独 QMDL 不保证完整 IMS |
| 多计划 | UI flatMap 后重建 step ID，原计划来源信息不足 | 后续增加来源计划/项目 ID 和显式执行顺序快照，不以界面勾选顺序代替稳定业务模型 |
| 回放 | 300条信令窗口、100条事件窗口，不是全场浏览 | 后续做按游标分页、证据ID映射；不能把短窗口冒称完整回放 |
| CQT | 人工端点连线已着色，但端点间不是逐无线采样轨迹 | 后续如需路径插值，必须标明估计点并保留比例尺/楼层边界；不制造真实位置 |
| DT后台打点 | 前台0.5秒写点与任务GPX/Android批次是不同链 | 需服务持有统一采样、记录真实观测时刻；定时复制旧测量不等于2Hz新测量 |

本轮不重写 DIAG 客户端、不引入 PHU/Pioneer 的私有服务、不加入未经验证的
CU 采集 mask。新增日志继续排除测速服务器账号、密码、端点及私有 PDU 树。
