# 现有条件下真机测试结果

时间：2026-12-04（设备 `rk3568_t`，口 `/dev/ttyS4`，下位机 MCP 页签 `COM8`）

判分依据：Demo 按钮 + logcat/`统计性能` + COM8 `read_logs`/`send_data`。不改产品代码。

| 条目 | 结果 | 说明 |
|---|---|---|
| discover | pass | adb 已授权；Demo 已装；MCP 可 list/send/read；沉默=不发送 |
| connect | pass | 选中 `/dev/ttyS4` 后打开，UI 为关闭，ttyS4 fd 0→1 |
| close | pass | 再按打开键关闭，UI 为开启，ttyS4 fd=0 |
| fire-forget | pass | 发送 `AA 55 02 1E 1F`，COM8 收到 1 帧 |
| one-response | pass | 超时响应 + 匹配帧，成功数 +1 |
| two-responses | pass | 一发多收(2) + 两帧匹配，成功数 +1 |
| silence-timeout | pass | 命令 `DE AD BE EF 01` 避开自动应答；超时 +1，对端只见 1 次写入 |
| timeout-retry | pass | 超时重试(3)；对端 4 次写入，requestsSent +4，超时 +1 |
| ack-with-data | pass | 先 `06` 再数据帧，成功数 +1 |
| ack-only | pass | 只回 `06`，成功数 +1 |
| nak-retry | pass | 先 `15` 再 `06`，成功数 +1，对端见 ≥2 次主机写入 |
| loop-10s | pass | 约 10 秒循环发送，对端约 166 帧，停止后不再增长 |
| exclusive | block | 本轮无法证明「第一笔完成前无第二笔写入」 |

机器可读结果：[serial-port-device-test-results.json](serial-port-device-test-results.json)

## 备注

- COM8 对默认命令 `AA 55 02 1E 1F` 有自动应答；沉默/重试改用不触发规则的命令。
- `read_logs` 为滚动窗口，计数按时间戳，不按数组下标。
- 未跑：4 小时浸泡、拔线、粘包半包、`disconnect` 语义、Flow/USB/蓝牙。
