package com.ok.serialport.engine

import com.ok.serialport.SerialRequest
import com.ok.serialport.SerialResponse
import com.ok.serialport.ack.AckAction
import com.ok.serialport.ack.AckNakHandler
import com.ok.serialport.ack.NakAction
import com.ok.serialport.config.AckNakConfig
import com.ok.serialport.config.ReadIdleAction
import com.ok.serialport.config.SerialConfig
import com.ok.serialport.connection.ConnectionListener
import com.ok.serialport.connection.ConnectionManager
import com.ok.serialport.connection.ConnectionState
import com.ok.serialport.error.CancelledException
import com.ok.serialport.error.ClosedException
import com.ok.serialport.error.ConfigurationException
import com.ok.serialport.error.ConnectException
import com.ok.serialport.error.ConnectionLostException
import com.ok.serialport.error.ErrorCode
import com.ok.serialport.error.FrameOverflowException
import com.ok.serialport.error.NakException
import com.ok.serialport.error.NotConnectedException
import com.ok.serialport.error.QueueFullException
import com.ok.serialport.error.RequestTimeoutException
import com.ok.serialport.error.SerialException
import com.ok.serialport.error.TimeoutPhase
import com.ok.serialport.frame.ControlTokenAware
import com.ok.serialport.frame.ControlTokenDecoder
import com.ok.serialport.frame.Frame
import com.ok.serialport.frame.FrameKind
import com.ok.serialport.frame.LengthFieldDecoder
import com.ok.serialport.listener.CallbackDispatcher
import com.ok.serialport.listener.DataListener
import com.ok.serialport.listener.TrafficListener
import com.ok.serialport.listener.UnmatchedFrameListener
import com.ok.serialport.log.LogCategory
import com.ok.serialport.log.LogEvent
import com.ok.serialport.log.LogLevel
import com.ok.serialport.match.FrameFilter
import com.ok.serialport.match.MatchEngine
import com.ok.serialport.stats.SerialStats
import com.ok.serialport.stats.StatsCollector
import com.ok.serialport.transport.Transport
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 单线程状态核心：队列、在途表、匹配、超时、ACK 门、连接状态只在本线程修改。
 *
 * 发送门：独占请求写出后到终态前不再派发后续请求。
 * ACK 门：同时 WAITING_ACK 的数量受 [SerialConfig.ackConcurrency] 限制。
 * 关闭顺序：先停 Reader/Writer 并 join，再关 fd，最后排空回调。
 */
internal class SessionEngine(
    private val config: SerialConfig,
    private val transport: Transport,
    private val clock: NanoClock,
    executor: Executor
) {
    /** 命令队列，容量 4096；满时 [offer] 返回 false。 */
    private val commands = LinkedBlockingQueue<EngineCommand>(4096)
    /** 回调线程。慢、出错或队列变深时回投 [EngineCommand.CallbackNote]。 */
    private val callbacks = CallbackDispatcher(executor) { slow, error, depth ->
        commands.offer(EngineCommand.CallbackNote(slow, error, depth))
    }
    private val sendQueue = SendQueue(config.maxPendingRequests)
    private val inflight = InflightTable()
    private val deadlines = DeadlineQueue()
    private val matchEngine = MatchEngine()
    private val collector = StatsCollector()
    private val connectionManager = ConnectionManager(transport, commands)
    /** 通知读写线程退出。 */
    private val stopThreads = AtomicBoolean(false)
    /** 读线程代次。断线或关闭时置 0，旧读结果被丢弃。 */
    private val readerGeneration = AtomicLong(0)
    private val writer = Writer(transport, commands, clock, stopThreads)
    /** 重连、发送间隔等不挂在单个请求上的截止句柄。 */
    private val globalDeadlines = HashMap<DeadlineKind, Long>()
    private val connectionListeners = ArrayList<ConnectionListener>()
    private val trafficListeners = ArrayList<TrafficListener>()
    private val dataListeners = ArrayList<DataRegistration>()
    private val unmatchedListeners = ArrayList<UnmatchedFrameListener>()
    /** 尚未完成的 [com.ok.serialport.SerialClient.connectBlocking] 等待者。 */
    private val connectWaiters = ArrayList<OneShot<Boolean>>()

    /** 对外可见的连接状态，任意线程可读。 */
    @Volatile var stateSnapshot: ConnectionState = ConnectionState.IDLE
        private set

    /** 最近一次统计快照。 */
    @Volatile private var statsSnapshot: SerialStats = SerialStats.zero()
    /** 引擎线程，用于拒绝在该线程上阻塞。 */
    @Volatile private var engineThread: Thread? = null
    /** 永久关闭已生效，之后发送和连接都会失败。 */
    @Volatile private var permanentlyClosed = false

    /** 引擎循环是否继续。 */
    private var running = true
    /** 关闭流程已开始，重复关闭直接完成。 */
    private var closeStarted = false
    /** 当前连接代次。过期的打开和读写结果直接丢弃。 */
    private var connectionGeneration = 0L
    /** 本轮已用的重连次数。 */
    private var reconnectAttempts = 0
    /** 写线程正占用唯一写槽。 */
    private var writeBlocked = false
    /** 独占请求的 requestId。终态前不再派发其它请求。 */
    private var sendGateOwner: String? = null
    /** 正占用 ACK 并发名额的请求数。 */
    private var ackHolders = 0
    /** 下一次允许写出的时间。未启用发送间隔时为 0。 */
    private var nextSendAt = 0L
    /** 当前连接上连续读错误次数。 */
    private var consecutiveIoErrors = 0
    /** 正在批量失败请求，期间不穿插派发或重武装解码器。 */
    private var bulkFail = false
    /** 测试推进时钟后，本轮截止扫描结束时要完成的等待者。 */
    private var pendingAdvance: OneShot<Unit>? = null
    private lateinit var readerThread: Thread
    private lateinit var writerThread: Thread

    /** 启动连接管理、读写线程和引擎线程。 */
    fun start() {
        connectionManager.start()
        readerThread = Thread({
            Reader(transport, commands, stopThreads, readerGeneration, config.readIdleTimeoutMs).loop()
        }, "SerialReader").apply { isDaemon = true; start() }
        writerThread = Thread({ writer.loop() }, "SerialWriter").apply { isDaemon = true; start() }
        Thread({ loop() }, "SerialEngine").apply { isDaemon = true; start() }
        publishStats()
    }

    /** 当前连接状态快照。 */
    fun state(): ConnectionState = stateSnapshot

    /** 是否已永久关闭。 */
    fun isPermanentlyClosed(): Boolean = permanentlyClosed

    /** 标记永久关闭。已标记时返回 false。 */
    fun markClosed(): Boolean {
        if (permanentlyClosed) return false
        permanentlyClosed = true
        return true
    }

    /** 统计快照。未开启统计时为全零。 */
    fun stats(): SerialStats = if (config.statsEnabled) statsSnapshot else SerialStats.zero()

    /** 禁止在引擎线程或回调线程上做阻塞调用。 */
    fun ensureCallable() {
        val current = Thread.currentThread()
        if (current == engineThread || callbacks.isCallbackThread()) {
            throw ConfigurationException("blocking call on engine or callback thread")
        }
    }

    /** 非阻塞入队。队列满返回 false。 */
    fun offer(command: EngineCommand): Boolean = commands.offer(command)

    /** 阻塞入队，直到命令被接受。 */
    fun put(command: EngineCommand) {
        commands.put(command)
    }

    /** 每轮最多处理 [MAX_EVENTS_PER_TURN] 条命令，然后扫描截止；空闲时等到下一条命令或最近截止。 */
    private fun loop() {
        engineThread = Thread.currentThread()
        while (running) {
            var handled = 0
            while (handled < MAX_EVENTS_PER_TURN) {
                val event = commands.poll() ?: break
                handle(event)
                handled++
            }
            expireDeadlines()
            if (handled == 0) {
                val wait = deadlines.nearestRemainingNanos(clock.nanoTime())
                try {
                    commands.poll(wait, TimeUnit.NANOSECONDS)?.let(::handle)
                } catch (_: InterruptedException) {
                    return
                }
                expireDeadlines()
            }
        }
    }

    /** 分发一条命令。帧溢出视为断线，其它异常只记日志。 */
    private fun handle(command: EngineCommand) {
        try {
            dispatch(command)
        } catch (overflow: FrameOverflowException) {
            onConnectionLost("frame overflow", overflow)
        } catch (error: Throwable) {
            log(LogCategory.CONN, LogLevel.ERROR, "engine ${error.message}", null, null)
        }
    }

    /** 按命令类型分发到对应处理。 */
    private fun dispatch(command: EngineCommand) {
        when (command) {
            is EngineCommand.Send -> onSend(command.ctx)
            is EngineCommand.Cancel -> onCancel(command.requestId, command.done)
            is EngineCommand.Connect -> onConnect(command.waiter)
            EngineCommand.Disconnect -> onDisconnect()
            is EngineCommand.Close -> onClose(command.done)
            is EngineCommand.CloseFinalize -> onCloseFinalize(command.done)
            EngineCommand.ResetStats -> {
                collector.reset()
                publishStats()
            }
            is EngineCommand.AdvanceClock -> {
                clock.advanceTo(command.toNanos)
                pendingAdvance = command.done
            }
            is EngineCommand.BytesReceived -> onBytes(command.generation, command.chunk)
            is EngineCommand.ReadIdle -> onReadIdle(command.generation)
            is EngineCommand.ReadFailed -> onReadFailed(command.generation, command.error)
            is EngineCommand.WriteCompleted -> onWriteCompleted(command.generation, command.requestId, command.writtenAtNanos)
            is EngineCommand.WriteFailed -> onWriteFailed(command.generation, command.requestId, command.error)
            is EngineCommand.OpenResult -> onOpenResult(command.generation, command.success, command.error)
            is EngineCommand.AddConnectionListener -> connectionListeners.add(command.listener)
            is EngineCommand.RemoveConnectionListener -> connectionListeners.remove(command.listener)
            is EngineCommand.AddTrafficListener -> trafficListeners.add(command.listener)
            is EngineCommand.RemoveTrafficListener -> trafficListeners.remove(command.listener)
            is EngineCommand.AddDataListener -> dataListeners.add(DataRegistration(command.filter, command.listener))
            is EngineCommand.RemoveDataListener -> dataListeners.removeAll { it.listener === command.listener }
            is EngineCommand.AddUnmatchedListener -> unmatchedListeners.add(command.listener)
            is EngineCommand.RemoveUnmatchedListener -> unmatchedListeners.remove(command.listener)
            is EngineCommand.CallbackNote -> onCallbackNote(command.slow, command.error, command.depth)
        }
    }

    /**
     * 处理连接命令。
     * [connectBlocking] 的等待者挂在 [connectWaiters]：成功为 true，重连失败为 false，永久关闭时 fail。
     */
    private fun onConnect(waiter: OneShot<Boolean>?) {
        if (permanentlyClosed) {
            waiter?.fail(ClosedException())
            return
        }
        when (stateSnapshot) {
            ConnectionState.CONNECTING, ConnectionState.RECONNECT_WAIT -> track(waiter)
            ConnectionState.CONNECTED -> waiter?.succeed(true)
            ConnectionState.IDLE, ConnectionState.FAILED, ConnectionState.LOST, ConnectionState.CLOSED -> {
                reconnectAttempts = 0
                startOpen(waiter)
            }
        }
    }

    /** 进入 CONNECTING，递增连接代次并请求打开设备。 */
    private fun startOpen(waiter: OneShot<Boolean>?) {
        track(waiter)
        stateSnapshot = ConnectionState.CONNECTING
        connectionGeneration++
        val generation = connectionGeneration
        count { connectAttempts++ }
        log(LogCategory.CONN, LogLevel.INFO, "opening generation $generation", null, null)
        connectionManager.requestOpen(generation, config)
    }

    /** 忽略过期代次。成功则进入 CONNECTED 并放行发送，失败则安排重连。 */
    private fun onOpenResult(generation: Long, success: Boolean, error: Throwable?) {
        if (generation != connectionGeneration || permanentlyClosed || stateSnapshot != ConnectionState.CONNECTING) return
        if (!success) {
            scheduleReconnect(error)
            return
        }
        val attempt = reconnectAttempts
        reconnectAttempts = 0
        consecutiveIoErrors = 0
        stateSnapshot = ConnectionState.CONNECTED
        readerGeneration.set(generation)
        count { connectSuccesses++ }
        if (attempt > 0) {
            eachConnection { it.onReconnectSucceeded(attempt) }
        }
        eachConnection { it.onConnected(config.devicePath) }
        completeWaiters(true)
        pumpSend()
    }

    /** 次数用尽进入 FAILED，否则进入 RECONNECT_WAIT 并预约重连。 */
    private fun scheduleReconnect(error: Throwable?) {
        if (permanentlyClosed) return
        val policy = config.reconnectPolicy
        if (policy.maxAttempts > 0 && reconnectAttempts >= policy.maxAttempts) {
            stateSnapshot = ConnectionState.FAILED
            eachConnection { it.onReconnectFailed(error ?: IOException("open failed")) }
            completeWaiters(false)
            return
        }
        reconnectAttempts++
        val delay = policy.delayFor(reconnectAttempts)
        stateSnapshot = ConnectionState.RECONNECT_WAIT
        count { reconnects++ }
        eachConnection { it.onReconnecting(reconnectAttempts, delay) }
        scheduleGlobal(DeadlineKind.RECONNECT, clock.nanoTime() + delay * 1_000_000L)
    }

    /** 重连到期：失败掉当前会话请求后再次打开。 */
    private fun onReconnectDue() {
        if (stateSnapshot != ConnectionState.RECONNECT_WAIT || permanentlyClosed) return
        failSession { ConnectionLostException(it.request.requestId, "reconnect") }
        startOpen(null)
    }

    /** 主动断开，之后仍可再连接。在途请求以断线失败。 */
    private fun onDisconnect() {
        if (permanentlyClosed) return
        if (stateSnapshot == ConnectionState.IDLE || stateSnapshot == ConnectionState.FAILED || stateSnapshot == ConnectionState.CLOSED) {
            stateSnapshot = ConnectionState.CLOSED
            return
        }
        failSession { ConnectionLostException(it.request.requestId, "manual") }
        reconnectAttempts = 0
        stateSnapshot = ConnectionState.CLOSED
        eachConnection { it.onDisconnected("manual", null) }
        completeWaiters(false)
        connectionManager.requestClose(null)
    }

    /**
     * 永久关闭：停读写线程并 join，再关 fd，最后经 [onCloseFinalize] 排空回调。
     * 进行中的 connect 等待者以 [ClosedException] 失败。
     */
    private fun onClose(done: OneShot<Unit>) {
        if (closeStarted) {
            done.succeed(Unit)
            return
        }
        closeStarted = true
        permanentlyClosed = true
        stopThreads.set(true)
        readerGeneration.set(0)
        failSession { ClosedException(it.request.requestId) }
        stateSnapshot = ConnectionState.CLOSED
        val waiters = connectWaiters.toList()
        connectWaiters.clear()
        for (waiter in waiters) {
            if (!waiter.isDone) waiter.fail(ClosedException())
        }
        val reader = readerThread
        val writerThread = this.writerThread
        Thread({
            try {
                reader.join(2_000)
                writerThread.join(2_000)
            } catch (_: InterruptedException) {
            }
            val closed = CountDownLatch(1)
            connectionManager.requestClose { closed.countDown() }
            try {
                closed.await(2_000, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
            }
            commands.offer(EngineCommand.CloseFinalize(done))
        }, "SerialClose").apply { isDaemon = true }.start()
    }

    /** 排空回调后停连接管理，并退出引擎循环。 */
    private fun onCloseFinalize(done: OneShot<Unit>) {
        callbacks.drain(15_000)
        connectionManager.stop()
        running = false
        done.succeed(Unit)
    }

    /** 已连接时判定断线，失败在途请求并安排重连。 */
    private fun onConnectionLost(reason: String, error: Throwable?) {
        if (permanentlyClosed || stateSnapshot != ConnectionState.CONNECTED) return
        failSession { ConnectionLostException(it.request.requestId, reason, error) }
        count { connectionLostCount++ }
        stateSnapshot = ConnectionState.LOST
        eachConnection { it.onDisconnected(reason, error) }
        connectionManager.requestClose(null)
        scheduleReconnect(error)
    }

    /** 清空在途与队列、复位门控和解码器，并作废当前连接代次。 */
    private fun failSession(errorFor: (RequestContext) -> SerialException) {
        readerGeneration.set(0)
        writer.clearSlot()
        writeBlocked = false
        nextSendAt = 0
        cancelGlobal(DeadlineKind.RECONNECT)
        cancelGlobal(DeadlineKind.SEND_INTERVAL)
        failAll(errorFor)
        deadlines.cancelAll()
        sendGateOwner = null
        ackHolders = 0
        config.frameDecoder.reset()
        connectionGeneration++
    }

    /** 仅在已连接时入队。已关闭或未连接则立即失败。 */
    private fun onSend(ctx: RequestContext) {
        if (permanentlyClosed) {
            failImmediate(ctx, ClosedException(ctx.request.requestId))
            return
        }
        if (stateSnapshot != ConnectionState.CONNECTED) {
            failImmediate(ctx, errorForState(ctx.request.requestId))
            return
        }
        if (!sendQueue.offer(ctx)) {
            failImmediate(ctx, QueueFullException(ctx.request.requestId))
            return
        }
        count {
            requestsQueued++
            noteQueue(sendQueue.size)
        }
        log(LogCategory.QUEUE, LogLevel.DEBUG, "queued size=${sendQueue.size}", null, ctx.request.requestId)
        pumpSend()
    }

    /** 取消未终态请求并返回 true。找不到或已终态返回 false。 */
    private fun onCancel(requestId: String, done: OneShot<Boolean>?) {
        if (permanentlyClosed) {
            done?.fail(ClosedException(requestId))
            return
        }
        val ctx = inflight.get(requestId) ?: sendQueue.find(requestId)
        if (ctx == null || ctx.state.terminal) {
            done?.succeed(false)
            return
        }
        done?.succeed(true)
        finish(ctx, RequestState.CANCELLED, null)
    }

    /** 已连接、写空闲且发送间隔到期时，派出下一条可发送请求。 */
    private fun pumpSend() {
        if (permanentlyClosed || stateSnapshot != ConnectionState.CONNECTED || writeBlocked) return
        val now = clock.nanoTime()
        if (now < nextSendAt) {
            scheduleGlobal(DeadlineKind.SEND_INTERVAL, nextSendAt)
            return
        }
        val ownerId = sendGateOwner
        if (ownerId != null) {
            val owner = inflight.get(ownerId)
            if (owner != null && owner.state == RequestState.RETRY_WAIT) beginWrite(owner)
            return
        }
        val next = sendQueue.pollNext(::canSend) ?: return
        beginWrite(next)
    }

    /** 非 ACK 请求始终可发。ACK 请求受 [SerialConfig.ackConcurrency] 限制。 */
    private fun canSend(ctx: RequestContext): Boolean {
        if (!needsAck(ctx)) return true
        if (ctx.holdsAckGate) return true
        return ackHolders < config.ackConcurrency
    }

    /** 编码并交给写线程。写槽满时，独占请求等待重试，其余插回队首。 */
    private fun beginWrite(ctx: RequestContext) {
        val bytes = try {
            encodePayload(ctx.request)
        } catch (error: Throwable) {
            finish(
                ctx,
                RequestState.FAILED,
                ConfigurationException("frame adapter encode failed", ctx.request.requestId, error)
            )
            pumpSend()
            return
        }
        ctx.encodedPayload = bytes
        ctx.state = RequestState.SENDING
        if (inflight.get(ctx.request.requestId) == null) inflight.add(ctx)
        if (needsAck(ctx)) {
            val (acks, naks) = resolveTokens(ctx.request)
            val decoder = config.frameDecoder
            if (decoder is ControlTokenAware) decoder.arm(acks, naks)
            if (!ctx.holdsAckGate) {
                ctx.holdsAckGate = true
                ackHolders++
            }
        }
        if (ctx.request.exclusive) sendGateOwner = ctx.request.requestId
        val job = WriteJob(
            connectionGeneration,
            ctx.request.requestId,
            bytes,
            writeTimeoutMs(bytes.size)
        )
        if (!writer.offer(job)) {
            writeBlocked = true
            if (ctx.request.exclusive) {
                ctx.state = RequestState.RETRY_WAIT
            } else {
                inflight.remove(ctx.request.requestId)
                ctx.state = RequestState.QUEUED
                sendQueue.requeueHead(ctx)
            }
            return
        }
        writeBlocked = true
        log(LogCategory.IO, LogLevel.DEBUG, "handoff ${bytes.size} bytes", bytes, ctx.request.requestId)
    }

    /** 写成功后进入完成、等 ACK 或等数据，并继续派发。过期代次只放开写槽。 */
    private fun onWriteCompleted(generation: Long, requestId: String, writtenAt: Long) {
        writeBlocked = false
        if (generation != connectionGeneration) {
            pumpSend()
            return
        }
        val ctx = inflight.get(requestId)
        if (ctx == null || ctx.state.terminal) {
            pumpSend()
            return
        }
        ctx.writtenAtNanos = writtenAt
        val sent = ctx.encodedPayload ?: ctx.request.payload
        count {
            requestsSent++
            bytesSent += sent.size.toLong()
        }
        postRequest(ctx) { it.onSent(ctx.request.requestId) }
        postTrafficSend(ctx, writtenAt)
        if (config.sendIntervalMs > 0) nextSendAt = writtenAt + config.sendIntervalMs * 1_000_000L
        when {
            ctx.request.expectedResponses == 0 -> finish(ctx, RequestState.COMPLETED, null)
            needsAck(ctx) -> {
                ctx.state = RequestState.WAITING_ACK
                val ackMs = ackConfig(ctx).ackTimeoutMs
                schedule(ctx, DeadlineKind.ACK, writtenAt + ackMs * 1_000_000L)
                schedule(ctx, DeadlineKind.RESPONSE, writtenAt + ctx.request.timeoutMs * 1_000_000L)
                drainEarly(ctx)
                pumpSend()
            }
            else -> {
                ctx.state = RequestState.WAITING_DATA
                schedule(ctx, DeadlineKind.RESPONSE, writtenAt + ctx.request.timeoutMs * 1_000_000L)
                scheduleIdle(ctx)
                drainEarly(ctx)
                pumpSend()
            }
        }
    }

    /** 写失败视为断线。过期代次只放开写槽。 */
    private fun onWriteFailed(generation: Long, requestId: String, error: Throwable) {
        writeBlocked = false
        if (generation != connectionGeneration) {
            pumpSend()
            return
        }
        log(LogCategory.IO, LogLevel.ERROR, "write failed ${error.message}", null, requestId)
        onConnectionLost("write", error)
    }

    /** 解码当前代次的读数据，经适配器后分发帧。 */
    private fun onBytes(generation: Long, chunk: ByteArray) {
        if (generation != connectionGeneration || stateSnapshot != ConnectionState.CONNECTED) return
        consecutiveIoErrors = 0
        count { bytesReceived += chunk.size.toLong() }
        log(LogCategory.IO, LogLevel.DEBUG, "read ${chunk.size}", chunk, null)
        val at = clock.nanoTime()
        for (listener in trafficListeners.toList()) {
            val copy = chunk.copyOf()
            callbacks.postDroppable {
                try {
                    listener.onReceive(copy, at)
                } catch (_: Throwable) {
                }
            }
        }
        val frames = config.frameDecoder.feed(chunk)
        noteDecoderStats(frames.size)
        for (frame in adaptFrames(frames)) dispatchFrame(stamp(frame), notify = true)
    }

    /** 按读空闲动作忽略、判定断线或调用探测。探测缺失视为忽略，探测抛错视为断线。 */
    private fun onReadIdle(generation: Long) {
        if (generation != connectionGeneration || stateSnapshot != ConnectionState.CONNECTED) return
        if (config.readIdleTimeoutMs <= 0) return
        when (config.readIdleAction) {
            ReadIdleAction.IGNORE -> log(LogCategory.IO, LogLevel.DEBUG, "read idle", null, null)
            ReadIdleAction.LOST -> onConnectionLost("read idle", null)
            ReadIdleAction.PROBE -> {
                val probe = config.readIdleProbe
                if (probe == null) {
                    log(LogCategory.IO, LogLevel.WARN, "probe missing, treated as ignore", null, null)
                    return
                }
                val healthy = try {
                    probe()
                } catch (error: Throwable) {
                    log(LogCategory.IO, LogLevel.WARN, "probe failed ${error.message}", null, null)
                    false
                }
                if (!healthy) onConnectionLost("probe", null)
            }
        }
    }

    /** 连续读错误达到阈值后判定断线。 */
    private fun onReadFailed(generation: Long, error: Throwable) {
        if (generation != connectionGeneration || stateSnapshot != ConnectionState.CONNECTED) return
        consecutiveIoErrors++
        log(LogCategory.IO, LogLevel.WARN, "read error $consecutiveIoErrors ${error.message}", null, null)
        if (consecutiveIoErrors >= config.ioErrorThreshold) onConnectionLost("io", error)
    }

    /** 控制帧走 ACK/NAK。数据帧先匹配在途请求，匹配不上再暂存或回调未匹配监听。 */
    private fun dispatchFrame(frame: Frame, notify: Boolean) {
        if (frame.kind != FrameKind.DATA) {
            if (handleControl(frame)) return
            if (stashIfSending(frame)) return
            log(LogCategory.ACK, LogLevel.DEBUG, "ack mismatch", frame.bytes, null)
            return
        }
        if (notify) notifyDataListeners(frame.bytes)
        val matched = matchEngine.match(frame.bytes, waitingData(), config.defaultMatchRule)
        if (matched != null) {
            log(LogCategory.MATCH, LogLevel.DEBUG, "matched", frame.bytes, matched.request.requestId)
            onDataMatched(matched, frame)
            return
        }
        if (stashIfSending(frame)) return
        count { unmatchedFrames++ }
        log(LogCategory.MATCH, LogLevel.DEBUG, "unmatched", frame.bytes, null)
        val at = frame.receivedAtNanos
        for (listener in unmatchedListeners.toList()) {
            val copy = frame.bytes.copyOf()
            callbacks.postReliable { listener.onUnmatched(copy, at) }
        }
    }

    /** 把 ACK/NAK 归给等待者。多个且都没有处理器时吞掉该帧，返回 true 表示已消费。 */
    private fun handleControl(frame: Frame): Boolean {
        val waiting = inflight.values().filter { it.state == RequestState.WAITING_ACK }
        if (waiting.isEmpty()) return false
        val withHandler = waiting.filter { it.request.ackNakHandler != null }
        val targets = when {
            withHandler.isNotEmpty() -> withHandler
            waiting.size == 1 -> waiting
            else -> {
                log(LogCategory.ACK, LogLevel.DEBUG, "ack not attributed", frame.bytes, null)
                return true
            }
        }
        for (ctx in targets) {
            val handler = ctx.request.ackNakHandler ?: defaultHandler(ctx)
            val kind = try {
                handler.classify(frame)
            } catch (error: Throwable) {
                log(LogCategory.ACK, LogLevel.ERROR, "classify ${error.message}", null, ctx.request.requestId)
                continue
            }
            when (kind) {
                FrameKind.ACK -> {
                    applyAck(ctx, handler, frame)
                    return true
                }
                FrameKind.NAK -> {
                    applyNak(ctx, handler, frame)
                    return true
                }
                FrameKind.DATA -> continue
            }
        }
        return false
    }

    /** ACK 为完成则交付并结束；为继续等数据则转入 [RequestState.WAITING_DATA]。 */
    private fun applyAck(ctx: RequestContext, handler: AckNakHandler, frame: Frame) {
        val action = try {
            handler.onAck(ctx.request, frame)
        } catch (error: Throwable) {
            log(LogCategory.ACK, LogLevel.ERROR, "onAck ${error.message}", null, ctx.request.requestId)
            return
        }
        log(LogCategory.ACK, LogLevel.DEBUG, "ack $action", frame.bytes, ctx.request.requestId)
        when (action) {
            AckAction.Complete -> {
                deliverResponse(ctx, frame.bytes, frame.receivedAtNanos)
                finish(ctx, RequestState.COMPLETED, null)
            }
            AckAction.AwaitData -> {
                ctx.state = RequestState.WAITING_DATA
                ctx.deadlines.remove(DeadlineKind.ACK)?.let { deadlines.cancel(it) }
                scheduleIdle(ctx)
                refreshArm()
            }
        }
    }

    /** NAK 按处理器重试或失败。处理器抛错视为失败。 */
    private fun applyNak(ctx: RequestContext, handler: AckNakHandler, frame: Frame) {
        count { nakCount++ }
        val action = try {
            handler.onNak(ctx.request, frame)
        } catch (error: Throwable) {
            log(LogCategory.ACK, LogLevel.ERROR, "onNak ${error.message}", null, ctx.request.requestId)
            NakAction.Fail
        }
        log(LogCategory.ACK, LogLevel.DEBUG, "nak $action", frame.bytes, ctx.request.requestId)
        when (action) {
            NakAction.Retry -> retransmit(ctx, ackPhase = true)
            NakAction.Fail -> finish(ctx, RequestState.FAILED, NakException(ctx.request.requestId))
        }
    }

    /** 交付一帧。收满期望条数后完成。 */
    private fun onDataMatched(ctx: RequestContext, frame: Frame) {
        deliverResponse(ctx, frame.bytes, frame.receivedAtNanos)
        if (ctx.state.terminal) return
        if (ctx.receivedCount >= ctx.request.expectedResponses) {
            finish(ctx, RequestState.COMPLETED, null)
        }
    }

    /** 记录一条响应并回调，再按空闲超时重排。 */
    private fun deliverResponse(ctx: RequestContext, bytes: ByteArray, at: Long) {
        ctx.receivedCount++
        ctx.lastResponseNanos = at
        val elapsed = if (ctx.writtenAtNanos == 0L) 0L else (at - ctx.writtenAtNanos) / 1_000_000L
        val response = SerialResponse(
            requestId = ctx.request.requestId,
            tag = ctx.request.tag,
            data = bytes,
            sequence = ctx.receivedCount,
            receivedAtNanos = at,
            elapsedMs = elapsed
        )
        ctx.responses.add(response)
        count {
            responsesReceived++
            recordLatency(elapsed)
        }
        postRequest(ctx) { it.onResponse(response) }
        scheduleIdle(ctx)
    }

    /** 写出尚未完成时先暂存帧。返回 true 表示已暂存。 */
    private fun stashIfSending(frame: Frame): Boolean {
        val sending = inflight.values().firstOrNull {
            it.state == RequestState.SENDING && it.request.expectedResponses > 0
        } ?: return false
        sending.earlyFrames.add(frame)
        return true
    }

    /** 写出完成后按原顺序重放暂存帧，不再通知数据监听。 */
    private fun drainEarly(ctx: RequestContext) {
        if (ctx.earlyFrames.isEmpty()) return
        val frames = ctx.earlyFrames.toList()
        ctx.earlyFrames.clear()
        for (frame in frames) {
            if (ctx.state.terminal) break
            dispatchFrame(frame, notify = false)
        }
    }

    /** 清掉已收响应后重发。独占请求直接写，其余插回队首。 */
    private fun retransmit(ctx: RequestContext, ackPhase: Boolean) {
        if (ctx.state.terminal) return
        if (ackPhase) ctx.ackRetriesUsed++ else ctx.dataRetriesUsed++
        count { retryCount++ }
        cancelDeadlines(ctx)
        ctx.receivedCount = 0
        ctx.responses.clear()
        ctx.state = RequestState.RETRY_WAIT
        log(LogCategory.TIMEOUT, LogLevel.INFO, "retry ack=$ackPhase", ctx.request.payload, ctx.request.requestId)
        if (ctx.request.exclusive || sendGateOwner == ctx.request.requestId) {
            if (!writeBlocked) beginWrite(ctx)
            return
        }
        inflight.remove(ctx.request.requestId)
        sendQueue.requeueHead(ctx)
        pumpSend()
    }

    /** ACK 超时：仍有重试则重发，否则失败。 */
    private fun onAckTimeout(ctx: RequestContext) {
        if (ctx.state != RequestState.WAITING_ACK) return
        val cfg = ackConfig(ctx)
        if (ctx.ackRetriesUsed < cfg.ackRetryCount) retransmit(ctx, ackPhase = true)
        else finish(ctx, RequestState.FAILED, RequestTimeoutException(TimeoutPhase.ACK, ctx.request.requestId))
    }

    /** 还没收到数据且仍有重试则重发，否则按数据超时失败。 */
    private fun onDataTimeout(ctx: RequestContext) {
        if (ctx.state != RequestState.WAITING_DATA) return
        if (ctx.receivedCount == 0 && ctx.dataRetriesUsed < ctx.request.retryCount) {
            retransmit(ctx, ackPhase = false)
        } else {
            finish(ctx, RequestState.FAILED, RequestTimeoutException(TimeoutPhase.DATA, ctx.request.requestId))
        }
    }

    /** 总超时：等 ACK 直接失败，等数据走 [onDataTimeout]。 */
    private fun onTotalTimeout(ctx: RequestContext) {
        when (ctx.state) {
            RequestState.WAITING_ACK ->
                finish(ctx, RequestState.FAILED, RequestTimeoutException(TimeoutPhase.ACK, ctx.request.requestId))
            RequestState.WAITING_DATA -> onDataTimeout(ctx)
            else -> Unit
        }
    }

    /** 处理到期截止。时钟推进的等待者在本轮扫描后完成。 */
    private fun expireDeadlines() {
        val now = clock.nanoTime()
        for (item in deadlines.pollExpired(now)) {
            when (item.kind) {
                DeadlineKind.RECONNECT -> onReconnectDue()
                DeadlineKind.SEND_INTERVAL -> pumpSend()
                DeadlineKind.RETRY -> Unit
                else -> {
                    val ctx = inflight.get(item.requestId) ?: continue
                    if (ctx.deadlines[item.kind] != item.handle) continue
                    ctx.deadlines.remove(item.kind)
                    when (item.kind) {
                        DeadlineKind.ACK -> onAckTimeout(ctx)
                        DeadlineKind.DATA -> onDataTimeout(ctx)
                        DeadlineKind.RESPONSE -> onTotalTimeout(ctx)
                        else -> Unit
                    }
                }
            }
        }
        val advance = pendingAdvance
        pendingAdvance = null
        advance?.succeed(Unit)
    }

    /** 进入唯一终态：完成阻塞/协程槽，再投递用户回调；重复调用无效。 */
    private fun finish(ctx: RequestContext, outcome: RequestState, error: SerialException?) {
        if (ctx.state.terminal) return
        ctx.state = outcome
        cancelDeadlines(ctx)
        ctx.earlyFrames.clear()
        inflight.remove(ctx.request.requestId)
        sendQueue.remove(ctx.request.requestId)
        sendQueue.releaseAdmission()
        if (sendGateOwner == ctx.request.requestId) sendGateOwner = null
        val heldAck = ctx.holdsAckGate
        ctx.holdsAckGate = false
        if (heldAck && ackHolders > 0) ackHolders--
        if (heldAck && !bulkFail) refreshArm()
        when (outcome) {
            RequestState.COMPLETED -> {
                count { successCount++ }
                if (!ctx.done.isDone) ctx.done.succeed(ctx.responses.toList())
                postRequest(ctx) { it.onComplete(ctx.request.requestId) }
            }
            RequestState.CANCELLED -> {
                val failure = CancelledException(ctx.request.requestId)
                count { cancelledCount++ }
                if (!ctx.done.isDone) ctx.done.fail(failure)
                postRequest(ctx) { it.onFailure(ctx.request.requestId, failure) }
            }
            RequestState.FAILED -> {
                val failure = error ?: ConnectionLostException(ctx.request.requestId)
                count {
                    failureCount++
                    if (failure is RequestTimeoutException) timeoutCount++
                }
                if (!ctx.done.isDone) ctx.done.fail(failure)
                postRequest(ctx) { it.onFailure(ctx.request.requestId, failure) }
            }
            else -> Unit
        }
        log(LogCategory.QUEUE, LogLevel.INFO, "terminal $outcome", null, ctx.request.requestId)
        if (!bulkFail) pumpSend()
    }

    /** 请求尚未入队时直接失败并回调，不走 [finish]。 */
    private fun failImmediate(ctx: RequestContext, error: SerialException) {
        ctx.state = RequestState.FAILED
        count { failureCount++ }
        if (!ctx.done.isDone) ctx.done.fail(error)
        postRequest(ctx) { it.onFailure(ctx.request.requestId, error) }
    }

    /** 一次性失败队列和在途请求，期间不穿插派发。 */
    private fun failAll(errorFor: (RequestContext) -> SerialException) {
        bulkFail = true
        try {
            val all = sendQueue.clear() + inflight.clear()
            val seen = HashSet<String>()
            for (ctx in all) {
                if (!seen.add(ctx.request.requestId) || ctx.state.terminal) continue
                finish(ctx, RequestState.FAILED, errorFor(ctx))
            }
        } finally {
            bulkFail = false
        }
        sendQueue.resetAdmission()
    }

    /** 仍有 ACK 等待则按最后一条重新武装解码器，否则解除并消化残留帧。 */
    private fun refreshArm() {
        val stillWaiting = inflight.values().filter {
            it.state == RequestState.WAITING_ACK ||
                (it.state == RequestState.SENDING && it.holdsAckGate)
        }
        val aware = config.frameDecoder as? ControlTokenAware ?: return
        if (stillWaiting.isEmpty()) {
            aware.disarm()
            val decoder = config.frameDecoder
            if (decoder is ControlTokenDecoder) {
                for (frame in decoder.takeResidue()) dispatchFrame(stamp(frame), notify = true)
            }
        } else {
            val ctx = stillWaiting.last()
            val (acks, naks) = resolveTokens(ctx.request)
            aware.arm(acks, naks)
        }
    }

    /** 过滤器命中的被动监听，在回调线程投递副本。 */
    private fun notifyDataListeners(frame: ByteArray) {
        for (registration in dataListeners.toList()) {
            val matches = try {
                registration.filter.matches(frame)
            } catch (_: Throwable) {
                false
            }
            if (!matches) continue
            val copy = frame.copyOf()
            val listener = registration.listener
            callbacks.postReliable { listener.onData(copy) }
        }
    }

    /** 当前正在等待数据响应的在途请求。 */
    private fun waitingData(): List<RequestContext> {
        return inflight.values().filter { it.state == RequestState.WAITING_DATA }
    }

    /** 请求或全局配置启用了 ACK/NAK。 */
    private fun needsAck(ctx: RequestContext): Boolean {
        return ctx.request.ackNakHandler != null ||
            ctx.request.ackNakConfig != null ||
            config.defaultAckNak != null
    }

    /** 请求自己的 ACK 配置优先，否则用全局默认。 */
    private fun ackConfig(ctx: RequestContext): AckNakConfig {
        return ctx.request.ackNakConfig ?: config.defaultAckNak ?: AckNakConfig()
    }

    /** 请求自己的非空 token 优先，否则用全局 token。 */
    private fun resolveTokens(request: SerialRequest): Pair<List<ByteArray>, List<ByteArray>> {
        val local = request.ackNakConfig
        val global = config.defaultAckNak
        val acks = if (local != null && local.ackTokens.isNotEmpty()) local.ackTokens
        else global?.ackTokens.orEmpty()
        val naks = if (local != null && local.nakTokens.isNotEmpty()) local.nakTokens
        else global?.nakTokens.orEmpty()
        return acks to naks
    }

    /** 没有自定义处理器时：ACK 按 waitDataAfterAck 完成或继续等数据，NAK 按剩余次数重试。 */
    private fun defaultHandler(ctx: RequestContext): AckNakHandler {
        val cfg = ackConfig(ctx)
        return object : AckNakHandler {
            override fun classify(frame: Frame): FrameKind = frame.kind
            override fun onAck(request: SerialRequest, consumed: Frame): AckAction {
                return if (cfg.waitDataAfterAck) AckAction.AwaitData else AckAction.Complete
            }
            override fun onNak(request: SerialRequest, consumed: Frame): NakAction {
                return if (ctx.ackRetriesUsed < cfg.ackRetryCount) NakAction.Retry else NakAction.Fail
            }
        }
    }

    /** 未连接时按当前状态生成对应异常。已连接却走到这里时也按未连接处理。 */
    private fun errorForState(requestId: String): SerialException {
        return when (stateSnapshot) {
            ConnectionState.IDLE -> NotConnectedException(requestId)
            ConnectionState.CONNECTING -> ConnectException(ErrorCode.CONNECTING, requestId, "connecting")
            ConnectionState.LOST -> ConnectionLostException(requestId)
            ConnectionState.RECONNECT_WAIT -> ConnectException(ErrorCode.RECONNECT_WAIT, requestId, "reconnecting")
            ConnectionState.FAILED -> ConnectException(ErrorCode.CONNECT_FAILED, requestId, "connect failed")
            ConnectionState.CLOSED -> ClosedException(requestId)
            ConnectionState.CONNECTED -> NotConnectedException(requestId)
        }
    }

    /** 替换该请求上同一种截止时间。 */
    private fun schedule(ctx: RequestContext, kind: DeadlineKind, atNanos: Long) {
        ctx.deadlines.remove(kind)?.let { deadlines.cancel(it) }
        ctx.deadlines[kind] = deadlines.schedule(atNanos, ctx.request.requestId, kind)
    }

    /** 按空闲超时重排数据截止，基准是上次响应时间，没有则用当前时间。 */
    private fun scheduleIdle(ctx: RequestContext) {
        val idle = ctx.request.idleTimeoutMs ?: return
        val base = if (ctx.lastResponseNanos > 0) ctx.lastResponseNanos else clock.nanoTime()
        schedule(ctx, DeadlineKind.DATA, base + idle * 1_000_000L)
    }

    /** 替换重连或发送间隔这类全局截止。 */
    private fun scheduleGlobal(kind: DeadlineKind, atNanos: Long) {
        cancelGlobal(kind)
        globalDeadlines[kind] = deadlines.schedule(atNanos, "", kind)
    }

    /** 取消一种全局截止。 */
    private fun cancelGlobal(kind: DeadlineKind) {
        globalDeadlines.remove(kind)?.let { deadlines.cancel(it) }
    }

    /** 取消该请求的全部截止。 */
    private fun cancelDeadlines(ctx: RequestContext) {
        for (handle in ctx.deadlines.values) deadlines.cancel(handle)
        ctx.deadlines.clear()
    }

    /** 登记尚未完成的连接等待者。 */
    private fun track(waiter: OneShot<Boolean>?) {
        if (waiter != null && !waiter.isDone) connectWaiters.add(waiter)
    }

    /** 结束所有挂起的 connectBlocking 等待者。 */
    private fun completeWaiters(connected: Boolean) {
        val waiters = connectWaiters.toList()
        connectWaiters.clear()
        for (waiter in waiters) {
            if (!waiter.isDone) waiter.succeed(connected)
        }
    }

    /** 有监听器时在回调线程投递请求回调。 */
    private fun postRequest(ctx: RequestContext, block: (com.ok.serialport.listener.ResponseListener) -> Unit) {
        val listener = ctx.request.listener ?: return
        callbacks.postReliable { block(listener) }
    }

    /** 向流量监听投递已写出的副本，队列拥挤时可丢弃。 */
    private fun postTrafficSend(ctx: RequestContext, at: Long) {
        val copy = (ctx.encodedPayload ?: ctx.request.payload).copyOf()
        for (listener in trafficListeners.toList()) {
            callbacks.postDroppable { listener.onSend(ctx.request.requestId, copy, at) }
        }
    }

    /** 按适配器顺序编码请求载荷。 */
    private fun encodePayload(request: SerialRequest): ByteArray {
        var bytes = request.payload
        for (adapter in config.frameAdapters) {
            bytes = adapter.encode(request, bytes)
        }
        return bytes
    }

    /** 按适配器逆序改写收到的帧。单个适配器失败只丢该帧。 */
    private fun adaptFrames(frames: List<Frame>): List<Frame> {
        if (config.frameAdapters.isEmpty() || frames.isEmpty()) return frames
        val (acks, naks) = waitingAckTokens()
        var current = frames
        for (adapter in config.frameAdapters.asReversed()) {
            if (current.isEmpty()) break
            val next = ArrayList<Frame>()
            for (frame in current) {
                try {
                    next += adapter.adapt(frame, acks, naks)
                } catch (error: Throwable) {
                    log(LogCategory.IO, LogLevel.WARN, "frame adapter adapt ${error.message}", frame.bytes, null)
                }
            }
            current = next
        }
        return current
    }

    /** 汇总正在等 ACK 或占着 ACK 门的请求 token，供适配器识别控制帧。 */
    private fun waitingAckTokens(): Pair<List<ByteArray>, List<ByteArray>> {
        val waiting = inflight.values().filter {
            it.state == RequestState.WAITING_ACK || (it.state == RequestState.SENDING && needsAck(it))
        }
        if (waiting.isEmpty()) return emptyList<ByteArray>() to emptyList()
        val acks = ArrayList<ByteArray>()
        val naks = ArrayList<ByteArray>()
        for (ctx in waiting) {
            val (a, n) = resolveTokens(ctx.request)
            acks += a
            naks += n
        }
        return acks to naks
    }

    /** 在回调线程通知所有连接监听。 */
    private fun eachConnection(block: (ConnectionListener) -> Unit) {
        for (listener in connectionListeners.toList()) {
            callbacks.postReliable { block(listener) }
        }
    }

    /** 记录回调错误、过慢和队列深度。 */
    private fun onCallbackNote(slow: Boolean, error: Boolean, depth: Int) {
        count {
            if (error) callbackErrors++
            if (slow) callbackSlow++
            if (depth > callbackQueueHighWatermark) callbackQueueHighWatermark = depth
        }
    }

    /** 记录解码帧数、丢弃数和 ACK 不匹配次数。 */
    private fun noteDecoderStats(frameCount: Int) {
        val decoder = config.frameDecoder
        if (decoder is LengthFieldDecoder) {
            val dropped = decoder.takeDropped()
            if (dropped > 0) count { framesDropped += dropped.toLong() }
        }
        if (decoder is ControlTokenDecoder) {
            val mismatches = decoder.drainMismatches()
            if (mismatches > 0) {
                log(LogCategory.ACK, LogLevel.DEBUG, "ackMismatch $mismatches", null, null)
            }
        }
        if (frameCount > 0) count { framesDecoded += frameCount.toLong() }
    }

    /** 用引擎时钟盖上接收时间。 */
    private fun stamp(frame: Frame): Frame = Frame(frame.bytes, clock.nanoTime(), frame.kind)

    /** 按约 12 位/字节估算写超时，再夹在 2 秒到 120 秒。 */
    private fun writeTimeoutMs(bytes: Int): Int {
        val baud = config.baudRate.coerceAtLeast(1)
        val millis = bytes.toLong() * 12L * 1000L / baud + 2_000L
        return millis.coerceIn(2_000L, 120_000L).toInt()
    }

    /** 开启统计时更新计数并发布快照。 */
    private inline fun count(block: StatsCollector.() -> Unit) {
        if (!config.statsEnabled) return
        collector.block()
        publishStats()
    }

    /** 把计数器发布成不可变快照。 */
    private fun publishStats() {
        if (!config.statsEnabled) return
        statsSnapshot = collector.snapshot(sendQueue.size, inflight.size)
    }

    /** debug 打开时写日志。日志实现抛错被忽略。 */
    private fun log(category: LogCategory, level: LogLevel, message: String, bytes: ByteArray?, requestId: String?) {
        if (!config.debug) return
        val logger = config.logger ?: return
        try {
            logger.log(LogEvent(clock.nanoTime(), category, level, message, bytes, requestId))
        } catch (_: Throwable) {
        }
    }

    /** 带过滤器的被动数据监听。 */
    private class DataRegistration(val filter: FrameFilter, val listener: DataListener)

    private companion object {
        /** 每轮循环最多连续处理的命令数，之后先扫描截止时间。 */
        const val MAX_EVENTS_PER_TURN = 64
    }
}
