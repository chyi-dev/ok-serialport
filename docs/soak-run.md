# P3 浸泡自动跑说明

## 启动

先保证：设备 `adb devices` 在线；**下位机已对 `AA 55 02 1E 1F` 配置自动回包**（脚本**不**通过 MCP 发数）。

```bash
# 正式
node docs/_run-soak.mjs --case P3-01    # 30 分钟，约 5 笔/s
node docs/_run-soak.mjs --case P3-02    # 4 小时，500ms 一发一收 + 每分钟 exclusive
node docs/_run-soak.mjs --case P3-03    # 24 小时（可选）

# 冒烟
node docs/_run-soak.mjs --case P3-01 --minutes 2
```

协议：请求 `AA 55 02 1E 1F`，回包 `A5 5A 0A 1E 00 00 01 00 00 00 00 00 28`，`frame[3]==0x1E` 匹配。

Demo 亦可手点：**浸泡30m / 浸泡4h / 浸泡24h / 停止浸泡**。

## 日志路径

生成在 `docs/soak-logs/`：

| 文件 | 内容 |
|---|---|
| `P3-0x_时间戳.log` | START、SAMPLE、文末 VERDICT |
| `P3-0x_时间戳.json` | `meta` / `samples[]` / `soakFinal` / `verdict` |

## 事后怎么看

1. 打开最新 `.log`，跳到文末 **`==== VERDICT ====`**
2. `status: pass|fail|block`；`reason` 写明破线项
3. fail/block 时向上翻 `SAMPLE`，对照 `SOAK:` 的 failure/timeout/success/bytesReceived
4. 细节看同名 `.json` 的 `samples`

**不必**盯 logcat；**不必**开 MCP 发回包。

## VERDICT 字段

| 字段 | 含义 |
|---|---|
| status | pass / fail / block（缺 SOAK 或无设备多为 block） |
| reason | 自动判分说明 |
| requestsSent / success / failure / timeout | Demo `SOAK:` stats |
| rssDeltaMb | VmRSS 增量（MB） |
| fdFinal | close 后 ttyS4 fd（期望 0） |
| threadsAfterClose | close 后 Serial*（期望 none） |

## 人工复核阈值

| 检查 | P3-01 | P3-02 | P3-03 |
|---|---|---|---|
| failure、timeout | ≤0.1%×sent | 各≤3 | 各≤10 |
| reconnects / connectionLost / framesDropped / callbackErrors | 0 | 0 | 0 |
| queueHighWatermark | ≤20 | 不持续猛涨 | 同左 |
| callbackQueueHighWatermark | ≤64 | ≤32 | ≤32 |
| 停后 queue / inflight | 0 | 0 | 0 |
| 连接中 fd | 1 | 1 | 1 |
| close 后 fd / Serial* | 0 / 空 | 同左 | 同左 |
| VmRSS 增量 | ≤8MB | ≤4MB | ≤8MB |

P3-03 未跑满 24h → 可记 **skip**，不否定已通过的 P3-02。
