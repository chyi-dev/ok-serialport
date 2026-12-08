package com.ok.serialport.engine

import com.ok.serialport.SerialClient
import com.ok.serialport.SerialRequest
import com.ok.serialport.SerialResponse
import com.ok.serialport.config.AckNakConfig
import com.ok.serialport.config.ReadIdleAction
import com.ok.serialport.config.ReconnectPolicy
import com.ok.serialport.connection.ConnectionListener
import com.ok.serialport.error.ClosedException
import com.ok.serialport.error.ConnectionLostException
import com.ok.serialport.error.NakException
import com.ok.serialport.error.RequestTimeoutException
import com.ok.serialport.error.SerialException
import com.ok.serialport.error.TimeoutPhase
import com.ok.serialport.frame.ControlTokenDecoder
import com.ok.serialport.frame.FixedLengthDecoder
import com.ok.serialport.frame.FrameDecoder
import com.ok.serialport.listener.DataListener
import com.ok.serialport.listener.ResponseListener
import com.ok.serialport.listener.TrafficListener
import com.ok.serialport.match.MatchRule
import com.ok.serialport.transport.FakeTransport
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * GAP_ROWS from the device test plan: behaviors that are hard to pin on hardware clocks.
 */
class GapEngineTest {
    private val transport = FakeTransport()
    private val clock = ManualClock()
    private var client: SerialClient? = null

    @After
    fun tearDown() {
        transport.unblockWrites()
        transport.failWrite = false
        transport.forceEof(0)
        client?.close()
        client = null
    }

    @Test
    fun ackDeadlineTotalTimeoutSkipsRemainingAckRetries() {
        val opened = open(ControlTokenDecoder(FixedLengthDecoder(1)), rule = null)
        val error = AtomicReference<SerialException>()
        val latch = CountDownLatch(1)
        opened.send(
            SerialRequest.Builder(byteArrayOf(0x01))
                .timeoutMs(800)
                .ackNak(
                    AckNakConfig(
                        ackTokens = listOf(byteArrayOf(0x06)),
                        ackTimeoutMs = 3000,
                        ackRetryCount = 3,
                        waitDataAfterAck = false
                    )
                )
                .matchRule { _, _ -> false }
                .listener(failListener(latch, error))
                .build()
        )
        awaitWritten(1)
        opened.advanceClock(800_000_000L)
        assertTrue(latch.await(2, TimeUnit.SECONDS))
        val timeout = error.get() as RequestTimeoutException
        assertEquals(TimeoutPhase.ACK, timeout.phase)
        assertEquals(1, transport.written.size)
        assertEquals(0, opened.stats().retryCount)
    }

    @Test
    fun ackDeadlineAckTimeoutRetransmitsThenFails() {
        val opened = open(ControlTokenDecoder(FixedLengthDecoder(1)), rule = null)
        val error = AtomicReference<SerialException>()
        val latch = CountDownLatch(1)
        opened.send(
            SerialRequest.Builder(byteArrayOf(0x01))
                .timeoutMs(4000)
                .ackNak(
                    AckNakConfig(
                        ackTokens = listOf(byteArrayOf(0x06)),
                        ackTimeoutMs = 500,
                        ackRetryCount = 1,
                        waitDataAfterAck = false
                    )
                )
                .matchRule { _, _ -> false }
                .listener(failListener(latch, error))
                .build()
        )
        awaitWritten(1)
        opened.advanceClock(500_000_000L)
        awaitWritten(2)
        opened.advanceClock(1_000_000_000L)
        assertTrue(latch.await(2, TimeUnit.SECONDS))
        assertEquals(TimeoutPhase.ACK, (error.get() as RequestTimeoutException).phase)
        assertEquals(2, transport.written.size)
        assertEquals(1, opened.stats().retryCount)
    }

    @Test
    fun idleDeadlineFiresBeforeTotalTimeoutAfterPartialResponse() {
        val opened = open(FixedLengthDecoder(1))
        val responses = AtomicInteger()
        val error = AtomicReference<SerialException>()
        val latch = CountDownLatch(1)
        opened.send(
            SerialRequest.Builder(byteArrayOf(0x01))
                .expectedResponses(3)
                .timeoutMs(5000)
                .idleTimeoutMs(400)
                .retry(2)
                .listener(object : ResponseListener {
                    override fun onResponse(response: SerialResponse) {
                        responses.incrementAndGet()
                    }

                    override fun onFailure(requestId: String, failure: SerialException) {
                        error.set(failure)
                        latch.countDown()
                    }
                })
                .build()
        )
        awaitWritten(1)
        transport.inject(byteArrayOf(0x11))
        Thread.sleep(40)
        opened.advanceClock(clock.nanoTime() + 400_000_000L)
        assertTrue(latch.await(2, TimeUnit.SECONDS))
        assertEquals(1, responses.get())
        assertEquals(1, transport.written.size)
        assertEquals(TimeoutPhase.DATA, (error.get() as RequestTimeoutException).phase)
    }

    @Test
    fun idleDeadlineTotalTimeoutStillWinsWhenFramesKeepArriving() {
        val opened = open(FixedLengthDecoder(1))
        val responses = AtomicInteger()
        val error = AtomicReference<SerialException>()
        val latch = CountDownLatch(1)
        opened.send(
            SerialRequest.Builder(byteArrayOf(0x01))
                .expectedResponses(100)
                .timeoutMs(1500)
                .idleTimeoutMs(2000)
                .retry(3)
                .listener(object : ResponseListener {
                    override fun onResponse(response: SerialResponse) {
                        responses.incrementAndGet()
                    }

                    override fun onFailure(requestId: String, failure: SerialException) {
                        error.set(failure)
                        latch.countDown()
                    }
                })
                .build()
        )
        awaitWritten(1)
        repeat(5) {
            transport.inject(byteArrayOf((0x20 + it).toByte()))
            Thread.sleep(20)
            opened.advanceClock(clock.nanoTime() + 300_000_000L)
        }
        opened.advanceClock(1_500_000_000L)
        assertTrue(latch.await(2, TimeUnit.SECONDS))
        assertTrue(responses.get() in 1..99)
        assertEquals(1, transport.written.size)
        assertEquals(TimeoutPhase.DATA, (error.get() as RequestTimeoutException).phase)
    }

    @Test
    fun retrySplitNakUsesAckRetryOnly() {
        val opened = open(ControlTokenDecoder(FixedLengthDecoder(1)), rule = null)
        val error = AtomicReference<SerialException>()
        val latch = CountDownLatch(1)
        opened.send(
            SerialRequest.Builder(byteArrayOf(0x01))
                .retry(5)
                .ackNak(
                    AckNakConfig(
                        ackTokens = listOf(byteArrayOf(0x06)),
                        nakTokens = listOf(byteArrayOf(0x15)),
                        ackRetryCount = 2,
                        waitDataAfterAck = false
                    )
                )
                .matchRule { _, _ -> false }
                .listener(failListener(latch, error))
                .build()
        )
        awaitWritten(1)
        transport.inject(byteArrayOf(0x15))
        awaitWritten(2)
        transport.inject(byteArrayOf(0x15))
        awaitWritten(3)
        transport.inject(byteArrayOf(0x15))
        assertTrue(latch.await(2, TimeUnit.SECONDS))
        assertTrue(error.get() is NakException)
        assertEquals(3, transport.written.size)
        assertEquals(3, opened.stats().nakCount)
        assertEquals(2, opened.stats().retryCount)
    }

    @Test
    fun multiAckDropWhenConcurrencyAboveOneWithoutHandler() {
        val opened = open(ControlTokenDecoder(FixedLengthDecoder(1)), rule = null) {
            ackConcurrency(2)
        }
        val failA = AtomicReference<SerialException>()
        val failB = AtomicReference<SerialException>()
        val latch = CountDownLatch(2)
        opened.send(
            SerialRequest.Builder(byteArrayOf(0x0A))
                .timeoutMs(800)
                .ackNak(AckNakConfig(ackTokens = listOf(byteArrayOf(0x06)), ackTimeoutMs = 2000, waitDataAfterAck = false))
                .matchRule { _, _ -> false }
                .listener(failListener(latch, failA))
                .build()
        )
        opened.send(
            SerialRequest.Builder(byteArrayOf(0x0B))
                .timeoutMs(800)
                .ackNak(AckNakConfig(ackTokens = listOf(byteArrayOf(0x06)), ackTimeoutMs = 2000, waitDataAfterAck = false))
                .matchRule { _, _ -> false }
                .listener(failListener(latch, failB))
                .build()
        )
        awaitWritten(2)
        transport.inject(byteArrayOf(0x06))
        Thread.sleep(40)
        opened.advanceClock(800_000_000L)
        assertTrue(latch.await(2, TimeUnit.SECONDS))
        assertTrue(failA.get() is RequestTimeoutException)
        assertTrue(failB.get() is RequestTimeoutException)
        assertEquals(0, opened.stats().successCount)
    }

    @Test
    fun generationResetDropsHalfFrameFromPreviousGeneration() {
        val opened = open(FixedLengthDecoder(4)) {
            reconnectPolicy(ReconnectPolicy(maxAttempts = 3, initialDelayMs = 500))
        }
        val firstFail = CountDownLatch(1)
        opened.send(
            SerialRequest.Builder(byteArrayOf(0x01))
                .timeoutMs(5000)
                .matchRule { _, frame -> frame.contentEquals(byteArrayOf(0x01, 0x02, 0x03, 0x04)) }
                .listener(failListener(firstFail, AtomicReference()))
                .build()
        )
        awaitWritten(1)
        transport.inject(byteArrayOf(0x01, 0x02)) // half frame before LOST
        Thread.sleep(40)
        transport.failWrite = true
        opened.send(SerialRequest.Builder(byteArrayOf(0x99.toByte())).expectedResponses(0).build())
        assertTrue(firstFail.await(2, TimeUnit.SECONDS))
        transport.failWrite = false
        opened.advanceClock(clock.nanoTime() + 500_000_000L)
        assertTrue(waitUntilConnected(opened, 4000))

        // If old half survived reset, injecting the former remainder would complete 01..04.
        val response = AtomicReference<SerialResponse>()
        val latch = CountDownLatch(1)
        val before = transport.written.size
        opened.send(
            SerialRequest.Builder(byteArrayOf(0x02))
                .matchRule { _, frame -> frame.contentEquals(byteArrayOf(0x01, 0x02, 0x03, 0x04)) }
                .listener(okListener(response, latch))
                .build()
        )
        awaitWrittenAtLeast(before + 1)
        transport.inject(byteArrayOf(0x03, 0x04))
        assertTrue("stale half completed after reset", !latch.await(250, TimeUnit.MILLISECONDS))

        // Complete the post-reconnect half as unmatched garbage, then feed a clean match.
        transport.inject(byteArrayOf(0xEE.toByte(), 0xFF.toByte()))
        Thread.sleep(40)
        transport.inject(byteArrayOf(0x01, 0x02, 0x03, 0x04))
        assertTrue(latch.await(2, TimeUnit.SECONDS))
        assertArrayEquals(byteArrayOf(0x01, 0x02, 0x03, 0x04), response.get().data)
    }

    @Test
    fun readIdleIgnoreKeepsConnection() {
        val opened = open(FixedLengthDecoder(1)) {
            readIdleTimeout(80, ReadIdleAction.IGNORE)
        }
        Thread.sleep(250)
        assertEquals(0, opened.stats().connectionLostCount)
        opened.send(SerialRequest.Builder(byteArrayOf(0x01)).expectedResponses(0).build())
        awaitWritten(1)
    }

    @Test
    fun readIdleLostDisconnects() {
        val opened = open(FixedLengthDecoder(1)) {
            readIdleTimeout(80, ReadIdleAction.LOST)
            reconnectPolicy(ReconnectPolicy(maxAttempts = 1, initialDelayMs = 500))
        }
        val lost = CountDownLatch(1)
        opened.addConnectionListener(object : ConnectionListener {
            override fun onConnected(devicePath: String) = Unit
            override fun onDisconnected(reason: String, error: Throwable?) {
                if (reason.contains("read idle")) lost.countDown()
            }
        })
        assertTrue(lost.await(2, TimeUnit.SECONDS))
        assertTrue(opened.stats().connectionLostCount >= 1)
    }

    @Test
    fun readIdleProbeMissingTreatedAsIgnore() {
        val opened = open(FixedLengthDecoder(1)) {
            readIdleTimeout(80, ReadIdleAction.PROBE)
        }
        Thread.sleep(250)
        assertEquals(0, opened.stats().connectionLostCount)
    }

    @Test
    fun ioErrorThresholdRequiresTenEofBeforeLost() {
        val opened = open(FixedLengthDecoder(1)) {
            ioErrorThreshold(10)
            reconnectPolicy(ReconnectPolicy(maxAttempts = 1, initialDelayMs = 500))
        }
        transport.forceEof(9)
        Thread.sleep(400)
        assertEquals(0, opened.stats().connectionLostCount)
        transport.forceEof(1)
        val lost = waitFor { opened.stats().connectionLostCount >= 1 }
        assertTrue(lost)
    }

    @Test
    fun writeFailureLosesConnectionImmediately() {
        val opened = open(FixedLengthDecoder(1)) {
            reconnectPolicy(ReconnectPolicy(maxAttempts = 1, initialDelayMs = 500))
        }
        val error = AtomicReference<SerialException>()
        val latch = CountDownLatch(1)
        transport.failWrite = true
        opened.send(request(byteArrayOf(0x01), failListener(latch, error)))
        assertTrue(latch.await(2, TimeUnit.SECONDS))
        assertTrue(error.get() is ConnectionLostException)
        assertTrue(error.get().message!!.contains("write"))
    }

    @Test
    fun exclusiveDoesNotWaitForAlreadyWrittenOrdinaryResponse() {
        val opened = open(FixedLengthDecoder(1))
        opened.send(
            SerialRequest.Builder(byteArrayOf(0x0A))
                .timeoutMs(5000)
                .matchRule { _, frame -> frame.contentEquals(byteArrayOf(0xA1.toByte())) }
                .build()
        )
        awaitWritten(1)
        opened.send(
            SerialRequest.Builder(byteArrayOf(0x0B))
                .exclusive()
                .timeoutMs(5000)
                .matchRule { _, frame -> frame.contentEquals(byteArrayOf(0xB1.toByte())) }
                .build()
        )
        opened.send(
            SerialRequest.Builder(byteArrayOf(0x0C))
                .timeoutMs(5000)
                .matchRule { _, frame -> frame.contentEquals(byteArrayOf(0xC1.toByte())) }
                .build()
        )
        awaitWritten(2)
        assertArrayEquals(byteArrayOf(0x0A), transport.written[0])
        assertArrayEquals(byteArrayOf(0x0B), transport.written[1])
        assertEquals(2, transport.written.size)
        transport.inject(byteArrayOf(0xB1.toByte()))
        awaitWritten(3)
        assertArrayEquals(byteArrayOf(0x0C), transport.written[2])
    }

    @Test
    fun exclusiveDoesNotJumpAheadOfUnwrittenOrdinary() {
        // exclusive 不插队：堵写时先排队的普通请求必须先写出；写出完成后不等响应，exclusive 可继续。
        transport.blockWrites = true
        val opened = open(FixedLengthDecoder(1))
        opened.send(SerialRequest.Builder(byteArrayOf(0x0A)).build())
        Thread.sleep(40)
        opened.send(SerialRequest.Builder(byteArrayOf(0x0B)).exclusive().build())
        transport.unblockWrites()
        awaitWritten(2)
        assertArrayEquals(byteArrayOf(0x0A), transport.written[0])
        assertArrayEquals(byteArrayOf(0x0B), transport.written[1])
    }

    @Test
    fun closeBoundReturnsWithinTwentyOneSecondsWhileCallbackSleeps() {
        val block = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        val opened = open(FixedLengthDecoder(1)) {
            callbackExecutor(executor)
        }
        val latch = CountDownLatch(1)
        opened.send(
            SerialRequest.Builder(byteArrayOf(0x01))
                .listener(object : ResponseListener {
                    override fun onResponse(response: SerialResponse) {
                        latch.countDown()
                        block.await(30, TimeUnit.SECONDS)
                    }
                })
                .build()
        )
        awaitWritten(1)
        transport.inject(byteArrayOf(0x11))
        assertTrue(latch.await(2, TimeUnit.SECONDS))
        val started = System.currentTimeMillis()
        val sendDuringClose = AtomicReference<Throwable>()
        Thread {
            Thread.sleep(200)
            try {
                opened.send(SerialRequest.Builder(byteArrayOf(0x02)).expectedResponses(0).build())
            } catch (error: Throwable) {
                sendDuringClose.set(error)
            }
        }.start()
        opened.close()
        client = null
        val elapsed = System.currentTimeMillis() - started
        block.countDown()
        executor.shutdownNow()
        assertTrue("close took ${elapsed}ms", elapsed <= 21_000)
        assertTrue(sendDuringClose.get() is ClosedException)
    }

    @Test
    fun sendBlockingGiveUpDoesNotCancelRequest() {
        val opened = open(FixedLengthDecoder(1))
        // ManualClock frozen: engine DATA deadline never fires; wall await is timeoutMs+1000.
        val short = SerialRequest.Builder(byteArrayOf(0x02))
            .timeoutMs(200)
            .matchRule { _, _ -> true }
            .build()
        val started = System.currentTimeMillis()
        try {
            opened.sendBlocking(short)
            fail("expected caller give up")
        } catch (timeout: RequestTimeoutException) {
            assertEquals(TimeoutPhase.RESPONSE, timeout.phase)
            assertTrue(timeout.message!!.contains("gave up"))
        }
        assertTrue(System.currentTimeMillis() - started in 900..5_000)
        assertEquals(0, opened.stats().timeoutCount)
        assertTrue(opened.stats().currentInflight >= 1)
    }

    @Test
    fun listenerRemoveDataRemovesAllCopiesConnectionRemovesOne() {
        val opened = open(FixedLengthDecoder(1))
        val dataHits = AtomicInteger()
        val disconnectHits = AtomicInteger()
        val data = DataListener { dataHits.incrementAndGet() }
        val connection = object : ConnectionListener {
            override fun onConnected(devicePath: String) = Unit
            override fun onDisconnected(reason: String, error: Throwable?) {
                disconnectHits.incrementAndGet()
            }
        }
        val dataHandle = opened.addDataListener({ true }, data)
        opened.addDataListener({ true }, data)
        val connHandle = opened.addConnectionListener(connection)
        opened.addConnectionListener(connection)
        Thread.sleep(40)
        dataHandle.remove()
        opened.send(request(byteArrayOf(0x01), okListener(AtomicReference(), CountDownLatch(1))))
        awaitWritten(1)
        transport.inject(byteArrayOf(0x11))
        Thread.sleep(80)
        assertEquals(0, dataHits.get())
        connHandle.remove()
        opened.disconnect()
        Thread.sleep(120)
        assertEquals(1, disconnectHits.get())
    }

    @Test
    fun earlyFrameHeldUntilWriteCompletedThenMatched() {
        transport.blockWrites = true
        val opened = open(FixedLengthDecoder(1))
        val response = AtomicReference<SerialResponse>()
        val latch = CountDownLatch(1)
        opened.send(request(byteArrayOf(0x01), okListener(response, latch)))
        Thread.sleep(40)
        transport.inject(byteArrayOf(0x55))
        Thread.sleep(40)
        assertEquals(0, opened.stats().unmatchedFrames)
        assertEquals(0, opened.stats().successCount)
        transport.unblockWrites()
        assertTrue(latch.await(2, TimeUnit.SECONDS))
        assertArrayEquals(byteArrayOf(0x55), response.get().data)
        assertEquals(0, opened.stats().unmatchedFrames)
    }

    @Test
    fun callbackPressureEngineKeepsWritingWhileCallbacksSleep() {
        val release = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        val traffic = AtomicInteger()
        val opened = open(FixedLengthDecoder(1), rule = null) {
            callbackExecutor(executor)
        }
        opened.addTrafficListener(object : TrafficListener {
            override fun onSend(requestId: String?, data: ByteArray, timestampNanos: Long) {
                traffic.incrementAndGet()
            }

            override fun onReceive(data: ByteArray, timestampNanos: Long) = Unit
        })
        opened.send(
            SerialRequest.Builder(byteArrayOf(0x01))
                .expectedResponses(0)
                .listener(object : ResponseListener {
                    override fun onComplete(requestId: String) {
                        release.await(5, TimeUnit.SECONDS)
                    }
                })
                .build()
        )
        Thread.sleep(40)
        repeat(30) {
            opened.send(SerialRequest.Builder(byteArrayOf((0x10 + it).toByte())).expectedResponses(0).build())
        }
        awaitWritten(31)
        assertTrue(opened.stats().callbackQueueHighWatermark >= 1 || traffic.get() >= 1)
        assertEquals(31, transport.written.size)
        release.countDown()
        executor.shutdownNow()
    }

    private fun waitUntilConnected(opened: SerialClient, timeoutMs: Long): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            try {
                val latch = CountDownLatch(1)
                opened.send(
                    SerialRequest.Builder(byteArrayOf(0x7E))
                        .expectedResponses(0)
                        .listener(object : ResponseListener {
                            override fun onComplete(requestId: String) {
                                latch.countDown()
                            }

                            override fun onFailure(requestId: String, error: SerialException) {
                                latch.countDown()
                            }
                        })
                        .build()
                )
                if (latch.await(300, TimeUnit.MILLISECONDS) && opened.stats().successCount > 0) return true
            } catch (_: SerialException) {
            }
            opened.advanceClock(clock.nanoTime() + 500_000_000L)
            Thread.sleep(50)
        }
        return opened.connectBlocking(500)
    }

    private fun waitFor(timeoutMs: Long = 2000, predicate: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (predicate()) return true
            Thread.sleep(20)
        }
        return predicate()
    }

    private fun open(
        decoder: FrameDecoder,
        rule: MatchRule? = MatchRule { _, _ -> true },
        configure: SerialClient.Builder.() -> Unit = {}
    ): SerialClient {
        client = newClient(decoder, rule, configure)
        assertTrue(client!!.connectBlocking(1000))
        return client!!
    }

    private fun newClient(
        decoder: FrameDecoder,
        rule: MatchRule? = MatchRule { _, _ -> true },
        configure: SerialClient.Builder.() -> Unit = {}
    ): SerialClient {
        val builder = SerialClient.builder()
            .device("/dev/ttyS0", 115200)
            .frameDecoder(decoder)
            .stats(true)
            .transport(transport)
            .clock(clock)
        if (rule != null) builder.defaultMatchRule(rule)
        builder.configure()
        return builder.build()
    }

    private fun request(payload: ByteArray, listener: ResponseListener): SerialRequest {
        return SerialRequest.Builder(payload).listener(listener).build()
    }

    private fun okListener(
        response: AtomicReference<SerialResponse>,
        latch: CountDownLatch
    ): ResponseListener {
        return object : ResponseListener {
            override fun onResponse(value: SerialResponse) {
                response.set(value)
                latch.countDown()
            }
        }
    }

    private fun failListener(
        latch: CountDownLatch,
        error: AtomicReference<SerialException>
    ): ResponseListener {
        return object : ResponseListener {
            override fun onFailure(requestId: String, failure: SerialException) {
                error.set(failure)
                latch.countDown()
            }
        }
    }

    private fun awaitWritten(count: Int) {
        awaitWrittenAtLeast(count)
        assertEquals(count, transport.written.size)
    }

    private fun awaitWrittenAtLeast(count: Int) {
        val started = System.currentTimeMillis()
        while (transport.written.size < count) {
            if (System.currentTimeMillis() - started > 3000) {
                fail("wrote ${transport.written.size} of $count")
            }
            Thread.sleep(5)
        }
    }
}
