# 无线无忧更新记录

## 未发布

- 修复 NR CA（例如 n41 + n41 + n28）时频段只显示主载波、载波表不出现的问题（#130）。骁龙 8 Gen 3（SM8650）等基带上报的 NR RRC 配置 0xB825 是 v3.6、CA 状态 0xB9A7 是 v3.1：此前 v3.6 一律被标为「推测」而不进入载波表，v3.1 被当作未知版本丢弃，所以只能显示主载波。现在 v3.6 在每个载波的 PCI、SSB 频点、频段、带宽都通过合理性检查（且频点能唯一确定的频段必须与上报一致）时才视为可信，任一载波不合理整包仍按推测处理；v3.1 与 v3.2 同布局。用户日志里的真实样本与同一小区的 B97F / MIB / SIB1 交叉核对一致。信号页摘要条和「小区参数」的频段改为列出全部分量载波（同频段的两个载波分别列出，如「n41+n41+n28」），带宽显示各载波之和；有载波未上报带宽时只显示主载波带宽并标注「PCC」，不凑合计。诊断导出新增 root_b825_config 记录（版本、是否推测、各载波频段 / 带宽、载波表行数）便于排查。注意：采集开始前已建立、期间没有重配置的连接拿不到 0xB825，此时仍只能显示主载波；频点 524001–537999 同属 n7 / n41，没有明确频段来源时仍显示「-」。
- 诊断日志导出脱敏补漏：SIP 记录的 src_ip / dst_ip 及其它 IP 地址字段（含 IPv6，按字段名和取值两道判断）一律删除，本机已有的旧诊断记录在导出时按新规则重新脱敏；导出中的任务名和测试计划名改为 task-1 / plan-1 这样的编号（任务 ID 不变）；「包含测量原始样本」选项注明为未脱敏的原始字节、仅自留。
- 信令页能解开旗舰机的大终端能力：UECapabilityInformation 里的 UE-NR / UE-MRDC / UE-EUTRA 能力容器以前超过 8 KB 就只显示「<N 字节>」，超过 16 KB（ASN.1 分段长度）还会让整条消息报「解码出错」；现在 64 KB 以内都按字段展开，超过 64 KB 显示大小后跳过、不影响后面字段，同样修了超过 8 KB 的扩展字段。截断或长度非法的消息只报错，不会读越界。
- 内部：新增峰值速率计算（38.306 §4.1.2 的 NR 公式、36.213 TBS 表的 LTE 逐子帧累加）和国内频段默认帧型（n41 DDDDDDDSUU 6:4:4，n78 / n79 DDDSUDDSUU 10:2:2，n28 FDD），同时给出未折算值和按帧型折算值，为后续「终端能力」页面做准备，暂无界面。
- 新增界面样式系统：设置 → 外观可在「标准 / 工程表格 / 仪表盘 / 户外高对比 / 极简」五种样式间切换并实时预览，卡片边距、圆角、行高、字号、分隔线等尺寸统一由样式决定。旧设置自动迁移：经典 → 标准，紧凑 → 工程表格，极简 → 重做后的极简。
- 外观页的界面样式选择改为紧凑单行（名称 · 一句话说明 · 单选），不再为每种样式单独画大预览；所选样式直接体现在顶部「主题预览」的信号页中（摘要条 + 4 个主读数），标题显示当前样式名。
- 信号页重排：顶部两行摘要条取代运营商大图标卡（运营商 · 制式 · 频段 · 带宽 · RRC · SIM / PCI · 频点 · 站号 · TAC）；主读数改为 4×2 指标网格，CQI / Rank / MCS / BLER 与调度卡同源；LTE 与 NR 载波合并为一张载波表；射频、广播与接入、功率与 MAC、调制占比等区块可折叠。无 root 时的系统 API 回落页使用同一套组件。
- 信令页每条消息改为一行（时间 | 制式 | 方向 | 消息名），点开看详情。
- 测速页和测试计划执行卡显示精简信号条（制式 · 频段 · PCI | RSRP / SINR / CQI / MCS），仅在 DIAG 有实时服务小区时出现；测试计划的「开始测试」移到顶栏。
- 工具页入口显示状态副标题：信令显示 DIAG 运行中和录制大小，测试计划显示执行进度，测速显示进行中或上次结果；拿不到状态时不显示。
- 基站地图信号卡、数据管理、设置页与工具页改用统一的样式卡片和分隔线。
- 测速改为后台执行（#117）：开始测速后可离开测速页、切到信号页查看 MCS 等物理层参数，或把 App 切到后台，测速都不会中断。测速期间通知栏显示进度和当前速率，可直接「停止测速」；回到测速页会接着显示实时速率、曲线和本次使用的参数。同一时间只运行一个测速，测速与测试计划互斥。
- 移除对已下线 HTTP 服务（47.108.209.162 / rsrp.cn:9000）的全部依赖：更新检测的 HTTP 备用地址、测速节点在线拉取、日志上传，以及对应的明文流量白名单。测速功能保留，可继续手动输入或使用已保存的服务器。
- 清理上游 Network Survey 遗留的不可达页面：蜂窝计算器、Survey Monitor、OUI 查询页、PLMN 查询页、Wi-Fi 频谱、旧版设置 / 塔图设置 / 运营商配色页，以及 networksurvey.app 观察列表深链。
- 继续清理界面中无法打开的页面：Wi-Fi 列表、蓝牙列表、GNSS 页面，以及只能从它们进入的 Wi-Fi / 蓝牙详情、SSID 排除列表、观察列表管理页和观察列表导入确认。同时移除只有这些页面使用的 OUI / 蓝牙厂商查询数据和旧仪表盘组件。后台 Wi-Fi / 蓝牙 / GNSS / 蜂窝记录、CSV 文件和 CDR 版本不受影响；点击观察列表通知仍会打开观察记录。
- 清理剩余的无用代码和资源：旧侧边栏、未使用的对话框和组件、无人触发的电池优化提示、已无作用的 OUI 查询开关（含 MDM 配置项 oui_lookup_enabled）和其它无界面的设置项、未使用的 NS 基站服务客户端，以及不再使用的 Retrofit、Vico、ZXing、Flexbox 等依赖。功能不变。
- 信令页分开显示「信令」和「事件」。过程事件覆盖切换、Attach / TAU / 5GS 注册、PRACH 与 RRC 接入，以及由 SIP 推导的呼叫建立、释放和掉话。单条 RRC Complete 不是切换成功，也不计算切换成功率。
- 基带上报的硬件事件（无服务、无线链路失败、切换失败、异系统重定向、SCG / MCG 失败等 24 类）不再直接显示英文原名：改用中文标题，按服务 / 链路 / 切换 / 重定向 / 重选 / SCG 分组，并附证据级说明——它是基带上报而非空口消息，不计入过程成功率；「结束」上报只说明源侧流程结束，不证明目标网络已接入；无服务是基带状态，SCG 失败不等于 RRC 掉线。原始英文名仍保留在记录里便于导出。事件与相邻 RRC 消息改为按时间窗关联并标注「仅时间相邻」，不再继承对端 cause 与事务号。
- 新增「门限时段」事件：持续低速率、持续弱覆盖、持续高 BLER 不再是转瞬即逝的数字，而是带起止时刻的时段记录，进入信令事件列表、任务事件库和地图打点。首批三条规则为 NR PDCP 下行速率低于 1 Mbps、服务小区 RSRP 低于 -110 dBm（NR / LTE 分开判定）、NR PDSCH 载波 0 的 BLER 达到 10%。判定只用上报到的样本：样本缺失或分母不足视为无观测、不按零处理；连续达标足够时长且样本足够密才开段，恢复需持续足够时长才关段，样本中断则按「样本中断」结束并停在最后一个有效样本。每条记录都附带证据级说明（可能只是无业务、弱 RSRP 只代表服务小区、高 BLER 只统计载波 0），门限为本地默认值而非运营商规范。该事件是观测，不是过程成功率或掉话计数。
- 门限时段事件只在 QMDL / DLF 录制期间判定和显示，停止录制后清空未完成的门限状态。
- 未知测量报告显示为带测量编号的「事件未知」，不再只显示 MR 编号。
- Grant/s 没有有效调度观测时显示 `-`。
- 信号页新增「测量候选」清单：解析 NR 测量候选码 0xB96D 的 v3.5 单候选格式，显示基带准备测量的 SSB 频点与 PCI。只解已用两个独立锚点证实过的字段（同一次抓包里两条记录分别给出 633984 / 627264 两个已知载波频点，且都给出两载波共用的 PCI 899）；其余长度与其余 6 个邻区探测码（0xB119 / 0xB123 / 0xB96E / 0xB96F / 0xB970 / 0xB992）仍只保留原始样本与布局记录，未定标就不出数。候选清单只有小区标识、没有测量值，且包含服务载波本身，因此单独成卡并注明「不等于邻区列表」。
- 补上会话与承载的拒绝结果：5GSM 建立拒绝（0xC3）、修改拒绝（0xCA），以及 LTE ESM 默认 / 专用承载激活拒绝（0xC3 / 0xC7）以前被直接丢弃，现在会生成带 cause 的拒绝事件进入事件列表与任务事件库。建立拒绝会清掉该 PSI / EBI 上残留的会话记录，修改拒绝保留原会话。释放事件补上了消息里的 cause：cause 36（常规去激活）按正常释放显示，其它 cause 标为「异常释放」，无 cause 则明确不分类；异常释放不等于掉话，也不计入任何掉线率。
- 提高测量报告（MR）触发事件的命名率与诚实度。真机数据显示无名 MR 中约 85% 是采集器中途重启后测量配置状态（measId→事件链接）随进程清零，而运行中的 RRC 连接不会重发配置（导出里 elapsed 单调、clock 不变但状态消失即子进程重启）；现在这类 MR 会标注「配置未见于本采集会话（在启动或重启前下发）」，不再默默显示裸的 MR 编号。其次，rrcSetup / rrcConnectionSetup 时清空对应制式的测量配置状态与短去重环——新连接的 MeasConfig 为空是协议语义，此前的残留状态理论上可能给新连接的 MR 标上上一连接的旧事件名。此外 reportType 的 reportCGI / reportSFTD / reportStrongestCells 分支现在会作为配置名被捕获（此前该类配置显示为「MeasConfig ?」、其触发的 MR 无名，占无名 MR 的约 15%，多为 ANR 的 CGI 上报）；修复用同一抓包内 6 条真实 NR 重配置 PDU 前后解码做了逐字节对比，输出完全一致。
- 测试任务可录制 CSV：新建测试任务和测试计划不再有「录制空口」开关，改为直接选录制格式「不录制 / CSV / QMDL / DLF」。选 CSV 时可设置采集字段（小区参数、物理层调度、各层吞吐率）与频率（默认每 1 秒一行，可选 0.5 / 1 / 2 / 5 秒或自定义 0.1–3600 秒）。任务开始即写入，结束时自动停止并关闭文件；CSV 与任务的 QMDL / DLF 放在同一录制目录，按 `<任务 ID>.csv` 命名，随「导出完整任务包」一起导出，不再弹出保存位置。每行依次为本地 ISO 8601 时间（含毫秒）、纬度、经度（WGS84）、海拔、精度、速度和所选字段；定位超过 10 秒或精度差于 100 米时经纬度留空，缺值留空，调度字段取主载波 CC 0。已保存的测试计划自动沿用原来的录制设置（原来不录制的仍不录制，原 QMDL / DLF 不变）。信号页不再显示 CSV 采集卡片。
- 测试任务录制 QMDL / DLF 时，向基带额外订阅 GNSS 定位报告 0x1476（GNSS Position Report）。这是基带定位引擎自己的输出，不是应用合成的包；录制期间任务会请求 GPS 定位（GPS 优先），基带出定位结果后，用 QCAT 打开 QMDL / DLF 即可直接处理出轨迹（KML）。不录制和 CSV 任务的订阅不变。没有定位时基带只输出「No Location Estimate」空报告；部分机型可能不输出或拒绝该日志码（导出诊断日志中 qmdl 状态的 mask_rejected 与新增的 gnss_position_records 计数可用于确认）。原有的同名 GPX 旁路保留。
- 双卡机录制 QMDL / DLF 只保留 Android 默认数据卡的记录：只丢明确属于另一张卡的记录，未带卡标签的全局记录（例如可能不带订阅头的 GNSS 0x1476）照常写入、索引卡号记为 0。默认数据卡对应的基带订阅最多等 5 秒；DIAG 不带卡标签、默认数据卡未知、或查卡映射失败 / 超时时不再无限等待，改为不过滤开录（写全部卡），录制状态和诊断日志提示「未能确定默认数据卡，本次录制包含所有卡」。查卡映射（root 程序）移到后台 IO 协程异步执行并缓存，不再在读 DIAG 输出的循环里同步运行，避免期间丢包。卡映射未确认时，任务事件和诊断归档全部保留，不再丢弃带卡标签的记录。单卡机不过滤。
- 基站地图自动打点：DIAG 采集运行时，写入库的打点改用 DIAG 解析的服务小区数据（与信号页 DIAG 模式同源）；DIAG 数据超过 3 秒未更新时该点回退为 Android 数据，备注标明「DIAG 超过 3 秒未更新」；非 DIAG 模式使用 Android 数据。每个打点的备注写明来源（DIAG / Android）。0.5 秒打点改为按时间节流并去重，样本没有更新时不再重复写入同一数据。地图信号卡显示当前数据来源。修复每次进入地图页都会重置打点状态、丢弃在途样本的问题。
- 录制过程中每 10 秒检查一次录制目录的剩余空间，低于 500 MB 时自动停止录制，已录数据保留；录制状态和任务结果提示「剩余空间不足 500 MB，已自动停止录制」，诊断日志记录 recording_low_space。
- 长时间录制不再被固定时限打断：测试计划的唤醒锁由一次性 5 小时改为 1 小时租约、每 30 分钟续期，测试结束时释放。Android 14 及以上测试计划前台服务改用 specialUse 类型（与 DIAG 采集服务一致），不受 Android 15 对 dataSync 类型每 24 小时 6 小时的限制；Android 11–13 仍用 dataSync，这些版本没有该时限。
- 未授予悬浮窗权限时也能开始测试 / 录制：不再拦截，只提示一次，改由通知栏和应用内状态控制。不在测试计划中的录制（手动录制）通知栏新增「停止录制」按钮。
- 没有测试任务时的手动录制改为真正的任务记录：每次录制生成独立 ID 的「手动录制 QMDL/DLF 时间」记录，结束录制即收尾，可在数据管理中查看、导出和删除；它不会成为当前测试任务（不触发地图打点、CSV 等）。应用异常退出时，未结束的手动录制在下次启动时自动收尾，不会被当成进行中的任务恢复。旧版本以 manual-recording 名义保存的录制不会自动迁移。
- 录制会话描述文件（session.json）升到 version 2，并写明 `sim_encoding: subscription_1based`（索引卡号 0 = 未标记，1 / 2 = 基带订阅）；manifest 同步标注。CU 导出兼容旧录制：旧版本录制（索引里 0 / 1 表示卡 1 / 卡 2、2 表示未标记）在列出卡号和按卡导出时自动换算，不会再标错卡。
- 录制队列丢包（dropped_records）显示到录制状态、悬浮窗和应用内任务面板。没有 Root DIAG 时，开始测试对话框默认选 CSV。测试计划不再强校验已废弃的分卷大小和时长字段。清理无用代码和资源：未使用的 SurveyTaskBar、RecordingChoice，以及 road_*、tool_road_coverage_title、tool_data_replay_title、diag_overlay_need_permission / show_* 等字符串；「数据管理」「分卷」、悬浮窗「停止」等硬编码中文补上英文资源。
- 修复部分高通机型（如 realme GT RMX2202）在 LTE 连接态下信号页物理层参数消失、回落到 Android 数据的问题（#119）。原因是连接态唯一的服务小区测量来源 0xB193 在这类基带上是 v48/v50 子包，其字段偏移尚未定标，每个小区都被物理范围检查丢弃；空闲态的 0xB17F 只在飞行模式开关后、RRC 建立前的几秒内上报，所以表现为“开关飞行模式后约 10 秒正常，随后消失”。现在连接态改用与 MobileInsight v4 定义交叉核对的 0xB179 服务小区滤波 RSRP / RSRQ 作为后备（仅使用载波索引为 0 且 PCI / EARFCN 与已知服务小区匹配的包；B193 / B17F 有 2 秒内的新读数时仍以它们为准）。未经核实的 v56 不用于服务信号；B179 没有 RSSI / SINR 时清空旧读数。此字段尚未用该设备的原始 B179 帧直接验证。B193 v48/v50 首帧会以完整字节写入诊断导出，供后续定标。

- 设置 › 诊断 新增「高通 USB DIAG 口」开关（#113）：root 下一键执行 `setprop sys.usb.config diag,serial_cdev,rmnet,adb`（设备不接受时改用 `diag,adb`），并读 `sys.usb.state` 确认，供电脑 QXDM 连接；关闭时恢复开启前的 USB 配置。开启期间 App 暂停自身 DIAG 采集，关闭后自动恢复。非高通或无 root 时给出提示。
- DIAG 自动恢复不再自动重启 diag-router（「重启基带」）：采集无数据时只在进程内重建 DCI 客户端并重发掩码，重建失败才重启采集进程。重启改为 设置 › 诊断 里的「重启基带」按钮，确认后以 root 执行原先自动恢复使用的 `setprop ctl.restart` 命令。
- 返回键确认退出（#138）：在首页（信号 / 工具 / 设置的根页面）按返回会先提示「再按一次返回键确认退出」，2 秒内再按一次弹出「退出无线无忧？」对话框，并列出正在运行的 DIAG 采集、录制、测试计划、测速和文件记录。「退出」依次停止测试计划和测速、收尾录制（已录数据保留）、暂停 DIAG 采集，再停止所有前台服务（各服务释放唤醒锁）并移除任务；「后台运行」把应用退到后台，任务照常运行；「取消」留在当前页。没有运行中的任务时也会弹出对话框。子页面的返回行为不变。可在 设置 › 常用 › 返回时确认退出 关闭（默认开启），关闭后按系统默认行为退到后台。

## 1.2.0 · 2026-11-17

- 加入 Root DIAG 信令详情和 QMDL 录制、导出功能。滚动浏览信令历史时停止自动跟随。
- 完善 LTE / NR 服务小区和邻区的测量显示。邻区按 RSRP 排序，信号柱颜色可在设置中调整。
- 区分注册 PLMN 和小区广播 PLMN，改善共建共享小区的运营商显示。无 Root 模式可查看双工和上下行参考频点及频率。
- 5G 带宽有有效值时显示。诊断日志可导出 Android 上报的带宽数据。
- 基站工参可按基站 ID 搜索。地图以不同颜色标出服务小区和实测邻区的连线。

以下为上游 Network Survey 的历史更新记录，链接指向上游版本。

## [1.58](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.58) - Unreleased

**NEW FEATURES**
* Add a Slovak translation, contributed through Weblate. (Thanks Pa Di)
* Add a Romanian translation, contributed through Weblate. (Thanks Laur Ioniță)
* Add the AGC (Automatic Gain Control) column to the GNSS Status UI.
* Log MMS events (INCOMING_MMS and OUTGOING_MMS) in the CDR file. CDR variant only.
* Log and stream `gnssAge` and `networkAge` on device status records, the age of the extra GNSS and network provider fixes reported when the location provider is set to "All". Without an age, a receiver that had stopped producing fixes looked identical to one still working. Device status CSV version is now 0.6.0. (NS Messaging API 2.6.0)
* Log and stream `mockLocation` on device status records, reporting that the location came from a mock location provider. It is only ever sent when the location really was mocked. (NS Messaging API 2.6.0)
* Populate `usedInSolution` on GNSS records, in the CSV file, the GeoPackage file, and the MQTT and gRPC streams. Android reports which satellites went into the position solution on the GNSS status rather than on the raw measurements the records are built from, so the app now tracks both and joins them. A satellite the status did not mention is left empty rather than reported as unused. GNSS CSV version is now 0.4.0.

**IMPROVEMENTS**
* Report `locationAge` on every Android version. The age was previously only measured on Android 13 and newer. This affects every record type.
* Drop the unused RECEIVE_SMS permission from the CDR variant. SMS events have been captured through the message store (READ_SMS) since 1.29, so the broadcast permission was never needed.

**BUG FIXES**
* Fix the tower map issuing queries when the map bounds are not usable, which could return no towers on the first load.

## [1.57](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.57) - 2026-08-03

**BUG FIXES**
* Show the 5G NSA secondary cell (the NR cell carrying your 5G data) in its own "NR Secondary Cell Details" card instead of the NR Neighbors table, where it was indistinguishable from a real neighbor. [#136](https://github.com/christianrowlands/android-network-survey/issues/136)
* Fix the Streaming Queue Limit setting ignoring an explicit `0`. A value of `0` now means disabled (unbounded queue) as the setting description states, instead of being silently clamped up to the default.
* Fix Bluetooth and Wi-Fi list rows collapsing or truncating text at large font and display sizes. Long company and device names now ellipsize, and the Wi-Fi vendor label wraps below the BSSID.
* Fix the Provider Colors screen showing stale color overrides after colors were edited from the tower map.
* Fix NS Analytics uploads stalling behind a batch that the server permanently rejects. Records past the retry cap are purged, and a retry only counts against the cap on a definitive server rejection, so outages, recoverable authorization states, and rate limiting can never cause records to be dropped.

**NEW FEATURES**
* Log and stream a new `connectionStatus` field on LTE and NR records (NS Messaging API 2.5.0), identifying the device's connection to each cell (`PRIMARY_SERVING`, `SECONDARY_SERVING`, `NEIGHBOR`). This lets downstream consumers tell the 5G NSA data leg apart from neighbor cells. In the CSV logs an unreported status is written as an empty cell (unlike the older `lteBandwidth` column, which writes the literal `UNKNOWN`; that column keeps its historical behavior).
* Log and stream a new `cellBandwidthsKhz` field on LTE and NR records: the per-carrier bandwidths of the device's data connection at scan time, populated on actively used cells only. Two or more entries means carrier aggregation was active. In the CSV and GeoPackage logs the value is semicolon-joined kHz values (e.g. `20000;10000`). The LTE CSV version is now 0.6.0 and the NR CSV version is 0.5.0.
* Redesign the cellular Network Technology card. It now leads with the technology actually in use (for example "NR · Standalone" or "LTE + NR · NSA", distinguishing 5G Standalone from Non-Standalone), with always-visible Voice, Data, and Branding pills, and shows carrier aggregation as per-carrier bandwidth chips with an aggregate summary.
* Add networks to the Wi-Fi Watchlist directly from the Wi-Fi Network Details screen. The eye icon opens the Add to Watchlist sheet pre-filled with the network's SSID and BSSID, or jumps to the Watchlist screen if the network is already watched.
* Fill in the 5G NR band from the NARFCN when the device does not report one, and keep the NR Secondary Cell card visible with an Idle badge and a "last seen" time when the NR leg detaches. The idle card hides after two minutes or when the serving cell changes.

**IMPROVEMENTS**
* Redesign the SSID Exclusion List and Provider Colors screens to match the Watchlist UI, with bottom sheets in place of the add dialogs and a confirmation before removing an entry.
* Update the Bluetooth company identifiers and member UUIDs to the latest Bluetooth SIG data.
* Update Kotlin to 2.4.10, and update Compose, Hilt, gRPC, Firebase, MapLibre, and Vico to the latest versions.

## [1.56](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.56) - 2026-07-03

**BUG FIXES**
* Fix duplicate Mission IDs within a single survey session, where phone state records could be assigned an earlier Mission ID than the other records in the same session.

**NEW FEATURES**
* Add a Wi-Fi Watchlist. Save networks by SSID and/or BSSID, get alerted when a watched network is seen during a survey, and browse a history of past sightings with a per-sighting details screen showing the sighting locations on a map. 
* Import a watchlist from a shared link, with a confirmation preview that merges the imported networks into your existing list without deleting or overwriting anything.
* Stream the Wi-Fi Watchlist over MQTT. Publish a match event whenever a watched network is seen, plus the full watchlist as a snapshot on connect and on every change. A Watchlist stream toggle (on by default) lives in the Watchlist settings and can be controlled by MDM.
* Add a display filter to the Wi-Fi network list, with SSID/BSSID search and band selection opened from the app bar, and an "Excluded" tag on rows and groups for networks that are on the SSID Exclusion List.
* Display the timing advance (TA) for 5G NR.
* Add a Chinese (Simplified) translation. [#75](https://github.com/christianrowlands/android-network-survey/issues/75) (Thanks [zhengyang3552](https://github.com/zhengyang3552))

**IMPROVEMENTS**
* Default NS Analytics uploads to allowed unless explicitly blocked by MDM, with a clearer upload-status message when uploads are disabled by policy.
* Migrate all dialogs to a shared Jetpack Compose dialog system for a consistent look and feel, and consolidate the three sequential startup permission rationale dialogs into a single screen.

## [1.55](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.55) - 2026-06-03

**BUG FIXES**
* Fix ann error when a survey's CSV logging is toggled off before any record is written.

**NEW FEATURES**
* Roll the Mission ID per survey session instead of once per app lifetime, and surface it to users with a copyable Dashboard card (with help dialog) and a copyable Mission ID row on the Survey Monitor Status tab.
* Add a "Last Updated" filter to the tower map to hide towers older than 6mo / 1yr / 2yr / 5yr, applied server-side and persisted across launches. [#131](https://github.com/christianrowlands/android-network-survey/issues/131)
* Pause NS Analytics uploads when a workspace quota is exceeded, with an "uploads paused" notification and an in-app banner showing quota usage and a manage-subscription link.

**IMPROVEMENTS**
* Move the OpenCelliD/BeaconDB Upload card to the bottom of the Dashboard to avoid confusion between the NS Analytics and Upload Start buttons.

## [1.54](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.54) - 2026-05-15

**BUG FIXES**
* Fix CSV survey log files appending to the same file across logging toggle cycles instead of rotating.
* Fix a nav drawer resource-not-found crash by converting the remaining drawer PNG icons to vector drawables.
* Fix the tower map empty state when filtered to the serving cell only, showing "No serving cell tower found" and correctly flagging the empty result when there is no serving cell to look up.

**NEW FEATURES**
* Add a PLMN Lookup screen for searching MCC/MNC operators by identifier, MCC, MNC, country, brand, or operator, with sortable results, a details screen, and an info bottom sheet explaining PLMN, MCC/MNC, brand vs operator, and TADIG.
* Add an OUI Lookup screen for searching MAC address manufacturers.

**IMPROVEMENTS**
* Reorganize the navigation drawer into labeled "Streaming & Cloud", "Reference Tools", and "Help & Resources" sections.
* Bump targetSdkVersion and compileSdk to 37 (Android 17) and request ACCESS_LOCAL_NETWORK for the gRPC and MQTT connection workflows.

## [1.53](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.53) - 2026-04-27

**BUG FIXES**
* Fix a resource not found crash on certain devices by replacing additional PNG icons (bug, calculator) with vector drawables.

**NEW FEATURES**
* Redesign the Wi-Fi list and Wi-Fi Network Details UIs in Jetpack Compose. The list now defaults to grouping rows by SSID.
* Resolve manufacturer names for Wi-Fi BSSIDs and Bluetooth MAC addresses via an OUI lookup service. Adds a Bluetooth manufacturer card that reconciles Company ID, UUID vendor, and OUI sources, with a new "Network lookups" settings toggle (MDM-overridable) and an offline cache.
* Add long-press copy on the SSID and BSSID in the Wi-Fi list and Network Details UIs.

**IMPROVEMENTS**
* Replace the expandable help card on the gRPC Connection screen with an app bar help icon, matching the MQTT screen pattern.
* Tighten dashboard spacing and shorten the OpenCelliD/BeaconDB upload description.
* Switch the per-ABI versionCodeOverride to the F-Droid splitabi convention. [#127](https://github.com/christianrowlands/android-network-survey/issues/127)

## [1.52](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.52) - 2026-04-08

**BUG FIXES**
* Fix the MQTT dashboard toggle not showing the connecting status immediately when toggling the connection on.

**NEW FEATURES**
* Encrypt MQTT credentials and the OpenCelliD API key with the Android Keystore using AES-256-GCM, including a one-time migration of existing plain-text credentials to encrypted storage.
* Add a PLMN field to preserve MNC leading zeros across the app, including GeoPackage tables, CSV exports, protobuf messages, and the UI display.

**IMPROVEMENTS**
* Migrate the Dashboard from Fragment to Jetpack Compose with a full MVVM architecture using per-card StateFlows for efficient recomposition.
* Use string MCC/MNC across the app to preserve leading zeros, including the tower cache database, tower map API, and cell search.

## [1.51](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.51) - 2026-03-19

**BUG FIXES**
* Fix the uploaded records count in the upload progress status UI.
* Fix the JSON creation for the Bluetooth message by updating the protobuf to have UNKNOWN as the default value instead of PUBLIC.

**NEW FEATURES**
* Add an auto-upload setting for the OpenCelliD and BeaconDB survey along with an option to only auto-upload over wifi (to prevent cellular data use). [#112](https://github.com/christianrowlands/android-network-survey/issues/112)
* Add a user setting to disable the creation of cellular neighbor cell records, so only serving cell records are included in log files, MQTT/gRPC streaming, NS Analytics upload, and UI display. [#124](https://github.com/christianrowlands/android-network-survey/issues/124)
* Generate APKs per ABI to reduce the download size for each processor architecture. [#117](https://github.com/christianrowlands/android-network-survey/issues/117)
* Display a badge with the count of operators/providers on each tower in the tower map view. [#95](https://github.com/christianrowlands/android-network-survey/issues/95)

**IMPROVEMENTS**
* Rework the Location Card UI to be more compact. Teplace the card with a status row, with click-through for full location details. Also removed from the Cellular Details UI. [#61](https://github.com/christianrowlands/android-network-survey/issues/61)
* Migrate kapt to KSP, remove Jetifier, and clean up build warnings.
* Update to v3 of the Vico charts library.
* Upgrade AGP to version 9.1.0 and Gradle to version 9.3.1.

## [1.50](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.50) - 2026-03-04

**BUG FIXES**
* Prevent an edge case crash where the user removes the Bluetooth permission while a survey is ongoing.
* Fix a location provider issue on de-googled OSs (e.g. GrapheneOS) where FUSED causes an error state when ALL is selected as the location provider. [#115](https://github.com/christianrowlands/android-network-survey/issues/115)
* Fix an edge case crash on certain devices running older Android OS versions by switching from SwitchCompat to MaterialSwitch.
* Fix an issue where the GeoPackage feature DAO cache was not cleared when turning off file logging.

**NEW FEATURES**
* Display multiple towers at the same location on the map with a tower list bottom sheet, replacing the old tower details dialog. [#95](https://github.com/christianrowlands/android-network-survey/issues/95)
* Display a number badge indicating the tower count at each map location.
* Add a color picker for selecting which color is used for each PLMN on the tower map for both tower icons and tower list colors. [#95](https://github.com/christianrowlands/android-network-survey/issues/95)
* Use different colors in the tower list and tower icons on the map for different cellular providers to help visually differentiate them.
* Display the eNB ID and Sector ID in the tower list and tower details bottom sheet for LTE towers.
* Add the missionId and recordNumber fields to the CDR and device status messages.

**IMPROVEMENTS**
* Switch the default map layer to OpenFreeMap and fall back to OpenFreeMap if MapTiler is unavailable.
* Remove the apply button from the tower map filter bottom sheet and instead apply changes on dismiss.
* Increase the map view tower icon halo width for better visibility.
* Upgrade AGP to version 9.0.1.
* Update the MQTT library to version 1.2.0.
* Reduce memory pressure by reusing the GeoPackage feature DAO instead of creating a new one for each record.
* Update the Bluetooth Company Identifiers and member UUIDs.

## [1.49](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.49) - 2026-02-18

**BUG FIXES**
* Fix a race condition crash related to layout measurement by removing the focusable aspect of certain Compose components.
* Fix the position of the C/N0 indicators on the GNSS Sky View meter bar when in landscape mode.
* Fix resource not found crashes by replacing additional PNG icons with SVG versions.

**NEW FEATURES**
* Redesign the File Logging section of the Dashboard UI to be more user friendly, and rewrite it in Jetpack Compose.
* Rework Phone State surveys to be independent of the cellular and device status surveys. Phone state surveys can now be started and stopped independently for file logging, MQTT streaming, NS Analytics uploads, and gRPC streaming. An auto-start setting ties phone state surveys to the cellular survey.
* Add a custom landscape view for the GNSS Sky View to better fit the sky view, C/N0 meter, and legend on the screen.
* Add links to the NS Analytics web app and analytics details screen from the app.

**IMPROVEMENTS**
* Improve the help dialogs for phone state, CDR, file vs MQTT, upload, and analytics to use a more modern UI approach.
* Update the phone state icon.
* Upgrade AGP to version 9.0.0.
* Upgrade the Java version to 21 in the CI/CD pipeline.
* Update all libraries and the Kotlin version to the latest.

## [1.48](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.48) - 2026-01-29

**BUG FIXES**
* Fix a bug where the second time the Details UI was opened the upload status UI was not being updated properly after an upload completed.
* Disable focus on the compose components of the GNSS Sky View and Cellular Details UI to prevent an edge case crash when switching tabs rapidly.
* Fixed an edge case crash with a fragment initialization race condition where the AndroidViewBinding inflates a layout containing FragmentContainerView and the fragment may not be attached to the FragmentManager yet.
* Fix a resource not found crash on certain devices that can't load specific png files by replacing the settings and cancel icons with SVG only files.
* Prevent a crash when centering the map on the user's location by using a local reference to the map just in case the map is no longer available when it completes.

**NEW FEATURES**
* Adds a user preference for switching between metric and imperial units in the various UIs. This does not change the unit of measurement written to the csv files, or sent over MQTT. [#118](https://github.com/christianrowlands/android-network-survey/issues/118)
* Implements a max MQTT queue size user preference that pauses the survey once the limit is reached to prevent Out of Memory app crashes when the MQTT queue grows too large. Also applies to gRPC queue and the preference can be set via MDM or in the local settings. When set to 0 the old behavior is applied where the queue can grow until a crash occurs.

**IMPROVEMENTS**
* Display a proper failure message when the auto-upload is unsuccessful.
* Added a location provider hint that is displayed if the location is not obtained in 15 seconds. This is to help address a bug where Android says a location provider is available, but it never provides a location. [#115](https://github.com/christianrowlands/android-network-survey/issues/115)
* Improve the performance of loading towers in the map view.
* Display an error dialog if the the MQTT settings is are too large to fit in the QR code.
* Adds a basic monochrome launcher icon to support the icon theme setting for Android (need to add a better one later). [#100](https://github.com/christianrowlands/android-network-survey/issues/100)

## [1.47](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.47) - 2025-12-18

**BUG FIXES**
* Handle the edge case where the Android OS does not have an activity for displaying the developer settings UI for wifi scan throttling.
* Fix an edge case resource not found crash by switching the help icon to a vector drawable instead of a png.
* Fix a bug where an old unsuccessful connection attempt was being retried and causing the current connection to be disconnected.

**NEW FEATURES**
* Set the locationAge field on the device status message.
* Allow the MQTT QoS to be set for the MQTT broker connection. [#113](https://github.com/christianrowlands/android-network-survey/issues/113)

**IMPROVEMENTS**
* Disable the upload button on the dashboard if there are not any records to upload.
* Improve the registration confirmation dialog UI.
* Request the bluetooth permission when it has not been granted yet when toggling the bluetooth survey.
* Improvements to the NS Analytics Upload process such as removing the dialog in favor of inline upload status and improve the upload now button to bypass the queued auto-upload workers and trigger an immediate upload.
* Update the Bluetooth company identifiers and member uuids.
* Rework the MQTT connection help information to be in a help dialog accessed via an app bar icon instead of the expandable section in the connection UI.
* Update AGP and all the libraries to the latest version.

## [1.46](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.46) - 2025-11-24

**IMPROVEMENTS**
* Adds deep link support for scanning a QR code to register the device.

## [1.45](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.45) - 2025-11-20

**BUG FIXES**
* Fix several edge case crashes.

**NEW FEATURES**
* Added a setting to auto start upload scanning when the phone reboots. [#112](https://github.com/christianrowlands/android-network-survey/issues/112)

**IMPROVEMENTS**
* Put the processing of phone state messages and other record processors on a single thread to ensure the record numbers are always in order.
* Several code improvements and library updates.
* Display an error dialog when the user tries to upload records that will exceed the quota limit for their workspace.

## [1.44.1](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.44.1) - 2025-10-28

**BUG FIXES**
* Fix a crash that occurs when staring Network Survey after upgrading from a previous version.

## [1.44](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.44) - 2025-10-27

**NEW FEATURES**
* A new custom server upload feature was added to allow for uploading survey data to a custom server using HTTP API calls. This will allow for uploading straight to NS Analytics once it is released.

**IMPROVEMENTS**
* Replace the bottom nav bar png icons with vector icons.
* Change the default log file type from "Both" to "CSV only".
* Add the deviceSerialNumber column to the CDR CSV file to help with uniqueness of records and linking to a specific device.
* Rename "Server Connection" to "gRPC Connection" and reorder the nav menu options.
* Increase the default wifi scan interval to 15 seconds, and the GNSS scan interval to 45 seconds (from 10 and 30) to improve battery life.
* Minor UI improvements (lighter card titles and icon colors).
* Pulled in the latest geopackage android library to resolve the not 16 KB aligned problem and to allow the F-Droid build to work again. [#109](https://github.com/christianrowlands/android-network-survey/issues/109)
* Remove the deprecated old connection approach for gRPC connections and update to version 2.0.0 of the NS messaging API library (along with other library version updates).

**BUG FIXES**
* Prevent an edge case crash that occurs when the GNSS failure dialog is displayed after the app is put in the background or the screen is rotated.
* Fix an edge case crash when starting Network Survey at boot.
* Handle when the operation is canceled for getting the location for a CDR message to prevent a crash.
* Fix a crash when the MapLibre tower map runs low on memory causing a stack overflow error.
* Move CellInfoCallback and TelephonyCallback outside of CellularController to prevent errors when running on older Android versions. [#104](https://github.com/christianrowlands/android-network-survey/issues/104)
* Only filter cellular scan results based on age on newer devices because of a possible bug where the timestamp is reported incorrectly. [#104](https://github.com/christianrowlands/android-network-survey/issues/104)
* Properly cleanup the maplibre location listener when exiting the map screen.
* Update the serving cell range circle and line when only displaying the serving cell tower on the map. [#103](https://github.com/christianrowlands/android-network-survey/issues/103)
* Fix an edge case crash if the user toggles BT file logging on while BT is turned off on Android, and navigates away from NS before the dialog to turn BT on is displayed.
* Fix an edge case crash on specific version of Android 10 where there is a framework bug where ParcelableException is null causing an NPE.
* Several memory leak fixes.
* Fix a race condition where the same bluetooth record number can be used twice for two different records.

## [1.43](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.43) - 2025-09-15

* Restart the GNSS survey when the user changes the scan rate for GNSS, and change the min and max gps listener rates.
* Ensure scan rate changes for WiFi and Device Status are applied even if the survey is already started.
* Include both the Service UUID and Manufacturer Specific Data Company ID in the Bluetooth record if both are present (previously only included the Service UUID if it was present and ignored the Manufacturer Specific Data Advertisement).
* Detect if a Bluetooth record is from an Apple AirTag, and if so display an indicator in the Bluetooth devices list.
* Rework the serving cell info box to have a better UI. [#99](https://github.com/christianrowlands/android-network-survey/issues/99)
* Rework of the tower map UI. [#99](https://github.com/christianrowlands/android-network-survey/issues/99)
* Parse and set the manufacturer specific advertisement on the bluetooth record. Logs it to CSV, GeoPackage, and send over MQTT and gRPC.
* Show the distance to the tower over the serving cell line. [#99](https://github.com/christianrowlands/android-network-survey/issues/99)
* Added an acknowledgement section to the app.
* Improved the font color contrast for the wifi scan throttling snackbar message.
* Added an option to tower map layers for displaying only the serving cell. [#103](https://github.com/christianrowlands/android-network-survey/issues/103)
* Fix for displaying out of range SNR values on the cellular details UI. [#107](https://github.com/christianrowlands/android-network-survey/issues/107)
* Allow for viewing the serving cell info on the survey monitor view.

## [1.42](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.42) - 2025-08-19

* Reverting to 8.11.1 of AGP because of an F-Droid build issue. [#97](https://github.com/christianrowlands/android-network-survey/issues/97)
* Include the NS App Serial Number in the settings UI for easy reference.
* Rename the upload card on the dashboard to OpenCelliD & BeaconDB Upload.
* Update the Bluetooth company identifiers and member UUIDs.
* Fix BT Survey: Don't use batch scanning as it causes BT records to never be seen and change the filtering approach to be more permissive of record updates.
* Set a minimum scan rate of 23 seconds for Bluetooth in the user settings and MDM config.
* Prevent a crash on devices with extra security software that restrict location permissions further and set the location age on the CDR csv records.
* Fix a crash when loading more than 7,500 towers to the map.
* Remove the extra map view location button by consolidating the "My Location" and "Follow Me" buttons. [#99](https://github.com/christianrowlands/android-network-survey/issues/99)
* Fix the text color of "No towers found in area" to make it more readable over the map.

## [1.41](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.41) - 2025-08-13

* Set better values for the SS_RSRP SS_RSRQ chart ranges for NR on the cellular details UI.
* Make the tower search fields in the bottom sheet a 2x2 grid instead of stacked to save vertical space.
* Make sure the tower coverage area is visible when searching for a tower on the map.
* Adds a status message and pauses cellular record processing when in airplane mode.
* Fixed duplicate alerts for the same tower.
* Indicate the currently connected wifi network in the network list.

## [1.40](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.40) - 2025-08-06

* Pause all survey operations when the battery drops below a user defined value. - [#90](https://github.com/christianrowlands/android-network-survey/issues/90)
* Adds an exclusion filter for WiFi SSIDs that allows the user to specify SSIDs to exclude from the survey data. - [#91](https://github.com/christianrowlands/android-network-survey/issues/91)
* Play a sound alert and show a notification when a new tower is seen that is not in the OpenCelliD DB. - [#81](https://github.com/christianrowlands/android-network-survey/issues/81)
* Adds a tower search feature to the tower map and survey monitor map. - [#89](https://github.com/christianrowlands/android-network-survey/issues/89)
* Improve the Survey Monitor Status UI.
* Adds an MDM field for setting the deviceName field when sending messages over MQTT.
* Improve the Tower Information Dialog for the towers on the map.
* Keep the protocol selection when locking and unlocking the tower map screen (it was previously being reverted).
* Fix a bug by triggering an update to the NR NCI calculator when the gNB ID bit length is changed.
* Restore the "my location" dot on the map after locking and unlocking the screen.
* Remove the extra dot at the end of the upload progress bar.
* Make the record count help dialog scrollable for larger font sizes.
* Prevent a crash on Android 8.1 where the device scan rate was 0 because of a race condition.
* Prevent a crash on Android 10 due to a known Android 10 bug.
* Add OpenFreeMap as a map tile option.

## [1.39](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.39) - 2025-07-14

* Prompt the user to disable Android's battery optimization for the app. This prevents the Android OS from silently pausing the survey due to battery optimizations.
* Increase the default scan rate for GNSS to 30 seconds (previously 20 seconds) and 10 seconds (previously 8 seconds) for Wi-Fi.
* Improve the interval of the bluetooth scanning to prevent multiple back to back scans.
* Fix a bug where the signal strength bars in the Cellular Details view would not go past a certain value.

## [1.38](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.38) - 2025-07-02

* Acquire a wake lock when starting a survey to make sure the Android OS does not pause the survey. This prevents gaps in the survey data.
* Created a new Survey Monitor UI that keeps the screen active and lets the user know when a survey is running.
* Adds a new map view to the Survey Monitor UI that displays the user's survey path and the BeaconDB coverage area.
* Update the Bluetooth company identifiers and member UUIDs.

## [1.37](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.37) - 2025-06-09

* **Tower Map Improvements**: Switched from OSM to MapLibre for enhanced map performance and visual quality.
* **Enhanced Cellular Details**: LTE and 5G NR bands are now displayed in their own dedicated sections with both band numbers and descriptive names - [#85](https://github.com/christianrowlands/android-network-survey/issues/85).
* **Improved Band Information**: Added frequency details for 5G NR bands (NARFCN) in the cellular details view.
* **Customizable Tower Display**: Added option to toggle cellular towers on/off on the map view.
* **Enhanced Coverage Visualization**: BeaconDB coverage areas now display as a layer on the tower map - [#83](https://github.com/christianrowlands/android-network-survey/issues/83).
* **Multi-SIM Support**: Improved the map serving cell display for devices with multiple SIM cards.
* **Map Preferences**: Added new settings including tower coverage colors, opacity controls, and screen-on option for the tower map - [#79](https://github.com/christianrowlands/android-network-survey/issues/79), [#82](https://github.com/christianrowlands/android-network-survey/issues/82).

## [1.36](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.36) - 2025-05-08

* Adds the `addressType`, `deviceClass`, `serviceUuids`, and `companyId` fields to the Bluetooth message.
* Displays the new fields in the Bluetooth UI.
* Resolve the company name and display it in the Bluetooth UI.
* Stop scrolling to the bottom when the upload status is updated.
* UI improvements for larger font settings in Wi-Fi and Bluetooth UIs.
* For database upload, ignore records that have a location accuracy worse than 100 meters.

## [1.35](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.35) - 2025-04-07

* Fixes a crash that occurs when the user quickly navigates to another app after enabling logging.
* Switches the default location provider to ALL (previously FUSED).
* Clarifies the description of the FUSED and ALL location providers in the app's Settings.
* Fixes a crash when uploading records to OpenCelliD or BeaconDB when running on Android 10 or lower.

## [1.34](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.34) - 2025-03-25

* Ensure the app notification is displayed when the MQTT connection is lost.
* Adds a UMTS Cell Id to RNC ID and Short Cell ID calculator - [#69](https://github.com/christianrowlands/android-network-survey/issues/69).
* Adds a link to the privacy policy in the app's settings.
* Fix a bug where the cellular icon would have a blue tint after opening the tower map view.
* Display the serving cell coverage area on the tower map - [#58](https://github.com/christianrowlands/android-network-survey/issues/58).
* Adds tower map settings, and link to the tower map settings from the map screen.
* Save and restore the last selected tower source for the map view.
* Reset the upload status when a new upload scan is started.
* Adds a preference for hiding the upload dialog.
* Move the upload to database section up on the dashboard.
* Save the last view position so it can be restored the next time the map is opened - [#65](https://github.com/christianrowlands/android-network-survey/issues/65).
* Fix a bug with uploading records on Android 11 and below - [#73](https://github.com/christianrowlands/android-network-survey/issues/73).

## [1.33](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.33) - 2025-02-17

* Adds support for uploading cellular and Wi-Fi survey data to OpenCelliD and BeaconDB.
* Set the locationAge field on all records streamed over MQTT as well as CSV and GeoPackage records (excluding CDR records).
* Allow the user to select the tower location data source on the Tower Map view (OpenCelliD or BTSearch).
* Update the tower map view protocol dropdown to show up under the button.
* Various improvements to the UI to aid with larger font size settings.
* Update all libraries to the latest versions.

## [1.32](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.32) - 2025-01-16

* Stale out old locations so they are not set on records and implement a location update rate ceiling - [#59](https://github.com/christianrowlands/android-network-survey/issues/59).
* Adds a PLMN filter option for the Tower Map - [#56](https://github.com/christianrowlands/android-network-survey/issues/56).
* Group the MCC and MNC together on the cellular UI - [#61](https://github.com/christianrowlands/android-network-survey/issues/61).
* Fix a bug with displaying the Sector ID for the LTE Cellular Calculator.
* Correctly display the Location Provider and log file type preferences in the settings when set via MDM.
* Trim the locations in the CSV log file to 6 decimal places - [#67](https://github.com/christianrowlands/android-network-survey/issues/67).
* Rounds the speed, altitude, and accuracy to 2 decimal places in the CSV log file for all survey types - [#68](https://github.com/christianrowlands/android-network-survey/issues/68).
* Fix clicking on the Server Connection (gRPC) notification to open the connection UI.

## [1.31](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.31) - 2024-11-04

* UI updates throughout the app.
* Sets the nonTerrestrialNetwork field in the phone state message (MQTT, gRPC, CSV, and GeoPackage)
* Prevent a crash when viewing the GNSS UI when no GPS provider is available on the device.
* Upgrade to SDK 35 (Android 15).
* Leverage new Android 15 getRejectCause API.
* Prevent really small speed values so that they are not displayed in scientific notation in JSON messages.
* Add additional permission checks for the other paths that turn on CDR logging to improve the UX and prevent crashes.
* Go to the devices location when the tower map is first opened and the info dialog is accepted.

## [1.30.2](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.30.2) - 2024-09-26

* Log the battery percentage in the device status message CSV file as an int instead of a protobuf value.

## [1.30.1](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.30.1) - 2024-09-25

* Don't add GMS and crashlytics to the classpath unless the google-services.json file is present.

## [1.30](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.30) - 2024-09-24

* Display the UMTS RNC ID and Short CID in the cellular details UI.
* Fixes a crash that was triggered when CDR logging was enabled while enabling a second SIM card.
* Other edge case crash fixes.

## [1.29](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.29) - 2024-08-28

* Support multiple SIM cards for the phone state messages (adds the slot field to the phone state message).
* Adds multi-SIM support for the CDR feature of NS.
* Adds the SIM slot to the CDR CSV records to track which SIM each record is associated with.
* Fixes the gRPC connection (server connection) bug on Android 14.
* Adds gRPC streaming for Phone State, Bluetooth, and GNSS records.
* Adds stream options for all the different survey types to the gRPC connection.
* Fixes a bug where the MDM override property was set differently in two places causing inconsistent override behavior.
* Hide the MQTT share QR code button if the password is set via MDM.
* Don't include the device name when sharing the MQTT connection information since it needs to be unique for each MQTT broker.
* Save the latest connection parameters before creating the MQTT connection QR Code so that the latest values are shared.
* Store the connection parameters on MDM override to facilitate MQTT start on boot and other edge case scenarios.

## [1.28](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.28) - 2024-08-08

* Adds a display overlay on the map with current serving cell information.
* Update the Tower Map if the SIM count changes.
* Adds the ability to start a survey via an Intent (see https://www.networksurvey.app/intent-api ).
* Adds the streaming options to the MQTT Settings QR Code.
* Adds a setting to turn on or off the ability for other apps to send intents to start/stop Network Survey.
* Set the NS version number in the device status message.
* Display the GSM BSIC in the cellular details view.
* Fix a couple of edge case crashes.
* Fixes a bug where the the LTE signal labels would remain visible when switching to a different technology.

## [1.27](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.27) - 2024-07-24

* Create a more detailed info window for the towers in the map view.
* Imported the Tower data from BTSearch.
* Adds the ability to share the MQTT connection settings via a QR Code.
* Adds a start auto logging setting for CDR.
* Logs the phone state messages to CSV.
* Prevent the background location permission info dialog from displaying on every app opening.
* Properly format the network registration info for the phone state message logging to CSV and GeoPackage.
* Adds speed and deviceSerialNumber columns to the GeoPackage files, and deviceSerialNumber to the CSV files. Also adds deviceModel to the GNSS CSV files.
* Fix a few edge case crash bugs.

## [1.26](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.26) - 2024-06-28

* Fixes a bug with gRPC streaming on Android 14. (Thanks [PeregrineFalcon](https://github.com/PeregrineFalcon))
* Fixes a couple edge case app crashes.
* Display the serving cell on the Tower Map.
* Draws a line to the serving cell on the Tower Map.
* Adds a follow me button to the Tower Map.
* Keeps the same zoom level when going to your location on the Tower Map.

## [1.25](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.25) - 2024-06-14

* Adds a Tower Map view that shows the location of cellular towers.

## [1.24](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.24) - 2024-05-14

* Adds a 5G NR calculator to the cellular calculators.
* Updates the cellular calculators UI to Jetpack Compose.
* Adds a link to GitHub in the Nav Drawer.
* Adds a link to report a bug in the Nav Drawer.
* Displays the Override Network Type (aka marketing network) in the cellular details view.
* Pulls in the latest GPSTest code, to include support for SouthPAN and a compass rotating sky view.
* Fixes the Avg C/N0 Slider on the Sky View screen.
* Adds support for sorting and filtering in the GNSS UIs.
* Prevents upside down screen rotation. (Thanks [joelkoen](https://github.com/joelkoen))

## [1.23](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.23) - 2024-04-15

* The Reference Signal SNR is now logged in LTE messages as well as displayed in the UI.
* Adds a fallback for getting the cellular providers name if it is not available from the system.
* Switched the donut cellular signal strength indicators to a horizontal signal bar.
* "Anchor" the view at the bottom of the cellular details screen when scrolled to the bottom to ensure that newly added neighbors are immediately visible.
* Adds "band" in title after EARFCN in LTE neighbor table. (Thanks [high3eam](https://github.com/high3eam))

## [1.22.5](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.22.5) - 2024-04-01

* Adds the band next to the EARFCN in the LTE neighbors table.
* Aligns the neighbor column headers with the data rows.

## [1.22.4](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.22.4) - 2024-03-25

* Display the app version number and Firebase app instance ID in the settings UI.

## [1.22.3](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.22.3) - 2024-03-21

* Prevent ANRs when the data connection drops.

## [1.22.2](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.22.2) - 2024-03-20

* App stability improvements.

## [1.22.1](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.22.1) - 2024-03-14

* Fixed several bugs causing app crashes.

## [1.22](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.22) - 2024-03-13

* Adds a 6 GHz Wi-Fi spectrum view.
* Fixed an edge case app crash issue when stopping surveys.

## [1.21](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.21) - 2024-03-05

* Fixed several memory leaks that would eventually result in app crashes.
* Fixed some edge case app crashes.
* Adds support for 6 GHz Wi-Fi channels.
* Adds CQI to the LTE cellular details view.
* Other minor UI improvements.

## [1.20](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.20) - 2024-02-16

* Add SSID labels to the Wi-Fi spectrum charts.
* Several other improvements to the Wi-Fi spectrum charts.
* Adds an MDM setting to stop showing the Wi-Fi throttling warning snackbar message.
* Adds a location provider preference to select which location provider to use.
* An ALL option was added to allow for adding locations from each location provider to the device
  status message which can be used for comparison and location analysis.
* Adds a CSV log file for the device status message.
* CSV header comments are now added to the top of the CSV log files.

## [1.19](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.19) - 2024-01-31

* Adds a chart showing the Wi-Fi Spectrum usage.
* The Wi-Fi Standard and Wi-Fi Bandwidth are now logged in Wi-Fi log files and MQTT messages, and
  displayed in the UI.
* The Wi-Fi center channel is displayed next to the channel.
* Reduced the range of the cellular signal chart to bring it more inline with reality.
* Removed the extra comma after the NR band(s).

## [1.18](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.18) - 2024-01-22

* Adds a chart showing the last two minutes of cellular signal strength to the cellular details
  view.
* Adds an information dialog about the cellular terms definitions.

## [1.17](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.17) - 2024-01-12

* Adds Details views for Wi-Fi and Bluetooth that display a chart of the signal strength over time.
* Adds support for setting a custom MQTT topic prefix.
* Fixes a bug where Bluetooth permissions were not being requested correctly.
* Other various bug fixes and improvements.

## [1.16](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.16) - 2023-12-20

* Adds support for Dual/Multi-SIM devices both in the UI as well as the messages (MQTT and file
  logging).
* Autogenerate the MQTT client ID when the app is opened for the first time to improve the UX.
* Move the cellular calculators to the nav drawer menu instead of a tab in cellular.
* Sets the CQI and Signal Strength (RSSI) on the LteRecord on supported devices.
* Makes several UI fields selectable so they can be copied.
* Fixes a bug with auto-starting Bluetooth logging on app opening.

## [1.15](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.15) - 2023-11-22

* Battery improvement for GNSS when the scan rate is set to 30 seconds or more.
* Adds support for logging AGC with GNSS on certain devices.
* Logs if a Wi-Fi access point supports Passpoint.
* Displays and logs WPA2/WPA3 and WPA3 for APs in the Wi-Fi Survey.
* Displays the LTE band number on the cellular details screen.
* Changes the default scan rates to 8 seconds for Wi-Fi, and 20 seconds for GNSS (from 5 and 10
  respectively).
* Adds the altitude to the location view.

## [1.14](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.14) - 2023-11-09

* Added support for logging Cellular, Wi-Fi, Bluetooth, and GNSS surveys to CSV files.
* Added a help dialog explaining the difference between file logging and MQTT.
* Added links to the user manual and NS Messaging API docs in the Nav menu.
* Allow for horizontal display (landscape mode).
* Updates for Android 14.

## [1.13](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.13) - 2023-06-29

* The speed (in meters per second) is now included in all messages.
* Fixed a bug where the MQTT toggle switch was not displaying when MDM override was enabled.

## [1.12.2](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.12.2) - 2023-03-28

* Changed the color of the MQTT protocol stream status light on the Dashboard.
* Fixed a bug where the MDM configured stream settings were not being reflected on the Dashboard.

## [1.12.1](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.12.1) - 2023-03-13

* Fixed a Bluetooth Permissions bug.
* Exclude the Google Protobuf Audit library.

## [1.12](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.12) - 2023-03-04

* Remove the use of the GMS library for CDR location.
* Fixed some bugs that resulted in the app crashing.

## [1.11](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.11) - 2023-02-27

* Adds support for logging Call Detail Record (CDR) events to a CSV file.
* Caches the Bluetooth UI results so the results are still visible when switching between tabs.
* Adds a connection toggle switch and direct link to the MQTT Connection Fragment from the
  Dashboard.
* Changes the default location provider to Fused, which should improve battery life.

## [1.10.0](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.10.0) - 2023-01-24

* Sets the mdmOverride field on the device status message instead of using firebase analytics
  events.
* Adds a Dashboard UI for toggling logging to files as well as viewing the MQTT connection status.

## [1.9.0](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.9.0) - 2022-10-28

* Library updates, permission updates, logging updates, and other minor changes.

## [1.8.0](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.8.0) - 2022-09-26

* Empty GNSS survey messages are now sent when GNSS survey is turned on and no GNSS satellites are
  observed. This is to indicate that the device is surveying as expected, but no satellites are
  visible.

## [1.7.0](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.7.0) - 2022-07-03

* Scan QR Code for configuring the MQTT Broker connection information. (
  Thanks [dtufekcic](https://github.com/dtufekcic)!)

## [1.6.0](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.6.0) - 2021-12-18

* The WiFi UI is saved when swapping between fragments, so you don’t have to wait for the next scan
  to see something.
* The Cellular UI got a total overhaul, and now displays all protocols (except CDMA) and all
  neighbor cells as well.
* Updated to compile against Android 12.

## [1.5.1](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.5.1) - 2021-11-30

* Fixed a bug where incorrect 5G NR values were being reported.
* Updated to NS Messaging API version 0.8.0.
* Added support for setting the EcNo field for UMTS.

## [1.5.0](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.5.0) - 2021-09-13

* Added support for 5G New Radio (NR) survey.
* Added the AGC to the GNSS Status Display.
* Added a location accuracy field to each message (both GeoPackage and MQTT).

## [1.4.3](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.4.3) - 2021-08-08

* Fixed several bugs that could cause the app to crash in various scenarios.

## [1.4.2](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.4.2) - 2021-07-08

* Fixed a bug where the survey record queue would fill up and reject new records.
* Added the missionId and recordNumber fields to the Phone State message.
* Added support for logging the Phone State message to GeoPackage.

## [1.4.1](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.4.1) - 2021-06-28

* Fixed a bug where the MQTT connection would not reconnect when the phone dropped its data
  connection.

## [1.4.0](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.4.0) - 2021-06-11

* Fixed a bug where permissions were not being requested on Android 11.
* Added support for streaming Phone State messages out over MQTT. The Phone State message is used to
  report some basic information about the phone such as the current serving cell, current
  technology, if a SIM is present, etc.
* Updated the default Bluetooth scan interval to 30 seconds because I kept seeing messages that the
  previous scan was not done when using 15 and 20 seconds as defaults.
* Updated the default GNSS scan interval to 10 seconds since 8 seconds seemed too often.
* Added a Device Model field to the GNSS and Device Status messages.
* Added the Mission ID field to the GeoPackage files.
* Improved the UX for error scenarios when connecting to an MQTT broker (e.g. notify the user of
  invalid username/password).
* Fixed the GNSS Raw Measurements information link.

## [1.3.0](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.3.0) - 2021-05-18

* Updated the permissions dialog with some extra details on why the background location is needed.

## [1.2.0](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.2.0) - 2021-04-29

* Improved the MQTT Connection stability and fixed a few bugs that resulted in the app crashing.

## [1.1.0](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.1.0) - 2021-04-15

* Added support for streaming a Device Status message over an MQTT connection.
* Fixed the logging buttons on the toolbar so that they are always visible.

## [1.0.0](https://github.com/christianrowlands/android-network-survey/releases/tag/v1.0.0) - 2021-01-20

* Added Bluetooth survey support for streaming over an MQTT connection and logging to a GeoPackage
  file.
* Added a Bluetooth survey UI for viewing all Bluetooth devices within range.
* Updated the Wi-Fi Status UI to reflect when Wi-Fi is disabled.

## [0.4.0](https://github.com/christianrowlands/android-network-survey/releases/tag/v0.4.0) - 2020-11-17

* Fixed a bug that caused an app crash if it was opened, hidden, and reopened in short sequence.
* Fixed a bug where the app would crash if trying to enable GNSS logging with location services
  turned off.
* Added a survey log file rollover option to prevent the log file from growing too large.
* Added support for streaming GNSS records over an MQTT connection.
* Added a dialog to warn the user if the device does not support raw GNSS measurements.
* Added several more app restrictions to allow more control when the device is under MDM.

## [0.3.0](https://github.com/christianrowlands/android-network-survey/releases/tag/v0.3.0) - 2020-10-01

* Reduced the GNSS GeoPackage file size by around 100x.
* Changed the GNSS GeoPackage table format.
* Added scan rate interval user preferences for Cellular, Wi-Fi, and GNSS.

## [0.2.1](https://github.com/christianrowlands/android-network-survey/releases/tag/v0.2.1) - 2020-08-21

* Updated the device time field to use RFC 3339 instead of Unix Epoch time.
* Fixed a bug where the connection would not stop if the server shutdown before the client.

## [0.2.0](https://github.com/christianrowlands/android-network-survey/releases/tag/v0.2.0) - 2020-08-11

* Updated to use the new Network Survey Messaging connection library.
* Updated to use the new Network Survey Messaging format for the MQTT messages.

## [0.1.5](https://github.com/christianrowlands/android-network-survey/releases/tag/v0.1.5) - 2020-07-02

* Fixed a bug where the MDM override setting was not being saved.

## [0.1.4](https://github.com/christianrowlands/android-network-survey/releases/tag/v0.1.4) - 2020-07-02

* Changed the TLS Enabled MDM setting from a string to a boolean.

## [0.1.3](https://github.com/christianrowlands/android-network-survey/releases/tag/v0.1.3) - 2020-06-30

* Added the user entered device name to the outgoing MQTT messages.
* When the MQTT connection is configured via MDM, the configuration is now displayed in the MQTT
  connection UI.
* Added a user preference to auto start the MQTT connection when the phone is booted.

## [0.1.2](https://github.com/christianrowlands/android-network-survey/releases/tag/v0.1.2) - 2020-06-03

* Wi-Fi beacon survey records can now be logged to a GeoPackage file, and sent over the connections.
* Added support for displaying the list of visible Wi-Fi networks.
* Improved the stability of the MQTT connection.
* The app's version number is now displayed in the navigation drawer.

## [0.1.1](https://github.com/christianrowlands/android-network-survey/releases/tag/v0.1.1) - 2020-05-08

* Added support for connecting to an MQTT broker and streaming cellular survey records.
* Added support for allowing the MQTT broker connection information to be set via MDM.
* Fixed a bug that caused the calculator text field to be covered on screens with low resolution and
  large font.

## [0.1.0](https://github.com/christianrowlands/android-network-survey/releases/tag/release-0.1.0) - 2020-03-24

* Added support for logging GNSS information to a GeoPackage file.

## [0.0.9](https://github.com/christianrowlands/android-network-survey/releases/tag/release-0.0.9) - 2020-01-10

* Moved the file logging and connection logic to foreground services to prevent the Android System
  from stopping them.
* The connection now supports sending GSM, CDMA, UMTS, and LTE survey records.
* Added a navigation drawer and put the calculators and connection in it.
* Added a settings UI.
* Other general improvements.
