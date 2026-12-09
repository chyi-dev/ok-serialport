package com.ok.serialport.demo

import android.util.Log
import android.widget.Toast
import com.elvishew.xlog.XLog
import com.ok.serialport.SerialClient
import com.ok.serialport.SerialRequest
import com.ok.serialport.SerialResponse
import com.ok.serialport.ack.AckAction
import com.ok.serialport.ack.AckNakHandler
import com.ok.serialport.ack.NakAction
import com.ok.serialport.config.AckNakConfig
import com.ok.serialport.error.RequestTimeoutException
import com.ok.serialport.error.SerialException
import com.ok.serialport.frame.ControlTokenDecoder
import com.ok.serialport.frame.FixedLengthDecoder
import com.ok.serialport.frame.Frame
import com.ok.serialport.frame.FrameDecoder
import com.ok.serialport.frame.FrameKind
import com.ok.serialport.frame.LengthFieldDecoder
import com.ok.serialport.frame.OverflowPolicy
import com.ok.serialport.frame.RawChunkDecoder
import com.ok.serialport.listener.DataListener
import com.ok.serialport.listener.ListenerHandle
import com.ok.serialport.listener.ResponseListener
import com.ok.serialport.listener.TrafficListener
import com.ok.serialport.listener.UnmatchedFrameListener
import java.util.concurrent.atomic.AtomicInteger

/** shortcut: MCP batch A-group fixture state/helpers for Demo. */
internal class McpBatchFixtures(
    private val activity: MainActivity,
    private val requireClient: () -> SerialClient?,
    private val rebuildAndOpen: (FrameDecoder, MatchMode, Boolean) -> Unit,
    private val addUiLog: (String, String) -> Unit
) {
    enum class MatchMode { DEFAULT_1E, MATCH_ALL, NONE }

    private var waitIdleMs: Long? = 1000L
    private var waitTimeoutMs: Long = 3000L
    private var waitRetry: Int = 0
    private var waitExpected: Int = 1

    private var p108DataHandle: ListenerHandle? = null
    private var p108MissHandle: ListenerHandle? = null
    private var p108UnmatchedHandle: ListenerHandle? = null
    private var p108TrafficHandle: ListenerHandle? = null
    private val p108TrafficRx = AtomicInteger(0)
    private val p108Data55 = AtomicInteger(0)
    private val p108DataMiss = AtomicInteger(0)
    private val p108Unmatched = AtomicInteger(0)
    private val p108OnSend = AtomicInteger(0)
    private val p108Success = AtomicInteger(0)

    private var p307Seq = 1

    fun bind(binding: com.ok.serialport.demo.databinding.ActivityMainBinding) {
        binding.btnP115?.setOnClickListener { runP115() }
        binding.btnP107Dual?.setOnClickListener { runP107Dual() }
        binding.btnP107Global?.setOnClickListener { runP107Global() }
        binding.btnP108Probe?.setOnClickListener { runP108Probe() }
        binding.btnP108Remove?.setOnClickListener { runP108Remove() }
        binding.btnP114Recv06?.setOnClickListener { runP114Recv06() }
        binding.btnP114AckThrow?.setOnClickListener { runP114AckThrow() }
        binding.btnP201Empty?.setOnClickListener { runP201() }
        binding.btnP217?.setOnClickListener { runP217() }
        binding.btnFixed4?.setOnClickListener {
            waitIdleMs = 1000L
            waitTimeoutMs = 3000L
            waitRetry = 0
            waitExpected = 1
            rebuildAndOpen(FixedLengthDecoder(4), MatchMode.NONE, false)
            log("P208", "mode=fixed4 idle=1000 timeout=3000")
        }
        binding.btnFixed2?.setOnClickListener {
            waitIdleMs = null
            waitTimeoutMs = 5000L
            waitRetry = 0
            waitExpected = 2
            rebuildAndOpen(FixedLengthDecoder(2), MatchMode.NONE, false)
            log("P209", "mode=fixed2 expected=2")
        }
        binding.btnFixed4Idle?.setOnClickListener {
            waitIdleMs = 400L
            waitTimeoutMs = 5000L
            waitRetry = 0
            waitExpected = 1
            rebuildAndOpen(FixedLengthDecoder(4), MatchMode.NONE, false)
            log("P210", "mode=fixed4 idle=400 timeout=5000 retry=0")
        }
        binding.btnLengthFail?.setOnClickListener {
            rebuildAndOpen(
                LengthFieldDecoder(
                    lengthFieldOffset = 0,
                    lengthFieldSize = 2,
                    lengthIncludesHeader = false,
                    maxFrameSize = 16,
                    overflowPolicy = OverflowPolicy.FAIL
                ),
                MatchMode.NONE,
                false
            )
            log("P218", "mode=lengthFail max=16")
        }
        binding.btnWaitFixed?.setOnClickListener { sendFixedWait(expected = 1) }
        binding.btnWait2Fixed?.setOnClickListener { sendFixedWait(expected = 2) }
        binding.btnP203?.setOnClickListener { runP203() }
        binding.btnP306?.setOnClickListener { runP306() }
        binding.btnP307?.setOnClickListener { runP307() }
        binding.btnRawReopen?.setOnClickListener {
            waitIdleMs = null
            waitTimeoutMs = 5000L
            waitRetry = 0
            rebuildAndOpen(ControlTokenDecoder(RawChunkDecoder()), MatchMode.DEFAULT_1E, false)
            log("RAW", "mode=rawChunk")
        }
    }

    private fun clientOrToast(): SerialClient? {
        val c = requireClient()
        if (c == null || c.isConnected != true) {
            Toast.makeText(activity, "请开启串口", Toast.LENGTH_SHORT).show()
            return null
        }
        return c
    }

    private fun log(tag: String, detail: String) {
        XLog.i("Ok-Serial", "$tag: $detail")
        addUiLog(tag, detail)
    }

    private fun failListener(tag: String): ResponseListener {
        return object : ResponseListener {
            override fun onResponse(response: SerialResponse) {
                log(tag, "ok data=${ByteUtils.byteArrToHexStr(response.data)}")
            }

            override fun onComplete(requestId: String) {
                log(tag, "complete id=$requestId")
            }

            override fun onFailure(requestId: String, error: SerialException) {
                val phase = (error as? RequestTimeoutException)?.phase?.name ?: "-"
                log(tag, "fail id=$requestId phase=$phase msg=${error.message}")
            }
        }
    }

    private fun runP115() {
        val c = clientOrToast() ?: return
        c.send(
            SerialRequest.Builder(byteArrayOf(0xDE.toByte(), 0xAD.toByte(), 0xBE.toByte(), 0xEF.toByte(), 0x15))
                .timeoutMs(800)
                .retry(1)
                .expectedResponses(1)
                .matchRule { _, _ -> false }
                .listener(failListener("P115"))
                .build()
        )
        log("P115", "armed timeout=800 retry=1")
    }

    private fun runP107Dual() {
        val c = clientOrToast() ?: return
        c.send(
            SerialRequest.Builder(byteArrayOf(0x0A))
                .tag("A")
                .timeoutMs(5000)
                .matchRule { _, frame -> frame.isNotEmpty() && frame[0] == 0xA1.toByte() }
                .listener(failListener("P107A"))
                .build()
        )
        c.send(
            SerialRequest.Builder(byteArrayOf(0x0B))
                .tag("B")
                .timeoutMs(5000)
                .matchRule { _, frame -> frame.isNotEmpty() && frame[0] == 0xB1.toByte() }
                .listener(failListener("P107B"))
                .build()
        )
        log("P107", "dual armed A=A1 B=B1")
    }

    private fun runP107Global() {
        rebuildAndOpen(ControlTokenDecoder(RawChunkDecoder()), MatchMode.MATCH_ALL, true)
        activity.window.decorView.postDelayed({
            val c = clientOrToast() ?: return@postDelayed
            c.send(
                SerialRequest.Builder(byteArrayOf(0x0A))
                    .tag("G1")
                    .timeoutMs(3000)
                    .listener(failListener("P107G1"))
                    .build()
            )
            c.send(
                SerialRequest.Builder(byteArrayOf(0x0B))
                    .tag("G2")
                    .timeoutMs(3000)
                    .listener(failListener("P107G2"))
                    .build()
            )
            log("P107G", "global-only two waiting")
        }, 1500)
    }

    private fun runP108Probe() {
        val c = clientOrToast() ?: return
        runP108Remove(silent = true)
        p108TrafficRx.set(0)
        p108Data55.set(0)
        p108DataMiss.set(0)
        p108Unmatched.set(0)
        p108OnSend.set(0)
        p108Success.set(0)

        p108DataHandle = c.addDataListener(
            { f -> f.isNotEmpty() && f[0] == 0x55.toByte() },
            DataListener {
                p108Data55.incrementAndGet()
                dumpP108("data55")
            }
        )
        p108MissHandle = c.addDataListener(
            { false },
            DataListener {
                p108DataMiss.incrementAndGet()
                dumpP108("dataMiss")
            }
        )
        p108UnmatchedHandle = c.addUnmatchedListener(object : UnmatchedFrameListener {
            override fun onUnmatched(frame: ByteArray, timestampNanos: Long) {
                p108Unmatched.incrementAndGet()
                dumpP108("unmatched")
            }
        })
        p108TrafficHandle = c.addTrafficListener(object : TrafficListener {
            override fun onSend(requestId: String?, data: ByteArray, timestampNanos: Long) {
                p108OnSend.incrementAndGet()
                dumpP108("onSend id=$requestId")
            }

            override fun onReceive(data: ByteArray, timestampNanos: Long) {
                p108TrafficRx.incrementAndGet()
                dumpP108("trafficRx")
            }
        })
        c.send(
            SerialRequest.Builder(byteArrayOf(0x01))
                .timeoutMs(5000)
                .expectedResponses(1)
                .matchRule { _, frame -> frame.isNotEmpty() && frame[0] == 0x11.toByte() }
                .listener(object : ResponseListener {
                    override fun onComplete(requestId: String) {
                        p108Success.incrementAndGet()
                        dumpP108("success")
                    }

                    override fun onFailure(requestId: String, error: SerialException) {
                        dumpP108("fail ${error.message}")
                    }
                })
                .build()
        )
        dumpP108("armed")
    }

    private fun runP108Remove(silent: Boolean = false) {
        p108DataHandle?.remove(); p108DataHandle = null
        p108MissHandle?.remove(); p108MissHandle = null
        p108UnmatchedHandle?.remove(); p108UnmatchedHandle = null
        p108TrafficHandle?.remove(); p108TrafficHandle = null
        if (!silent) dumpP108("phase=removed")
    }

    private fun dumpP108(note: String) {
        val stats = requireClient()?.stats()
        log(
            "P108",
            "$note trafficRx=${p108TrafficRx.get()} data55=${p108Data55.get()} dataMiss=${p108DataMiss.get()} unmatched=${p108Unmatched.get()} onSend=${p108OnSend.get()} success=${p108Success.get()} unmatchedFrames=${stats?.unmatchedFrames ?: -1} callbackErrors=${stats?.callbackErrors ?: -1}"
        )
    }

    private fun runP114Recv06() {
        val c = clientOrToast() ?: return
        c.send(
            SerialRequest.Builder(byteArrayOf(0x06))
                .timeoutMs(5000)
                .matchRule { _, frame -> frame.size == 1 && frame[0] == 0x06.toByte() }
                .listener(failListener("P114"))
                .build()
        )
        log("P114", "armed recv06-as-data")
    }

    private fun runP114AckThrow() {
        val c = clientOrToast() ?: return
        val handler = object : AckNakHandler {
            override fun classify(frame: Frame): FrameKind {
                throw RuntimeException("classify boom")
            }

            override fun onAck(request: SerialRequest, consumed: Frame): AckAction = AckAction.Complete
            override fun onNak(request: SerialRequest, consumed: Frame): NakAction = NakAction.Fail
        }
        c.send(
            SerialRequest.Builder(byteArrayOf(0x01))
                .tag("P114-throw")
                .ackNak(
                    AckNakConfig(
                        ackTokens = listOf(byteArrayOf(0x06)),
                        nakTokens = listOf(byteArrayOf(0x15)),
                        ackTimeoutMs = 2000,
                        ackRetryCount = 1,
                        waitDataAfterAck = false
                    )
                )
                .ackNakHandler(handler)
                .timeoutMs(4000)
                .listener(failListener("P114"))
                .build()
        )
        log("P114", "armed ack classify throw")
    }

    private fun runP201() {
        val c = clientOrToast() ?: return
        c.send(
            SerialRequest.Builder(byteArrayOf())
                .expectedResponses(0)
                .listener(failListener("P201FF"))
                .build()
        )
        c.send(
            SerialRequest.Builder(byteArrayOf())
                .expectedResponses(1)
                .timeoutMs(800)
                .matchRule { _, _ -> true }
                .listener(failListener("P201W"))
                .build()
        )
        log("P201", "empty ff+wait800")
    }

    private fun runP217() {
        val c = clientOrToast() ?: return
        c.send(
            SerialRequest.Builder(byteArrayOf(0x21))
                .tag("P217")
                .timeoutMs(500)
                .ackNak(
                    AckNakConfig(
                        ackTokens = listOf(byteArrayOf(0x06)),
                        nakTokens = listOf(byteArrayOf(0x15)),
                        ackTimeoutMs = 500,
                        ackRetryCount = 2,
                        waitDataAfterAck = false
                    )
                )
                .listener(failListener("P217"))
                .build()
        )
        log("P217", "dual deadline 500/500 retry2")
    }

    private fun sendFixedWait(expected: Int) {
        val c = clientOrToast() ?: return
        val b = SerialRequest.Builder(byteArrayOf(0x01, 0x02, 0x03, 0x04).copyOf(expected.coerceAtMost(4)))
            .expectedResponses(expected)
            .timeoutMs(waitTimeoutMs)
            .retry(waitRetry)
            .matchRule { _, _ -> true }
            .listener(failListener(if (expected == 2) "P209" else "P2xx"))
        waitIdleMs?.let { b.idleTimeoutMs(it) }
        c.send(b.build())
        log("P2xx", "fixed-wait expected=$expected idle=$waitIdleMs timeout=$waitTimeoutMs")
    }

    private fun runP203() {
        val c = clientOrToast() ?: return
        val ok = AtomicInteger(0)
        val fail = AtomicInteger(0)
        for (i in 1..20) {
            val seq = i.toByte()
            c.send(
                SerialRequest.Builder(byteArrayOf(seq))
                    .tag("S$i")
                    .timeoutMs(8000)
                    .matchRule { _, frame -> frame.isNotEmpty() && frame[0] == seq }
                    .listener(object : ResponseListener {
                        override fun onComplete(requestId: String) {
                            val n = ok.incrementAndGet()
                            log("P203", "ok=$n fail=${fail.get()} inflight=${c.stats()?.currentInflight}")
                        }

                        override fun onFailure(requestId: String, error: SerialException) {
                            fail.incrementAndGet()
                            log("P203", "fail ${error.message} ok=${ok.get()} fail=${fail.get()}")
                        }
                    })
                    .build()
            )
        }
        log("P203", "burst20 armed")
    }

    private fun runP306() {
        val c = clientOrToast() ?: return
        c.send(
            SerialRequest.Builder(byteArrayOf(0x30))
                .tag("P306")
                .retry(4)
                .ackNak(
                    AckNakConfig(
                        ackTokens = listOf(byteArrayOf(0x06)),
                        nakTokens = listOf(byteArrayOf(0x15)),
                        ackTimeoutMs = 1000,
                        ackRetryCount = 2,
                        waitDataAfterAck = false
                    )
                )
                .listener(failListener("P306"))
                .build()
        )
        log("P306", "always-nak armed ackRetry=2 retry=4")
    }

    private fun runP307() {
        val c = clientOrToast() ?: return
        val seq = (p307Seq++).toByte()
        if (p307Seq > 20) p307Seq = 1
        c.send(
            SerialRequest.Builder(byteArrayOf(seq))
                .tag("P307-$seq")
                .timeoutMs(5000)
                .matchRule { _, frame -> frame.size == 1 && frame[0] == seq }
                .listener(failListener("P307"))
                .build()
        )
        log("P307", "strict seq=${seq.toInt() and 0xFF}")
    }
}
