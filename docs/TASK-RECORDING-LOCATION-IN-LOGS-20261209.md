# 经纬度能否写进 QMDL / DLF / CSV（#108 调研）

日期：2026-12-09。范围：测试任务录制格式改为「不录制 / CSV / QMDL / DLF」之后，
用户问经纬度能否直接写进三种文件。CSV 已实现；QMDL / DLF 第一轮只调研。
**更新（同日第二轮）：用户确认「QCAT 直接出轨迹就够了」，已实现方案 2：QMDL / DLF 录制掩码加入 0x1476，见下文「实现（方案 2）」。**

## 结论

| 格式 | 结论 | 做法 |
| --- | --- | --- |
| CSV | 已实现 | 每行固定 `Latitude, Longitude, Altitude_m, Accuracy_m, Speed_mps` 五列（紧跟 Timestamp）。来源是任务位置 feed（`TaskLocationCapture` → `RecordingLocationFeed`，GPS → fused → network），同 `android_map_sample` 的门限：定位不超过 10 秒、精度不差于 100 米，否则留空，不伪造。 |
| QMDL / DLF | **已实现：录制掩码订阅基带真实的 0x1476**；不插合成 GPS 包 | 录制 QMDL / DLF 时向基带请求 `0x1476 GNSS Position Report`，基带定位引擎出结果后 QCAT 可直接处理出轨迹（KML）。同会话 GPX 旁路（`part-000001.qmdl.gpx` / `task-<id>.gpx`）保留作兜底。未编译、未真机验证。 |

## 现有文件格式（本项目）

- `diag_recording.h`：DLF 是逐条原始 LOG 记录直接拼接（`len:u16, code:u16, ts:u64, payload`）；
  QMDL 是同样的记录前面加 `0x10 0x00 len:u16` 再做 HDLC 转义 + CRC16 + `0x7E` 帧尾（`diag_rec_frame`）。
  两者都没有文件头、没有扩展区，只能装「LOG 包」。
- 已有位置旁路：DT 任务的 GPX 由任务起止管理（`TaskLocationCapture`、`RecordingLocationSidecar`），
  分卷会话里 `part-000001.<fmt>.gpx`、`manifest.json` 的 `location_scope=session`；
  另外 `record-index.bin` 给每条原始记录存了墙钟与单调时钟，可与 GPX 的 `elapsed_realtime_ms` 对齐
  （`docs/PIONEER480-DCF-DT-CQT-STORAGE.md` §5、`docs/TASK-DATASET-IMPLEMENTATION-20261206.md`）。
- 对照：Pioneer 的 DCF 是带索引的数据集容器，有独立的 GPS decoded / indoor 分区和 GPS 事件入口
  （`docs/PIONEER480-DCF-DT-CQT-STORAGE.md` §2–3）。QMDL / DLF 没有这种分区，不能类比成「加一个 GPS 段」。

## 为什么不插合成包

1. **QXDM 的外接 GPS 不在 LOG 包里。** QXDM 把外接 GPS 接收机数据记为独立条目类型「GPS Reports（来源 GPS Receiver）」，
   与「Log Packets（来源 Phone）」并列，存在 ISF 里（QXDM Professional v5 用户手册表 3-1，搜索摘录）。
   QMDL / DLF 只装手机发出的 LOG 包，没有这种条目类型的位置。
2. **能被 QCAT 识别的 GPS LOG 码是基带 GNSS 引擎自己的报告，结构未公开且随版本变化。**
   最常用的是 `0x1476 GNSS Position Report`：QCAT 可对它做 Process 并导出 KML（zukgit 博客的 QCAT/QXDM 笔记）；
   日志里出现过 Version 18、24，SDX72 已是 Version 30（Kismet celldiag 文档）。
   公开的逆向结构（openpilot `qcomgpsd/structs.py`，MIT）里经纬度为弧度 double，且需要占位字段来对齐，
   说明各版本布局不同。要伪造它，必须猜中目标 QCAT 数据库支持的某个版本的完整字节布局；猜错会解码失败或解出错误位置。
3. **伪造的包会污染原始日志的可信度。** 原始 QMDL / DLF 的价值是「基带原样输出」，第三方工具、`record-index.bin`
   序号和分卷 manifest 都按此假设；插入应用生成的包，需要编造基带时间戳（ts:u64 是基带时钟），
   还会被当成基带 GNSS 结果（Position Source 字段只能填某个枚举，如 Externally Injected），
   与项目「不伪造位置」的原则（`docs/TASK-DATASET-IMPLEMENTATION-20261206.md`）冲突。
4. **其它候选也不更好。** `0x1384 CGPS PDSM External Status NMEA Report` 名义上携带 NMEA，但同样是私有结构、
   QCAT 是否用它画轨迹没有公开依据；老的 `LOG_GPS_C`（1X 基 + 0x14）属于 CDMA 时代，现行工具不保证解码。

## 建议方案

1. **保持 GPX 旁路（已实现，零风险）。** 导出完整任务包时 QMDL / DLF 与同名 GPX、`manifest.json`、`record-index.bin` 一起导出；
   后处理按时间对齐。可选的小改进（未做）：导出时在 `manifest.json` 写明对齐方法（GPX `elapsed_realtime_ms` ↔
   `record-index.bin` `mono_ms`，同 `clock_id`）。
2. **已采用：录制掩码加入 `0x1476`（真实基带日志，待真机验证）。** 在测试任务的 QMDL / DLF 录制里额外订阅
   `0x1476`，让基带 GNSS 引擎自己的定位报告进入文件，QCAT 打开即可出轨迹。`0x1477 / 0x1478` 不加（见下文）。
   前提与风险：
   - 只有基带 GNSS 引擎正在定位时才有有效报告（任务位置 feed 已在 DT 任务中请求 GPS，多数高通手机的 GNSS 跑在基带侧，但需逐机确认）；
   - DCI / diag-router 是否放行 GNSS 日志码未知，需要看 `mask accepted/rejected` 统计；
   - 无定位时基带也会输出「No Location Estimate」的空报告，或在 GNSS 时钟冻结时重复旧位置（Kismet 文档提到需要丢弃这类副本）；
   - 定位数据进入原始日志，导出时同样按敏感数据处理；
   - 日志量约 1 Hz，可忽略。
3. **不做：** 往 QMDL / DLF 写入应用合成的 GPS LOG 包；把 CQT 室内像素坐标写成经纬度。

## 实现（方案 2，2026-12-09 第二轮）

**加了哪些码**：只加 `0x1476 GNSS Position Report`。

| 码 | 名称 | 取舍 |
| --- | --- | --- |
| `0x1476` | GNSS Position Report | **加**。QCAT 对它做 Process 即导出 KML（zukgit QCAT 笔记）；含经纬度、海拔、速度、Position Source。约 1 Hz、几百字节。 |
| `0x1477` | GNSS GPS Measurement Report | 不加。逐卫星测量（伪距 / 载噪比），画轨迹不需要，体积随卫星数增长。 |
| `0x1478` | GNSS Clock Report | 不加。时钟偏差 / 漂移，画轨迹不需要。 |
| `0x1480 / 0x1756 / 0x1886` | GLONASS / 北斗 / Galileo 测量 | 不加，同 0x1477。 |
| `0x1370` | Converged GPS Position Report | 不加。老平台的位置报告，没找到 QCAT 用它画轨迹的公开依据；不确定就不加。 |

（码值以 openpilot `qcomgpsd/structs.py` 常量表与 qlogsort 的码表为准：`0x1477` 是 GPS 测量、`0x1478` 是时钟，第一轮文中「0x1477/0x1478 时钟与测量」顺序写反，已更正。）

**改在哪里**

- `networksurvey/src/main/cpp/root_diag.c` `k_qmdl_codes[]`：录制专用掩码追加 `0x1476`。该表只在 `qmdl_start()` 成功后由 `qmdl_request_mask(1)` → `qmdl_mask_worker` 下发；QMDL 与 DLF 走同一个 `qmdl_start()`（按扩展名区分 `.dlf`），所以两种格式都带它。实时采集的 `k_default_codes`、NR bootstrap、邻区探测、NR CA 状态码都不含它；停止录制时用同一表 `p_logcfg(..., 0, ...)` 撤销。
- 应用侧只有 `TaskRecordingFormat.Qmdl / Dlf` 有 `diagFormat`，`DiagRecordingPolicy.automaticRecordingFormat` 对「不录制 / CSV」返回 null，不会发 `Q` / `D` 命令，因此不录制和 CSV 任务的掩码不变。
- **过滤层**：写文件不经过白名单。`on_log()` 对每条 DCI 记录先 `qmdl_submit_sim()` 原样入录制队列，再交给实时解码；`handle_record()` 的 `switch` 对未知码走 `default`（只保存原始记录）。DLF / QMDL 写入（`diag_rec_append` / `diag_rec_frame`）也不看码值。因此 0x1476 只要基带下发就会写进文件。另把 0x1476 归到实时解码的低优先级队列（`diag_queue.c` `diag_code_priority`），它不解码，不占信令队列；这只影响实时解码，不影响录制。
- **真机确认用的计数**：`qmdl` 状态 JSON 新增 `gnss_position_records`（本次会话入队写文件的 0x1476 条数），随 `mask_accepted / mask_rejected` 一起进诊断日志（DiagJournal）。录制几分钟后为 0 表示基带没吐或 DCI 拒绝（看 `mask_rejected` 与日志里的 `QMDL code 0x1476 rejected`）。
- **定位引擎**：`TaskLocationCapture.start()` 在每个测试任务开始时启动 `RecordingLocationFeed`（DT 与 CQT 都会启动），按 `providerOrder` GPS → fused → network 取第一个可用 provider，1 秒间隔请求更新，任务结束才停。GPS provider 开着时就是在请求 GPS，没有改代码。若系统关了位置服务或 GPS provider 不可用而退到 fused / network，基带 GNSS 引擎可能不运行，0x1476 只会是「No Location Estimate」。未授予精确定位权限时 feed 不启动。
- **测试**：`networksurvey/src/test/cpp/diag_record_mask_test.c`（由 `extract_record_mask_test.py` 从生产源码抽取掩码表）验证 0x1476 只在录制掩码中且只出现一次、不在任何实时掩码中、没有加 0x1477 / 0x1478；已加入 CI 的 host C 测试与 `test_diag_host.sh`。`diag_queue_test.c` 验证 0x1476 为低优先级。Kotlin `TaskRecordingFormatTest.onlyQmdlAndDlfOpenTheRecordingThatRequestsGnssPosition` 验证只有 QMDL / DLF 会打开原生录制。

**待真机确认**

1. 该机型的基带是否输出 0x1476（GNSS 引擎在 MPSS 侧时才会有；`gnss_position_records` > 0）。
2. DCI / diag-router 是否接受该码（`mask_rejected`）。
3. QCAT 打开录下的 QMDL / DLF 能否对 0x1476 Process 出 KML 轨迹；DLF 能否被所用 QCAT 版本识别同 QMDL。
4. 首次定位前与室内无定位时的空报告、GNSS 时钟冻结时重复的旧位置，QCAT 轨迹是否需要人工剔除。

## 来源

- 本项目：`networksurvey/src/main/cpp/diag_recording.h`（`diag_rec_frame`、`diag_rec_append`）、
  `ui/rootdiag/RecordingLocationSidecar.kt`、`ui/rootdiag/RecordingLocationFeed.kt`、`ui/rootdiag/SegmentedRecordingFiles.kt`、
  `docs/PIONEER480-DCF-DT-CQT-STORAGE.md`、`docs/TASK-DATASET-IMPLEMENTATION-20261206.md`。
- Kismet「Cell: Qualcomm DIAG」：<https://kismetwireless.net/docs/readme/datasources/cell-diag/>（默认掩码含 GNSS `0x1476`；SDX72 为 version 30；冻结 GNSS 时钟的重复位置需丢弃）。
- openpilot `qcomgpsd/structs.py`（MIT）：<https://github.com/commaai/openpilot/blob/master/openpilot/system/qcomgpsd/structs.py>（`LOG_GNSS_POSITION_REPORT = 0x1476`，经纬度弧度，结构需对齐占位）。仅作结构参考，未复制代码。
- zukgit「QCAT 工具使用」：<https://zukgit.github.io/2021/09/02/QCAT_%E5%B7%A5%E5%85%B7%E4%BD%BF%E7%94%A8.html>（QCAT 处理 0x1476 导出 KML；Version 18 样例，Position Source 含 Externally Injected）。
- qlogsort `q2xdmsort2` 码表：<https://github.com/crs-chin/qlogsort/blob/master/q2xdmsort2>（`1476 GNSS Position Report`、`1477 GNSS GPS Measurement Report`、`1370 Converged GPS Position Report`）。
- QXDM Professional v5 用户手册表 3-1「Item types」（GPS Reports 来源 GPS Receiver，与 Log Packets 分开），仅见搜索摘录，未打开原文。
