# Qualcomm DIAG Event Mask 与事件包研究

调查日期：2026-11-29。目标是确认 `libdiag.so` 的 DCI event 订阅接口、
事件包最小帧格式，以及当前能够安全启用的首批事件。

## 证据

- Walktour 的 `ipcDevDiag` 会在 root 进程内调用 `diag_event_stream_config`。
- `diag-research` 的实验实现使用 CAF `diag_lsm_dci.h` 签名：

```c
int diag_event_stream_config(int client, int enable, int *event_ids, int count);
```

- `diag-research` 报告记录的 event report item 头布局与当前实现一致。
- T-Phone 的 `QualcommEventType` 提供了以下事件 ID 的独立名称映射。

调查时没有连接真机，因此 API 返回值和厂商固件差异仍需设备实测。

## 首批事件

当前只订阅与无线状态和移动过程直接相关、名称有独立证据的事件：

| ID | 事件 |
|---:|---|
| 417 | `CM_OPERATIONAL_MODE` |
| 418 | `CM_SYSTEM_MODE` |
| 557 | `CM_PLMN_FOUND` |
| 558 | `CM_SERVICE_CONFIRMED` |
| 1607 | `LTE_RRC_OUT_OF_SERVICE` |
| 1608 | `LTE_RRC_RADIO_LINK_FAILURE` |
| 1612 | `LTE_RRC_CELL_RESEL_FAILURE` |
| 1613 | `LTE_RRC_HO_FAILURE` |
| 1807 | `LTE_RRC_IRAT_REDIR_FROM_EUTRAN_START` |
| 1808 | `LTE_RRC_IRAT_REDIR_FROM_EUTRAN_END` |
| 1721 | `CM_DS_OPERATIONAL_MODE` |
| 1741 | `CM_DS_PLMN_FOUND` |
| 1742 | `CM_DS_SERVICE_CONFIRMED` |
| 1820 | `CM_DS_SYSTEM_MODE` |
| 2201 | `LTE_RRC_CELL_RESEL_STARTED` |
| 3189 | `NR5G_RRC_HO_FAILURE_V2` |
| 3243 | `NR5G_RRC_SCG_FAILURE` |
| 3270 | `NR5G_RRC_IRAT_HO_FROM_NR_START` |
| 3271 | `NR5G_RRC_IRAT_REDIR_FROM_NR_START` |
| 3272 | `NR5G_RRC_IRAT_REDIR_FROM_NR_END` |
| 3274 | `NR5G_RRC_IRAT_HO_FROM_NR_FAILURE` |
| 3275 | `NR5G_RRC_IRAT_HO_FROM_NR_END` |
| 3279 | `NR5G_RRC_MCG_FAILURE` |
| 3281 | `NR5G_RRC_HO_FAILURE_V3` |

整组订阅失败时逐项订阅，避免一个固件不支持的 ID 阻止其余事件。状态页
JSON 会记录实际接受数量以及是否为部分启用。

## 事件帧

一个 callback 可以包含多个连续的 event report item：

2026-12-01 增加版本 1 扩展事件支持：每项可带 `98 01` 扩展 API 头、
订阅编号和 `-2` 事件标记。格式证据、边界与回归用例见
[DCI-CHANNEL-HEALTH.md](DCI-CHANNEL-HEALTH.md)。

```text
u16 item_length
u16 header
time[2 or 8]
payload_length_byte (only when length code == 3)
payload[payload_length]
```

`item_length` 表示其后的 event item 字节数，不包括自身的 2 字节。

`header` 字段：

- bits 0-11：event ID。
- bits 13-14：payload length code。
- length code 0-2：直接表示 payload 字节数。
- length code 3：下一字节为 payload 长度。
- bit 15：置位时使用 2 字节缩短时间，否则使用 8 字节时间。

整个 callback buffer 必须完整解析到末尾。任何截断、长度越界或残留字节都
只记录一次 `unknown_layout` 诊断，不按猜测继续解码 payload。

2026-11-29 SM8750 日志中的 `0b 00 a1 21 54 24 e8 11 f0 a9 13 01 05`
已验证为：长度 11、事件 ID 417、8 字节时间、1 字节 payload。

## 输出与隐私

已识别事件输出为：

```json
{
  "type": "event",
  "rat": "LTE",
  "event": "LTE_RRC_OUT_OF_SERVICE",
  "src": "EVENT",
  "event_id": 1607,
  "payload_len": 0,
  "time_raw": 123,
  "time_bytes": 2
}
```

当前不输出 event payload 原始字节。先依据 ID 建立事件时间线，后续只有在取得
同一事件 ID 的真实样本并确认字段后才增加 payload 解析。

`status` 增加的诊断字段：

- `event_subscribe_rc`
- `event_accepted`
- `event_partial`
- `event_callbacks`
- `event_packets`
- `event_bad_frames`

## 验证

- `diag_event.h` 的 host 测试覆盖缩短时间、完整时间、短 payload、
  扩展长度和多事件连续解析。
- 截断帧必须在 host 测试中拒绝。
- 真机需要确认：
  1. `diag_event_stream_config` 返回 `1001` 或逐项接受部分 ID。
  2. 飞行模式切换应出现 OOS 或相应 IRAT 事件。
  3. 相邻小区移动时事件 ID、时间和当前 RRC/服务小区变化能够对应。
  4. 不支持 event API 的设备仍正常保留 log stream，不影响现有采集。
