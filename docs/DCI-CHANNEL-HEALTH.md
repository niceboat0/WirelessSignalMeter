# DCI 通道、健康统计与扩展事件

2026-12-01。仅改采集与诊断，不新增界面文字或开关。

## 通道通知

客户端注册前安装带 `SA_SIGINFO` 的 `SIGCONT` 处理函数。
处理函数只把通知值写入带 `O_NONBLOCK | O_CLOEXEC` 的管道，保留 `errno`；
不调用厂商库、日志或互斥锁。普通 `kill(SIGCONT)` 不算 DCI 状态通知。

控制循环区分 `0x10000` OPEN、`0x20000` CLOSED 和 peripheral mask，
只有 MPSS 位 `0x2` 改变蜂窝通道状态，LPASS 等通知不关闭蜂窝采集。
重复 CLOSED 不延长等待窗口。关闭后最多暂缓恢复 30 秒，随后仍走原有
8 秒静默、30 秒重试间隔、最多两次的恢复策略。
仍明确处于 CLOSED 时，超时只补发本客户端基础订阅，不重启共享 router。

OPEN 后在订阅工作线程重新查询支持列表、注册回调、恢复本客户端的基础 mask，
以及之前已请求的详情、事件、可选测量和 QMDL mask。OPEN 本身不重启 router。
状态代次用于丢弃被后续 CLOSED 覆盖的恢复工作；静默恢复执行前再次检查状态与回调计数。

管道溢出时将状态退回 unknown，保留超时兜底，避免因漏掉 OPEN 永久停在 CLOSED。
设备没有通知或通知初始化失败时，原有采集和静默恢复仍可工作。

诊断记录：`type=dci_channel`；周期 status 中有 `dci_channel`、
通知计数、OPEN/CLOSED 次数、溢出次数和最近通知龄期。

## 上游健康统计

只通过可选符号 `diag_get_health_stats_proc` 接入设备自己的 libdiag：

```c
int query(int client, struct diag_dci_health *stats, int peripheral);
struct diag_dci_health {
    uint32_t log_dropped, event_dropped, log_received, event_received;
    uint32_t reset_status;
};
```

`peripheral=0` 表示本地 MPSS，不是 SIM 编号。`reset_status` 是输入清零控制，
每次查询均为 0，不清除其他诊断使用者可能依赖的计数。

每 30 秒取样，启动、通道变动、恢复请求会追加取样原因。独立工作线程合并请求，
两次查询至少相隔 5 秒。厂商调用期间不持采集锁，不占订阅工作线程，
不会让健康查询阻塞心跳或停止录制回执。退出沿用采集器的 3 秒进程清理上限。
恢复前后原因位表示取样请求，不保证异步查询恰好夹在恢复操作两侧。

输出 `type=dci_health`，周期 status 的同名对象携带最近成功值及其龄期、
最近返回码、失败数、查询耗时和进行中查询耗时。
失败不覆盖最近成功样本。跨通道代次或任何计数下降时不计算差值，
避免将基带重启、计数重置或回绕误报成巨量丢包。

这些是上游 DCI 计数；`decode_dropped_hi/lo` 仍是本软件队列的丢弃计数，
两者不混算，也不凭单项统计直接断定故障原因。

## 扩展事件

已核对本地参考二进制：

- `diag_dci_sample:notify_handler.cfi`（0x51e4）及健康统计调用（0x5ee0）。
- `diag-router:extract_dci_events`（0x34924），生成扩展元数据和 `-2` 事件标记；
  `diag_dci_copy_health_stats`（0x35e48），验证清零控制语义。
- 本地 Pioneer 所带 `libdiag.so:diag_get_health_stats_proc.cfi`（0x20484），
  验证 20 字节客户端结构及第三参数；`CreateWaitThread.cfi`（0x1c3e8），
  验证扩展事件回调包含 12 字节封装。
- 新提供目录 `Downloads/libdiag/libdiag` 中的 `libdiag.so`（0x2e540）、
  `libdiag_system.so`（0x33a20）和 `libdiagjni.so`（0x6178）
  再次确认客户端统计结构为 20 字节，`+16` 为输入 reset 标志。
  vendor 库的 `CreateWaitThread.cfi`（0x28ef8--0x29028）
  和 system 库的 `process_diag_payload.cfi`（0x24c2c--0x24f68）
  确认版本 1 的事件回调长度为 `item_length + 14`。

仅识别已验证的版本 1：

```text
98 01 xx xx | u32 subscription | fe ff ff ff | u16 item_length | event item
```

日志标记 `ff ff ff ff` 不接受为事件。普通事件长度 `98 00` 仍按普通事件解析。
支持每个回调内普通与扩展事件混合；先校验整个回调，再发布事件，截断不会产生部分事件。
扩展订阅 1/2 输出对应 `sim`；其他值保留 `subscription_id`，
计入未知订阅计数，不猜成 SIM1。未带扩展头的事件继续保留未知订阅。
不扩展事件 payload 解码，也不写入本次范围以外的原始录制格式。
新 system 库支持版本 2 和 `0x9e` 安全封装；当前明确请求版本 1，
不把未经验证的新版封装按旧偏移解析。完整对比见
[LIBDIAG-REVIEW-20261201.md](LIBDIAG-REVIEW-20261201.md)。

## 验证

`test_diag_queue_host.ps1` 包含原有队列测试及生产代码抽取的 DCI 测试；
Linux CI 用 `extract_dci_test.py` 抽取相同代码后运行 `diag_dci_test.c`。
覆盖初始化失败、普通信号隔离、重复/连续通知、管道溢出、重新订阅、
过期恢复、CLOSED 时禁止 router 重启、查询失败、代次变动、计数下降、
事件双卡归属、未知订阅及损坏回调。
`test_nr_config_host.ps1` 继续覆盖 CA、SINR、实时监听与 QMDL 停止。

主机测试不能替代不同厂商固件实测。需用测试机确认飞行模式、锁频触发基带重启、
后台监听、QMDL 开始/停止，以及设备不提供健康接口时的行为。
