package com.ok.serialport.stats

/** 引擎线程上的可变计数器；对外只发布 [snapshot] 不可变副本。 */
internal class StatsCollector {
    var connectAttempts = 0L
    var connectSuccesses = 0L
    var reconnects = 0L
    var connectionLostCount = 0L
    var requestsQueued = 0L
    var requestsSent = 0L
    var responsesReceived = 0L
    var successCount = 0L
    var failureCount = 0L
    var timeoutCount = 0L
    var retryCount = 0L
    var nakCount = 0L
    var cancelledCount = 0L
    var bytesSent = 0L
    var bytesReceived = 0L
    var minResponseMs = 0L
    var maxResponseMs = 0L
    var queueHighWatermark = 0
    var framesDecoded = 0L
    var framesDropped = 0L
    var unmatchedFrames = 0L
    var callbackErrors = 0L
    var callbackSlow = 0L
    var callbackQueueHighWatermark = 0
    val startedAtMillis: Long = System.currentTimeMillis()

    private var latencyCount = 0L
    private var latencySum = 0.0

    fun recordLatency(elapsedMs: Long) {
        latencyCount++
        latencySum += elapsedMs.toDouble()
        if (latencyCount == 1L || elapsedMs < minResponseMs) minResponseMs = elapsedMs
        if (elapsedMs > maxResponseMs) maxResponseMs = elapsedMs
    }

    fun noteQueue(size: Int) {
        if (size > queueHighWatermark) queueHighWatermark = size
    }

    fun snapshot(queueSize: Int, inflight: Int): SerialStats = SerialStats(
        connectAttempts = connectAttempts,
        connectSuccesses = connectSuccesses,
        reconnects = reconnects,
        connectionLostCount = connectionLostCount,
        requestsQueued = requestsQueued,
        requestsSent = requestsSent,
        responsesReceived = responsesReceived,
        successCount = successCount,
        failureCount = failureCount,
        timeoutCount = timeoutCount,
        retryCount = retryCount,
        nakCount = nakCount,
        cancelledCount = cancelledCount,
        bytesSent = bytesSent,
        bytesReceived = bytesReceived,
        avgResponseMs = if (latencyCount == 0L) 0.0 else latencySum / latencyCount,
        minResponseMs = minResponseMs,
        maxResponseMs = maxResponseMs,
        currentQueueSize = queueSize,
        currentInflight = inflight,
        queueHighWatermark = queueHighWatermark,
        framesDecoded = framesDecoded,
        framesDropped = framesDropped,
        unmatchedFrames = unmatchedFrames,
        callbackErrors = callbackErrors,
        callbackSlow = callbackSlow,
        callbackQueueHighWatermark = callbackQueueHighWatermark,
        startedAtMillis = startedAtMillis,
        snapshotAtMillis = System.currentTimeMillis()
    )

    fun reset() {
        connectAttempts = 0
        connectSuccesses = 0
        reconnects = 0
        connectionLostCount = 0
        requestsQueued = 0
        requestsSent = 0
        responsesReceived = 0
        successCount = 0
        failureCount = 0
        timeoutCount = 0
        retryCount = 0
        nakCount = 0
        cancelledCount = 0
        bytesSent = 0
        bytesReceived = 0
        minResponseMs = 0
        maxResponseMs = 0
        queueHighWatermark = 0
        framesDecoded = 0
        framesDropped = 0
        unmatchedFrames = 0
        callbackErrors = 0
        callbackSlow = 0
        callbackQueueHighWatermark = 0
        latencyCount = 0
        latencySum = 0.0
    }
}
