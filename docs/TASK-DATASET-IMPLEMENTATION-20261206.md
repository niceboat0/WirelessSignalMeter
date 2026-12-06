# 完整任务数据集实现

日期：2026-12-06。工作区：`D:/wsm-b184b126-wt`。
在原有测试计划、QMDL/DLF 分卷和 Grant/s 改动上补齐，未引入 Pioneer 私有库或 DCF 格式。

## 已接入

- 任务开始创建 `noBackupFilesDir/task-data/<task_id>`。DIAG 公开解码记录按原始接收顺序追加，
  独立于页面 4,000 条信令缓存和 400 条诊断缓存。进程重建生成新的 archive session，不续写断尾。
- 原始 PDU、私有解码树和诊断身份字段沿用现有脱敏边界，不写入结构化流；
  用户选择录制的 QMDL/DLF 仍可能含完整原始信令，需要按敏感数据保管。
- 保存源 `sim`、Android 真实订阅、当前显示选卡、collector run、subscription epoch、接收墙钟和单调时钟。
  未知来源保留未知，不拿显示选卡补造来源。
- Android 小区批次直接从 SurveyRecordProcessor 归档，不依赖 DIAG。任务持有已有蜂窝采集服务的消费者，
  取得定位权限时保持 location 前台服务；结束后释放，不新建通知 ID。没有定位权限仍归档小区参数，
  坐标字段留空而不伪造位置。
- DIAG 归档使用最多 64 行、合计 8 MiB 的有界后台队列。每行最多 1.2 MB；
  拒收、写入失败、未落盘数量及关闭状态写入独立 health 文件。停止走队列外标志，避免满队列死锁。
- DT GPX 和 CQT 打点直接由任务起止管理，`needLog=false` 也会保存。QMDL 的停止、失败或切卷不结束位置档案。
- CQT 点下、撤销和底图/楼层变更使用追加式 journal；结束时原子生成兼容 JSON 快照。
  记录 floor ID、版本、楼宇、楼层、米/像素和底图内容；图片按 SHA-256 保留，切换不覆盖旧图片。
  打点、撤销和图片处理在 IO 线程执行。可从完整 journal 行重建，忽略未完成尾行。
- 测试计划保存分卷大小和时长；开始对话框可只覆盖本次名称、循环、DT/CQT、录制和分卷，模板不变。
- 同一录制线程支持大小、时长和手动切卷，保持 DIAG 客户端及实时订阅。没有数据时不产生定时空卷，
  在下一条完整记录到达时切换。默认 128 MiB，时长默认关闭。
- 原始记录另存 `record-index.bin`，保存每条记录的来源 DIAG SIM、卷号、字节偏移、序号和接收时间。
  使用批量缓冲，未知 SIM=0。QMDL/DLF 文件本体格式保持兼容。
- “测试任务”回放菜单提供完整任务包导出、导入、回放。
  导出包含所有任务事件、全部已存地图样本、执行快照/逐次结果、结构化记录、定位/室内数据和同任务原始卷。
  数据库导出使用游标/分页，不受页面历史窗口限制；计划中的账号、密码、服务器地址及路径不导出。
- 包内 manifest 带格式版本、相对路径、长度和 SHA-256。导入验证归属、路径、重复项、大小和摘要，
  只写临时目录，不覆盖现有任务数据库；限制 20,000 个文件、16 GiB 总内容，并单独限制 JSON 元数据/底图大小。
- 回放建立独立的临时 SQLite 时间索引，信令、事件和参数按页读取。参数页取时间游标之前的最新观测，
  不把未来记录当成当前值。保留各源时间信息，优先同 clock 域的单调时钟对齐。
- DT 轨迹与 CQT journal 都进入索引。回放可读测试结果、逐条数据、底图和人工打点，
  并把选中的时间同步到道路地图。导入包的事件使用现有地图事件关联逻辑，不创造模糊 SIM 归属。

## 格式

```text
task.json
dataset.json
events.jsonl
map_samples.jsonl
execution.json                       # 有执行计划时
task-data/
  diagnostics-<archive_session>.jsonl
  archive-<archive_session>.json      # health / 缺口 / error
  location/<位置会话>/
    task-<task_id>.gpx                # DT
    task-<task_id>.cqt.jsonl          # CQT journal
    task-<task_id>.cqt.json           # 兼容快照
    task-<task_id>.cqt-plan           # 当前底图，可能不存在
    floor-<SHA256>.cqt-plan           # 各历史图片
raw/qmdl/sessions/<session>/
  session.json
  segments.jsonl
  manifest.json
  recording-policy.bin
  record-index.bin
  part-000001.qmdl                   # 或 dlf
  part-000002.qmdl
manifest.json                        # 包级版本/文件摘要
```

`record-index.bin` 每项 48 字节，小端：
`sequence:u64, offset:u64, wall_ms:i64, mono_ms:i64, segment:u32, size:u32, sim:u32, reserved:u32`。
索引可能在崩溃时领先于数据刷盘，离线读取必须同时检查对应卷实际长度及卷清单确认范围，不能仅凭索引声称记录完整。
新包可供自行开发的离线工具读取，不宣称可被 Pioneer/鼎利桌面软件直接打开。
Android 的单小区来源记录在结构化流中以 `android_map_sample` 表示。

## 验证与限制

已加入归档队列溢出/失败停止、隐私脱敏、超过旧窗口的事件导出、任务隔离、无原始录制的 CQT、
打点撤销/尾行恢复、ZIP 路径/摘要校验、索引分页、GPX/CQT 时间游标及原生时间/手动切卷和 SIM 索引测试。
最终执行结果见本次交付记录。

最终全量 JVM/Robolectric：92 个测试类、923 项，0 失败、0 错误、0 跳过，
包括旧 CQT 快照兼容回归。
原生录制核心五组测试（含时长/手动切卷/SIM 索引）、生产录制线程三组测试、
DIAG 队列/生产 DCI 与 worker 隔离回归均通过；Android arm64 helper 编译通过。
最终 R8 DEX 检查：54,179 个方法，最大 5,426 code units。

- 当前没有连接真机或可用 AVD，尚未验证厂商后台限制、真机长时写入、CQT 页面手势或地图渲染。
- 无定位权限/设备不提供定位时保留任务和可获得的无线数据，不伪造经纬度。
- 新增结构化记录只能覆盖安装此版本之后实际采到的数据，不能恢复旧环形缓存已经丢弃的历史。
- 本轮统一回放读取本项目结构化数据；保留原始卷供离线分析，并没有声称在手机上重解码任意 QMDL 或私有 DCF。
- 断电或强制杀进程仍可能丢失内存队列和尚未刷盘的尾部；health 状态不完整时按中断处理。
- 地图展示仍采用有界视图，整包导出不受其限制；数据分页回放能继续向后查看。
