package com.ok.serialport.stats

/**
 * 统计快照，任意线程可读。
 * 未开启统计时 [com.ok.serialport.SerialClient.stats] 返回 [zero]。
 */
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
) {
    companion object {
        fun zero(): SerialStats = SerialStats(
            connectAttempts = 0,
            connectSuccesses = 0,
            reconnects = 0,
            connectionLostCount = 0,
            requestsQueued = 0,
            requestsSent = 0,
            responsesReceived = 0,
            successCount = 0,
            failureCount = 0,
            timeoutCount = 0,
            retryCount = 0,
            nakCount = 0,
            cancelledCount = 0,
            bytesSent = 0,
            bytesReceived = 0,
            avgResponseMs = 0.0,
            minResponseMs = 0,
            maxResponseMs = 0,
            currentQueueSize = 0,
            currentInflight = 0,
            queueHighWatermark = 0,
            framesDecoded = 0,
            framesDropped = 0,
            unmatchedFrames = 0,
            callbackErrors = 0,
            callbackSlow = 0,
            callbackQueueHighWatermark = 0,
            startedAtMillis = 0,
            snapshotAtMillis = 0
        )
    }
}
