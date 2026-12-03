# 串口软件框架架构设计方案

> 本文为新架构基线。目标平台 Android 直连串口，语言 Kotlin。本文只描述设计，不包含实现代码；不修改现有代码与既有设计文档。

## 1. 背景与目标

### 1.1 背景

现有 `ok-serialport` 已可工作，但引擎存在结构性限制：

- 读循环“一次 `read` 即一帧”，没有真正的粘包/拆包能力，`AbsStickPacketHandle` 把阻塞读和帧解析耦合在一起。
- 请求匹配依赖一把全局锁扫描 FIFO 队列，ACK/NAK 必须是独立完整帧。
- 回调强制切到 Android 主线程，引擎与 UI 生命周期耦合。
- 请求没有稳定 ID，超时、取消、重连时难以精确对应。
- 调试只有零散日志，统计只有粗粒度计数。
- 仓库内多份设计文档相互冲突，缺少统一基线。

### 1.2 目标

设计一套全新的 Android Kotlin 串口通信框架，满足：

- 连接参数配置、连接、失败重连、读写中断重连、重连参数配置、连接事件监听。
- 发送队列轮询、读取轮询、可插拔拆包、请求-响应匹配、回调分发。
- 一发一收、一发多收（数量限制）、被动数据监听（多监听、可移除）。
- 阻塞请求、响应超时、重试次数。
- 全局收发监听、内置 ACK/NAK（含 ACK 后直接跟数据）、单请求自定义 ACK/NAK 处理。
- 请求级匹配规则优先于全局规则、自定义帧组合规则。
- 调试模式全量日志、统计模式数据快照。
- 同步、协程与接口回调三种使用方式。

### 1.3 非目标

- 不兼容现有 `OkSerialPort` / `Request` / `ResponseProcess` API。
- 不实现 USB 串口、蓝牙串口；底层仍是 `/dev/ttyS*` 直连。
- 不提供跨进程/服务端能力。
- 本次不产出实现代码。

## 2. 需求 → 设计映射

| # | 需求 | 设计落点 |
|---|---|---|
| 1 | 配置连接参数、发起连接 | `SerialClient.Builder`、`connect()`、`connectBlocking()` |
| 2 | 连接失败进入重连 | `ConnectionManager` 状态机、`ReconnectPolicy` |
| 3 | 读写中断进入重连 | Reader 异常/EOF、写失败统一上报 `onConnectionLost` |
| 4 | 可配置重连参数 | `ReconnectPolicy(maxAttempts, initialDelayMs, maxDelayMs, backoffFactor)` |
| 5 | 监听连接成功/断开/重连成功 | `ConnectionListener` 多播、`ListenerHandle.remove()` |
| 6 | 发送轮询队列、发完入等待队列 | EngineLoop + `SendQueue` + `InflightTable` |
| 7 | 读取轮询、拆包、匹配、回调 | Reader 线程 + `FrameDecoder` + `MatchEngine` + `CallbackDispatcher` |
| 8 | 一发一收 | `expectedResponses = 1`（默认） |
| 9 | 一发多收、数量限制 | `expectedResponses = N`，收满或空闲超时结束；`sendAll` 返回完整列表 |
| 10 | 指定数据监听、多监听、可移除 | `addDataListener(rule, listener): ListenerHandle` |
| 11 | 阻塞请求 | `exclusive()` 标记 + 发送门（与普通请求共用 FIFO 队列） |
| 12 | 仅响应超时 | `timeoutMs`，自写完成起算 |
| 13 | 重试与次数 | `retry(count)`，零响应时才重发 |
| 14 | 全局收发监听 | `TrafficListener.onSend/onReceive` |
| 15 | 内置 ACK/NAK、ACK+数据 | `AckNakDetector` + `AckNakConfig` |
| 16 | 单请求自定义 ACK/NAK | 请求级 `AckNakHandler` |
| 17 | 请求规则优先于全局规则 | `SerialRequest.matchRule` > `defaultMatchRule` |
| 18 | 自定义帧组合规则 | `FrameDecoder` 接口 + 内置实现 |
| 19 | 调试模式全量日志 | `debug(true)`、结构化 `LogEvent`、全量 HEX |
| 20 | 统计模式 | `stats(true)`、不可变 `SerialStats` |
| 21 | 同步/协程/回调调用 | `sendBlocking` / `sendSuspend` / `sendAll` / `send` |

## 3. 设计原则

1. **状态单线程独占**：所有可变状态只在 EngineLoop 上修改，避免大锁和跨线程状态不一致。
2. **I/O 与状态分离**：阻塞读、阻塞打开各自独立线程，只把事件投递给状态核心。
3. **协议可插拔**：拆包、匹配、ACK 识别都是接口，框架只提供默认实现与优先级规则。
4. **回调隔离**：用户回调永不运行在引擎线程上，异常不影响引擎。
5. **终态可控**：每个请求有且只有一个终态；断线、取消、超时、成功互斥。
6. **可观测**：调试与统计是一等能力，而非事后补丁。
7. **可测试**：解码器、匹配器、ACK 检测器是纯逻辑；引擎可注入假 Transport 与假时钟。

## 4. 总体架构

```mermaid
flowchart TB
    subgraph API[公开 API]
        Client[SerialClient]
        Builder[SerialClient.Builder]
        Req[SerialRequest]
        Resp[SerialResponse]
        Listeners[ConnectionListener / TrafficListener / DataListener]
    end

    subgraph Core[核心]
        Ctx[SessionContext 配置与生命周期]
        CM[ConnectionManager]
        SE[SessionEngine 单线程状态核心]
        SQ[SendQueue 统一 FIFO]
        IT[InflightTable]
        DQ[DeadlineQueue]
        ME[MatchEngine]
        AD[AckNakDetector]
    end

    subgraph IO[I/O]
        TR[Transport 接口]
        JT[JniTransport 复用现有 JNI]
        RD[Reader 线程]
        CW[ConnectionWorker]
    end

    subgraph Support[支撑]
        FD[FrameDecoder]
        CD[CallbackDispatcher]
        ST[StatsCollector]
        LG[DebugLogger]
    end

    Client --> Ctx
    Client --> CM
    Client --> SE
    Client --> Listeners
    CM --> CW
    CW --> TR
    TR --> JT
    RD --> TR
    RD --> SE
    SE --> SQ
    SE --> IT
    SE --> DQ
    SE --> ME
    SE --> AD
    AD --> FD
    FD --> ME
    ME --> CD
    SE --> ST
    SE --> LG
```

### 4.1 分层职责

| 层 | 职责 | 不做什么 |
|---|---|---|
| API 层 | 配置、调用入口、监听器注册、结果模型 | 不持有 I/O，不做状态迁移 |
| 连接层 | 打开/关闭/重连状态机、连接事件 | 不碰请求队列 |
| 引擎层 | 发送队列、在途表、拆包结果处理、匹配、超时、ACK 阶段、统计打点 | 不阻塞 I/O、不回调用户 |
| I/O 层 | 阻塞读、阻塞写、JNI 打开/关闭、权限处理 | 不解析协议 |
| 支撑层 | 拆包、回调分发、日志、统计 | 不修改引擎状态 |

### 4.2 包结构

```
com.ok.serialport.core
├── SerialClient.kt
├── SerialClientBuilder.kt
├── config/
│   ├── SerialConfig.kt
│   ├── ReconnectPolicy.kt
│   └── AckNakConfig.kt
├── transport/
│   ├── Transport.kt
│   ├── JniTransport.kt          // 包装现有 jni/SerialPort
│   └── DeviceInfo.kt
├── connection/
│   ├── ConnectionManager.kt
│   ├── ConnectionState.kt
│   └── ConnectionListener.kt
├── engine/
│   ├── SessionEngine.kt
│   ├── EngineCommand.kt
│   ├── SendQueue.kt
│   ├── InflightTable.kt
│   ├── DeadlineQueue.kt
│   └── RequestContext.kt
├── frame/
│   ├── FrameDecoder.kt
│   ├── RawChunkDecoder.kt
│   ├── FixedLengthDecoder.kt
│   ├── LengthFieldDecoder.kt
│   └── DelimiterDecoder.kt
├── ack/
│   ├── AckNakDetector.kt
│   ├── AckNakHandler.kt
│   └── AckNakKind.kt
├── match/
│   ├── MatchRule.kt
│   └── MatchEngine.kt
├── listener/
│   ├── TrafficListener.kt
│   ├── DataListener.kt
│   ├── UnmatchedFrameListener.kt
│   └── ListenerHandle.kt
├── stats/
│   ├── StatsCollector.kt
│   └── SerialStats.kt
├── log/
│   ├── SerialLogger.kt
│   ├── LogEvent.kt
│   └── LogCategory.kt
└── error/
    ├── SerialException.kt
    └── ErrorCode.kt
```

## 5. 线程模型

### 5.1 线程与职责

| 线程 | 数量 | 职责 | 阻塞点 |
|---|---|---|---|
| Reader | 1 | 循环 `InputStream.read`，把字节块投递 EngineLoop | 串口读 |
| EngineLoop | 1 | 唯一的状态修改者：命令、发送、拆包、匹配、超时、统计 | 队列 `poll(最近截止时间)` |
| ConnectionWorker | 1 | JNI 打开/关闭/chmod/权限处理 | 打开设备、`su chmod` |
| CallbackDispatcher | 1（可配置） | 执行用户回调，保持顺序 | 用户回调 |

### 5.2 状态归属

- `SendQueue`、`InflightTable`、`DeadlineQueue`、`ConnectionState`、统计计数器：**只由 EngineLoop 读写**。
- Reader 只产生 `BytesReceived(chunk)` 事件。
- ConnectionWorker 只产生 `OpenResult(generation, success/error)` 事件。
- API 调用方通过命令队列提交 `SendRequest`、`CancelRequest`、`Disconnect` 等命令。
- 回调线程只读取已构造好的不可变快照（`SerialResponse`、`SerialStats`）。

### 5.3 引擎循环

```kotlin
while (running) {
    val timeoutNanos = deadlineQueue.nearestRemainingNanos()
    val event = eventQueue.poll(timeoutNanos, NANOSECONDS)
    if (event != null) handle(event) else expireDeadlines()
}
```

- 事件入队顺序即处理顺序，天然串行化。
- 截止时间使用 `System.nanoTime()`，避免系统时间跳变。
- 同一时刻既有事件到期又有帧到达：**先处理队列中已到达的帧事件，再处理截止时间**，避免“帧已到但被判超时”。

### 5.4 写入策略

- 写入在 EngineLoop 执行。串口帧通常 ≤ 256 字节，115200 bps 下约 22 ms，可接受。
- 约束：`maxFrameSize` 默认 64 KiB；超过上限的请求在入队时拒绝（`ConfigurationException`）。
- 写入返回后记录 `writtenAtNanos`，再启动响应超时；不假设 `write` 一定一次性写完，Short write 视为写失败并断线。

### 5.5 关闭顺序

1. 停止接受新命令（`closing = true`）。
2. 取消重连、停止 ConnectionWorker。
3. 停止 Reader，关闭 Transport。
4. EngineLoop 终结所有排队/在途请求（`ClosedException`），清空队列。
5. 停止 EngineLoop。
6. 等待 CallbackDispatcher 队列排空（有上限），用户注入的 Executor 不主动关闭。

### 5.6 回调线程

- 默认使用独立单线程 `SerialCallback`，保证顺序且不与 UI 耦合。
- `Builder.callbacksOnMainThread(true)` 可切 Android 主线程；`callbackExecutor(executor)` 可完全自定义。
- 回调抛异常：捕获、记 `CALLBACK` 日志、统计 `callbackErrors`，继续处理后续回调。
- 同一请求、同一监听器的回调按产生顺序投递。

## 6. 公开 API

### 6.1 客户端

```kotlin
class SerialClient private constructor(...) : AutoCloseable {

    companion object {
        @JvmStatic fun builder(): Builder
    }

    // ---- 连接 ----
    fun connect()
    fun connectBlocking(timeoutMs: Long = 3000): Boolean
    fun disconnect()
    override fun close()

    val state: ConnectionState
    val isConnected: Boolean
    val devicePath: String

    // ---- 发送 ----
    fun send(request: SerialRequest): String
    fun sendBlocking(request: SerialRequest): SerialResponse
    suspend fun sendSuspend(request: SerialRequest): SerialResponse
    suspend fun sendAll(request: SerialRequest): List<SerialResponse>   // 收满 expectedResponses 后返回
    fun cancel(requestId: String): Boolean

    // ---- 监听 ----
    fun addConnectionListener(listener: ConnectionListener): ListenerHandle
    fun addTrafficListener(listener: TrafficListener): ListenerHandle
    fun addDataListener(rule: MatchRule, listener: DataListener): ListenerHandle
    fun addUnmatchedListener(listener: UnmatchedFrameListener): ListenerHandle

    // ---- 统计 ----
    fun stats(): SerialStats
    fun resetStats()

    class Builder {
        fun device(path: String, baudRate: Int): Builder
        fun dataBits(bits: Int): Builder
        fun stopBits(bits: Int): Builder
        fun parity(parity: Parity): Builder
        fun frameDecoder(decoder: FrameDecoder): Builder
        fun reconnectPolicy(policy: ReconnectPolicy): Builder
        fun defaultMatchRule(rule: MatchRule?): Builder
        fun defaultAckNak(config: AckNakConfig?): Builder
        fun sendIntervalMs(ms: Long): Builder
        fun maxPendingRequests(count: Int): Builder
        fun maxFrameSize(bytes: Int): Builder
        fun callbacksOnMainThread(enabled: Boolean): Builder
        fun callbackExecutor(executor: Executor): Builder
        fun debug(enabled: Boolean): Builder
        fun stats(enabled: Boolean): Builder
        fun logger(logger: SerialLogger): Builder
        fun build(): SerialClient
    }
}
```

### 6.2 请求

```kotlin
class SerialRequest private constructor(...) {
    val requestId: String
    val payload: ByteArray
    val tag: String
    val timeoutMs: Long
    val retryCount: Int
    val expectedResponses: Int
    val exclusive: Boolean
    val matchRule: MatchRule?
    val ackNakConfig: AckNakConfig?
    val ackNakHandler: AckNakHandler?
    val listener: ResponseListener?

    class Builder(payload: ByteArray) {
        fun tag(tag: String): Builder
        fun timeoutMs(ms: Long): Builder
        fun retry(count: Int): Builder
        fun expectedResponses(count: Int): Builder
        fun exclusive(): Builder
        fun matchRule(rule: MatchRule): Builder
        fun ackNak(config: AckNakConfig): Builder
        fun ackNakHandler(handler: AckNakHandler): Builder
        fun listener(listener: ResponseListener): Builder
        fun build(): SerialRequest
    }
}
```

默认值：`timeoutMs = 5000`、`retryCount = 0`、`expectedResponses = 1`、`exclusive = false`、`matchRule = null`（使用全局规则）。

### 6.3 响应与监听器

```kotlin
data class SerialResponse(
    val requestId: String,
    val tag: String,
    val data: ByteArray,
    val sequence: Int,          // 第几个响应，从 1 开始
    val receivedAtNanos: Long,
    val elapsedMs: Long
)

interface ResponseListener {
    fun onSent(requestId: String) {}
    fun onResponse(response: SerialResponse) {}
    fun onComplete(requestId: String) {}
    fun onFailure(requestId: String, error: SerialException) {}
}

interface ConnectionListener {
    fun onConnected(devicePath: String) {}
    fun onDisconnected(reason: String, error: Throwable?) {}
    fun onReconnecting(attempt: Int, delayMs: Long) {}
    fun onReconnectSucceeded(attempt: Int) {}
    fun onReconnectFailed(error: Throwable) {}
}

interface TrafficListener {
    fun onSend(requestId: String?, data: ByteArray, timestampNanos: Long) {}
    fun onReceive(data: ByteArray, timestampNanos: Long) {}
}

fun interface DataListener {
    fun onData(frame: ByteArray)
}

interface UnmatchedFrameListener {
    fun onUnmatched(frame: ByteArray, timestampNanos: Long)
}

fun interface ListenerHandle {
    fun remove()
}
```

### 6.4 拆包与匹配

```kotlin
interface FrameDecoder {
    fun feed(chunk: ByteArray, offset: Int = 0, length: Int = chunk.size): List<Frame>
    fun reset()
}

data class Frame(val bytes: ByteArray, val receivedAtNanos: Long)

fun interface MatchRule {
    fun matches(frame: ByteArray): Boolean
}
```

### 6.5 ACK/NAK

```kotlin
data class AckNakConfig(
    val ackTokens: List<ByteArray> = emptyList(),
    val nakTokens: List<ByteArray> = emptyList(),
    val ackTimeoutMs: Long = 1000,
    val ackRetryCount: Int = 0,
    val waitDataAfterAck: Boolean = false,
    val dataTimeoutMs: Long? = null
)

enum class AckNakKind { ACK, NAK, DATA, NEED_MORE }

interface AckNakHandler {
    fun classify(bytes: ByteArray): AckNakKind
    fun onAck(request: SerialRequest, consumed: ByteArray): AckAction
    fun onNak(request: SerialRequest, consumed: ByteArray): NakAction
}

sealed interface AckAction {
    data object Complete : AckAction
    data object AwaitData : AckAction
    data class Custom(val next: AckNakKind) : AckAction
}

sealed interface NakAction {
    data object Retry : NakAction
    data object Fail : NakAction
}
```

- 未提供 `AckNakHandler` 时，引擎使用 `AckNakConfig` 的默认实现。
- 提供 handler 时，完全接管该请求的 ACK/NAK 分类与动作。

## 7. 连接管理与重连

### 7.1 状态机

```mermaid
stateDiagram-v2
    [*] --> IDLE
    IDLE --> CONNECTING: connect()
    CONNECTING --> CONNECTED: 打开成功
    CONNECTING --> RECONNECT_WAIT: 打开失败且策略允许
    CONNECTING --> FAILED: 打开失败且策略不允许
    CONNECTING --> CLOSED: disconnect()
    CONNECTED --> LOST: 读 EOF / 写失败 / 持续 IO 异常
    CONNECTED --> CLOSED: disconnect()
    LOST --> RECONNECT_WAIT: 重试次数未耗尽
    LOST --> FAILED: 重试耗尽
    RECONNECT_WAIT --> CONNECTING: 延迟到期
    RECONNECT_WAIT --> CLOSED: disconnect()
    FAILED --> CONNECTING: connect()
    CLOSED --> CONNECTING: connect()
```

`ConnectionState`：`IDLE`、`CONNECTING`、`CONNECTED`、`LOST`、`RECONNECT_WAIT`、`FAILED`、`CLOSED`。

### 7.2 重连策略

```kotlin
data class ReconnectPolicy(
    val maxAttempts: Int = 3,          // <= 0 表示无限重试
    val initialDelayMs: Long = 1000,
    val maxDelayMs: Long = 30_000,
    val backoffFactor: Double = 2.0    // 1.0 表示固定间隔
) {
    fun delayFor(attempt: Int): Long
}
```

- `attempt` 从 1 开始，延迟 `initialDelayMs * backoffFactor^(attempt-1)`，不超过 `maxDelayMs`。
- 连接成功或手动断开后尝试计数归零。
- 策略校验：`initialDelayMs >= 500`，`maxAttempts` 与 `backoffFactor` 合理范围。

### 7.3 事件与副作用

| 事件 | 引擎动作 | 监听器 |
|---|---|---|
| 打开成功 | 启动 Reader；`state=CONNECTED`；重置重连计数 | `onConnected`；若为第 N 次重试成功，先 `onReconnectSucceeded` |
| 打开失败 | 按策略进入 `RECONNECT_WAIT` 或 `FAILED` | `onReconnecting(attempt, delay)` 或 `onReconnectFailed` |
| 连接中手动断开 | 取消打开（代次失效），丢弃迟到结果 | `onDisconnected("manual")` |
| 运行中断开 | 终结所有排队/在途请求为 `ConnectionLostException`；释放独占门；`state=LOST` | `onDisconnected(reason, error)` |
| 自动重连 | ConnectionWorker 重新打开，其余同上 | 重连成功/失败回调 |

### 7.4 断线时请求处理

- **排队未发送**：直接失败 `ConnectionLostException`，不留到重连后（避免长时间悬挂；调用方自行重试）。
- **在途请求**：失败并移除，超时结构同步清理。
- **独占请求**：失败并释放发送门。
- **被动监听器**：保留（监听的是会话，不是单次连接）。
- **统计**：计入 `connectionLostCount` 与失败数。

### 7.5 代次（generation）

每次打开/关闭递增 `connectionGeneration`。Reader 与 ConnectionWorker 的事件携带代次，EngineLoop 丢弃过期代次事件，解决“已断开但旧读线程又报数据/旧打开结果迟到”的竞态。

## 8. 帧组合（粘包/拆包）

### 8.1 接口约定

- 解码器只接收内存字节块，不持有 `InputStream`，不做阻塞 I/O。
- `feed` 可返回 0..n 个完整帧；内部保留未完成字节。
- `reset()` 在断线/重连、协议错误时清空内部缓冲。
- 帧数据必须复制，避免与内部缓冲区共享可变数组。

### 8.2 内置解码器

| 实现 | 规则 | 适用 |
|---|---|---|
| `RawChunkDecoder` | 每次 `read` 的字节块即一帧 | 兼容旧行为、调试 |
| `FixedLengthDecoder(length)` | 每 `length` 字节一帧 | 定长协议 |
| `LengthFieldDecoder(...)` | 按长度字段切帧 | 常见变长协议 |
| `DelimiterDecoder(delimiter)` | 按分隔符切帧 | 文本/行协议 |

`LengthFieldDecoder` 参数：

```kotlin
class LengthFieldDecoder(
    val lengthFieldOffset: Int,
    val lengthFieldSize: Int,          // 1/2/4
    val lengthIncludesHeader: Boolean,
    val lengthAdjust: Int = 0,        // 修正值
    val byteOrder: ByteOrder = BIG_ENDIAN,
    val maxFrameSize: Int = 64 * 1024,
    val overflowPolicy: OverflowPolicy = RESET
) : FrameDecoder
```

### 8.3 溢出与异常

- 缓冲区超过 `maxFrameSize`：
  - `RESET`：清空缓冲，统计 `frameOverflow`，继续接收。
  - `SKIP_ONE`：丢弃 1 字节后重新同步（用于可自同步的协议）。
  - `FAIL`：上报 `FrameOverflowException`，由上层决定是否断线。
- 帧校验（CRC 等）不属于拆包器职责，由 `MatchRule` 或业务层完成；文档给出示例。

### 8.4 自定义

实现 `FrameDecoder` 即可，示例（文档附录）：带帧头 `0xAA 0x55` + 长度 + CRC 的协议。

## 9. 发送队列与请求生命周期

### 9.1 队列结构

```kotlin
class SendQueue(maxPending: Int) {
    private val queue = ArrayDeque<RequestContext>()
    private var admittedCount = 0   // 已准入且未终态：排队 + 在途 + 待重试

    fun offer(ctx: RequestContext): Boolean   // 准入：admittedCount < maxPending
    fun requeueHead(ctx: RequestContext)      // 重试入队头，不再准入
    fun pollNext(): RequestContext?           // 严格队首 FIFO
    fun remove(requestId: String): Boolean
    fun clear(): List<RequestContext>
}
```

- 普通与 `exclusive` 请求共用同一 FIFO 队列，新请求严格按入队顺序发送；`exclusive` 不插队、不优先。
- 发送门由 EngineLoop 判断；门关闭时不出队、不写入，队列顺序保持不变。
- `admittedCount` 在请求进入终态时递减；重试不重新准入，不重复占用 `maxPending`。
- 非阻塞重试通过 `requeueHead` 插入队首，先于尚未开始发送的请求；阻塞重试不经过队列（见 §12.3）。
- 发送间隔 `sendIntervalMs`：两次写之间至少间隔该值（默认 0 或 10 ms），由 EngineLoop 的截止时间实现。
- 队列满抛 `QueueFullException`（异步入口通过 `onFailure` 返回）。

### 9.2 请求状态机

```mermaid
stateDiagram-v2
    [*] --> QUEUED
    QUEUED --> SENDING: 出队
    QUEUED --> CANCELLED: cancel()
    QUEUED --> FAILED: 断线/关闭
    SENDING --> WAITING_ACK: 写成功且配置 ACK
    SENDING --> WAITING_DATA: 写成功且无 ACK
    SENDING --> FAILED: 写失败
    WAITING_ACK --> WAITING_DATA: ACK 且 waitData
    WAITING_ACK --> COMPLETED: ACK 且无需数据
    WAITING_ACK --> RETRY_WAIT: NAK/ACK 超时且可重试
    WAITING_ACK --> FAILED: 重试耗尽
    WAITING_ACK --> CANCELLED: cancel()
    WAITING_DATA --> COMPLETED: 收满 expectedResponses
    WAITING_DATA --> RETRY_WAIT: 响应超时且零响应且可重试
    WAITING_DATA --> FAILED: 超时/NAK/断线
    WAITING_DATA --> CANCELLED: cancel()
    RETRY_WAIT --> QUEUED: 非阻塞重排队头
    RETRY_WAIT --> SENDING: 阻塞重试直接重发
    RETRY_WAIT --> CANCELLED: cancel()
    RETRY_WAIT --> FAILED: 断线/关闭
    COMPLETED --> [*]
    FAILED --> [*]
    CANCELLED --> [*]
```

终态：`COMPLETED`、`FAILED`、`CANCELLED`。每个请求只允许进入一次终态。

### 9.3 在途表

- `LinkedHashMap<String, RequestContext>` 保持发送顺序，用于按序匹配。
- 每个 `RequestContext` 记录：请求、状态、发送时间、最近响应时间、已收响应数、重试次数、ACK 阶段、截止时间句柄、generation。
- 帧匹配为 O(n) 线性扫描；`maxPendingRequests` 默认 100，足够。

### 9.4 发送流程

1. 入队：校验规则（请求级或全局至少一个）、校验 ACK 配置、生成 `requestId`。
2. EngineLoop 出队：发送门空闲时按 FIFO 取队首；发送门关闭时不出队、不写入。
3. 写 Transport：成功 → `writtenAt`、状态迁移、注册截止时间、`onSent`；失败 → 连接丢失流程。
4. 独占请求写完：关闭发送门，直到该请求进入终态；期间不写任何排队请求。

## 10. 匹配与分发

### 10.1 处理顺序

一个字节块到达后：

1. **ACK/NAK 检测**（仅当存在 `WAITING_ACK` 请求）：字节级前缀匹配，必要时消费 ACK/NAK。
2. **帧解码**：剩余字节进入 `FrameDecoder.feed`。
3. **请求匹配**：对每个完整帧，按发送顺序遍历在途请求：
   - 请求有 `matchRule` → 用它；
   - 否则用全局 `defaultMatchRule`；
   - 首个命中者消费该帧。
4. **被动监听**：所有 `DataListener` 按注册顺序检查规则，命中即回调；**不受帧是否被请求消费影响**。
5. **未命中**：若有 `UnmatchedFrameListener`，回调；统计 `unmatchedFrames`。
6. **全局流量监听**：`TrafficListener.onReceive` 在原始字节到达时已回调（不依赖匹配）。

### 10.2 优先级总结

```
ACK/NAK（字节级，仅 ACK 阶段）
  > 在途请求（发送顺序，请求规则 > 全局规则，首个命中消费）
  > 被动 DataListener（全部命中，不消费）
  > UnmatchedFrameListener（观测）
```

### 10.3 一发多收

- `expectedResponses = N`。
- 每命中一帧：`sequence++`，回调 `onResponse`。
- `sequence == N` → `COMPLETED`，回调 `onComplete`。
- 空闲超时（距最近一次命中）→ 若已收部分响应，`FAILED(RequestTimeoutException)`，不重试。
- `sendBlocking` / `sendSuspend` 只返回首个响应；协程需要完整列表时用 `sendAll`，回调方式则逐帧 `onResponse` 收集。

### 10.4 被动监听器

```kotlin
val handle = client.addDataListener(
    MatchRule { frame -> frame.size >= 2 && frame[0] == 0x55.toByte() }
) { frame -> /* 处理 */ }
handle.remove()
```

- 多个监听器独立命中。
- 监听器异常被隔离，不影响其他监听器与引擎。

### 10.5 全局收发监听

- `onSend`：写成功后回调，携带 `requestId` 与原始字节。
- `onReceive`：Reader 收到原始字节即回调（拆包前），便于抓全量报文。
- 两者都在 CallbackDispatcher 上执行。

## 11. ACK/NAK

### 11.1 检测器

```kotlin
class AckNakDetector(maxBufferBytes: Int = 256) {
    fun onBytes(
        chunk: ByteArray,
        waiting: List<RequestContext>,      // 按发送顺序的 WAITING_ACK 请求
    ): AckNakResult
}
```

- 仅在存在 `WAITING_ACK` 请求时启用；否则字节直接进入拆包。
- 内部维护前缀缓冲，支持 ACK 跨多次 `read` 到达。
- 匹配顺序：先 NAK 后 ACK（NAK 通常更短且不应被 ACK 前缀误判）；多个待 ACK 请求时归属发送顺序最早者。
- 判定：
  - 缓冲以某 NAK token 开头 → 消费，交引擎处理 NAK。
  - 缓冲以某 ACK token 开头 → 消费；若 `waitDataAfterAck`，剩余字节继续拆包；否则剩余字节按普通数据进入拆包（通常是下一帧）。
  - 缓冲是某 token 的严格前缀 → 等待更多字节（受 `ackTimeoutMs` 约束）。
  - 无法匹配 → 视为数据/协议异常，进入拆包并统计 `ackMismatch`。

### 11.2 ACK + 数据

```mermaid
sequenceDiagram
    participant App
    participant Client as SerialClient
    participant Engine as SessionEngine
    participant Det as AckNakDetector
    participant Dec as FrameDecoder
    participant Dev as 串口设备

    App->>Client: send(request, ackNak(waitData=true))
    Client->>Engine: SendRequest
    Engine->>Dev: write(payload)
    Engine->>Engine: WAITING_ACK + ackDeadline
    Dev-->>Engine: 0x06 + DATA...
    Engine->>Det: feed(chunk)
    Det->>Det: 匹配 ACK token，消费 0x06
    Det-->>Engine: Ack + 剩余 DATA
    Engine->>Engine: WAITING_DATA
    Engine->>Dec: feed(DATA)
    Dec-->>Engine: Frame
    Engine->>Engine: 匹配成功，COMPLETED
    Engine-->>App: onResponse / onComplete
```

### 11.3 默认行为

| 阶段 | 事件 | 动作 |
|---|---|---|
| WAITING_ACK | ACK，`waitData=false` | 完成，`onResponse`（响应为 ACK 字节） |
| WAITING_ACK | ACK，`waitData=true` | 转 WAITING_DATA，启动 data 超时 |
| WAITING_ACK | NAK | 可重试则重发，否则 `NakException` |
| WAITING_ACK | 超时 | 可重试则重发，否则 `RequestTimeoutException(ACK)` |
| WAITING_DATA | 收到数据 | 计数、回调；收满完成 |
| WAITING_DATA | 超时 | 零响应且可重试则重发，否则 `RequestTimeoutException(DATA)` |

### 11.4 自定义

- 请求级 `AckNakHandler` 优先于 `AckNakConfig`。
- 自定义示例：变长 ACK、带序号 ACK、ACK 需要业务层确认后再继续。
- handler 必须是纯函数式、快速返回；不得阻塞或回调用户。

## 12. 超时、重试、取消

### 12.1 截止时间队列

```kotlin
class DeadlineQueue {
    fun schedule(atNanos: Long, requestId: String, kind: DeadlineKind): Long
    fun cancel(handle: Long)
    fun nearestRemainingNanos(): Long
    fun pollExpired(nowNanos: Long): List<ExpiredDeadline>
}
```

- `DeadlineKind`：`RESPONSE`、`ACK`、`DATA`、`RETRY`、`RECONNECT`、`SEND_INTERVAL`。
- 同一请求的旧截止时间通过 generation/handle 失效，避免重复触发。
- 每次重发/收到响应刷新截止时间。

### 12.2 超时语义

- 响应超时自 `writtenAt` 起算。
- 多收场景：每次收到匹配帧刷新截止时间（空闲超时）。
- ACK 超时与数据超时分别配置；`dataTimeoutMs` 缺省时用 `timeoutMs`。
- 取消/完成/断线时移除所有相关截止时间。

### 12.3 重试规则

- ACK 阶段：NAK 或 ACK 超时 → 重发，计数加一，直到 `ackRetryCount`。
- 数据阶段：**仅在 `receivedCount == 0`** 时允许重试；已有部分响应后超时直接失败。
- 非阻塞请求重试：插入发送队列头部，先于尚未开始发送的请求，重新计时；不重新准入，不重复占用 `maxPending`。
- 阻塞（exclusive）请求重试：不进入发送队列，继续留在发送门所有者上，由 EngineLoop 直接重写；门的所有者与队列顺序不变，其他请求继续等待。
- 每次重试都经 `TrafficListener.onSend` 与统计。

### 12.4 取消

- `cancel(requestId)` 返回是否找到。
- 从队列/在途/截止时间结构中移除，进入 `CANCELLED`，回调 `onFailure(CancelledException)`。
- 已发出但未响应的请求无法撤回设备侧，文档明确。

## 13. 阻塞（独占）请求

- `exclusive()` 只控制发送门，不控制排队位置；与普通请求共用 §9.1 的 FIFO 队列。
- 写成功后关闭发送门：EngineLoop 不再写任何排队请求，直到该请求进入终态。
- 接收、拆包、匹配、被动监听、全局监听不受影响。
- 超时重试期间发送门保持关闭；阻塞重试不重新入队（见 §12.3）。
- 取消/失败/断线立即释放发送门，并恢复队列发送。
- 入队时已有请求在途或排队：不抢占在途请求；排在前面的排队请求先发送（不等待其响应）；发送门从它实际写完开始生效。
- 当前不提供插队/优先发送 API；以后需要时按 §20 的扩展处理。

```mermaid
sequenceDiagram
    participant App
    participant Engine
    participant Dev as 设备
    App->>Engine: normal A
    Engine->>Dev: write A
    App->>Engine: exclusive B（入队）
    Engine->>Dev: write B（A 的响应可尚未到达；发送门关闭）
    App->>Engine: normal C（排队）
    Dev-->>Engine: A 的响应
    Engine->>Engine: A COMPLETED（不影响发送门）
    Dev-->>Engine: B 的响应
    Engine->>Engine: B COMPLETED，开门
    Engine->>Dev: write C
```

图中 B 前没有其他排队请求；若 B 入队时前面已有排队请求，则先发送它们再发送 B。

## 14. 同步 / 协程 / 回调

### 14.1 回调式

```kotlin
client.send(
    SerialRequest.Builder(bytes)
        .tag("read-status")
        .timeoutMs(1500)
        .retry(2)
        .matchRule { frame -> frame.size >= 4 && frame[0] == 0x01.toByte() }
        .listener(object : ResponseListener {
            override fun onResponse(response: SerialResponse) { /* ... */ }
            override fun onFailure(requestId: String, error: SerialException) { /* ... */ }
        })
        .build()
)
```

- 返回 `requestId`，可取消。
- 未连接时异步回调 `NotConnectedException`。
- 配置错误（无匹配规则、非法参数）同步抛 `ConfigurationException`。

### 14.2 同步阻塞

```kotlin
val response = client.sendBlocking(
    SerialRequest.Builder(bytes).timeoutMs(1500).build()
)
```

- 内部 `CompletableFuture.get(timeout + 缓冲)`，由 EngineLoop 完成。
- 超时抛 `RequestTimeoutException`；失败抛对应 `SerialException`。
- 禁止在 EngineLoop/回调线程中调用（文档警告；回调线程调用会占用回调线程但不死锁）。
- 多收只返回首个响应；完整列表用 §14.4 的 `sendAll`。

### 14.3 协程挂起

```kotlin
suspend fun readStatus(): SerialResponse =
    withContext(Dispatchers.IO) {
        client.sendSuspend(
            SerialRequest.Builder(bytes).timeoutMs(1500).build()
        )
    }
```

- `suspendCancellableCoroutine` + `CompletableFuture`；协程取消会调用 `cancel(requestId)`。
- `sendSuspend` / `sendAll` 与回调方式共享同一引擎路径，行为一致。

### 14.4 多收挂起

```kotlin
suspend fun readAll(): List<SerialResponse> =
    client.sendAll(
        SerialRequest.Builder(cmd)
            .expectedResponses(3)
            .timeoutMs(5000)
            .build()
    )
```

- 等待 `expectedResponses` 帧全部到达后返回不可变列表，按 `sequence` 升序；`expectedResponses` 必须 >= 1。
- 只有全部收到才返回；超时、NAK、断线、取消抛对应 `SerialException`。部分响应不随异常返回，需要逐帧处理时用回调。
- 协程取消会调用 `cancel(requestId)`；独占请求同时释放发送门。
- 持续推送、数量未知的场景不属于一发多收，使用被动 `DataListener`。

## 15. 调试与统计

### 15.1 调试模式

```kotlin
data class LogEvent(
    val timestampNanos: Long,
    val category: LogCategory,
    val level: LogLevel,
    val message: String,
    val bytes: ByteArray? = null,
    val requestId: String? = null
)

enum class LogCategory { CONN, IO, FRAME, MATCH, ACK, TIMEOUT, QUEUE, CALLBACK }
enum class LogLevel { DEBUG, INFO, WARN, ERROR }

interface SerialLogger {
    fun log(event: LogEvent)
}
```

开启 `debug(true)` 后记录：

- 每次打开/关闭/重连及耗时。
- 每次写入的完整 HEX 与请求 ID。
- 每次读取的原始字节 HEX。
- 拆包结果（帧数、每帧 HEX、缓冲残留）。
- 匹配过程（候选请求、命中规则、未命中）。
- ACK/NAK 判定与消费字节。
- 超时、重试、取消、终态。
- 队列长度、在途数变化。

默认实现输出 Android Logcat；可注入文件日志。文档说明调试模式的开销与建议仅在排障时开启。

### 15.2 统计

```kotlin
data class SerialStats(
    val connectAttempts: Long,
    val connectSuccesses: Long,
    val reconnects: Long,
    val connectionLostCount: Long,
    val requestsQueued: Long,
    val requestsSent: Long,
    val responsesReceived: Long,
    val successCount: Long,
    val failureCount: Long,
    val timeoutCount: Long,
    val retryCount: Long,
    val nakCount: Long,
    val cancelledCount: Long,
    val bytesSent: Long,
    val bytesReceived: Long,
    val avgResponseMs: Double,
    val minResponseMs: Long,
    val maxResponseMs: Long,
    val currentQueueSize: Int,
    val currentInflight: Int,
    val queueHighWatermark: Int,
    val framesDecoded: Long,
    val framesDropped: Long,
    val unmatchedFrames: Long,
    val callbackErrors: Long,
    val startedAtMillis: Long,
    val snapshotAtMillis: Long
)
```

- `stats(false)` 时所有打点短路，零额外开销；此时 `stats()` 返回零值快照，不抛异常。
- 计数器用 `LongAdder`/`AtomicLong`；延迟统计维护 count/sum/min/max。
- `stats()` 返回不可变快照；`resetStats()` 重置计数但保留启动时间。

## 16. 错误模型

```kotlin
enum class ErrorCode {
    NOT_CONNECTED, CONNECT_FAILED, CONNECTION_LOST, WRITE_FAILED,
    ACK_TIMEOUT, DATA_TIMEOUT, RESPONSE_TIMEOUT, NAK_REJECTED,
    QUEUE_FULL, CONFIGURATION, CANCELLED, CLOSED, FRAME_OVERFLOW
}

sealed class SerialException(
    val code: ErrorCode,
    override val message: String,
    override val cause: Throwable? = null,
    val requestId: String? = null
) : Exception(message, cause)

class NotConnectedException(...)
class ConnectException(...)
class ConnectionLostException(...)
class WriteException(...)
class RequestTimeoutException(val phase: TimeoutPhase, ...)
class NakException(...)
class QueueFullException(...)
class ConfigurationException(...)
class CancelledException(...)
class ClosedException(...)
class FrameOverflowException(...)
```

- 每个异常携带 `requestId`（适用时）与稳定错误码，便于上层分支处理。
- `RequestTimeoutException.phase`：`ACK`、`DATA`、`RESPONSE`。

## 17. 边界情况与对策

| 场景 | 结论 |
|---|---|
| 部分写入 / 写失败 | 视为连接丢失；在途请求失败；进入重连 |
| 读取 EOF / 持续 IO 异常 | 连续错误阈值（默认 10）后断线；单次异常记日志继续 |
| 帧到达与超时同时发生 | 先处理已入队帧事件，再处理截止时间 |
| 多字节 ACK 跨 read | `AckNakDetector` 前缀缓冲，等待补齐 |
| ACK 与数据同块 | 剥离 ACK，剩余字节继续拆包 |
| ACK 字节与数据帧冲突 | 要求 ACK/NAK token 与帧头不歧义；提供 `ackMismatch` 统计与调试日志 |
| 发送门持有期间入队 | 准入按已准入未终态总数（排队 + 在途 + 待重试）计数；超限 `QueueFullException` |
| 断线时排队请求 | 立即失败，不跨重连保留 |
| 重连期间新请求 | 快速失败 `NotConnectedException` |
| 回调抛异常 | 捕获、记日志、统计，不影响引擎与后续回调 |
| 回调线程阻塞 | 只影响回调队列；设上限并统计丢弃（可选策略） |
| 解码缓冲无限增长 | `maxFrameSize` 限制 + 溢出策略 |
| `disconnect()` 与打开/写入竞态 | generation 校验，过期事件丢弃 |
| 多收请求超时重试 | 已收到响应后不重试，直接失败 |
| 取消已发出的请求 | 引擎侧终结，但无法撤回已写入设备的数据 |
| `close()` 重复调用 | 幂等 |
| 统计关闭时读取 | `stats()` 返回零值快照，不抛异常 |

## 18. 测试策略

### 18.1 纯逻辑测试（JVM 单元测试）

- `FrameDecoder`：半包、粘包、连续多帧、超长、分隔符跨块、长度字段大小端、溢出策略。
- `AckNakDetector`：单字节/多字节 ACK、跨块、ACK+DATA、NAK、前缀歧义、超时。
- `MatchRule`/`MatchEngine`：请求规则优先、全局回退、多个被动监听、未命中。
- `DeadlineQueue`：到期顺序、取消、刷新。
- `StatsCollector`：并发计数、快照一致性。

### 18.2 引擎测试（假 Transport + 假时钟）

- `FakeTransport`：可注入读数据、捕获写数据、模拟打开失败/断开。
- `ManualClock`/手动触发截止时间，避免 `Thread.sleep`。
- 用例：一发一收、一发多收、阻塞门、ACK+数据、超时重试、断线清理、重连连成功/失败、取消、关闭。
- 阻塞请求排在普通请求之后时严格 FIFO，不插队；发送门从它实际写完开始生效。
- 普通请求 A 仍在等待响应时，紧邻其后的阻塞请求 B 可以被写出；A 的响应不影响 B 的门。
- 阻塞请求重试期间门不释放，且重试不进入发送队列。
- 非阻塞请求重试插入队首，先于尚未开始发送的排队请求。
- `sendAll` 收满返回全部响应；部分响应后超时抛 `RequestTimeoutException`，不返回部分列表。
- 断言：写序列、回调顺序、终态唯一、统计值。

### 18.3 真机验收矩阵

| 维度 | 用例 |
|---|---|
| 连接 | 正常打开、设备不存在、权限拒绝、打开中取消 |
| 重连 | 拔插设备、波特率错误、重试耗尽、手动断开不重连 |
| 收发 | 一发一收、一发多收、长帧、高频短帧、发送间隔 |
| 协议 | 定长、长度字段、分隔符、自定义解码器 |
| ACK/NAK | ACK、NAK、ACK+数据、多字节 ACK 拆分、自定义 handler |
| 阻塞 | 独占请求期间普通请求排队、超时释放 |
| 稳定性 | 连续运行 24h、内存曲线、队列高水位 |
| 观测 | 调试日志完整性、统计准确性 |

## 19. 与现有 ok-serialport 的复用与差异

### 19.1 直接复用

- `jni/SerialPort.kt`：JNI 打开/关闭、权限与 `su chmod` 逻辑。
- `jni/SerialPortFinder.kt`、`jni/model/Device.kt`、`Driver.kt`：设备枚举。
- `src/main/cpp/SerialPort.c/.h`：termios 配置。
- `utils/ByteUtils.kt`：HEX 转换。
- `SerialLogger` 概念：扩展为结构化日志。
- Demo App：作为新引擎的验收载体。

### 19.2 概念沿用但重写

| 旧 | 新 | 差异 |
|---|---|---|
| `AbsStickPacketHandle` | `FrameDecoder` | 纯内存、可测试、支持变长与溢出策略 |
| `AckNakConfig`/`AckNakRule` | `AckNakConfig`/`AckNakHandler` | 字节级检测、支持跨块与 ACK+数据、可自定义 |
| `ResponseProcess` 状态 | `RequestContext` | 显式状态机、请求 ID、终态唯一 |
| `PerformanceStats` | `SerialStats` | 更全指标、不可变快照 |
| 单监听器 | `ListenerHandle` 多监听 | 可注册多个、可移除 |
| 主线程回调 | `CallbackDispatcher` | 默认独立线程，可配置 |

### 19.3 迁移

- 新框架使用独立包 `com.ok.serialport.core`，旧 `com.ok.serialport` 保留。
- 文档给出旧 API → 新 API 的对照表（连接、发送、监听、统计）。
- 旧 Demo 可逐步切换到新 API；本次不实施。

## 20. 风险与演进

| 风险 | 影响 | 缓解 |
|---|---|---|
| EngineLoop 写入阻塞 | 超时事件顺延 | 帧长上限、发送分片、调试日志监控写耗时 |
| ACK token 与数据歧义 | 误判 ACK | 配置校验、`ackMismatch` 统计、调试日志、推荐 token 设计 |
| 回调线程积压 | 内存增长 | 有界队列 + 丢弃/阻塞策略可配 |
| JNI 打开慢 | 连接卡顿 | ConnectionWorker 隔离、可取消 |
| 单线程引擎吞吐上限 | 高频小帧场景 | 当前目标场景足够；后续可拆分匹配线程 |
| 多设备/多会话 | 单例模型不足 | 演进为 `SerialClient` 多实例 + 共享调度器 |

演进方向（不在本次范围）：

- 多端口会话管理与统一调度。
- 指标导出（Prometheus/本地文件）。
- USB/蓝牙 Transport 适配。
- 帧校验与协议 DSL。
- 发送优先级/插队发送（priority send），本次不实现。

## 附录 A：完整使用示例

### A.1 初始化与连接

```kotlin
val client = SerialClient.builder()
    .device("/dev/ttyS3", 115200)
    .dataBits(8)
    .stopBits(1)
    .parity(Parity.NONE)
    .frameDecoder(
        LengthFieldDecoder(
            lengthFieldOffset = 2,
            lengthFieldSize = 2,
            lengthIncludesHeader = true
        )
    )
    .reconnectPolicy(ReconnectPolicy(maxAttempts = 5, initialDelayMs = 1000))
    .defaultMatchRule { frame ->
        frame.size >= 4 && frame[0] == 0xAA.toByte() && frame[1] == 0x55.toByte()
    }
    .sendIntervalMs(10)
    .debug(true)
    .stats(true)
    .build()

client.addConnectionListener(object : ConnectionListener {
    override fun onConnected(devicePath: String) { /* ... */ }
    override fun onDisconnected(reason: String, error: Throwable?) { /* ... */ }
    override fun onReconnectSucceeded(attempt: Int) { /* ... */ }
})

client.connectBlocking(timeoutMs = 3000)
```

### A.2 一发一收

```kotlin
client.send(
    SerialRequest.Builder(byteArrayOf(0x01, 0x03, 0x00, 0x00, 0x00, 0x01))
        .tag("read-register")
        .timeoutMs(1000)
        .retry(2)
        .matchRule { frame -> frame[2] == 0x03.toByte() && frame[3] == 0x04.toByte() }
        .listener(object : ResponseListener {
            override fun onResponse(response: SerialResponse) {
                println("data=${response.data.toHex()}")
            }
            override fun onFailure(requestId: String, error: SerialException) {
                println("failed: ${error.code}")
            }
        })
        .build()
)
```

### A.3 一发多收

回调方式逐帧处理：

```kotlin
client.send(
    SerialRequest.Builder(cmd)
        .expectedResponses(3)
        .timeoutMs(5000)
        .matchRule { frame -> frame[0] == 0x02.toByte() }
        .listener(object : ResponseListener {
            override fun onResponse(response: SerialResponse) {
                println("part ${response.sequence}: ${response.data.toHex()}")
            }
            override fun onComplete(requestId: String) { /* 收满 3 帧 */ }
        })
        .build()
)
```

协程下也可以一次拿到完整列表：

```kotlin
val responses = client.sendAll(
    SerialRequest.Builder(cmd)
        .expectedResponses(3)
        .timeoutMs(5000)
        .matchRule { frame -> frame[0] == 0x02.toByte() }
        .build()
)
responses.forEach { println("part ${it.sequence}: ${it.data.toHex()}") }
```

### A.4 阻塞请求

```kotlin
val response = client.sendBlocking(
    SerialRequest.Builder(cmd)
        .exclusive()
        .timeoutMs(3000)
        .build()
)
```

### A.5 ACK + 数据

```kotlin
client.send(
    SerialRequest.Builder(cmd)
        .ackNak(
            AckNakConfig(
                ackTokens = listOf(byteArrayOf(0x06)),
                nakTokens = listOf(byteArrayOf(0x15)),
                ackTimeoutMs = 1000,
                ackRetryCount = 3,
                waitDataAfterAck = true,
                dataTimeoutMs = 3000
            )
        )
        .listener(listener)
        .build()
)
```

### A.6 监听与移除

```kotlin
val handle = client.addDataListener(
    MatchRule { frame -> frame[0] == 0x55.toByte() }
) { frame -> println("notify: ${frame.toHex()}") }

// 不再需要时
handle.remove()
```

### A.7 统计

```kotlin
val stats = client.stats()
println("sent=${stats.requestsSent}, success=${stats.successCount}, " +
        "avg=${stats.avgResponseMs}ms, queue=${stats.currentQueueSize}")
```

## 附录 B：已确认决策与剩余待评审点

已确认：

1. **多收语义**：`sendBlocking` / `sendSuspend` 只返回首个响应；完整多收用 `sendAll`（协程，返回完整列表）或回调逐帧 `onResponse`。
2. **断线时排队请求**：已排队未发送的请求立即失败 `ConnectionLostException`，不跨重连保留。
3. **回调默认线程**：独立单线程 `SerialCallback`；可通过 `callbacksOnMainThread(true)` 或自定义 Executor 覆盖。
4. **统计关闭时**：`stats()` 返回零值快照，不抛异常。
5. **重试排队**：非阻塞请求重试插入发送队列头部，先于尚未开始发送的请求；阻塞（exclusive）请求重试不重新入队，继续占用发送门直接重发。
6. **Flow 适配**：本次不引入 Flow；多收使用 `sendAll`，被动监听继续使用 `DataListener`。

剩余待评审（不阻塞文档产出，先按下列默认值写入）：

7. **ACK token 与帧头歧义**：默认要求 ACK/NAK token 与帧头不冲突，并在 `Builder.build()` 时做可检出的冲突校验；歧义帧计入 `ackMismatch`。若你的协议确实存在冲突，需要在文档中补充“ACK 优先/数据优先”的开关。
