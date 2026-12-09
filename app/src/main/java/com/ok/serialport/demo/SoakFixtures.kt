package com.ok.serialport.demo

import android.util.Log
import android.widget.Toast
import com.elvishew.xlog.XLog
import com.ok.serialport.SerialClient
import com.ok.serialport.SerialRequest
import com.ok.serialport.error.SerialException
import com.ok.serialport.frame.ControlTokenDecoder
import com.ok.serialport.frame.RawChunkDecoder
import com.ok.serialport.listener.ResponseListener
import com.ok.serialport.stats.SerialStats
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

/** shortcut: P3-01/02/03 soak harness with SOAK: log lines for adb harvest. */
internal class SoakFixtures(
    private val activity: MainActivity,
    private val scope: CoroutineScope,
    private val requireClient: () -> SerialClient?,
    private val prepareSoakClient: () -> Unit,
    private val closeClient: () -> Unit,
    private val addUiLog: (String, String) -> Unit
) {
    private val cmd = byteArrayOf(0xAA.toByte(), 0x55, 0x02, 0x1E, 0x1F)
    private var soakJob: Job? = null
    private var caseName: String = ""
    private val startedAt = AtomicLong(0)

    fun bind(binding: com.ok.serialport.demo.databinding.ActivityMainBinding) {
        binding.btnSoak30m?.setOnClickListener {
            startSoak("P3-01", durationMs = 30L * 60_000, sendDelayMs = 200, timeoutMs = 1000, exclusiveEveryMs = 0, sampleEveryMs = 5L * 60_000)
        }
        binding.btnSoak4h?.setOnClickListener {
            startSoak("P3-02", durationMs = 4L * 60 * 60_000, sendDelayMs = 500, timeoutMs = 2000, exclusiveEveryMs = 60_000, sampleEveryMs = 10L * 60_000)
        }
        binding.btnSoak24h?.setOnClickListener {
            startSoak("P3-03", durationMs = 24L * 60 * 60_000, sendDelayMs = 500, timeoutMs = 2000, exclusiveEveryMs = 60_000, sampleEveryMs = 60L * 60_000)
        }
        binding.btnSoakStop?.setOnClickListener { stopSoak(userRequested = true) }
    }

    /** Used by instrumentation / adb text clicks; duration can be overridden for short smoke. */
    fun startSoak(
        name: String,
        durationMs: Long,
        sendDelayMs: Long,
        timeoutMs: Long,
        exclusiveEveryMs: Long,
        sampleEveryMs: Long
    ) {
        if (soakJob?.isActive == true) {
            Toast.makeText(activity, "浸泡进行中，先点停止", Toast.LENGTH_SHORT).show()
            return
        }
        caseName = name
        prepareSoakClient()
        startedAt.set(System.currentTimeMillis())
        logSoak("phase=start case=$name delayMs=$sendDelayMs timeoutMs=$timeoutMs durationMs=$durationMs")
        soakJob = scope.launch {
            // wait connect
            var waits = 0
            while (isActive && (requireClient()?.isConnected != true) && waits < 40) {
                delay(100)
                waits++
            }
            if (requireClient()?.isConnected != true) {
                logSoak("phase=block reason=not_connected")
                return@launch
            }
            emitSample("sample")
            val tickMs = minOf(sampleEveryMs, 30_000L)
            var nextSampleAt = tickMs
            var nextExclusiveAt = if (exclusiveEveryMs > 0) exclusiveEveryMs else Long.MAX_VALUE
            val endAt = System.currentTimeMillis() + durationMs
            while (isActive && System.currentTimeMillis() < endAt) {
                val exclusive = exclusiveEveryMs > 0 &&
                    System.currentTimeMillis() - startedAt.get() >= nextExclusiveAt
                sendOne(timeoutMs, exclusive)
                if (exclusive) {
                    nextExclusiveAt += exclusiveEveryMs
                    logSoak("exclusive=1")
                }
                val elapsed = System.currentTimeMillis() - startedAt.get()
                if (elapsed >= nextSampleAt) {
                    emitSample("sample")
                    nextSampleAt += tickMs
                }
                delay(sendDelayMs)
            }
            if (!isActive) return@launch
            finishSoak()
        }
    }

    fun stopSoak(userRequested: Boolean) {
        val job = soakJob ?: return
        if (!job.isActive) return
        logSoak("phase=stop_requested user=$userRequested")
        job.cancel()
        soakJob = null
        scope.launch { finishSoak() }
    }

    private var lastStats: SerialStats = SerialStats.zero()

    private suspend fun finishSoak() {
        delay(5_000)
        emitSample("drained")
        val drained = lastStats
        closeClient()
        delay(5_000)
        // client gone — still print drained counters on closed/done for harvest
        val elapsedMin = (System.currentTimeMillis() - startedAt.get()) / 60_000.0
        logSoak(formatSample("closed", elapsedMin, drained))
        logSoak(formatSample("done", elapsedMin, drained))
        soakJob = null
    }

    private fun sendOne(timeoutMs: Long, exclusive: Boolean) {
        val c = requireClient()
        if (c == null || c.isConnected != true) {
            logSoak("phase=warn reason=send_skipped_not_connected")
            return
        }
        val b = SerialRequest.Builder(cmd)
            .expectedResponses(1)
            .timeoutMs(timeoutMs)
            .retry(0)
            .matchRule { _, frame -> frame.size >= 9 && frame[3] == 0x1E.toByte() }
            .listener(object : ResponseListener {
                override fun onFailure(requestId: String, error: SerialException) {
                    // quiet during soak; periodic SOAK line carries counts
                }
            })
        if (exclusive) b.exclusive()
        c.send(b.build())
    }

    private fun emitSample(phase: String) {
        val stats = requireClient()?.stats() ?: lastStats
        lastStats = stats
        val elapsedMin = (System.currentTimeMillis() - startedAt.get()) / 60_000.0
        logSoak(formatSample(phase, elapsedMin, stats))
    }

    private fun formatSample(phase: String, elapsedMin: Double, stats: SerialStats): String {
        return "phase=$phase case=$caseName elapsedMin=${"%.2f".format(elapsedMin)} " +
            "requestsSent=${stats.requestsSent} success=${stats.successCount} " +
            "failure=${stats.failureCount} timeout=${stats.timeoutCount} " +
            "reconnects=${stats.reconnects} connectionLost=${stats.connectionLostCount} " +
            "framesDropped=${stats.framesDropped} unmatched=${stats.unmatchedFrames} " +
            "callbackErrors=${stats.callbackErrors} callbackSlow=${stats.callbackSlow} " +
            "queueHw=${stats.queueHighWatermark} cbQueueHw=${stats.callbackQueueHighWatermark} " +
            "queue=${stats.currentQueueSize} inflight=${stats.currentInflight} " +
            "bytesSent=${stats.bytesSent} bytesReceived=${stats.bytesReceived} " +
            "connected=${requireClient()?.isConnected == true}"
    }

    private fun logSoak(detail: String) {
        XLog.i("Ok-Serial", "SOAK: $detail")
        addUiLog("SOAK", detail)
    }

    companion object {
        fun formatStats(stats: SerialStats): String {
            return "发送:${stats.requestsSent} 成功:${stats.successCount} 失败:${stats.failureCount} " +
                "超时:${stats.timeoutCount} 重连:${stats.reconnects} 断连:${stats.connectionLostCount} " +
                "丢帧:${stats.framesDropped} 未匹配:${stats.unmatchedFrames} " +
                "cbErr:${stats.callbackErrors} cbSlow:${stats.callbackSlow} " +
                "队列水位:${stats.queueHighWatermark} 回调水位:${stats.callbackQueueHighWatermark} " +
                "队列:${stats.currentQueueSize} 在途:${stats.currentInflight} " +
                "发字节:${stats.bytesSent} 收字节:${stats.bytesReceived}"
        }
    }
}
