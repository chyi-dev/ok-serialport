# 现有条件下真机测试结果

## 2026-12-08 MCP 批跑结果

时间：2026-12-08T08:40:00.000Z（`rk3568_t` / `/dev/ttyS4` / COM7）

| 条目 | 结果 | 说明 |
|---|---|---|
| P1-15 | block | apk built; adb devices empty — cannot install/run Demo+MCP batch |
| P3-06 | block | apk built; adb devices empty — cannot install/run Demo+MCP batch |
| P2-17 | block | apk built; adb devices empty — cannot install/run Demo+MCP batch |
| P2-01 | block | apk built; adb devices empty — cannot install/run Demo+MCP batch |
| P1-07 | block | apk built; adb devices empty — cannot install/run Demo+MCP batch |
| P1-08 | block | apk built; adb devices empty — cannot install/run Demo+MCP batch |
| P1-14 | block | apk built; adb devices empty — cannot install/run Demo+MCP batch |
| P2-09 | block | apk built; adb devices empty — cannot install/run Demo+MCP batch |
| P2-08 | block | apk built; adb devices empty — cannot install/run Demo+MCP batch |
| P2-10 | block | apk built; adb devices empty — cannot install/run Demo+MCP batch |
| P2-18 | block | apk built; adb devices empty — cannot install/run Demo+MCP batch |
| P2-03 | block | apk built; adb devices empty — cannot install/run Demo+MCP batch |
| P3-07 | block | apk built; adb devices empty — cannot install/run Demo+MCP batch |
| P2-05 | block | apk built; adb devices empty — cannot install/run Demo+MCP batch |

机器可读：[\_mcp-batch-results.json](_mcp-batch-results.json)

## 2026-12-08 MCP 批跑范围（Demo + adb + COM7）

判分约定：板端 `logcat`（`Ok-Serial` / `onSend` / `Pxxx:`）+ `stats` / UI；**COM7 RX 不作通过条件**；缺证据标 `block`，不得假 pass。口 `/dev/ttyS4` 9600；对端 MCP `send_data`。

| 分组 | 条目 | 说明 |
|---|---|---|
| **A 本批** | P1-15, P1-07, P1-08, P1-14, P2-01, P2-17, P2-08, P2-09, P2-10, P2-18, P2-03, P2-05, P3-06, P3-07 | Demo 夹具 + MCP 注入；见 `_mcp-batch-results.json` |
| **B 已 pass** | P0-03～08, P1-04/05/09/10/11/12/18, P3-04/05（及 P0-02、P3-08） | 同模式已过，本批不重跑 |
| **B′ Gap skip** | P1-06/13/16/17/19, P2-04/06/07/14/16, P3-03 | 单测已锁，不重开；P2-15 依赖拔插归 C |
| **C 环境 block** | P1-02/03, P2-02/11/12/13/15, P3-01/02 | 权限/线参/大包/拔线/流控/浸泡 |

执行顺序：P1-15 → P3-06 → P2-17 → P2-01 → P1-07 → P1-08 → P1-14 → P2-09 → P2-08 → P2-10 → P2-18 → P2-03 → P3-07 → P2-05。

## 2026-12-08 对端证明重跑（onSend / UI）

时间：2026-12-08T04:09:40.032Z（设备 `rk3568_t`，口 `/dev/ttyS4`，对端 MCP `COM7`）

| 条目 | 结果 | 说明 |
|---|---|---|
| P1-04 | pass | TrafficListener onSend gap≈202ms（双击无 dumpUi）；COM7 本轮 peerHits=0，线侧 RX 仍不可用，用写出时间戳判分 |
| P0-05 | pass | exclusive 写出 mid=1，MATCH/完成后 end=3 且 gap≈1.5s；ordinary 未抢在 exclusive 完成前写出；COM7 RX 仍 0 |
| P3-04 | pass | 停应答后 UI 见失败；peerWrites=0（COM7 不收板端） |
| P3-05 | pass | 超时后 UI 已失败，再补 MATCH；timeoutBeforeLateReply=true |

机器可读：[\_peer-proof-results.json](_peer-proof-results.json)

### 备注

- 跑前 force-stop `com.yj.coffeemachines` + `com.gs.coffee.localserver`，COM7 噪声采样为空。
- COM7 `read_logs` 仍看不到板端 `CAFEBE**` 写出；本轮用 Demo `TrafficListener.onSend` 时间戳与 UI「失败」判分，不把对端 RX 当假通过。
- P1-04 双击「发送」中间禁止 uiautomator dump，否则间隔会被 dump 拉到数秒。

## 2026-12-08 分层续跑（夹具 + Gap 单测 + COM7）

时间：2026-12-08（设备 `rk3568_t`，口 `/dev/ttyS4`，对端 MCP `COM7`）

| 条目 | 结果 | 说明 |
|---|---|---|
| GapEngineTest | pass | 19 方法（原 12 主题）全绿，已并入计划自动化表；对应真机条标 skip |
| P0-02 | pass | disconnect 后 fd=0 且 Reader 仍在；再连可发；close 后线程/fd 清空 |
| P1-01 | pass | 假路径 `/dev/ttyS4-not-exist` 可发起 connect |
| P1-10 | pass | 未连接 send → `not connected` |
| P1-09 | pass | 一发一收可见响应 |
| P0-05 | pass | exclusive 写出 mid=1，MATCH/完成后 end=3 且 gap≈1.5s；ordinary 未抢在 exclusive 完成前写出；COM7 RX 仍 0 |
| P1-04 | pass | TrafficListener onSend gap≈202ms（双击无 dumpUi）；COM7 本轮 peerHits=0，线侧 RX 仍不可用，用写出时间戳判分 |
| P3-04 | pass | 停应答后 UI 见失败；peerWrites=0（COM7 不收板端） |
| P1-02/P1-03/P2-02/P2-11/P2-12/P2-13 | block | 环境做不到（权限/线参/大包/拔线/写超时） |
| P1-06/13/16/17/19、P2-04/06/07/14/15/16 | skip | GapEngineTest 已锁 |
| P3-01/P3-02 | block | 浸泡待稳定对端排期 |
| P3-03 | skip | 24h 可选，不挡发布 |

机器可读：[\_layer2-results.json](_layer2-results.json)

### 备注

- Demo 已加调试按钮：`断开(disconnect)` / `间隔200再开` / `假路径连接` / `队列2/未连发`。
- COM7 页签 `open=true`，但本轮 `read_logs` 最近 RX 停在约 09:01，而板子 11:45 仍有写出；对端证明类条目维持 block。
- 跑前 `am force-stop com.yj.coffeemachines`。

## 2026-12-08 续跑（本机可执行部分）

时间：2026-12-08（设备 `rk3568_t`，口 `/dev/ttyS4`；本机无 COM8，下位机 MCP 未用于本轮）

| 条目 | 结果 | 说明 |
|---|---|---|
| jvm-unit | pass | `gradle :ok-serialport:testDebugUnitTest` BUILD SUCCESSFUL（本机已有 Gradle 8.7） |
| P0-08 | pass | 在途「超时响应」后立刻关闭；UI 见 `失败：closed`；close 约 3.7s；ttyS4 fd 1→0；Serial* 线程清空 |
| P3-08 | pass | Home 120s 后连接保持并可再发；本机 Quickstep 下 BACK 只暂停，用 `am stack remove` 结束任务后 fd=0、线程清空；冷启动再连 fd=1 |

机器可读本轮结果：[\_p0-08-p3-08-results.json](_p0-08-p3-08-results.json)

### 本轮备注

- 跑真机前 `am force-stop com.yj.coffeemachines`，减少线上干扰帧。
- Demo 无 `disconnect` 入口；P0-02 仍未真机补测。
- COM8 / 可脚本对端不在，P0-05 及其他需对端条目维持原状态。

## 2026-12-04（设备 `rk3568_t`，口 `/dev/ttyS4`，下位机 MCP 页签 `COM8`）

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

### 备注

- COM8 对默认命令 `AA 55 02 1E 1F` 有自动应答；沉默/重试改用不触发规则的命令。
- `read_logs` 为滚动窗口，计数按时间戳，不按数组下标。
- 未跑：4 小时浸泡、拔线、粘包半包、`disconnect` 语义、Flow/USB/蓝牙。
