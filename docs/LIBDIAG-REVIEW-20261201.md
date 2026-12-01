# libdiag 二进制对照研究

日期：2026-12-01。
输入：`C:\Users\Administrator\Downloads\libdiag\libdiag`。
仅进行静态分析，没有执行库，也没有替换手机的系统服务。

## 文件与用途

| 文件 | 结果 |
|---|---|
| `libdiag.so`、`libdiag (1).so` 至 `(6).so` | 7 份 SHA-256 完全相同，保留一份即可用于研究 |
| `libdiag_system.so` | 通过 DIAG HAL 通信的 system 版本，包含 HIDL/AIDL 路径 |
| `libdiag_system.qti.so` | 文件哈希不同，但 `.text`、`.rodata` 和压缩调试符号分别与 system 版本完全一致；SONAME 不同 |
| `libdiagjni.so` | Qualcomm `diagservice` 的 Java 桥接，依赖 `libdiag.so` 和 `libtime_genoff.so` |

这些文件均为 ARM64。vendor 和 JNI 库的 Android 构建标记为 35，
system 两份为 36；标记不等同于本项目的 minSdk，也不能证明 Android 11 运行兼容。
system 版本依赖 `vendor.qti.diaghal@1.0.so`、
`vendor.qti.diaghal-V1-ndk.so`、`libhidlbase.so` 等设备组件。
当前仍动态调用设备自己的库，没有把这些二进制加入 APK。

## 已用于本次接入的证据

### 健康统计

三处独立调用链相互印证：

- vendor：`diag_get_health_stats_proc.cfi`，`0x2e540`。
- system：`diag_get_health_stats_proc.cfi`，`0x33a20`。
- JNI：`diag_get_health_stats_proc` 包装，`0x6178`。

客户端签名为 `int query(int client, stats*, int peripheral)`。
两份实现都读取客户端缓冲区 `+16` 的 32 位 reset 控制，
成功后仅写回前 16 字节的四项计数；JNI 明确分配并清零 20 字节。
库内部另有 28 字节结构用于 ioctl/通信，不能据此扩大或改变客户端字段偏移。

本次使用的结构与其一致：

```c
struct diag_dci_health {
    uint32_t log_dropped, event_dropped, log_received, event_received;
    uint32_t reset_status;
};
```

保持 reset 为 0。计数失败、下降或跨通道代次时，不计算丢包增量。
vendor 的 `wait_for_dci_health_stats.cfi`（`0x209f0`）存在不带超时的
`pthread_cond_wait`，因此可选健康查询使用独立线程，不能放进回调或采集锁内。

### 事件扩展头

vendor 的 `CreateWaitThread.cfi`（`0x28ef8` 起）在版本大于 0 时
把扩展头连同类型标记交给回调；事件 `-2` 另加自身长度前缀 2 字节。
system 的 `process_diag_payload.cfi`（`0x24c2c` 起）也保留版本 1 路径。
两者都印证当前处理的封装：

```text
98 01 xx xx | u32 subscription | i32 -2 | u16 item_length | event item
```

事件回调总长为 `item_length + 14`，普通事件总长为 `item_length + 2`。
日志 `-1` 与事件 `-2` 必须区分。订阅未知时保留数值，不猜测 SIM1。
JNI 的事件回调只把字节复制到 Java，没有提供额外的 LTE/NR 事件 payload 解码。

### 通道恢复

两份库的 `diag_register_dci_client` 都把调用方的通知信号写入注册结构；
另行注册的 `diag_register_dci_signal_data` 用于数据到达通知。
`CreateWaitThread` / `process_diag_payload` 的数据通知路径调用 `sigqueue`，
不能把它与 modem OPEN/CLOSED 状态通知混为一谈。
OPEN/CLOSED 的常量及信号参数继续依据已分析的 `diag_dci_sample` 和 router。

本次恢复只重新订阅本客户端的 mask；收到 OPEN 不立即重启共享 router。
明确处于 CLOSED 时，超时兜底同样只补发自己的基础 mask。

## 后续可以研究的部分

| 能力 | 价值与边界 |
|---|---|
| system HAL 后端 | 没有可用 vendor 库时的潜在通道；需先核对设备权限、服务和依赖，不能只追加一个 dlopen 路径就算适配 |
| 版本 2 / 安全封装 | system 支持 DCI 版本 0--2，并识别 `0x9e`、32 字节安全头；需要真实回调样本和独立格式校验 |
| 缓冲状态、drain 和实时投票 | 可用于延迟诊断；当前没有修改实时采集或录制模式 |
| 多处理器支持 | vendor/system 接受的 peripheral 范围存在差异；处理器、peripheral 和 SIM 是不同维度，不能混用 |

本次只完成已经授权的通道通知、可选健康统计和版本 1 扩展事件兼容。
未发现可以直接补齐 CA、SINR、LTE TA 或 APN-AMBR 的解码代码；
这些库负责传输、订阅和诊断基础设施。

## 复核标识

| 文件 | SHA-256 |
|---|---|
| `libdiag.so`（含 6 份副本） | `7BAAA7F6862CA244F26E37229C0D6D6B6D7409B475B9D51A0568573FF311EAE9` |
| `libdiag_system.so` | `4F8515143AA4978953331136F97FD7D8E256E279F91ED6278F0D0147EF0B21CF` |
| `libdiag_system.qti.so` | `E3D60D4A5E3E96CA2FF2ED181EF6C16A6D5ABA8AC5CBC4FB4EE1EE942FA7B18D` |
| `libdiagjni.so` | `EC8DA919A92C8F4AFB83E4041447410472D6A11DB0E07D8FC957F1BC7870AD53` |
