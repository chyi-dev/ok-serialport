# 串口软件框架架构设计方案

> 本文为新架构基线。目标平台 Android 直连串口，语言 Kotlin。本文只描述设计，不包含实现代码；不修改现有代码与既有设计文档。

## 基线效力

**本文件是 `com.ok.serialport.core` 新实现的唯一设计基线。** 仓库内其他文档（`串口封装文档说明.md`、`README.md`、`ACK_NAK_TEST_CASES.md`、`.cursor/plans/*` 等）不作为本实现的规范依据；与本文冲突时，一律以本文为准。旧文档仅描述旧 `com.ok.serialport` 包，保持原样。

## 1. 背景与目标

### 1.1 背景

现有 `ok-serialport` 已可工作，但引擎存在结构性限制：

- `BaseStickPacketHandle` 一次 `read` 即一帧；`LenStickPacketHandle` 在阻塞读里按长度等到定长。两者都把阻塞读和帧解析耦合，缺少独立残包缓冲、一次 `feed` 多帧和可单测的纯内存解码器。
- 请求匹配依赖一把全局锁扫描 FIFO 队列；现有 `AckNakConfig.isAck(receive)` 拿整段读结果做判定，ACK 与数据同一次读到达时过不了。
- 回调强制切到 Android 主线程，引擎与 UI 生命周期耦合。
- 请求没有稳定 ID，超时、取消、重连时难以精确对应。
- 现有 `ResponseRule.match(request, receive)` 带请求参数；新草案的 `MatchRule.matches(frame)` 丢了请求，相同指令并发时无法关联，属于退步。
- 现有数据阶段超时重试只刷新等待时间、不重发；新草案改成零响应时整包重发，属于行为变更，需要写明。
- 现有请求/响应拦截器由有序 `FrameAdapter` 承接；`open(flags)` 保留在 `SerialConfig`。
- `cfmakeraw` 后没有显式设置 `VTIME`，阻塞读在无数据/拔线时不会返回；只靠读 EOF/写失败发现断线，在真机上会漏掉只读等待中的掉线。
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
- 不提供旧的 OkHttp 式请求/响应拦截器；改为有序的 `FrameAdapter`（发送正序 `encode`，回包逆序 `adapt`）。MDB 透传等协议适配放在应用示例，不进框架。`open` 的 `flags` 保留在 `SerialConfig`，默认 0。
- 本次不引入 Flow 适配；一发多收用 `sendAll` 或回调。
- 本次不产出实现代码。

## 2. 需求 → 设计映射

| # | 需求 | 设计落点 |
|---|---|---|
| 1 | 配置连接参数、发起连接 | `SerialClient.Builder`、`connect()`、`connectBlocking()` |
| 2 | 连接失败进入重连 | `ConnectionManager` 状态机、`ReconnectPolicy` |
| 3 | 读写中断进入重连 | Reader 异常/EOF/读空闲策略、Writer `WriteFailed` 统一上报 `onConnectionLost` |
| 4 | 可配置重连参数 | `ReconnectPolicy(maxAttempts, initialDelayMs, maxDelayMs, backoffFactor)` |
| 5 | 监听连接成功/断开/重连成功 | `ConnectionListener` 多播、`ListenerHandle.remove()` |
| 6 | 发送轮询队列、发完入等待队列 | EngineLoop + `SendQueue` + `InflightTable` |
| 7 | 读取轮询、拆包、匹配、回调 | Reader 线程 + `FrameDecoder` + `MatchEngine` + `CallbackDispatcher` |
| 8 | 一发一收 | `expectedResponses = 1`（默认） |
| 9 | 一发多收、数量限制 | `expectedResponses = N`，收满或空闲超时结束；`sendAll` 返回完整列表 |
| 10 | 指定数据监听、多监听、可移除 | `addDataListener(filter, listener): ListenerHandle` |
| 11 | 阻塞请求 | `exclusive()` 标记 + 发送门（与普通请求共用发送队列，按入队顺序） |
| 12 | 仅响应超时 | `timeoutMs`，自写完成起算 |
| 13 | 重试与次数 | `retry(count)`，零响应时才重发 |
| 14 | 全局收发监听 | `TrafficListener.onSend/onReceive` |
| 15 | 内置 ACK/NAK、ACK+数据 | `AckNakConfig` + 解码管线的控制 token 阶段 |
| 16 | 单请求自定义 ACK/NAK | 请求级 `AckNakHandler` |
| 17 | 请求规则优先于全局规则 | `SerialRequest.matchRule` > `defaultMatchRule`（均为 `matches(request, frame)`） |
| 18 | 自定义帧组合规则 | `FrameDecoder` 接口 + 内置实现 |
| 19 | 调试模式全量日志 | `debug(true)`、结构化 `LogEvent`、全量 HEX |
| 20 | 统计模式 | `stats(true)`、不可变 `SerialStats` |
| 21 | 同步/协程/回调调用 | `sendBlocking` / `sendSuspend` / `sendAll` / `send` |

## 3. 设计原则

1. **状态单线程独占**：所有可变状态只在 EngineLoop 上修改，避免大锁和跨线程状态不一致。
2. **I/O 与状态分离**：阻塞读、阻塞写、阻塞打开各自独立线程，只把事件投递给状态核心。
3. **协议可插拔**：拆包、匹配、ACK 识别都是接口，框架只提供默认实现与优先级规则。
4. **回调隔离**：监听器回调（`ResponseListener`/`ConnectionListener`/`TrafficListener`/`DataListener`/`UnmatchedFrameListener`）永不运行在引擎线程上，异常不影响引擎。**协议扩展点**（`MatchRule`、`AckNakHandler`、`FrameFilter`、`FrameDecoder`、`FrameAdapter`、`SerialLogger`）是纯函数式钩子，运行在 EngineLoop 上，必须快速返回、不得阻塞、不得回调用户（见 §5.7）。
5. **终态可控**：每个请求有且只有一个终态；断线、取消、超时、成功互斥。
6. **可观测**：调试与统计是一等能力，而非事后补丁。
7. **可测试**：解码器、匹配器、ACK 分类器是纯逻辑；引擎可注入假 Transport 与假时钟。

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
        SQ[SendQueue 统一发送队列]
        IT[InflightTable]
        DQ[DeadlineQueue]
        ME[MatchEngine]
        AD[ACK/NAK 解码阶段]
    end

    subgraph IO[I/O]
        TR[Transport 接口]
        NT[NativeTransport 复用现有 JNI]
        RD[Reader 线程]
        WR[Writer 线程]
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
        TR --> NT
    RD --> TR
    RD --> SE
    SE --> WR
    WR --> TR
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
| 连接层 | 执行打开/关闭/重连并投递事件；状态迁移由 EngineLoop 决定 | 不持有第二套状态机、不碰请求队列 |
| 引擎层 | 发送队列、在途表、拆包结果处理、匹配、超时、ACK 阶段、统计打点 | 不做阻塞 I/O、不回调用户 |
| I/O 层 | Reader/Writer 的阻塞读/阻塞写、JNI 打开/关闭、权限处理 | 不解析协议、不修改引擎状态 |
| 支撑层 | 拆包、回调分发、日志、统计 | 不修改引擎状态 |

### 4.2 包结构

```
com.ok.serialport.core
├── SerialClient.kt
├── SerialClientBuilder.kt
├── config/
│   ├── SerialConfig.kt
│   ├── ReconnectPolicy.kt
│   ├── ReadIdleAction.kt
│   ├── Parity.kt
│   └── AckNakConfig.kt
├── transport/
│   ├── Transport.kt
│   ├── NativeTransport.kt       // 包装现有 jni/SerialPort
│   └── DeviceInfo.kt
├── connection/
│   ├── ConnectionManager.kt
│   ├── ConnectionState.kt
│   └── ConnectionListener.kt
├── engine/
│   ├── SessionEngine.kt
│   ├── EngineCommand.kt
│   ├── SendQueue.kt
│   ├── Writer.kt
│   ├── InflightTable.kt
│   ├── DeadlineQueue.kt
│   └── RequestContext.kt
├── frame/
│   ├── FrameDecoder.kt
│   ├── FrameAdapter.kt
│   ├── FrameKind.kt
│   ├── OverflowPolicy.kt
│   ├── ControlTokenDecoder.kt
│   ├── RawChunkDecoder.kt
│   ├── FixedLengthDecoder.kt
│   ├── LengthFieldDecoder.kt
│   └── DelimiterDecoder.kt
├── ack/
│   ├── AckNakDecoder.kt
│   └── AckNakHandler.kt
├── match/
│   ├── MatchRule.kt
│   ├── FrameFilter.kt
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
    ├── ErrorCode.kt
    └── TimeoutPhase.kt
```

## 5. 线程模型

### 5.1 线程与职责

| 线程 | 数量 | 职责 | 阻塞点 |
|---|---|---|---|
| Reader | 1 | 循环读串口（可带空闲超时/`poll`），把字节块投递 EngineLoop | 串口读 |
| EngineLoop | 1 | 唯一的状态修改者：命令、出队、解码结果、匹配、超时、统计 | 队列 `poll(最近截止时间)` |
| Writer | 1 | 从深度 1 的写交接槽取待写字节，阻塞写 Transport，投递 `WriteCompleted` / `WriteFailed` | 串口写 |
| ConnectionWorker | 1 | JNI 打开/关闭/chmod/权限处理 | 打开设备、`su chmod` |
| CallbackDispatcher | 1 | 串行执行用户回调，保持产生顺序 | 用户回调 |

稳态通常只有 Reader、EngineLoop、Writer 和回调线程在跑；ConnectionWorker 只在连接/重连时工作，Writer 多数时间空闲。

### 5.2 状态归属

- `SendQueue`、`InflightTable`、`DeadlineQueue`、`ConnectionState`、发送门、**ACK 门**（§11.1）、`writeBlocked`、统计计数器：**只由 EngineLoop 读写**。
- Reader 只产生 `BytesReceived(chunk)` / `ReadIdle(generation)` 事件。
- Writer 只产生 `WriteCompleted(generation, requestId, writtenAtNanos)` / `WriteFailed(generation, requestId, error)` 事件。
- ConnectionWorker 只产生 `OpenResult(generation, success/error)` 事件；`connectionGeneration` 的递增和过期事件丢弃由 EngineLoop 做。
- API 调用方生成 `requestId`，再通过命令队列提交 `SendRequest`、`CancelRequest`、`Disconnect` 等命令。
- Reader → EngineLoop 的事件队列有界；满时阻塞 Reader，不丢字节。
- 回调线程只读取已构造好的不可变快照（`SerialResponse`、`SerialStats`）；完成阻塞等待和协程的动作在 EngineLoop，不在回调线程。
- `state`、`isConnected`、`SerialStats` 对外只发布 `@Volatile` 不可变快照，调用线程读到的是一致状态，不直接读引擎的可变字段。

### 5.3 引擎循环

```kotlin
while (running) {
    var handled = 0
    while (handled < MAX_EVENTS_PER_TURN) {          // 默认 64
        val event = eventQueue.poll(0, NANOSECONDS) ?: break
        handle(event)
        handled++
    }
    expireDeadlines()                                 // 每轮必执行，与事件积压无关
    if (handled == 0) {
        val timeoutNanos = deadlineQueue.nearestRemainingNanos()
        eventQueue.poll(timeoutNanos, NANOSECONDS)?.let(::handle)
        expireDeadlines()
    }
}
```

- 事件入队顺序即处理顺序，天然串行化。
- 截止时间使用 `System.nanoTime()`，避免系统时间跳变。
- **截止时间不会被入站流量饿死**：每轮最多处理 `MAX_EVENTS_PER_TURN` 个事件后无条件执行 `expireDeadlines()`；持续高频入站时，超时、重试、重连延迟仍按截止时间推进。
- 「先帧后超时」的有界定义：一轮内先处理该轮开始前最多 K 个已入队事件，再判超时；第 K+1 个及之后的事件留到下一轮，因此正好排在超时之后到达的帧不会被本轮优先处理。

### 5.4 写入策略

- EngineLoop 不执行阻塞写。出队后把待写字节交给独立的 Writer（深度 1 的写交接槽，见下）；EngineLoop 继续处理命令、入站帧、超时和取消。
- Writer 循环执行阻塞写；成功后投递 `WriteCompleted(writtenAtNanos)`，`IOException` 投递 `WriteFailed`。只有 `WriteCompleted` 之后才记录 `writtenAtNanos` 并启动响应超时。
- **写交接槽（writeSlot）深度 1、非阻塞**：同一时刻最多一笔请求的字节已交 Writer、未收尾。EngineLoop 用 `offer` 交付，已有在途写时立即返回并置 `writeBlocked`，停止继续出队。Writer 收尾时随 `WriteCompleted`/`WriteFailed` 一并投递 `WriteDrained`；EngineLoop 处理事件时清除 `writeBlocked` 并恢复出队。**引擎线程永不在 writeSlot 上阻塞**。深度 1 保证「已交出」的顺序就是上线顺序，也让 §8.5 的 token arm/disarm 不会跨请求串台。
- Writer 的停止/关闭信号走独立控制位（`AtomicBoolean` 或控制事件），不排在 `EventQueue` 末尾，避免写阻塞时关闭信号排在入站帧之后。
- Writer 阻塞只影响写侧，不影响 Reader、超时和回调。
- 约束：`maxFrameSize` 默认 64 KiB；超过上限的请求在入队时拒绝（`ConfigurationException`）。64 KiB 在 9600 bps 下可能要几十秒，这正是写必须离开 EngineLoop 的原因。
- `FileOutputStream.write(byte[])` 的契约是写完或抛 `IOException`，不是短写；如果 Transport 直接用 native `write`，短写由 Transport 循环写完或报 `WriteException`，不在引擎里假设。
- Transport 的写需要支持超时或中断（`O_NONBLOCK` + `poll` 或等价机制）；否则关闭时 Writer 可能卡在不可中断的 `write` 上，join 无法完成。

### 5.5 关闭顺序

1. 停止接受新命令（`closing = true`）。
2. 取消重连等待，ConnectionWorker 不再发起新的打开。
3. 通知 Writer 停止：不再接受新字节；当前 `write` 受写超时约束收尾（成功或失败），随后退出。
4. 通知 Reader 停止：`poll`/self-pipe/读空闲超时使其返回，不依赖“另一个线程 close fd 一定能唤醒阻塞 read”。
5. join Reader/Writer。
6. **ConnectionWorker 关闭 fd（fd 的唯一关闭者）**。此时已无阻塞在 fd 上的线程，避免 EBADF、部分写和 fd 号复用。
7. EngineLoop 终结所有排队/在途请求（`ClosedException`），清空发送队列、写交接槽和截止时间，`reset` 解码管线。
8. 停止 EngineLoop。
9. 等待 CallbackDispatcher 可靠队列排空（不丢弃终态回调；若用户回调长时间阻塞，关闭会等待，`callbackSlow` 持续告警），用户注入的 Executor 不主动关闭。

关闭信号不依赖 `EventQueue` 的排队顺序（见 §5.4），否则写阻塞时关闭会排在入站帧之后。

### 5.6 回调线程

- **v1 固定串行投递**：默认使用独立单线程 `SerialCallback`，保证顺序且不与 UI 耦合。
- `Builder.callbacksOnMainThread(true)` 使用 Android 主线程；`callbackExecutor(executor)` 必须是单线程或串行 Executor。多线程调度会破坏「同一请求、同一监听器按产生顺序投递」，不属于 v1；需要并发处理时由监听器内部自行分发。
- 发送成功/失败/完成由 EngineLoop 直接完成阻塞等待和协程，不经过回调线程；用户回调只做通知。
- 引擎线程与回调线程的禁调 API 清单统一见 §5.7（含 `connectBlocking` 与 `close`）。
- `onResponse` / `onComplete` / `onFailure` 是终态或关键回调，不丢弃；终态事件走独立可靠队列。该队列**不设硬上限**（每个请求的终态回调次数本身有界），引擎线程永不在其上阻塞；队列深度超过高水位时告警并计入 `callbackSlow`。只允许 `TrafficListener` 和调试日志类事件因拥挤被丢弃（计数）。
- `onSent` 在每次实际写入（含重试）后投递（§12.3）。
- 回调抛异常：捕获、记 `CALLBACK` 日志、统计 `callbackErrors`，继续处理后续回调。
- 同一请求、同一监听器的回调按产生顺序投递。

### 5.7 用户扩展点的执行线程

| 扩展点 | 执行线程 | 约束 |
|---|---|---|
| `MatchRule.matches` | EngineLoop | 纯函数、快速返回；不得阻塞、不得调用等待引擎的 API、不得回调用户 |
| `AckNakHandler.classify/onAck/onNak` | EngineLoop | 同上 |
| `FrameFilter.matches` | EngineLoop | 同上 |
| `FrameDecoder.feed/reset`、`ControlTokenAware.arm/disarm` | EngineLoop | 同上；不得持有 I/O |
| `FrameAdapter.encode/adapt` | EngineLoop | 同上；不得改输入数组；`adapt` 返回空列表即丢帧 |
| `SerialLogger.log` | EngineLoop（调试开启时） | 不得阻塞；建议只做入队或异步落盘 |
| `ResponseListener` / `ConnectionListener` / `TrafficListener` / `DataListener` / `UnmatchedFrameListener` | CallbackDispatcher | 可调用非阻塞 API；不得调用等待引擎的 API |
| `SerialClient.send` / `cancel` / `connect` / `disconnect` / `add*Listener` | 任意线程 | 非阻塞投递，线程安全 |

- 在 EngineLoop 或 CallbackDispatcher 线程调用 `sendBlocking` / `sendSuspend` / `sendAll` / `connectBlocking` / `close` 直接抛 `ConfigurationException`；`cancel` 非阻塞，不在禁用之列。
- 引擎线程上的扩展点若阻塞或间接等待引擎（例如在 `MatchRule` 里等待某个 future 完成），框架不保证不死锁；扩展点抛出的异常被捕获并计入日志/统计，不影响引擎继续运行。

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

    val state: ConnectionState               // getter 读取内部 @Volatile 快照，任意线程可读
    val isConnected: Boolean                 // 由 state 快照派生
    val devicePath: String

    // ---- 发送 ----
    fun send(request: SerialRequest): String
    fun sendBlocking(request: SerialRequest): SerialResponse
    suspend fun sendSuspend(request: SerialRequest): SerialResponse
    suspend fun sendAll(request: SerialRequest): List<SerialResponse>   // 收满 expectedResponses 后返回
    fun cancel(requestId: String, onResult: ((Result<Boolean>) -> Unit)? = null) // 非阻塞投递
    suspend fun cancelSuspend(requestId: String): Boolean               // true=找到并进入 CANCELLED

    // ---- 监听 ----
    fun addConnectionListener(listener: ConnectionListener): ListenerHandle
    fun addTrafficListener(listener: TrafficListener): ListenerHandle
    fun addDataListener(filter: FrameFilter, listener: DataListener): ListenerHandle
    fun addUnmatchedListener(listener: UnmatchedFrameListener): ListenerHandle

    // ---- 统计 ----
    fun stats(): SerialStats
    fun resetStats()

    class Builder {
        fun device(path: String, baudRate: Int): Builder
        fun dataBits(bits: Int): Builder
        fun stopBits(bits: Int): Builder
        fun parity(parity: Parity): Builder
        fun flags(flags: Int): Builder                 // open(2) flags，默认 0
        fun frameDecoder(decoder: FrameDecoder): Builder
        fun addFrameAdapter(adapter: FrameAdapter): Builder  // 可多次；发送正序 encode，回包逆序 adapt
        fun reconnectPolicy(policy: ReconnectPolicy): Builder
        fun defaultMatchRule(rule: MatchRule): Builder      // 非空重载，支持 SAM 转换
        fun clearDefaultMatchRule(): Builder                // 清除全局规则
        fun defaultAckNak(config: AckNakConfig?): Builder
        fun ackConcurrency(count: Int): Builder             // 允许同时 WAITING_ACK 的请求数，默认 1
        fun sendIntervalMs(ms: Long): Builder               // 默认 0，不额外限速
        fun maxPendingRequests(count: Int): Builder
        fun ioErrorThreshold(count: Int): Builder           // 连续 IO 错误阈值，默认 10
        fun readIdleTimeout(ms: Long, action: ReadIdleAction = ReadIdleAction.IGNORE): Builder
        fun readIdleProbe(probe: () -> Boolean): Builder     // PROBE 动作；返回 true=链路正常
        fun maxFrameSize(bytes: Int): Builder
        fun callbacksOnMainThread(enabled: Boolean): Builder
        fun callbackExecutor(executor: Executor): Builder   // 必须单线程/串行，保证投递顺序
        fun debug(enabled: Boolean): Builder
        fun stats(enabled: Boolean): Builder
        fun logger(logger: SerialLogger): Builder
        fun build(): SerialClient
    }
}

enum class Parity { NONE, ODD, EVEN }
```

### 6.2 请求

```kotlin
class SerialRequest private constructor(...) {
    val requestId: String
    val payload: ByteArray
    val tag: String
    val timeoutMs: Long
    val idleTimeoutMs: Long?        // 数据阶段 idle 超时；null 表示只看总截止
    val retryCount: Int
    val expectedResponses: Int
    val exclusive: Boolean
    val matchRule: MatchRule?
    val ackNakConfig: AckNakConfig?
    val ackNakHandler: AckNakHandler?
    val listener: ResponseListener?

    class Builder(payload: ByteArray) {
        fun tag(tag: String): Builder
        fun timeoutMs(ms: Long): Builder        // 自 writtenAt 起的总截止
        fun idleTimeoutMs(ms: Long): Builder    // 可选：每次命中后刷新的空闲超时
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

默认值：`timeoutMs = 5000`、`idleTimeoutMs = null`、`retryCount = 0`、`expectedResponses = 1`、`exclusive = false`、`matchRule = null`（使用全局规则）。

- `SerialRequest` 不是 `data class`：显式按内容实现 `equals`/`hashCode`（`contentEquals`/`contentHashCode`），构造时复制 `payload`，外部可变数组不能进入框架。同一规则适用于 `SerialResponse`、`Frame`、`LogEvent`。
- `expectedResponses = 0`：只发不等，写成功后直接 `COMPLETED`，此时不需要匹配规则。
- `expectedResponses >= 1` 且请求级和全局都没有匹配规则：发送前同步抛 `ConfigurationException`。
- `sendBlocking` / `sendSuspend` 要求 `expectedResponses == 1`；多收用 `sendAll` 或回调。

### 6.3 响应与监听器

```kotlin
class SerialResponse(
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

/** 支持控制 token 生效期的解码管线（§8.5）；配置 ACK 的请求要求管线实现它 */
interface ControlTokenAware {
    fun arm(ackTokens: List<ByteArray>, nakTokens: List<ByteArray>)
    fun disarm()
}

enum class FrameKind { DATA, ACK, NAK }

class Frame(
    val bytes: ByteArray,
    val receivedAtNanos: Long,
    val kind: FrameKind = FrameKind.DATA
)

fun interface MatchRule {
    fun matches(request: SerialRequest, frame: ByteArray): Boolean
}

fun interface FrameFilter {
    fun matches(frame: ByteArray): Boolean
}
```

- `Frame` / `SerialResponse` / `LogEvent` 的 `ByteArray` 字段是构造时复制的副本；相等性按内容实现，不按引用。

### 6.5 ACK/NAK

```kotlin
data class AckNakConfig(
    val ackTokens: List<ByteArray> = emptyList(),
    val nakTokens: List<ByteArray> = emptyList(),
    val ackTimeoutMs: Long = 1000,
    val ackRetryCount: Int = 0,
    val waitDataAfterAck: Boolean = false
)

interface AckNakHandler {
    fun classify(frame: Frame): FrameKind
    fun onAck(request: SerialRequest, consumed: Frame): AckAction
    fun onNak(request: SerialRequest, consumed: Frame): NakAction
}

sealed interface AckAction {
    data object Complete : AckAction
    data object AwaitData : AckAction
}

sealed interface NakAction {
    data object Retry : NakAction
    data object Fail : NakAction
}
```

下文表格与流程中的 `waitData` 均指 `AckNakConfig.waitDataAfterAck`。

- ACK 配置解析：请求级 `ackNakConfig` 非空时按类型覆盖全局 `defaultAckNak`；为空时使用全局；两者都为空表示该请求不等待 ACK。
- 未提供 `AckNakHandler` 时，引擎使用 `AckNakConfig` 的默认实现。
- 提供 handler 时，完全接管该请求的 ACK/NAK 分类与动作。
- `classify` 只接收完整控制帧/数据帧；半包由解码管线保留，不进入 handler。
- 同一时刻默认只允许一个 `WAITING_ACK`（ACK 门，§11.1）；需要多请求同时等待时，必须提高 `ackConcurrency` 并使用能按请求/序号区分的 handler，不能靠“最早者吃掉 token”。

## 7. 连接管理与重连

### 7.1 连接状态机（SessionEngine 持有）

```mermaid
stateDiagram-v2
    [*] --> IDLE
    IDLE --> CONNECTING: connect()
    CONNECTING --> CONNECTED: 打开成功
    CONNECTING --> RECONNECT_WAIT: 打开失败且策略允许
    CONNECTING --> FAILED: 打开失败且策略不允许
    CONNECTING --> CLOSED: disconnect()
    CONNECTED --> LOST: 读 EOF / 写失败 / 持续 IO 异常 / 读空闲策略判定 LOST
    CONNECTED --> CLOSED: disconnect()
    LOST --> RECONNECT_WAIT: 重试次数未耗尽
    LOST --> FAILED: 重试耗尽
    RECONNECT_WAIT --> CONNECTING: 延迟到期
    RECONNECT_WAIT --> CLOSED: disconnect()
    FAILED --> CONNECTING: connect()
    CLOSED --> CONNECTING: connect()（仅 disconnect 产生的 CLOSED）
```

`ConnectionState`：`IDLE`、`CONNECTING`、`CONNECTED`、`LOST`、`RECONNECT_WAIT`、`FAILED`、`CLOSED`。

连接状态由 `SessionEngine` 在 EngineLoop 上维护；`ConnectionManager` 只执行打开/关闭并投递事件，不持有第二套状态机。

- `connect()`：`CONNECTING` / `CONNECTED` / `RECONNECT_WAIT` 下幂等；只有 `IDLE` / `FAILED` / `LOST`，或 `disconnect()` 产生的 `CLOSED` 进入新的打开（`close()` 产生的 `CLOSED` 不可重连）。
- `connectBlocking(timeoutMs)`：等到 `CONNECTED`、`FAILED`、`CLOSED` 或超时；超时不取消后台重连。
- `disconnect()`：结束当前会话，状态置 `CLOSED`，之后可以再次 `connect()`。
- `close()`：终结操作。线程停止后，`connect()` / `send()` 抛 `ClosedException`，`cancel()` 的回调或 `cancelSuspend()` 以 `ClosedException` 失败，监听器清空，状态保持 `CLOSED`；状态图中的 `CLOSED → CONNECTING` 只适用于 `disconnect()` 产生的 `CLOSED`。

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

enum class ReadIdleAction { IGNORE, PROBE, LOST }
```

- `attempt` 从 1 开始，延迟 `initialDelayMs * backoffFactor^(attempt-1)`，不超过 `maxDelayMs`。
- 连接成功或手动断开后尝试计数归零。
- 策略校验：`initialDelayMs >= 500`，`maxAttempts` 与 `backoffFactor` 合理范围。
- 读空闲检测：`Builder.readIdleTimeout(ms, ReadIdleAction)`，默认 `(0, IGNORE)`。
  - `IGNORE`：仅计数/日志，不断线。
  - `PROBE`：空闲超时触发链路探测；探测失败进入 `LOST`。v1 的探测动作由 `Builder.readIdleProbe { }` 提供，在 EngineLoop 上同步执行，必须快速、非阻塞，返回 `true` 表示链路正常；未提供探测动作时 `PROBE` 退化为 `IGNORE` 并记 WARN。
  - `LOST`：空闲超时直接进入 `LOST`。
- Reader 用 `poll` 或 `VMIN=0`/`VTIME` 实现读超时；不能依赖另一个线程 close fd 唤醒阻塞 read。
- 读/写 IO 错误按**连续次数**统计，超过 `Builder.ioErrorThreshold(count)`（默认 10）判定连接丢失；单次异常记日志后继续。

### 7.3 事件与副作用

| 事件 | 引擎动作 | 监听器 |
|---|---|---|
| 打开成功 | 启动 Reader/Writer；`state=CONNECTED`；重置重连计数 | `onConnected`；若为第 N 次重试成功，先 `onReconnectSucceeded` |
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

### 7.6 重连路径的资源清理

进入 `LOST` 以及每次重连重新打开（`RECONNECT_WAIT → CONNECTING`）之前，EngineLoop 必须按顺序完成：

1. 清空**写交接槽（writeSlot）**：未写完的字节丢弃，旧 `WriteCompleted`/`WriteFailed` 携带的 generation 不再匹配，直接丢弃。
2. 清空发送队列：排队请求按 §7.4 失败，`RETRY_WAIT` 请求转 `FAILED`。
3. 取消所有截止时间句柄（`RESPONSE`/`ACK`/`DATA`/`RETRY`/`SEND_INTERVAL`），释放 ACK 门与发送门。
4. `reset()` 解码管线：清空残包缓冲并 `disarm` 控制 token（§8.5）；`armed` 状态不得跨连接保留。
5. 递增 `connectionGeneration`。

清理完成前不接受任何新的 `OpenResult`；清理后旧代次事件一律丢弃。否则旧连接的半帧、待写字节和过期回执会污染新连接。

## 8. 帧组合（粘包/拆包）

### 8.1 接口约定

- 解码器只接收内存字节块，不持有 `InputStream`，不做阻塞 I/O。
- `feed` 可返回 0..n 个完整帧；内部保留未完成字节。
- `reset()` 在断线/重连、协议错误时清空内部缓冲。
- 帧数据必须复制，避免与内部缓冲区共享可变数组。
- 解码管线可以组合：控制 token 解码器先切 ACK/NAK，再把剩余字节交给数据帧解码器；两者共享同一个缓冲归属，`reset()` 一次清空。
- 控制 token 的切分只在 **armed** 期间生效（§8.5）；未 armed 时管线不消费任何字节，`0x06`/`0x15` 等按普通数据帧解码。

### 8.2 内置解码器

| 实现 | 规则 | 适用 |
|---|---|---|
| `ControlTokenDecoder(inner)` | armed 期间先切 ACK/NAK 控制帧，剩余字节交给内层数据解码器；未 armed 时全部转交内层 | ACK/NAK 与数据同流 |
| `RawChunkDecoder` | 每次 `read` 的字节块即一帧 | 兼容旧行为、调试 |
| `FixedLengthDecoder(length)` | 每 `length` 字节一帧 | 定长协议 |
| `LengthFieldDecoder(...)` | 按长度字段切帧 | 常见变长协议 |
| `DelimiterDecoder(delimiter)` | 按分隔符切帧 | 文本/行协议 |

配置了 ACK 的请求要求解码管线实现 `ControlTokenAware`（通常用 `ControlTokenDecoder` 包裹数据解码器）；否则 `build()` 抛 `ConfigurationException`。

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

```kotlin
enum class OverflowPolicy { RESET, SKIP_ONE, FAIL }
```

- 缓冲区超过 `maxFrameSize`：
  - `RESET`：清空缓冲，统计 `frameOverflow`，继续接收。
  - `SKIP_ONE`：丢弃 1 字节后重新同步（用于可自同步的协议）。
  - `FAIL`：上报 `FrameOverflowException`，由上层决定是否断线。
- 帧校验（CRC 等）不属于拆包器职责，由 `MatchRule` 或业务层完成；文档给出示例。

### 8.4 自定义

实现 `FrameDecoder` 即可，示例（文档附录）：带帧头 `0xAA 0x55` + 长度 + CRC 的协议。

### 8.4.1 帧适配器

切帧之后、匹配之前的有序变换。`Builder.addFrameAdapter` 可注册多个：发送按注册顺序 `encode`，回包按相反顺序 `adapt`。列表为空时路径不变。`adapt` 返回空列表即丢帧。配了适配器时，ACK 可不要求 `ControlTokenAware` 解码器（由适配器标 `Frame.kind`）。协议特例（如 MDB ASCII 透传）写在应用示例，不进框架。

```kotlin
interface FrameAdapter {
    fun encode(request: SerialRequest, payload: ByteArray): ByteArray = payload
    fun adapt(frame: Frame, acks: List<ByteArray>, naks: List<ByteArray>): List<Frame> = listOf(frame)
}
```

### 8.5 控制 token 的生效期（arm / disarm）

ACK/NAK 的 token 是**请求级**配置，而解码管线是会话级对象，因此 token 不固定在构造时，而是由引擎在请求真正写入前动态生效：

```kotlin
class ControlTokenDecoder(private val inner: FrameDecoder) : FrameDecoder, ControlTokenAware
```

- **有效 token 集**：按类型合并——请求级 `AckNakConfig` 中非空的 `ackTokens`/`nakTokens` 覆盖全局默认的同类型列表；请求级未提供的类型沿用全局 `defaultAckNak`。
- **arm 时机**：EngineLoop 把该请求的待写字节交给 Writer 之前（真实写入前）调用 `arm`；重试时重新 `arm`。
- **disarm 时机**：请求进入 `WAITING_DATA` 或任一终态时调用 `disarm`。
- **快照语义**：一次 `feed` 在入口快照 armed 状态与 token 集，同一块内的切分不因中途状态迁移改变（保证 ACK+数据同块时剩余字节按数据帧解码）。
- **未 armed**：管线不消费任何字节，控制字节按数据帧解码，也不计 `ackMismatch`。
- **armed 且无法匹配**：计入 `ackMismatch` 并丢弃该 token，剩余字节继续按数据解码。
- **多字节 token**：按**最长前缀匹配**切分，短 token 是长 token 前缀时不会误切。
- `reset()` 清空残留缓冲并 `disarm`。

## 9. 发送队列与请求生命周期

### 9.1 队列结构

```kotlin
class SendQueue(maxPending: Int) {
    private val queue = ArrayDeque<RequestContext>()
    private var admittedCount = 0   // 已准入且未终态：排队 + 在途 + 待重试

    fun offer(ctx: RequestContext): Boolean   // 准入：admittedCount < maxPending
    fun requeueHead(ctx: RequestContext)      // 重试入队头，不再准入
    fun pollNext(sendable: (RequestContext) -> Boolean): RequestContext?  // 按入队顺序取第一个可发送者
    fun remove(requestId: String): Boolean
    fun clear(): List<RequestContext>
}
```

- 普通与 `exclusive` 请求共用同一队列，按入队顺序发送；`exclusive` 不插队、不优先。
- 发送门由 EngineLoop 判断；门关闭时不出队、不写入，队列顺序保持不变。
- 出队规则统一为「按入队顺序取第一个可发送请求」，不是无条件的严格队首：**ACK 门**（§11.1）关闭时跳过带 ACK 的请求，继续查看后面的请求，不带 ACK 的请求照常发送；被跳过的请求保持在队列中的原位置，门打开后按原顺序继续发送（越它先发的非 ACK 请求不受影响）。
- `admittedCount` 在请求进入终态时递减；重试不重新准入，不重复占用 `maxPending`。
- 非阻塞重试通过 `requeueHead` 插入队首，先于尚未开始发送的请求；若重试请求带 ACK，仍受 ACK 门约束。阻塞重试不经过队列（见 §12.3）。
- 发送间隔 `sendIntervalMs`：两次写之间至少间隔该值（**默认 0，即不额外限速**），由 EngineLoop 的截止时间实现。
- 已有在途写（`writeBlocked`）时不出队，但引擎线程不会因此阻塞（§5.4）。
- 队列满时 `offer` 返回 false；`send()` 的准入在 EngineLoop 判定，通过 `onFailure` / future 返回 `QueueFullException`，不在调用线程同步抛。

### 9.2 请求状态机

```mermaid
stateDiagram-v2
    [*] --> QUEUED
    QUEUED --> SENDING: 出队
    QUEUED --> CANCELLED: cancel()
    QUEUED --> FAILED: 断线/关闭
    SENDING --> COMPLETED: 写成功且 expectedResponses = 0
    SENDING --> WAITING_ACK: 写成功且配置 ACK
    SENDING --> WAITING_DATA: 写成功且无 ACK
    SENDING --> FAILED: 写失败
    SENDING --> CANCELLED: cancel()（已交 Writer；WriteCompleted 后丢弃响应）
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

1. 调用线程：校验配置（请求级或全局匹配规则、ACK 配置、`expectedResponses`），生成 `requestId`；配置错误同步抛 `ConfigurationException`。
2. 入队：EngineLoop 做准入；队列满或未连接通过 `onFailure` / future 返回，不同步抛。
3. EngineLoop 出队：发送门空闲且 ACK 门允许时，按入队顺序取第一个可发送请求（§9.1）；否则不出队、不写入。待写字节交给 Writer（非阻塞 `offer`），不阻塞自己。
4. 带 ACK 的请求：交出写入前 `arm` 解码管线（§8.5）；`WAITING_ACK` 在 `WriteCompleted` 后进入；转入 `WAITING_DATA` 或终态时 `disarm`。
5. Writer 完成写：投递 `WriteCompleted`；EngineLoop 记录 `writtenAt`、状态迁移、注册截止时间、`onSent`；`WriteFailed` → 连接丢失流程。若请求已被 cancel（`CANCELLED`），丢弃响应、不启动超时。
6. 独占请求交出写入后：EngineLoop 不再派发后续请求；写完成后发送门保持关闭，直到该请求进入终态。

## 10. 匹配与分发

### 10.1 处理顺序

一个字节块到达后：

1. **解码管线**：原始字节只进入解码管线。管线在 armed 期间先切出控制 token（ACK/NAK），再把剩余字节交给数据 `FrameDecoder`；未 armed 时不切分，全部按数据解码（§8.5）。一次 `feed` 可返回控制帧和数据帧。控制与数据缓冲由同一管线持有，断线/代次失效时一起 `reset`。
2. **ACK/NAK 分类**（仅 armed 且存在 `WAITING_ACK` 请求）：只对完整控制帧分类，交给请求级 `AckNakHandler` 或默认 `AckNakConfig`；不再做第二套字节级前缀缓冲。未 armed 时不存在控制帧，控制字节按数据帧处理。
3. **请求匹配**：对每个完整数据帧，按发送顺序遍历在途请求：
   - 请求有 `matchRule` → 用 `matches(request, frame)`；
   - 否则用全局 `defaultMatchRule`（拿得到当前请求；多个在途时只作兜底，必须能区分响应）；
   - 首个命中者消费该帧。
4. **被动监听**：所有 `DataListener` 用 `FrameFilter` 按注册顺序检查，命中即回调；**不受帧是否被请求消费影响**。
5. **未命中**：若有 `UnmatchedFrameListener`，回调；统计 `unmatchedFrames`。
6. **全局流量监听**：`TrafficListener.onReceive` 在原始字节到达时已回调（不依赖匹配）。

### 10.2 优先级总结

```
ACK/NAK 控制帧（完整帧分类）
  > 在途请求（发送顺序，matches(request, frame)，请求规则 > 全局兜底，首个命中消费）
  > 被动 DataListener（FrameFilter，全部命中，不消费）
  > UnmatchedFrameListener（观测）
```

全局 `defaultMatchRule` 在多个在途请求时无法区分相同响应；并发流水线必须使用请求级匹配规则。

### 10.3 一发多收

- `expectedResponses = N`（N >= 1）。
- 每命中一帧：`sequence++`，回调 `onResponse`。
- `sequence == N` → `COMPLETED`，回调 `onComplete`。
- **总截止** = `writtenAt + timeoutMs`，一定存在；可选 **idle 截止** = `最近一次命中 + idleTimeoutMs`，每次命中刷新。任一到期即 `FAILED(RequestTimeoutException(DATA))`；已收部分响应时不重试。总截止保证设备持续吐帧但凑不满 N 时不会永久挂起（§12.2）。
- 配置 ACK 且 `waitData = true` 时，ACK 帧不计入 `expectedResponses`；`waitData = false` 时 ACK 即唯一响应（§11.5）。
- `expectedResponses = 0`：只发不等，写成功即 `COMPLETED`，不进入 `WAITING_DATA`；该值与 `ackNakConfig` 互斥。
- `sendBlocking` / `sendSuspend` 要求 `expectedResponses == 1`；多收用 `sendAll` 或回调逐帧 `onResponse`。

### 10.4 被动监听器

```kotlin
val handle = client.addDataListener(
    FrameFilter { frame -> frame.size >= 2 && frame[0] == 0x55.toByte() }
) { frame -> /* 处理 */ }
handle.remove()
```

- 多个监听器独立命中。
- 监听器异常被隔离，不影响其他监听器与引擎。

### 10.5 全局收发监听

- `onSend`：`WriteCompleted` 后回调，携带 `requestId` 与原始字节。
- `onReceive`：Reader 收到原始字节即回调（拆包前），便于抓全量报文。
- 两者都在 CallbackDispatcher 上执行。

## 11. ACK/NAK

### 11.1 解码管线中的 ACK/NAK

ACK/NAK 不是引擎的第二套拆包器，而是解码管线的一个阶段：

- 原始字节只进入管线；armed 期间控制 token 解码器先切出 ACK/NAK，剩余字节交给数据帧解码器；未 armed 时全部按数据解码，不消费字节（§8.5）。
- 控制帧携带 `FrameKind.ACK` / `FrameKind.NAK`，数据帧为 `FrameKind.DATA`；自定义 handler 可以重新 `classify`。
- 控制 token 前缀缓冲与数据帧缓冲由同一管线持有；`reset()` 一次清空，断线/代次失效时不会出现“前缀字节归谁”的问题。
- 一次 `feed` 可以返回多个事件：控制帧 + 数据帧；ACK+数据就是同一次 `feed` 里连续的控制帧/数据帧。
- **ACK 门**：同一时刻最多 `ackConcurrency` 个 `WAITING_ACK` 请求（`Builder.ackConcurrency(count)`，默认 1）。门满时，带 ACK 的请求即使到达队首也不出队；不带 ACK 的请求照常发送（§9.1）。`exclusive` 请求带 ACK 时同样要等门空闲，避免在途出现超出并发数的 `WAITING_ACK`。
- ACK 门在请求交出写入时占用、进入终态时释放；`ackRetryCount` 重试期间不释放，请求保持门的所有权。
- 匹配顺序：先 NAK 后 ACK，避免短 NAK 被 ACK 前缀误判。
- armed 期间无法匹配的控制 token 计入 `ackMismatch` 并丢弃，剩余字节继续按数据解码；未 armed 时不产生控制帧，也不计 `ackMismatch`。
- 需要多个请求同时等待 ACK 时，必须把 `ackConcurrency` 调到对应值，并配置能按请求/序号区分的请求级 `AckNakHandler`；框架不提供“最早者吃掉 token”的语义。
- 自定义协议用组合解码器：先切 ACK/NAK 控制帧，再把剩余字节交给内层数据解码器；不要在引擎里做第二套拆包。

### 11.2 ACK + 数据

```mermaid
sequenceDiagram
    participant App
    participant Client as SerialClient
    participant Engine as SessionEngine
    participant Writer as Writer
    participant Pipe as 解码管线
    participant Dev as 串口设备

    App->>Client: send(request, ackNak(waitData=true))
    Client->>Engine: SendRequest
    Engine->>Pipe: arm(请求级 token ∪ 全局 token)
    Engine->>Writer: offer(payload)
    Writer->>Dev: write(payload)
    Writer-->>Engine: WriteCompleted
    Engine->>Engine: WAITING_ACK + ackDeadline
    Dev-->>Engine: 0x06 + DATA...
    Engine->>Pipe: feed(chunk)
    Pipe-->>Engine: Control(ACK) + Data Frame
    Engine->>Engine: WAITING_DATA
    Engine->>Pipe: disarm()
    Engine->>Engine: 匹配成功，COMPLETED
    Engine-->>App: onResponse / onComplete
```

### 11.3 默认行为

| 阶段 | 事件 | 动作 |
|---|---|---|
| WAITING_ACK | ACK，`waitData=false` | 完成，`onResponse`（响应为 ACK 字节） |
| WAITING_ACK | ACK，`waitData=true` | 转 WAITING_DATA，启用数据阶段的总截止与 idle 截止 |
| WAITING_ACK | NAK | 可重试则重发，否则 `NakException` |
| WAITING_ACK | 超时 | 可重试则重发，否则 `RequestTimeoutException(ACK)` |
| WAITING_DATA | 收到数据 | 计数、回调；收满完成 |
| WAITING_DATA | 总截止或 idle 截止到期 | 零响应且可重试则重发，否则 `RequestTimeoutException(DATA)` |

### 11.4 自定义

- 请求级 `AckNakHandler` 优先于 `AckNakConfig`。
- 自定义示例：变长 ACK、带序号 ACK、ACK 需要业务层确认后再继续。
- `classify(frame)` 只接完整帧；半包由解码管线处理，不会进入 handler。
- `NEED_MORE` / `Custom(next)` 不再存在；变长/带序号 ACK 在 `classify` 里按完整帧判断。
- 多 `WAITING_ACK` 仅在 `ackConcurrency > 1` 且请求级 handler 能区分响应时使用。
- handler 必须是纯函数式、快速返回；不得阻塞或回调用户。

### 11.5 ACK 与 `expectedResponses` 的组合语义

| 组合 | 语义 |
|---|---|
| 无 ACK | 写成功后进入 `WAITING_DATA`，收满 `expectedResponses` 个数据帧完成 |
| ACK + `waitData = false` | 只等待 ACK；收到 ACK 即完成，`onResponse` 的 `data` 为 ACK 字节，`sequence = 1`。要求 `expectedResponses == 1`，否则 `ConfigurationException` |
| ACK + `waitData = true` | ACK 只表示传输确认，不计入数据响应数；随后进入 `WAITING_DATA`，收满 `expectedResponses` 个数据帧完成 |
| `expectedResponses = 0` + 生效的 ACK 配置（请求级或全局） | 矛盾组合，`ConfigurationException` |
| `expectedResponses >= 1` 且无请求级/全局匹配规则 | `ConfigurationException`（§6.2） |

- `sequence` 口径：`waitData = true` 时只统计数据响应，ACK 不占序号；`waitData = false` 时该 ACK 就是唯一响应，`sequence = 1`。
- `elapsedMs`：ACK 完成取 ACK 到达时间，数据完成取最后一个数据帧到达时间。
- 超时口径见 §12.2：ACK 阶段用 `ackTimeoutMs`，数据阶段用总截止 + 可选 idle。
- `sendBlocking` 的等待超时只表示**调用方放弃等待**，不自动 cancel；要撤请求必须显式 `cancel`，此时请求可能仍在途（§12.4）。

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

- 响应超时自 `WriteCompleted` 的 `writtenAt` 起算。
- **总截止** = `writtenAt + timeoutMs`，所有等待响应的请求都有；每次重发写入都会更新 `writtenAt` 并重算总截止。`retry` 次数有限，因此请求最终一定会结束。
- **idle 截止**（可选，请求级 `idleTimeoutMs`）= `最近一次命中 + idleTimeoutMs`，每次匹配命中后刷新。
- 总截止与 idle 截止**任一到期即失败**（取先到期者）；未配置 `idleTimeoutMs` 时只看总截止。这样单帧超时不晚于 `timeoutMs`，多收也不会因持续吐帧而无限延长。
- 带 ACK 的请求：ACK 阶段按 `ackTimeoutMs`（含重试）判定，总截止同时生效，取先到期者；进入 `WAITING_DATA` 后再叠加 idle 截止。
- 数据阶段只有一个 idle 超时来源：请求级 `idleTimeoutMs`（默认 `null`）。`AckNakConfig` 不再有 `dataTimeoutMs`，新包无历史调用方，不保留兼容字段。
- ACK 阶段用 `AckNakConfig.ackTimeoutMs`；数据阶段用 `timeoutMs` 总截止 + `idleTimeoutMs`。
- 取消/完成/断线时移除所有相关截止时间。

### 12.3 重试规则

- `retry(count)` 与 `ackRetryCount` 分开计数，互不消耗。
- ACK 阶段：NAK 或 ACK 超时 → 消耗一次 `ackRetryCount`，整包重发，重新走 ACK。重发前重新 `arm` 解码管线，ACK 门全程不释放。
- 数据阶段：**仅在 `receivedCount == 0`** 时允许重试；消耗一次 `retry(count)`，整包重发并重新走 ACK（未配置 ACK 的请求直接重新等待数据）。已有部分响应后超时直接失败，不重试。
- 非阻塞请求重试：插入发送队列头部，先于尚未开始发送的请求，重新计时；不重新准入，不重复占用 `maxPending`。重试请求带 ACK 时仍受 ACK 门约束。
- 阻塞（exclusive）请求重试：不进入发送队列，继续留在发送门所有者上，由 EngineLoop 直接交给 Writer 重写；门的所有者与队列顺序不变，其他请求继续等待。
- 每次实际写入都经 `TrafficListener.onSend` 与 `ResponseListener.onSent`（含重试），计入统计并遵守 `sendIntervalMs`。

### 12.4 取消

- `cancel(requestId)` 是**非阻塞投递**。不传回调时忽略结果；传入 `onResult` 时，`Result.success(true)` 表示引擎处理命令时找到了该请求并转入 `CANCELLED`，`success(false)` 表示未找到或已终态，客户端已永久关闭时为 `Result.failure(ClosedException)`。`cancelSuspend(requestId)` 挂起直到同一结果，已永久关闭时抛 `ClosedException`。
- 从队列/在途/截止时间结构中移除，进入 `CANCELLED`，回调 `onFailure(CancelledException)`。
- 处于 `SENDING`（已交 Writer、未 `WriteCompleted`）的请求也可取消，进入 `CANCELLED`；`WriteCompleted` 到达后引擎发现已取消，丢弃响应、不启动超时。取消生效有“字节已交 Writer”的可见延迟，`onFailure` 可能在字节上线之后到达。
- 已写出但未响应的请求无法撤回设备侧；设备仍可能回应，引擎侧忽略该响应并计入 `unmatchedFrames`/`ackMismatch`（按是否 armed）。
- `send()` 后立即 `cancel()`：`SendRequest` 与 `CancelRequest` 跨线程入队顺序不确定；若 `cancel` 先被处理，返回 `false` 且请求随后仍会发出。需要确定取消时，等 `onSent` 或 `send()` 返回后的下一次同步点再调用。

## 13. 阻塞（独占）请求

- 本节采用 B 方案：`exclusive()` 只控制发送门，不控制排队位置；与普通请求共用 §9.1 的队列。
- 不等待在途请求：独占请求轮到队首、前面排队请求都已交出写入后，即可交给 Writer；前面已写出的普通请求仍在等待响应也没关系。
- 独占请求交给 Writer 后，EngineLoop 不再向 Writer 交任何后续请求，直到该请求进入终态；写完成后发送门保持关闭，响应超时从 `WriteCompleted` 起算。
- 带 ACK 的独占请求：交出写入前同样要等 ACK 门空闲并 `arm` 管线（§11.1、§8.5）；ACK 门在它进入终态时释放。
- 接收、拆包、匹配、被动监听、全局监听不受影响。
- 超时重试期间发送门保持关闭；阻塞重试不重新入队（见 §12.3）。
- 取消/失败/断线立即释放发送门，并恢复队列发送。
- 在途普通请求的响应可能在独占请求等待期间到达；必须用 `matches(request, frame)` 的请求级规则区分，不能依赖无法区分请求的全局规则，否则会误配。
- 当前不提供插队/优先发送 API；以后需要时按 §20 的扩展处理。

```mermaid
sequenceDiagram
    participant App
    participant Engine
    participant Writer as Writer
    participant Dev as 设备
    App->>Engine: normal A
    Engine->>Writer: write A
    Writer->>Dev: write A
    App->>Engine: exclusive B（入队）
    Engine->>Writer: write B（A 的响应可尚未到达）
    Writer->>Dev: write B（发送门关闭）
    App->>Engine: normal C（排队）
    Dev-->>Engine: A 的响应
    Engine->>Engine: A COMPLETED（不影响发送门）
    Dev-->>Engine: B 的响应
    Engine->>Engine: B COMPLETED，开门
    Engine->>Writer: write C
    Writer->>Dev: write C
```

图中 B 前没有其他排队请求；若 B 入队时前面已有排队请求，则先发送它们再发送 B。B 不等待 A 的响应；A 的响应在 B 等待期间到达是 B 方案允许的，必须由请求级匹配区分。

## 14. 同步 / 协程 / 回调

以下示例省略了匹配规则；实际请求需要请求级或全局匹配规则，或者设置 `expectedResponses = 0`。

### 14.1 回调式

```kotlin
client.send(
    SerialRequest.Builder(bytes)
        .tag("read-status")
        .timeoutMs(1500)
        .retry(2)
        .matchRule { request, frame -> frame.size >= 4 && frame[0] == 0x01.toByte() }
        .listener(object : ResponseListener {
            override fun onResponse(response: SerialResponse) { /* ... */ }
            override fun onFailure(requestId: String, error: SerialException) { /* ... */ }
        })
        .build()
)
```

- `requestId` 在调用线程生成；`send()` 返回后可取消。
- 配置错误（无匹配规则且 `expectedResponses > 0`、非法参数、ACK 配置）同步抛 `ConfigurationException`。
- 队列满、未连接、连接中、重连等待、已关闭等由 EngineLoop 判定，异步回调对应 `SerialException`；错误码按状态区分，不全部叫 `NotConnectedException`。
- `send()` 不同步抛 `QueueFullException` / `NotConnectedException`。
- `expectedResponses = 0` 时写成功即 `COMPLETED`，不需要匹配规则。

### 14.2 同步阻塞

```kotlin
val response = client.sendBlocking(
    SerialRequest.Builder(bytes).timeoutMs(1500).build()
)
```

- 内部等待 `timeout + 缓冲`，由 EngineLoop 直接完成，不经过回调线程。
- 超时抛 `RequestTimeoutException`；失败抛对应 `SerialException`。
- 禁止在 EngineLoop/CallbackDispatcher 线程调用，直接抛 `ConfigurationException`。
- 要求 `expectedResponses == 1`；多收用 §14.4 的 `sendAll` 或回调。

### 14.3 协程挂起

```kotlin
suspend fun readStatus(): SerialResponse =
    withContext(Dispatchers.IO) {
        client.sendSuspend(
            SerialRequest.Builder(bytes).timeoutMs(1500).build()
        )
    }
```

- `sendSuspend` 要求 `expectedResponses == 1`；`sendAll` 用于多收。
- 挂起由 EngineLoop 直接恢复；协程取消会调用 `cancel(requestId)`。
- 与回调方式共享同一引擎路径，行为一致。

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
class LogEvent(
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
    val callbackSlow: Long,
    val callbackQueueHighWatermark: Int,
    val startedAtMillis: Long,
    val snapshotAtMillis: Long
)
```

- `stats(false)` 时所有打点短路，零额外开销；此时 `stats()` 返回零值快照，不抛异常。
- `callbackSlow` 记录回调耗时超过阈值（默认 100 ms）的次数；`callbackQueueHighWatermark` 记录终态可靠队列历史最大深度（§5.6）。
- 计数器只在 EngineLoop 上用普通 `Long` 更新；延迟统计维护 count/sum/min/max。
- EngineLoop 发布不可变 `SerialStats` 快照（`@Volatile` 引用）；`stats()` 读取最新快照，避免跨线程读普通 `Long` 的数据竞争。
- `resetStats()` 通过命令队列在 EngineLoop 上执行；重置计数但保留启动时间。

## 16. 错误模型

```kotlin
enum class ErrorCode {
    NOT_CONNECTED, CONNECTING, RECONNECT_WAIT, CONNECT_FAILED, CONNECTION_LOST,
    WRITE_FAILED, ACK_TIMEOUT, DATA_TIMEOUT, RESPONSE_TIMEOUT, NAK_REJECTED,
    QUEUE_FULL, CONFIGURATION, CANCELLED, CLOSED, FRAME_OVERFLOW
}

enum class TimeoutPhase { ACK, DATA, RESPONSE }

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
- `send()` 按连接状态返回不同 code：`IDLE` → `NOT_CONNECTED`，`CONNECTING` → `CONNECTING`，`LOST` → `CONNECTION_LOST`，`RECONNECT_WAIT` → `RECONNECT_WAIT`，`FAILED` → `CONNECT_FAILED`，`CLOSED` → `CLOSED`。
- `RequestTimeoutException.phase`：`ACK`、`DATA`、`RESPONSE`。

## 17. 边界情况与对策

| 场景 | 结论 |
|---|---|
| 写失败（FileOutputStream 无短写；native write 短写由 Transport 处理） | Writer 投递 `WriteFailed`；视为连接丢失；在途请求失败；进入重连 |
| 读取 EOF / 持续 IO 异常 / 读空闲策略判定 LOST | 连续错误超过 `ioErrorThreshold`（默认 10）后断线；单次异常记日志继续；纯读等待拔线需配置 `readIdleTimeout`/PROBE，否则发现不了 |
| 帧到达与超时同时发生 | 每轮先处理最多 K 个已入队事件，再处理截止时间；高频入站下超时不会被饿死（§5.3） |
| 多字节 ACK 跨 read | 解码管线的控制 token 缓冲，等待补齐；与数据帧缓冲同步 `reset` |
| ACK 与数据同块 | 同一次 `feed` 返回控制帧 + 数据帧，按顺序处理 |
| ACK token 与数据字节冲突 | token 只在 armed 期间切分（§8.5）：没有 `WAITING_ACK` 时不消费任何字节；armed 期间无法匹配的 token 计 `ackMismatch`。协议本身无法区分时，由 `FrameDecoder` 或请求级 handler 定义优先级 |
| 发送门持有期间入队 | 准入按 `admittedCount` 计数；队列满时 `send()` 异步 `onFailure` |
| 写交接槽已有在途写 | `writeBlocked` 停止出队，`WriteDrained` 恢复；引擎线程不阻塞（§5.4） |
| ACK 门满 | 带 ACK 的请求跳过不出队，不带 ACK 的请求继续发送（§9.1） |
| `SENDING` 中取消 | 进入 `CANCELLED`；`WriteCompleted` 后丢弃响应、不启动超时（§12.4） |
| `sendBlocking` 超时 | 只表示调用方放弃等待，不自动 cancel；请求可能仍在途（§11.5） |
| exclusive 与在途普通请求 | B 方案：不等待；按入队顺序写，门从写完开始；依赖 `matches(request, frame)` 区分响应 |
| 纯读等待拔线 | 默认发现不了；配置 `readIdleTimeout` + PROBE/LOST 才能检测 |
| 断线时排队请求 | 立即失败，不跨重连保留 |
| 重连期间新请求 | 按状态异步返回 `NOT_CONNECTED`/`CONNECTING`/`RECONNECT_WAIT`/`CLOSED` 等错误码 |
| 回调抛异常 | 捕获、记日志、统计，不影响引擎与后续回调 |
| 回调线程阻塞 | 只影响回调队列；Traffic/日志可丢弃计数；`onResponse`/`onComplete`/`onFailure` 使用独立可靠队列，**不设硬上限、引擎线程不阻塞**，超过高水位记录 `callbackSlow` 与高水位（§5.6） |
| 解码缓冲无限增长 | `maxFrameSize` 限制 + 溢出策略 |
| `disconnect()` 与打开/写入竞态 | generation 校验，过期事件丢弃；关闭顺序见 §5.5（Reader/Writer 先停并 join，fd 最后由 ConnectionWorker 关闭） |
| 多收请求超时重试 | 已收到响应后不重试，直接失败 |
| 取消已发出的请求 | 引擎侧终结，但无法撤回已写入设备的数据 |
| `close()` 重复调用 | 幂等 |
| `close()` 之后调用 API | `connect`/`send` 抛 `ClosedException`，`cancel` 回调或 `cancelSuspend` 以 `ClosedException` 失败；状态保持 `CLOSED`（§7.1） |
| `disconnect()` 之后 | 状态 `CLOSED`，可再次 `connect()`（§7.1） |
| 统计关闭时读取 | `stats()` 返回零值快照，不抛异常 |

## 18. 测试策略

### 18.1 纯逻辑测试（JVM 单元测试）

- `FrameDecoder` / 解码管线：半包、粘包、连续多帧、超长、分隔符跨块、长度字段大小端、溢出策略；控制 token + 数据帧组合。
- ACK/NAK：单字节/多字节 ACK、跨块、ACK+DATA、NAK、前缀歧义、超时；只对完整帧分类；多 WAITING_ACK 的序号区分。
- `MatchRule`/`MatchEngine`：请求规则优先、全局回退、相同请求并发、`FrameFilter` 被动监听、未命中。
- `DeadlineQueue`：到期顺序、取消、刷新。
- `StatsCollector`：EngineLoop 单线程计数、快照一致性。

### 18.2 引擎测试（假 Transport + 假时钟）

- `FakeTransport`：可注入读数据、捕获写数据、模拟打开失败/断开。
- `ManualClock`/手动触发截止时间，避免 `Thread.sleep`。
- 用例：一发一收、一发多收、阻塞门、ACK+数据、超时重试、断线清理、重连连成功/失败、取消、关闭。
- ACK 门：两个带 ACK 请求时第二个不出队；不带 ACK 的请求可越过它发送；重试期间门不释放。
- token 生效期：未等待 ACK 时 `0x06` 出现在 payload 中按数据解码、不丢字节；armed 时 ACK+数据同块按顺序处理；请求级 token 覆盖全局同类型 token。
- 写背压：已有在途写时引擎不阻塞，超时、入站帧与关闭信号仍推进；`WriteDrained` 后恢复出队。
- 组合语义：`expectedResponses=0 + ACK` 与 `waitData=false + expectedResponses=2` 均抛 `ConfigurationException`；总截止到期时即使设备持续输出也失败。
- `SENDING` 中 cancel：`WriteCompleted` 后丢弃响应，终态为 `CANCELLED`。
- 截止时间不饿死：持续注入入站事件时超时/重试仍按时触发；单轮最多处理 K 个事件。
- 重连清理：旧连接的半帧、待写字节、过期 `WriteCompleted` 不进入新会话；重连后管线从 `disarm` 状态开始。
- `close()` 后 `connect`/`send` 抛 `ClosedException`，`cancel` 回调或 `cancelSuspend` 以 `ClosedException` 失败；`disconnect()` 后可再次 `connect`。
- 阻塞请求排在普通请求之后时按入队顺序发送、不插队；带 ACK 且 ACK 门满时按 §9.1 跳过等待，不算插队；发送门从它实际写完开始生效。
- 普通请求 A 仍在等待响应时，紧邻其后的阻塞请求 B 可以被写出；A 的响应不影响 B 的门。
- 阻塞请求重试期间门不释放，且重试不进入发送队列。
- 非阻塞请求重试插入队首，先于尚未开始发送的排队请求。
- `sendAll` 收满返回全部响应；部分响应后超时抛 `RequestTimeoutException`，不返回部分列表。
- Writer 阻塞不影响 EngineLoop：写未完成时超时/取消/入站帧仍推进；`WriteCompleted` 后才启动响应超时；`WriteFailed` 触发断线。
- 终态回调不丢：回调队列满时 `onResponse`/`onComplete`/`onFailure` 仍送达；在 EngineLoop/CallbackDispatcher 线程调用阻塞 API 抛 `ConfigurationException`。
- 相同请求并发时 `matches(request, frame)` 能区分响应；`expectedResponses = 0` 写成功即完成；无规则且 `expectedResponses > 0` 同步抛 `ConfigurationException`。
- 队列满/未连接走异步失败；`connect()` 幂等；`connectBlocking` 超时不取消重连；stats 快照一致；`readIdleTimeout` 触发 PROBE/LOST。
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

验收时框架独占端口；两个独立读工具同时读同一个 tty 不是受支持场景（读是竞争消费，不是广播），不要用它做吞吐对比。

## 19. 与现有 ok-serialport 的复用与差异

### 19.1 直接复用

- `jni/SerialPort.kt`：JNI 打开/关闭、权限与 `su chmod` 逻辑；保留 `open(flags)` 参数。
- `jni/SerialPortFinder.kt`、`jni/model/Device.kt`、`Driver.kt`：设备枚举。
- `src/main/cpp/SerialPort.c/.h`：termios 配置；保留 `open(flags)`，并按 `readIdleTimeout` 设置 `VMIN`/`VTIME` 或 `poll`。
- `utils/ByteUtils.kt`：HEX 转换。
- `SerialLogger` 概念：扩展为结构化日志。
- Demo App：作为新引擎的验收载体。

### 19.2 概念沿用但重写

| 旧 | 新 | 差异 |
|---|---|---|
| `AbsStickPacketHandle` | `FrameDecoder` | 纯内存、可测试、支持变长与溢出策略 |
| `AckNakConfig`/`AckNakRule` | `AckNakConfig`/`AckNakHandler` | 统一解码管线、完整控制帧分类、ACK+数据、可自定义 |
| `ResponseRule.match(request, receive)` | `MatchRule.matches(request, frame)` | 保留请求参数，相同指令并发可区分 |
| `ResponseProcess` 状态 | `RequestContext` | 显式状态机、请求 ID、终态唯一 |
| `PerformanceStats` | `SerialStats` | 更全指标、不可变快照 |
| 单监听器 | `ListenerHandle` 多监听 | 可注册多个、可移除 |
| 主线程回调 | `CallbackDispatcher` | 默认独立线程，可配置 |

### 19.3 迁移

- 新框架使用独立包 `com.ok.serialport.core`，旧 `com.ok.serialport` 保留。
- 文档给出旧 API → 新 API 的对照表（连接、发送、监听、统计）。
- 旧拦截器不原样迁移；用有序 `FrameAdapter` 替代（协议示例如 MDB ASCII 透传放在 demo）。`open` 的 `flags` 通过 `SerialConfig.flags` 保留。`SerialConfig` 是 Builder 构建出的内部不可变配置（`devicePath/baudRate/dataBits/stopBits/parity/flags/...` 的最终值），`Builder.flags()` 是写入 `flags` 的唯一公开入口，文档中不再出现第二套配置类型。
- 旧 Demo 可逐步切换到新 API；本次不实施。

## 20. 风险与演进

| 风险 | 影响 | 缓解 |
|---|---|---|
| Writer 写阻塞/写积压 | 写入延后、后续请求等待 | Writer 独立、深度 1 写交接、**非阻塞 offer + `writeBlocked`/`WriteDrained`**、写超时/断线、监控高水位；引擎线程不阻塞 |
| 解码管线 token 与数据歧义 | 误判 ACK | token 只在 armed 期间切分；协议无法区分时由 `FrameDecoder` 或请求级 handler 定义优先级；`ackMismatch` 统计 |
| 回调线程积压 | 内存增长 | Traffic/日志有界可丢；终态回调独立可靠队列**不设硬上限**，记 `callbackSlow` 与高水位，引擎线程不阻塞 |
| Reader 事件队列积压 | 内存增长/丢字节风险 | 有界队列，满时背压 Reader，监控高水位 |
| 纯读等待拔线 | 发现不了断线 | 配置 `readIdleTimeout` + PROBE/LOST |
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
    .defaultMatchRule { request, frame ->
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
        .matchRule { request, frame -> frame[2] == 0x03.toByte() && frame[3] == 0x04.toByte() }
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
        .matchRule { request, frame -> frame[0] == 0x02.toByte() }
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
        .matchRule { request, frame -> frame[0] == 0x02.toByte() }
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
                waitDataAfterAck = true
            )
        )
        .idleTimeoutMs(3000)
        .listener(listener)
        .build()
)
```

使用 ACK 时解码管线必须实现 `ControlTokenAware`：把 A.1 的 `frameDecoder` 改成 `ControlTokenDecoder(LengthFieldDecoder(...))`，否则 `build()` 抛 `ConfigurationException`（§8.2、§8.5）。

### A.6 监听与移除

```kotlin
val handle = client.addDataListener(
    FrameFilter { frame -> frame[0] == 0x55.toByte() }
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

## 附录 B：已确认决策

已确认：

1. **多收语义**：`sendBlocking` / `sendSuspend` 要求 `expectedResponses == 1`；完整多收用 `sendAll`（协程，返回完整列表）或回调逐帧 `onResponse`。
2. **断线时排队请求**：已排队未发送的请求立即失败 `ConnectionLostException`，不跨重连保留。
3. **回调与完成信号**：默认独立单线程 `SerialCallback`；阻塞等待和协程在 EngineLoop 完成；终态回调不丢弃、可靠队列不设硬上限、引擎线程不阻塞，超过高水位记 `callbackSlow`；在 EngineLoop/CallbackDispatcher 线程调用阻塞 API 抛 `ConfigurationException`。
4. **统计关闭时**：`stats()` 返回零值快照，不抛异常。
5. **重试排队**：非阻塞请求重试插入发送队列头部，先于尚未开始发送的请求；阻塞（exclusive）请求重试不重新入队，继续占用发送门直接重发。
6. **Flow 适配**：本次不引入 Flow；多收使用 `sendAll`，被动监听继续使用 `DataListener`。
7. **写线程**：Writer 独立于 EngineLoop；EngineLoop 只交出待写字节；`WriteCompleted` 后才启动响应超时；阻塞写不影响超时/取消/入站帧。
8. **匹配与只发不等**：`MatchRule.matches(request, frame)`；被动监听用 `FrameFilter`；`expectedResponses = 0` 写成功即 `COMPLETED`；无规则且 `expectedResponses > 0` 是配置错误。
9. **ACK/NAK 解码与生效期**：ACK/NAK 是解码管线的控制帧阶段，与数据帧共享缓冲归属；token 集 = 请求级 ∪ 全局默认（请求级覆盖同类型），真实写入前 `arm`、进入 `WAITING_DATA`/终态 `disarm`，未 armed 时不消费字节；**ACK 门**默认并发 1，门满时带 ACK 请求不出队、不带 ACK 请求照常发；需要并发时用 `ackConcurrency` 配可按序号区分的 handler。
10. **exclusive（B 方案）**：按入队顺序写，不等待在途普通请求；独占请求交出写入后不再派发后续请求，门保持到终态；响应区分依赖 `matches(request, frame)`。
11. **同步失败与连接状态**：配置错误同步抛；队列满/未连接/连接中/重连等待/已关闭由 EngineLoop 异步失败；`connect()` 幂等；`connectBlocking` 超时不取消重连；关闭顺序统一为 Reader/Writer 先停并 join、ConnectionWorker 最后关闭 fd（§5.5）。
12. **统计与非目标**：统计只在 EngineLoop 用普通 `Long` 更新并发布不可变快照；旧拦截器由有序 `FrameAdapter` 替代（MDB 等协议适配仅在 demo）；`open(flags)` 保留在 `SerialConfig`；读空闲检测通过 `readIdleTimeout` + `ReadIdleAction`。

本轮修订新增的已定口径：

13. **基线效力**：本文是 `com.ok.serialport.core` 新实现的唯一设计基线，仓库内其他文档不作为规范依据（见文首）。
14. **组合语义**：`waitData=true` 时 ACK 不计入 `expectedResponses`，`waitData=false` 时 ACK 即唯一响应（`sequence = 1`）；后者要求 `expectedResponses == 1`；`expectedResponses = 0` 与 `AckNakConfig` 互斥；数据阶段用总截止 + 可选 idle 截止（§11.5、§12.2）。
15. **扩展点线程**：`MatchRule`/`AckNakHandler`/`FrameFilter`/`FrameDecoder`/`FrameAdapter`/`SerialLogger` 在 EngineLoop 上执行，必须纯函数式、快速返回；监听器回调在 CallbackDispatcher（§5.7）。
16. **取消**：`cancel` 非阻塞投递，结果经 Kotlin 回调或 `cancelSuspend` 返回；`SENDING` 可取消，`WriteCompleted` 后丢弃响应（§12.4）。
17. **写背压**：非阻塞 `offer` + `writeBlocked`/`WriteDrained`；关闭信号走独立控制位，不排 `EventQueue`（§5.4）。
18. **`sendBlocking` 超时**：只表示调用方放弃等待，不自动 cancel；请求可能仍在途（§11.5）。
19. **`sendIntervalMs` 默认 0**，全文档唯一说法。
20. **`SerialConfig`**：Builder 内部构建的不可变配置；`Builder.flags()` 是 `flags` 的唯一公开入口（§19.3）。
21. **含 `ByteArray` 的类型**：`SerialRequest`/`SerialResponse`/`Frame`/`LogEvent` 用普通类并显式按内容实现 `equals`/`hashCode`（§6.2、§6.4）。

二轮终签新增：

22. **数据阶段超时唯一来源**：请求级 `idleTimeoutMs`（默认 `null`）；`AckNakConfig.dataTimeoutMs` 删除（§11.5、§12.2）。
23. **截止时间不被饿死**：每轮最多处理 K=64 个事件后必执行 `expireDeadlines()`（§5.3）。
24. **重连清理**：清空 writeSlot 与发送队列、失效全部 deadline、`reset` 并 `disarm` 解码管线、递增 generation（§7.6）。
25. **回调串行**：CallbackDispatcher 固定单线程或串行 Executor，多线程调度不在 v1（§5.1、§5.6）。
26. **命名**：`writeSlot` 指 Writer 交接槽，`SendQueue` 指发送队列，二者不混用（§5.4、§9.1）。
27. **PROBE v1**：探测动作由 `Builder.readIdleProbe { }` 提供，未提供时退化为 `IGNORE`（§7.2）。
28. **`disconnect()`/`close()` 边界**：`disconnect()` 后可再 `connect()`；`close()` 终结，后续 API 走 `ClosedException`（§7.1）。

原「ACK token 与帧头冲突的自动检测范围」已并入第 9 条：token 只在 armed 期间切分，未 armed 时按数据解码；armed 期间无法匹配的 token 计 `ackMismatch`。
