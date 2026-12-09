# 经纬度能否写进 QMDL / DLF / CSV（#108 调研）

日期：2026-12-09。范围：测试任务录制格式改为「不录制 / CSV / QMDL / DLF」之后，
用户问经纬度能否直接写进三种文件。CSV 已实现；QMDL / DLF 只调研，本文不含代码改动。

## 结论

| 格式 | 结论 | 做法 |
| --- | --- | --- |
| CSV | 已实现 | 每行固定 `Latitude, Longitude, Altitude_m, Accuracy_m, Speed_mps` 五列（紧跟 Timestamp）。来源是任务位置 feed（`TaskLocationCapture` → `RecordingLocationFeed`，GPS → fused → network），同 `android_map_sample` 的门限：定位不超过 10 秒、精度不差于 100 米，否则留空，不伪造。 |
| QMDL / DLF | **不建议往文件里插合成 GPS 包** | 继续用已有的同会话 GPX 旁路（`part-000001.qmdl.gpx` / `task-<id>.gpx`）；如要让 QCAT 直接出轨迹，下一步可选「把基带自己的 GNSS 日志 0x1476 加进录制掩码」，属于真实基带日志，不是伪造包，需真机验证。 |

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
2. **可选：录制掩码加入 `0x1476`（真实基带日志，需真机验证后再做）。** 在 DT 任务的 QMDL / DLF 录制里额外订阅
   `0x1476`（可再加 `0x1477/0x1478` 时钟与测量），让基带 GNSS 引擎自己的定位报告进入文件，QCAT 打开即可出轨迹。
   前提与风险：
   - 只有基带 GNSS 引擎正在定位时才有有效报告（任务位置 feed 已在 DT 任务中请求 GPS，多数高通手机的 GNSS 跑在基带侧，但需逐机确认）；
   - DCI / diag-router 是否放行 GNSS 日志码未知，需要看 `mask accepted/rejected` 统计；
   - 无定位时基带也会输出「No Location Estimate」的空报告，或在 GNSS 时钟冻结时重复旧位置（Kismet 文档提到需要丢弃这类副本）；
   - 定位数据进入原始日志，导出时同样按敏感数据处理；
   - 日志量约 1 Hz，可忽略。
3. **不做：** 往 QMDL / DLF 写入应用合成的 GPS LOG 包；把 CQT 室内像素坐标写成经纬度。

## 来源

- 本项目：`networksurvey/src/main/cpp/diag_recording.h`（`diag_rec_frame`、`diag_rec_append`）、
  `ui/rootdiag/RecordingLocationSidecar.kt`、`ui/rootdiag/RecordingLocationFeed.kt`、`ui/rootdiag/SegmentedRecordingFiles.kt`、
  `docs/PIONEER480-DCF-DT-CQT-STORAGE.md`、`docs/TASK-DATASET-IMPLEMENTATION-20261206.md`。
- Kismet「Cell: Qualcomm DIAG」：<https://kismetwireless.net/docs/readme/datasources/cell-diag/>（默认掩码含 GNSS `0x1476`；SDX72 为 version 30；冻结 GNSS 时钟的重复位置需丢弃）。
- openpilot `qcomgpsd/structs.py`（MIT）：<https://github.com/commaai/openpilot/blob/master/openpilot/system/qcomgpsd/structs.py>（`LOG_GNSS_POSITION_REPORT = 0x1476`，经纬度弧度，结构需对齐占位）。仅作结构参考，未复制代码。
- zukgit「QCAT 工具使用」：<https://zukgit.github.io/2021/09/02/QCAT_%E5%B7%A5%E5%85%B7%E4%BD%BF%E7%94%A8.html>（QCAT 处理 0x1476 导出 KML；Version 18 样例，Position Source 含 Externally Injected）。
- QXDM Professional v5 用户手册表 3-1「Item types」（GPS Reports 来源 GPS Receiver，与 Log Packets 分开），仅见搜索摘录，未打开原文。
