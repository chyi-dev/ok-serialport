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
import com.ok.serialport.transport.JniTransport
import com.ok.serialport.transport.Transport
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class SerialClient private constructor(
    private val config: SerialConfig,
    private val engine: SessionEngine,
    private val callbackExecutor: Executor,
    private val ownsCallbackExecutor: Boolean
) : AutoCloseable {

    val state: ConnectionState
        get() = engine.state()

    val isConnected: Boolean
        get() = state == ConnectionState.CONNECTED

    val devicePath: String
        get() = config.devicePath

    fun connect() {
        ensureOpen()
        engine.offer(EngineCommand.Connect(null))
    }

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

    fun disconnect() {
        ensureOpen()
        engine.offer(EngineCommand.Disconnect)
    }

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

    fun send(request: SerialRequest): String {
        ensureOpen()
        validate(request)
        submit(request)
        return request.requestId
    }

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

    suspend fun sendSuspend(request: SerialRequest): SerialResponse {
        engine.ensureCallable()
        if (request.expectedResponses != 1) {
            throw ConfigurationException("sendSuspend requires expectedResponses == 1", request.requestId)
        }
        val responses = awaitResponses(request)
        return responses.first()
    }

    suspend fun sendAll(request: SerialRequest): List<SerialResponse> {
        engine.ensureCallable()
        if (request.expectedResponses < 1) {
            throw ConfigurationException("sendAll requires expectedResponses >= 1", request.requestId)
        }
        return awaitResponses(request)
    }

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

    fun addConnectionListener(listener: ConnectionListener): ListenerHandle {
        ensureOpen()
        engine.offer(EngineCommand.AddConnectionListener(listener))
        return ListenerHandle { engine.offer(EngineCommand.RemoveConnectionListener(listener)) }
    }

    fun addTrafficListener(listener: TrafficListener): ListenerHandle {
        ensureOpen()
        engine.offer(EngineCommand.AddTrafficListener(listener))
        return ListenerHandle { engine.offer(EngineCommand.RemoveTrafficListener(listener)) }
    }

    fun addDataListener(filter: FrameFilter, listener: DataListener): ListenerHandle {
        ensureOpen()
        engine.offer(EngineCommand.AddDataListener(filter, listener))
        return ListenerHandle { engine.offer(EngineCommand.RemoveDataListener(listener)) }
    }

    fun addUnmatchedListener(listener: UnmatchedFrameListener): ListenerHandle {
        ensureOpen()
        engine.offer(EngineCommand.AddUnmatchedListener(listener))
        return ListenerHandle { engine.offer(EngineCommand.RemoveUnmatchedListener(listener)) }
    }

    fun stats(): SerialStats = engine.stats()

    fun resetStats() {
        ensureOpen()
        engine.offer(EngineCommand.ResetStats)
    }

    internal fun advanceClock(toNanos: Long) {
        val done = OneShot<Unit>()
        engine.offer(EngineCommand.AdvanceClock(toNanos, done))
        done.await(2, TimeUnit.SECONDS)
    }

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

    private fun ensureOpen() {
        if (engine.isPermanentlyClosed()) throw ClosedException()
    }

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

    private fun unwrap(error: Throwable, requestId: String): SerialException {
        return error as? SerialException ?: ClosedException(requestId, error.message ?: "failed")
    }

    companion object {
        @JvmStatic
        fun builder(): Builder = Builder()
    }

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

        fun device(path: String, baudRate: Int): Builder = apply {
            devicePath = path
            this.baudRate = baudRate
        }

        fun dataBits(bits: Int): Builder = apply { dataBits = bits }

        fun stopBits(bits: Int): Builder = apply { stopBits = bits }

        fun parity(parity: Parity): Builder = apply { this.parity = parity }

        fun flags(flags: Int): Builder = apply { this.flags = flags }

        fun frameDecoder(decoder: FrameDecoder): Builder = apply { frameDecoder = decoder }

        fun addFrameAdapter(adapter: FrameAdapter): Builder = apply { frameAdapters.add(adapter) }

        fun reconnectPolicy(policy: ReconnectPolicy): Builder = apply { reconnectPolicy = policy }

        fun defaultMatchRule(rule: MatchRule): Builder = apply { defaultMatchRule = rule }

        fun clearDefaultMatchRule(): Builder = apply { defaultMatchRule = null }

        fun defaultAckNak(config: AckNakConfig?): Builder = apply { defaultAckNak = config }

        fun ackConcurrency(count: Int): Builder = apply { ackConcurrency = count }

        fun sendIntervalMs(ms: Long): Builder = apply { sendIntervalMs = ms }

        fun maxPendingRequests(count: Int): Builder = apply { maxPendingRequests = count }

        fun ioErrorThreshold(count: Int): Builder = apply { ioErrorThreshold = count }

        fun readIdleTimeout(ms: Long, action: ReadIdleAction = ReadIdleAction.IGNORE): Builder = apply {
            readIdleTimeoutMs = ms
            readIdleAction = action
        }

        fun readIdleProbe(probe: () -> Boolean): Builder = apply { readIdleProbe = probe }

        fun maxFrameSize(bytes: Int): Builder = apply { maxFrameSize = bytes }

        fun callbacksOnMainThread(enabled: Boolean): Builder = apply { callbacksOnMainThread = enabled }

        fun callbackExecutor(executor: Executor): Builder = apply { callbackExecutor = executor }

        fun debug(enabled: Boolean): Builder = apply { debug = enabled }

        fun stats(enabled: Boolean): Builder = apply { statsEnabled = enabled }

        fun logger(logger: SerialLogger): Builder = apply { this.logger = logger }

        internal fun transport(transport: Transport): Builder = apply { this.transport = transport }

        internal fun clock(clock: NanoClock): Builder = apply { this.clock = clock }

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
            val engine = SessionEngine(serialConfig, transport ?: JniTransport(), clock, executor)
            engine.start()
            return SerialClient(serialConfig, engine, executor, ownsExecutor)
        }
    }
}
