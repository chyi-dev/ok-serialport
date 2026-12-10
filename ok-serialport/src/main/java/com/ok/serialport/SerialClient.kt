package com.ok.serialport

import android.os.Handler
import android.os.Looper
import com.ok.serialport.config.AckNakConfig
import com.ok.serialport.config.Parity
import com.ok.serialport.config.ReadIdleAction
import com.ok.serialport.config.ReconnectPolicy
import com.ok.serialport.config.SerialConfig
import com.ok.serialport.connection.ConnectionListener
import com.ok.serialport.connection.ConnectionState
import com.ok.serialport.engine.EngineCommand
import com.ok.serialport.engine.NanoClock
import com.ok.serialport.engine.OneShot
import com.ok.serialport.engine.RequestContext
import com.ok.serialport.engine.SessionEngine
import com.ok.serialport.engine.SystemNanoClock
import com.ok.serialport.error.ClosedException
import com.ok.serialport.error.ConfigurationException
import com.ok.serialport.error.RequestTimeoutException
import com.ok.serialport.error.SerialException
import com.ok.serialport.error.TimeoutPhase
import com.ok.serialport.frame.ControlTokenAware
import com.ok.serialport.frame.FrameAdapter
import com.ok.serialport.frame.FrameDecoder
import com.ok.serialport.listener.DataListener
import com.ok.serialport.listener.ListenerHandle
import com.ok.serialport.listener.TrafficListener
import com.ok.serialport.listener.UnmatchedFrameListener
import com.ok.serialport.log.LogcatSerialLogger
import com.ok.serialport.log.SerialLogger
import com.ok.serialport.match.FrameFilter
import com.ok.serialport.match.MatchRule
import com.ok.serialport.stats.SerialStats
import com.ok.serialport.transport.NativeTransport
import com.ok.serialport.transport.Transport
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * 串口客户端入口。
 *
 * 发送有三种用法：`send` 走 [ResponseListener]；`sendBlocking` 阻塞等待；
 * `sendSuspend` / `sendAll` 挂起等待。监听器回调在回调线程，不在引擎线程。
 */
class SerialClient private constructor(
    private val config: SerialConfig,
    private val engine: SessionEngine,
    private val callbackExecutor: Executor,
    private val ownsCallbackExecutor: Boolean
) : AutoCloseable {

    /** 当前连接状态快照，任意线程可读。 */
    val state: ConnectionState
        get() = engine.state()

    /** 是否已连接，即 [state] 为 [ConnectionState.CONNECTED]。 */
    val isConnected: Boolean
        get() = state == ConnectionState.CONNECTED

    /** 构建时指定的设备路径。 */
    val devicePath: String
        get() = config.devicePath

    /** 非阻塞发起连接；已在连接中或已连接时幂等。 */
    fun connect() {
        ensureOpen()
        engine.offer(EngineCommand.Connect(null))
    }

    /**
     * 阻塞等到连接成功、失败或超时。
     * 超时返回 `false`，后台重连不会因此取消。
     */
    fun connectBlocking(timeoutMs: Long = 3000): Boolean {
        engine.ensureCallable()
        ensureOpen()
        val waiter = OneShot<Boolean>()
        engine.put(EngineCommand.Connect(waiter))
        return try {
            waiter.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            false
        }
    }

    /** 断开当前会话，之后仍可再次 [connect]。 */
    fun disconnect() {
        ensureOpen()
        engine.offer(EngineCommand.Disconnect)
    }

    /**
     * 永久关闭客户端。之后再调用 `connect` / `send` 会抛 [ClosedException]。
     * 最多等待约 20 秒排空回调；超时仍返回。
     */
    override fun close() {
        engine.ensureCallable()
        if (!engine.markClosed()) return
        val done = OneShot<Unit>()
        engine.put(EngineCommand.Close(done))
        try {
            done.await(20, TimeUnit.SECONDS)
        } catch (_: TimeoutException) {
            // shortcut: close waits up to 20s for callbacks, then returns
        }
        if (ownsCallbackExecutor && callbackExecutor is ExecutorService) {
            callbackExecutor.shutdown()
        }
    }

    /**
     * 非阻塞发送，结果经请求上的 [ResponseListener] 回调。
     * @return 请求 ID，可用于 [cancel]
     */
    fun send(request: SerialRequest): String {
        ensureOpen()
        validate(request)
        submit(request)
        return request.requestId
    }

    /**
     * 阻塞等待单条响应。要求 `expectedResponses == 1`。
     * 调用方等待超时只表示放弃等待，不会自动 [cancel]，请求可能仍在途。
     */
    fun sendBlocking(request: SerialRequest): SerialResponse {
        engine.ensureCallable()
        if (request.expectedResponses != 1) {
            throw ConfigurationException("sendBlocking requires expectedResponses == 1", request.requestId)
        }
        ensureOpen()
        validate(request)
        val ctx = submit(request)
        try {
            return ctx.done.await(request.timeoutMs + 1_000, TimeUnit.MILLISECONDS).first()
        } catch (_: TimeoutException) {
            throw RequestTimeoutException(TimeoutPhase.RESPONSE, request.requestId, "caller gave up waiting")
        } catch (error: SerialException) {
            throw error
        }
    }

    /** 挂起等待单条响应。要求 `expectedResponses == 1`；协程取消会投递 [cancel]。 */
    suspend fun sendSuspend(request: SerialRequest): SerialResponse {
        engine.ensureCallable()
        if (request.expectedResponses != 1) {
            throw ConfigurationException("sendSuspend requires expectedResponses == 1", request.requestId)
        }
        val responses = awaitResponses(request)
        return responses.first()
    }

    /** 挂起直到收满 `expectedResponses` 条响应；部分响应后失败不会返回已收到的列表。 */
    suspend fun sendAll(request: SerialRequest): List<SerialResponse> {
        engine.ensureCallable()
        if (request.expectedResponses < 1) {
            throw ConfigurationException("sendAll requires expectedResponses >= 1", request.requestId)
        }
        return awaitResponses(request)
    }

    /**
     * 非阻塞取消。不传 [onResult] 时忽略结果。
     * `Result.success(true)` 表示找到并进入取消；`success(false)` 表示未找到或已终态；
     * 客户端已永久关闭时为 `Result.failure(ClosedException)`。
     */
    fun cancel(requestId: String, onResult: ((Result<Boolean>) -> Unit)? = null) {
        if (engine.isPermanentlyClosed()) {
            onResult?.invoke(Result.failure(ClosedException(requestId)))
            return
        }
        val done = onResult?.let { callback ->
            OneShot<Boolean>().also { shot ->
                shot.listen { value, error ->
                    if (error != null) callback(Result.failure(error))
                    else callback(Result.success(value == true))
                }
            }
        }
        engine.offer(EngineCommand.Cancel(requestId, done))
    }

    /** 挂起直到取消命令处理完；已永久关闭时抛 [ClosedException]。 */
    suspend fun cancelSuspend(requestId: String): Boolean {
        return suspendCancellableCoroutine { continuation ->
            cancel(requestId) { result ->
                if (!continuation.isActive) return@cancel
                result.fold(
                    onSuccess = { continuation.resume(it) },
                    onFailure = { continuation.resumeWithException(it) }
                )
            }
        }
    }

    /** 注册连接状态监听，回调在回调线程。返回的句柄用于取消注册。 */
    fun addConnectionListener(listener: ConnectionListener): ListenerHandle {
        ensureOpen()
        engine.offer(EngineCommand.AddConnectionListener(listener))
        return ListenerHandle { engine.offer(EngineCommand.RemoveConnectionListener(listener)) }
    }

    /** 注册全局收发监听，回调在回调线程。返回的句柄用于取消注册。 */
    fun addTrafficListener(listener: TrafficListener): ListenerHandle {
        ensureOpen()
        engine.offer(EngineCommand.AddTrafficListener(listener))
        return ListenerHandle { engine.offer(EngineCommand.RemoveTrafficListener(listener)) }
    }

    /** 注册被动数据监听，帧需通过 [filter]。返回的句柄用于取消注册。 */
    fun addDataListener(filter: FrameFilter, listener: DataListener): ListenerHandle {
        ensureOpen()
        engine.offer(EngineCommand.AddDataListener(filter, listener))
        return ListenerHandle { engine.offer(EngineCommand.RemoveDataListener(listener)) }
    }

    /** 注册未被在途请求匹配的帧监听。返回的句柄用于取消注册。 */
    fun addUnmatchedListener(listener: UnmatchedFrameListener): ListenerHandle {
        ensureOpen()
        engine.offer(EngineCommand.AddUnmatchedListener(listener))
        return ListenerHandle { engine.offer(EngineCommand.RemoveUnmatchedListener(listener)) }
    }

    /** 当前统计快照；未开启统计时为全零。 */
    fun stats(): SerialStats = engine.stats()

    /** 清零统计计数。 */
    fun resetStats() {
        ensureOpen()
        engine.offer(EngineCommand.ResetStats)
    }

    /** 测试用：把引擎时钟推到 [toNanos] 并同步等待引擎处理。 */
    internal fun advanceClock(toNanos: Long) {
        val done = OneShot<Unit>()
        engine.offer(EngineCommand.AdvanceClock(toNanos, done))
        done.await(2, TimeUnit.SECONDS)
    }

    /** 入队发送；队列满时立即失败，并在回调线程通知 [SerialRequest.listener]。 */
    private fun submit(request: SerialRequest): RequestContext {
        val ctx = RequestContext(request)
        if (!engine.offer(EngineCommand.Send(ctx))) {
            val error = com.ok.serialport.error.QueueFullException(request.requestId, "command queue full")
            ctx.done.fail(error)
            request.listener?.let { listener ->
                callbackExecutor.execute { listener.onFailure(request.requestId, error) }
            }
        }
        return ctx
    }

    /** 挂起到请求终态；协程取消会 [cancel]。队列满时立即失败。 */
    private suspend fun awaitResponses(request: SerialRequest): List<SerialResponse> {
        ensureOpen()
        validate(request)
        val ctx = RequestContext(request)
        return suspendCancellableCoroutine { continuation ->
            ctx.done.listen { value, error ->
                if (!continuation.isActive) return@listen
                if (error != null) continuation.resumeWithException(unwrap(error, request.requestId))
                else continuation.resume(value!!)
            }
            if (!engine.offer(EngineCommand.Send(ctx))) {
                val error = com.ok.serialport.error.QueueFullException(request.requestId, "command queue full")
                ctx.done.fail(error)
                request.listener?.let { listener ->
                    callbackExecutor.execute { listener.onFailure(request.requestId, error) }
                }
            }
            continuation.invokeOnCancellation { cancel(request.requestId) }
        }
    }

    /** 已永久关闭时抛 [ClosedException]。 */
    private fun ensureOpen() {
        if (engine.isPermanentlyClosed()) throw ClosedException()
    }

    /** 校验帧长、ACK 与匹配规则，不合法抛 [ConfigurationException]。 */
    private fun validate(request: SerialRequest) {
        val id = request.requestId
        if (request.payload.size > config.maxFrameSize) {
            throw ConfigurationException("payload exceeds maxFrameSize", id)
        }
        val ack = request.ackNakHandler != null || request.ackNakConfig != null || config.defaultAckNak != null
        if (request.expectedResponses == 0 && ack) {
            throw ConfigurationException("expectedResponses = 0 conflicts with ACK", id)
        }
        if (request.expectedResponses >= 1 && request.matchRule == null && config.defaultMatchRule == null) {
            throw ConfigurationException("match rule required", id)
        }
        if (ack && config.frameDecoder !is ControlTokenAware && config.frameAdapters.isEmpty()) {
            throw ConfigurationException("ACK requires a ControlTokenAware decoder or frame adapter", id)
        }
        if (ack) {
            val ackConfig = request.ackNakConfig ?: config.defaultAckNak ?: AckNakConfig()
            if (!ackConfig.waitDataAfterAck && request.expectedResponses != 1) {
                throw ConfigurationException("waitData=false requires expectedResponses == 1", id)
            }
        }
    }

    /** 非 [SerialException] 一律包成 [ClosedException]。 */
    private fun unwrap(error: Throwable, requestId: String): SerialException {
        return error as? SerialException ?: ClosedException(requestId, error.message ?: "failed")
    }

    companion object {
        /** 新建尚未 [Builder.build] 的构建器。 */
        @JvmStatic
        fun builder(): Builder = Builder()
    }

    /** 构建 [SerialClient]。设备路径、波特率和帧解码器必填，校验失败抛 [ConfigurationException]。 */
    class Builder {
        private var devicePath: String? = null
        private var baudRate: Int? = null
        private var dataBits: Int = 8
        private var stopBits: Int = 1
        private var parity: Parity = Parity.NONE
        private var flags: Int = 0
        private var frameDecoder: FrameDecoder? = null
        private val frameAdapters = ArrayList<FrameAdapter>()
        private var reconnectPolicy: ReconnectPolicy = ReconnectPolicy()
        private var defaultMatchRule: MatchRule? = null
        private var defaultAckNak: AckNakConfig? = null
        private var ackConcurrency: Int = 1
        private var sendIntervalMs: Long = 0
        private var maxPendingRequests: Int = 100
        private var ioErrorThreshold: Int = 10
        private var readIdleTimeoutMs: Long = 0
        private var readIdleAction: ReadIdleAction = ReadIdleAction.IGNORE
        private var readIdleProbe: (() -> Boolean)? = null
        private var maxFrameSize: Int = 64 * 1024
        private var callbacksOnMainThread: Boolean = false
        private var callbackExecutor: Executor? = null
        private var debug: Boolean = false
        private var statsEnabled: Boolean = false
        private var logger: SerialLogger? = null
        private var transport: Transport? = null
        private var clock: NanoClock = SystemNanoClock

        /** 设备路径与波特率。路径不能为空白，波特率必须大于 0。 */
        fun device(path: String, baudRate: Int): Builder = apply {
            devicePath = path
            this.baudRate = baudRate
        }

        /** 数据位，必须在 5..8，默认 8。 */
        fun dataBits(bits: Int): Builder = apply { dataBits = bits }

        /** 停止位，只能是 1 或 2，默认 1。 */
        fun stopBits(bits: Int): Builder = apply { stopBits = bits }

        /** 校验位，默认 [Parity.NONE]。 */
        fun parity(parity: Parity): Builder = apply { this.parity = parity }

        /** open 额外 flags，默认 0。 */
        fun flags(flags: Int): Builder = apply { this.flags = flags }

        /** 帧解码器，[build] 时必填。 */
        fun frameDecoder(decoder: FrameDecoder): Builder = apply { frameDecoder = decoder }

        /** 追加帧适配器。ACK 可由此提供控制字，而不要求解码器实现 [ControlTokenAware]。 */
        fun addFrameAdapter(adapter: FrameAdapter): Builder = apply { frameAdapters.add(adapter) }

        /** 断线后的自动重连策略，默认最多 3 次。 */
        fun reconnectPolicy(policy: ReconnectPolicy): Builder = apply { reconnectPolicy = policy }

        /** 请求未指定匹配规则时使用的默认规则。 */
        fun defaultMatchRule(rule: MatchRule): Builder = apply { defaultMatchRule = rule }

        /** 去掉 [defaultMatchRule]。 */
        fun clearDefaultMatchRule(): Builder = apply { defaultMatchRule = null }

        /** 请求未单独指定时使用的默认 ACK/NAK；传 null 表示关闭。 */
        fun defaultAckNak(config: AckNakConfig?): Builder = apply { defaultAckNak = config }

        /** 同时处于 ACK 等待的请求上限，必须 >= 1，默认 1。 */
        fun ackConcurrency(count: Int): Builder = apply { ackConcurrency = count }

        /** 相邻写出的最小间隔（毫秒），必须 >= 0，默认 0。 */
        fun sendIntervalMs(ms: Long): Builder = apply { sendIntervalMs = ms }

        /** 待发送队列上限，必须 >= 1，默认 100。满了发送会立即失败。 */
        fun maxPendingRequests(count: Int): Builder = apply { maxPendingRequests = count }

        /** 连续 IO 错误达到该次数后判定断线，必须 >= 1，默认 10。 */
        fun ioErrorThreshold(count: Int): Builder = apply { ioErrorThreshold = count }

        /** 读空闲超时及动作。超时必须 >= 0，默认 0 且 [ReadIdleAction.IGNORE]。 */
        fun readIdleTimeout(ms: Long, action: ReadIdleAction = ReadIdleAction.IGNORE): Builder = apply {
            readIdleTimeoutMs = ms
            readIdleAction = action
        }

        /** 读空闲动作为 [ReadIdleAction.PROBE] 时调用的探测。 */
        fun readIdleProbe(probe: () -> Boolean): Builder = apply { readIdleProbe = probe }

        /** 单帧最大字节数，必须 > 0，默认 64KiB。超出的请求在发送前被拒绝。 */
        fun maxFrameSize(bytes: Int): Builder = apply { maxFrameSize = bytes }

        /** 为 true 时回调投到主线程。不能与 [callbackExecutor] 同时设置。 */
        fun callbacksOnMainThread(enabled: Boolean): Builder = apply { callbacksOnMainThread = enabled }

        /** 自定义回调执行器。不能与 [callbacksOnMainThread] 同时设置。 */
        fun callbackExecutor(executor: Executor): Builder = apply { callbackExecutor = executor }

        /** 为 true 且未设 [logger] 时，调试日志输出到 Logcat。 */
        fun debug(enabled: Boolean): Builder = apply { debug = enabled }

        /** 是否累计统计，默认关闭；关闭时 [SerialClient.stats] 返回全零。 */
        fun stats(enabled: Boolean): Builder = apply { statsEnabled = enabled }

        /** 调试日志输出。设置后不再改用默认 Logcat。 */
        fun logger(logger: SerialLogger): Builder = apply { this.logger = logger }

        /** 测试注入传输层，默认使用 [NativeTransport]。 */
        internal fun transport(transport: Transport): Builder = apply { this.transport = transport }

        /** 测试注入时钟，默认 [SystemNanoClock]。 */
        internal fun clock(clock: NanoClock): Builder = apply { this.clock = clock }

        /** 校验配置、启动引擎并返回客户端。失败抛 [ConfigurationException]。 */
        fun build(): SerialClient {
            val path = devicePath ?: throw ConfigurationException("device path is required")
            val baud = baudRate ?: throw ConfigurationException("baud rate is required")
            val decoder = frameDecoder ?: throw ConfigurationException("frameDecoder is required")
            if (path.isBlank()) throw ConfigurationException("device path is required")
            if (baud <= 0) throw ConfigurationException("baud rate must be > 0")
            if (dataBits !in 5..8) throw ConfigurationException("dataBits must be 5..8")
            if (stopBits != 1 && stopBits != 2) throw ConfigurationException("stopBits must be 1 or 2")
            if (ackConcurrency < 1) throw ConfigurationException("ackConcurrency must be >= 1")
            if (sendIntervalMs < 0) throw ConfigurationException("sendIntervalMs must be >= 0")
            if (maxPendingRequests < 1) throw ConfigurationException("maxPendingRequests must be >= 1")
            if (ioErrorThreshold < 1) throw ConfigurationException("ioErrorThreshold must be >= 1")
            if (readIdleTimeoutMs < 0) throw ConfigurationException("readIdleTimeout must be >= 0")
            if (maxFrameSize < 1) throw ConfigurationException("maxFrameSize must be > 0")
            if (callbacksOnMainThread && callbackExecutor != null) {
                throw ConfigurationException("choose callbacksOnMainThread or callbackExecutor")
            }
            if (defaultAckNak != null && decoder !is ControlTokenAware && frameAdapters.isEmpty()) {
                throw ConfigurationException("ACK requires a ControlTokenAware decoder or frame adapter")
            }
            val activeLogger = logger ?: if (debug) LogcatSerialLogger() else null
            val serialConfig = SerialConfig(
                devicePath = path,
                baudRate = baud,
                dataBits = dataBits,
                stopBits = stopBits,
                parity = parity,
                flags = flags,
                frameDecoder = decoder,
                frameAdapters = frameAdapters.toList(),
                reconnectPolicy = reconnectPolicy,
                defaultMatchRule = defaultMatchRule,
                defaultAckNak = defaultAckNak,
                ackConcurrency = ackConcurrency,
                sendIntervalMs = sendIntervalMs,
                maxPendingRequests = maxPendingRequests,
                ioErrorThreshold = ioErrorThreshold,
                readIdleTimeoutMs = readIdleTimeoutMs,
                readIdleAction = readIdleAction,
                readIdleProbe = readIdleProbe,
                maxFrameSize = maxFrameSize,
                callbacksOnMainThread = callbacksOnMainThread,
                callbackExecutor = callbackExecutor,
                debug = debug,
                statsEnabled = statsEnabled,
                logger = activeLogger
            )
            val ownsExecutor = callbackExecutor == null && !callbacksOnMainThread
            val executor = when {
                callbackExecutor != null -> callbackExecutor!!
                callbacksOnMainThread -> {
                    val handler = Handler(Looper.getMainLooper())
                    Executor { command -> handler.post(command) }
                }
                else -> Executors.newSingleThreadExecutor { runnable ->
                    Thread(runnable, "SerialCallback").apply { isDaemon = true }
                }
            }
            val engine = SessionEngine(serialConfig, transport ?: NativeTransport(), clock, executor)
            engine.start()
            return SerialClient(serialConfig, engine, executor, ownsExecutor)
        }
    }
}
