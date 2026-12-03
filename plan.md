# 串口队列与算法：从零规划

相对现有「三协程 + 双队列 + 大锁」增量修补，从零会按下面模型做。对外 API（`request` / `blocking` / ACK-NAK / 粘包）尽量保持兼容；内部换骨架。

## 设计原则

- **串口是单工资源**：同一端口同时只有一个「会话状态机」拥有写权与匹配权。
- **帧先进匹配器，再进业务**：粘包与队列解耦；队列只处理已定界的 `ByteArray` 帧。
- **超时是请求的一部分**：每个在途请求自带 deadline，不靠全局 100ms 扫表。
- **回调在边界**：状态机只产出事件；Main 派发在最外层，不进临界路径。

## 整体结构

```mermaid
flowchart TB
  subgraph api [Public API]
    Req[request / cancel]
  end
  subgraph session [SerialSession single owner]
    TxQ[Bounded TxQueue]
    SM[RequestStateMachine]
    Match[FrameMatcher]
    Timer[DeadlineHeap]
  end
  subgraph io [IO edges]
    Writer[SerialWriter]
    Reader[FrameReader stick]
  end
  Req --> TxQ
  TxQ --> SM
  SM --> Writer
  Reader --> Match
  Match --> SM
  Timer --> SM
  SM -->|events| Callbacks[Listener dispatcher]
```

一个 `SerialSession`（可用专用单线程/`Dispatchers.IO.limitedParallelism(1)` 或 actor/`Channel` 串行邮箱）独占：

| 组件 | 职责 |
|---|---|
| `TxQueue` | 有界 FIFO；`offer` 满则拒绝；`blocking` 请求占住「写闸」直到终态 |
| `RequestStateMachine` | 单请求生命周期：`Queued → Sent → WaitingAck → WaitingData → Done/Failed` |
| `FrameMatcher` | 对「在途表」按 FIFO 或显式 key 匹配一帧；命中即原子推进状态 |
| `DeadlineHeap` | 按最近 deadline 睡眠；到期投递 `Timeout` 事件给状态机 |
| `FrameReader` | 只负责粘包；输出完整帧 Channel |
| `SerialWriter` | 只写字节 + 可选 `sendInterval` 节流 |

## 队列怎么规划

**只保留一层业务队列：`TxQueue`（待发送）。**

在途不再用「可被多协程 mutate 的 ConcurrentLinkedQueue」，而用状态机内部的：

- `inflight: LinkedHashMap<RequestId, Inflight>`（保序 + O(1) 按 id 取消）
- 可选 `passiveWatchers`（无发送的纯监听 `ResponseProcess`）

发送策略：

1. 若写闸关闭（当前 blocking 未终态）→ 不 dequeue。
2. 否则 `poll` → 写串口 → 进入 `inflight` → 登记 deadline。
3. 重试：状态机决定「立刻重写」或「重新入 TxQueue 尾」；计数在状态机内完整 reset，不泄漏半扣减。

容量：`AtomicInteger` / Channel 容量与 `maxRequestSize` 对齐，入队与计数同一临界区。

唤醒：`TxQueue` 用 `Channel`/`Mutex+Condition`；有任务或闸门打开时唤醒 writer，**禁止空队列定时空转**。

## 核心算法（事件驱动）

状态机只处理这些事件（全部在 session 单线程上串行）：

- `Enqueue(req)` / `Cancel(id)`
- `WriteGranted`（闸门空闲且队列非空）
- `Frame(bytes)`（来自 FrameReader）
- `Deadline(id, phase)`（来自 DeadlineHeap）
- `Disconnect`

**帧匹配算法（默认）：**

1. 扫描 `inflight` 保序表。
2. 按当前 phase 选规则：ACK/NAK 规则 vs data/response 规则。
3. 第一个命中者 `claim`；同一事件内完成 phase 迁移或终态。
4. 无人认领 → 全局 `onData` / passive watcher，不碰请求状态。

**超时算法：**

- 进入 `Sent/WaitingAck/WaitingData` 时计算 `deadline = now + timeout`。
- `DeadlineHeap` 只睡到最近 deadline；到期投 `Deadline` 事件。
- 处理时校验 generation（防止迟到超时打中已成功的请求）。

这样 **match 与 timeout 天然互斥**，不再需要「match 解锁 → response 再加锁」窗口。

## ACK / blocking / 多响应语义（写死，避免歧义）

- `blocking`：占写闸直到该请求 `Done|Failed|Cancelled`；多数据帧期间闸门一直占着。
- `waitData=false`：ACK 成功 → `onAck` + `onResponse(ackFrame)` → Done。
- `waitData=true`：ACK → `WaitingData(count)`；每帧 `onDataReceived`；count 耗尽 → Done。
- NAK / ACK 超时：若仍有 retry → reset 计数与 phase → 重发；否则 Failed。
- 数据阶段超时：默认「延长等待、不重发」（与现行为一致）；若将来要重发，做成显式策略枚举。

## 粘包层

- `FrameReader` 接口：`Flow<ByteArray>` 或 `ReceiveChannel<ByteArray>`。
- 内置：`LenFrameReader`（块读填满）、`DelimiterFrameReader`、`RawChunkReader`（兼容今日默认「一次 read 一块」）。
- 队列/状态机 **从不** 直接碰 `InputStream`。

## 与「现有增量方案 C」的关系

| | 增量修补（已选 C） | 从零重做（本方案） |
|---|---|---|
| 风险 | 低，局部改 `SerialPortProcess` | 中高，内部重写 + 行为对齐测试 |
| 竞态 | 靠加长锁/`matchAndClaim` 堵 | 靠单线程事件循环消除 |
| 超时 | 仍可 100ms 轮询或逐步换堆 | 一开始就是 deadline heap |
| 工期 | 短 | 长，但后续更干净 |

**建议：** 若目标是尽快稳住线上，继续执行 C；若你愿意付一次重构成本换长期简洁，用本方案替换内部实现，对外 API 冻结，靠现有 ACK/匹配/超时测试做行为锚点。

## 落地顺序（若选从零）

1. 抽出 `FrameReader` + 单测（Len/Raw）。
2. 实现 `SerialSession` 事件循环 + `TxQueue` + 无 ACK 普通请求路径。
3. 接上 ACK-NAK 两阶段与 blocking 写闸。
4. DeadlineHeap 替换轮询。
5. `OkSerialPort` 门面改委托 Session；旧 `SerialPortProcess` 删除或变薄适配。
6. 全量 `:ok-serialport:test` + demo 场景回归。
