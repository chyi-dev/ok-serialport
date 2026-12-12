package com.ok.serialport.engine

import com.ok.serialport.SerialClient
import com.ok.serialport.SerialRequest
import com.ok.serialport.SerialResponse
import com.ok.serialport.config.AckNakConfig
import com.ok.serialport.error.CancelledException
import com.ok.serialport.error.ClosedException
import com.ok.serialport.error.ConfigurationException
import com.ok.serialport.error.NotConnectedException
import com.ok.serialport.error.QueueFullException
import com.ok.serialport.error.RequestTimeoutException
import com.ok.serialport.error.SerialException
import com.ok.serialport.error.TimeoutPhase
import com.ok.serialport.frame.FixedLengthDecoder
import com.ok.serialport.frame.Frame
import com.ok.serialport.frame.FrameAdapter
import com.ok.serialport.frame.FrameDecoder
import com.ok.serialport.frame.FrameKind
import com.ok.serialport.listener.ResponseListener
import com.ok.serialport.match.MatchRule
import com.ok.serialport.transport.FakeTransport
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class SessionEngineTest {
    private val transport = FakeTransport()
    private val clock = ManualClock()
    private var client: SerialClient? = null

    @After
    fun tearDown() {
        transport.unblockWrites()
        client?.close()
        client = null
    }

    @Test
    fun oneWriteOneResponse() {
        val opened = open(FixedLengthDecoder(2))
        val response = AtomicReference<SerialResponse>()
        val latch = CountDownLatch(1)
        opened.send(request(byteArrayOf(0x01, 0x02), listener(response, latch, null)))
        awaitWritten(1)
        transport.inject(byteArrayOf(0x0A, 0x0B))
        assertTrue(latch.await(2, TimeUnit.SECONDS))
        assertArrayEquals(byteArrayOf(0x0A, 0x0B), response.get().data)
        assertEquals(1, response.get().sequence)
        assertEquals(1, opened.stats().requestsSent)
        assertEquals(1, opened.stats().successCount)
    }

    @Test
    fun threeResponsesCompleteTogether() {
        val opened = open(FixedLengthDecoder(1))
        val responses = mutableListOf<SerialResponse>()
        val latch = CountDownLatch(1)
        opened.send(
            SerialRequest.Builder(byteArrayOf(0x01))
                .expectedResponses(3)
                .matchRule { _, _ -> true }
                .listener(object : ResponseListener {
                    override fun onResponse(response: SerialResponse) {
                        responses.add(response)
                    }

                    override fun onComplete(requestId: String) {
                        latch.countDown()
                    }
                })
                .build()
        )
        awaitWritten(1)
        transport.inject(byteArrayOf(0x11))
        transport.inject(byteArrayOf(0x12))
        transport.inject(byteArrayOf(0x13))
        assertTrue(latch.await(2, TimeUnit.SECONDS))
        assertEquals(listOf(1, 2, 3), responses.map { it.sequence })
    }

    @Test
    fun fireAndForgetCompletesOnWrite() {
        val opened = open(FixedLengthDecoder(1), rule = null)
        val latch = CountDownLatch(1)
        opened.send(
            SerialRequest.Builder(byteArrayOf(0x01))
                .expectedResponses(0)
                .listener(object : ResponseListener {
                    override fun onComplete(requestId: String) {
                        latch.countDown()
                    }
                })
                .build()
        )
        assertTrue(latch.await(2, TimeUnit.SECONDS))
        assertEquals(1, transport.written.size)
    }

    @Test
    fun missingMatchRuleThrows() {
        val opened = open(FixedLengthDecoder(1), rule = null)
        try {
            opened.send(SerialRequest.Builder(byteArrayOf(0x01)).build())
            fail("expected configuration error")
        } catch (error: ConfigurationException) {
            assertTrue(error.message!!.contains("match rule"))
        }
    }

    @Test
    fun zeroResponsesPlusAckIsRejected() {
        val opened = open(FixedLengthDecoder(1), rule = null)
        try {
            opened.send(
                SerialRequest.Builder(byteArrayOf(0x01))
                    .expectedResponses(0)
                    .ackNak(AckNakConfig(ackTokens = listOf(byteArrayOf(0x06))))
                    .build()
            )
            fail("expected configuration error")
        } catch (_: ConfigurationException) {
        }
    }

    @Test
    fun ackWithoutDataRequiresOneResponse() {
        val opened = open(FixedLengthDecoder(1))
        try {
            opened.send(
                SerialRequest.Builder(byteArrayOf(0x01))
                    .expectedResponses(2)
                    .ackNak(AckNakConfig(ackTokens = listOf(byteArrayOf(0x06)), waitDataAfterAck = false))
                    .build()
            )
            fail("expected configuration error")
        } catch (_: ConfigurationException) {
        }
    }

    @Test
    fun notConnectedFailsAsynchronously() {
        client = newClient(FixedLengthDecoder(1))
        val error = AtomicReference<SerialException>()
        val latch = CountDownLatch(1)
        client!!.send(request(byteArrayOf(0x01), listener(null, latch, error)))
        assertTrue(latch.await(2, TimeUnit.SECONDS))
        assertTrue(error.get() is NotConnectedException)
    }

    @Test
    fun queueFullFailsWithoutThrowing() {
        transport.blockWrites = true
        val opened = open(FixedLengthDecoder(1)) { maxPendingRequests(1) }
        opened.send(SerialRequest.Builder(byteArrayOf(0x01)).expectedResponses(0).build())
        val error = AtomicReference<SerialException>()
        val latch = CountDownLatch(1)
        opened.send(request(byteArrayOf(0x02), listener(null, latch, error)))
        assertTrue(latch.await(2, TimeUnit.SECONDS))
        assertTrue(error.get() is QueueFullException)
    }

    @Test
    fun exclusiveHoldsTheGateUntilItCompletes() {
        val opened = open(FixedLengthDecoder(1))
        transport.blockWrites = true
        opened.send(SerialRequest.Builder(byteArrayOf(0x0A)).exclusive().build())
        Thread.sleep(50)
        opened.send(SerialRequest.Builder(byteArrayOf(0x0B)).build())
        transport.unblockWrites()
        awaitWritten(1)
        assertArrayEquals(byteArrayOf(0x0A), transport.written[0])
        Thread.sleep(50)
        assertEquals(1, transport.written.size)
        transport.inject(byteArrayOf(0x01))
        awaitWritten(2)
        assertArrayEquals(byteArrayOf(0x0B), transport.written[1])
    }

    @Test
    fun ackGateLetsANonAckRequestPass() {
        val opened = open(FixedLengthDecoder(1), rule = null)
        opened.send(ackRequest(byteArrayOf(0x0A)))
        awaitWritten(1)
        opened.send(ackRequest(byteArrayOf(0x0B)))
        opened.send(
            SerialRequest.Builder(byteArrayOf(0x0C))
                .expectedResponses(0)
                .build()
        )
        awaitWritten(2)
        assertArrayEquals(byteArrayOf(0x0A), transport.written[0])
        assertArrayEquals(byteArrayOf(0x0C), transport.written[1])
    }

    @Test
    fun ackThenDataInOneChunkCompletesWithTheData() {
        val opened = open(FixedLengthDecoder(1))
        val response = AtomicReference<SerialResponse>()
        val latch = CountDownLatch(1)
        opened.send(
            SerialRequest.Builder(byteArrayOf(0x01))
                .ackNak(
                    AckNakConfig(
                        ackTokens = listOf(byteArrayOf(0x06)),
                        nakTokens = listOf(byteArrayOf(0x15)),
                        waitDataAfterAck = true
                    )
                )
                .listener(listener(response, latch, null))
                .build()
        )
        awaitWritten(1)
        transport.inject(byteArrayOf(0x06, 0x11))
        assertTrue(latch.await(2, TimeUnit.SECONDS))
        assertArrayEquals(byteArrayOf(0x11), response.get().data)
    }

    @Test
    fun controlByteWithoutWaitingAckStaysData() {
        val opened = open(FixedLengthDecoder(1))
        val response = AtomicReference<SerialResponse>()
        val latch = CountDownLatch(1)
        opened.send(request(byteArrayOf(0x01), listener(response, latch, null)))
        awaitWritten(1)
        transport.inject(byteArrayOf(0x06))
        assertTrue(latch.await(2, TimeUnit.SECONDS))
        assertArrayEquals(byteArrayOf(0x06), response.get().data)
    }

    @Test
    fun dataTimeoutRetriesOnceThenFails() {
        val opened = open(FixedLengthDecoder(1))
        val error = AtomicReference<SerialException>()
        val latch = CountDownLatch(1)
        opened.send(
            SerialRequest.Builder(byteArrayOf(0x01))
                .timeoutMs(1000)
                .retry(1)
                .listener(listener(null, latch, error))
                .build()
        )
        awaitWritten(1)
        opened.advanceClock(1_000_000_000L)
        awaitWritten(2)
        opened.advanceClock(2_000_000_000L)
        assertTrue(latch.await(2, TimeUnit.SECONDS))
        val timeout = error.get() as RequestTimeoutException
        assertEquals(TimeoutPhase.DATA, timeout.phase)
        assertEquals(1, opened.stats().retryCount)
    }

    @Test
    fun partialResponsesDoNotRetry() {
        val opened = open(FixedLengthDecoder(1))
        val error = AtomicReference<SerialException>()
        val latch = CountDownLatch(1)
        opened.send(
            SerialRequest.Builder(byteArrayOf(0x01))
                .expectedResponses(2)
                .timeoutMs(1000)
                .retry(2)
                .listener(listener(null, latch, error))
                .build()
        )
        awaitWritten(1)
        transport.inject(byteArrayOf(0x11))
        Thread.sleep(40)
        opened.advanceClock(1_000_000_000L)
        assertTrue(latch.await(2, TimeUnit.SECONDS))
        assertEquals(1, transport.written.size)
        assertTrue(error.get() is RequestTimeoutException)
    }

    @Test
    fun cancelWhileWriteIsBlockedStaysCancelled() {
        transport.blockWrites = true
        val opened = open(FixedLengthDecoder(1))
        val error = AtomicReference<SerialException>()
        val latch = CountDownLatch(1)
        val id = opened.send(request(byteArrayOf(0x01), listener(null, latch, error)))
        Thread.sleep(40)
        assertTrue(runBlocking { opened.cancelSuspend(id) })
        transport.unblockWrites()
        assertTrue(latch.await(2, TimeUnit.SECONDS))
        assertTrue(error.get() is CancelledException)
        transport.inject(byteArrayOf(0x0A))
        Thread.sleep(40)
        assertEquals(0, opened.stats().successCount)
    }

    @Test
    fun disconnectAllowsAnotherConnectAndCloseRejectsCalls() {
        val opened = open(FixedLengthDecoder(1))
        opened.disconnect()
        Thread.sleep(80)
        assertTrue(opened.connectBlocking(1000))
        opened.close()
        client = null
        try {
            opened.connect()
            fail("connect after close")
        } catch (_: ClosedException) {
        }
        try {
            opened.send(SerialRequest.Builder(byteArrayOf(0x01)).expectedResponses(0).build())
            fail("send after close")
        } catch (_: ClosedException) {
        }
    }

    @Test
    fun inboundFrameCompletesWhileAnotherWriteIsBlocked() {
        val opened = open(FixedLengthDecoder(1))
        val response = AtomicReference<SerialResponse>()
        val latch = CountDownLatch(1)
        opened.send(request(byteArrayOf(0x0A), listener(response, latch, null)))
        awaitWritten(1)
        transport.blockWrites = true
        opened.send(SerialRequest.Builder(byteArrayOf(0x0B)).build())
        transport.inject(byteArrayOf(0x11))
        assertTrue(latch.await(2, TimeUnit.SECONDS))
        assertArrayEquals(byteArrayOf(0x11), response.get().data)
    }

    @Test
    fun disabledStatsStayZero() {
        client = newClient(FixedLengthDecoder(1), rule = null) { stats(false) }
        assertTrue(client!!.connectBlocking(1000))
        val latch = CountDownLatch(1)
        client!!.send(
            SerialRequest.Builder(byteArrayOf(0x01))
                .expectedResponses(0)
                .listener(object : ResponseListener {
                    override fun onComplete(requestId: String) {
                        latch.countDown()
                    }
                })
                .build()
        )
        assertTrue(latch.await(2, TimeUnit.SECONDS))
        assertEquals(0, client!!.stats().requestsSent)
        assertEquals(0, client!!.stats().successCount)
    }

    @Test
    fun stackedAdaptersEncodeForwardAndAdaptReverse() {
        val opened = open(FixedLengthDecoder(1)) {
            addFrameAdapter(XorAdapter(0x01))
            addFrameAdapter(XorAdapter(0x02))
        }
        val response = AtomicReference<SerialResponse>()
        val latch = CountDownLatch(1)
        opened.send(request(byteArrayOf(0x10), listener(response, latch, null)))
        awaitWritten(1)
        assertArrayEquals(byteArrayOf(0x13), transport.written[0])
        transport.inject(byteArrayOf(0x20))
        assertTrue(latch.await(2, TimeUnit.SECONDS))
        assertArrayEquals(byteArrayOf(0x23), response.get().data)
    }

    @Test
    fun encodeRunsAgainOnRetry() {
        val counter = AtomicInteger(0)
        val opened = open(FixedLengthDecoder(1)) {
            addFrameAdapter(object : FrameAdapter {
                override fun encode(request: SerialRequest, payload: ByteArray): ByteArray {
                    val out = payload.copyOf()
                    out[0] = (out[0] + counter.incrementAndGet()).toByte()
                    return out
                }
            })
        }
        val error = AtomicReference<SerialException>()
        val latch = CountDownLatch(1)
        opened.send(
            SerialRequest.Builder(byteArrayOf(0x10))
                .timeoutMs(1000)
                .retry(1)
                .listener(listener(null, latch, error))
                .build()
        )
        awaitWritten(1)
        assertArrayEquals(byteArrayOf(0x11), transport.written[0])
        opened.advanceClock(1_000_000_000L)
        awaitWritten(2)
        assertArrayEquals(byteArrayOf(0x12), transport.written[1])
        opened.advanceClock(2_000_000_000L)
        assertTrue(latch.await(2, TimeUnit.SECONDS))
        assertTrue(error.get() is RequestTimeoutException)
    }

    @Test
    fun emptyAdaptDropsTheFrame() {
        val opened = open(FixedLengthDecoder(1)) {
            addFrameAdapter(object : FrameAdapter {
                override fun adapt(
                    frame: Frame,
                    acks: List<ByteArray>,
                    naks: List<ByteArray>
                ): List<Frame> = emptyList()
            })
        }
        val response = AtomicReference<SerialResponse>()
        val latch = CountDownLatch(1)
        opened.send(request(byteArrayOf(0x01), listener(response, latch, null)))
        awaitWritten(1)
        transport.inject(byteArrayOf(0x0A))
        assertFalse(latch.await(200, TimeUnit.MILLISECONDS))
        assertEquals(0, opened.stats().successCount)
    }

    @Test
    fun ackWorksWithExactFrameMatchWithoutAdapter() {
        val opened = open(FixedLengthDecoder(1))
        val latch = CountDownLatch(1)
        opened.send(
            SerialRequest.Builder(byteArrayOf(0x01))
                .ackNak(AckNakConfig(ackTokens = listOf(byteArrayOf(0x06)), waitDataAfterAck = false))
                .matchRule { _, _ -> false }
                .listener(object : ResponseListener {
                    override fun onComplete(requestId: String) {
                        latch.countDown()
                    }
                })
                .build()
        )
        awaitWritten(1)
        transport.inject(byteArrayOf(0x06))
        assertTrue(latch.await(2, TimeUnit.SECONDS))
    }

    @Test
    fun adapterTaggedKindIsNotOverridden() {
        val opened = open(FixedLengthDecoder(1)) {
            addFrameAdapter(object : FrameAdapter {
                override fun adapt(
                    frame: Frame,
                    acks: List<ByteArray>,
                    naks: List<ByteArray>
                ): List<Frame> {
                    // Bytes match NAK token, but adapter already marked ACK — engine must keep ACK.
                    if (frame.bytes.contentEquals(byteArrayOf(0x15))) {
                        return listOf(Frame(frame.bytes, frame.receivedAtNanos, FrameKind.ACK))
                    }
                    return listOf(frame)
                }
            })
        }
        val latch = CountDownLatch(1)
        opened.send(
            SerialRequest.Builder(byteArrayOf(0x01))
                .ackNak(
                    AckNakConfig(
                        ackTokens = listOf(byteArrayOf(0x06)),
                        nakTokens = listOf(byteArrayOf(0x15)),
                        waitDataAfterAck = false
                    )
                )
                .matchRule { _, _ -> false }
                .listener(object : ResponseListener {
                    override fun onComplete(requestId: String) {
                        latch.countDown()
                    }
                })
                .build()
        )
        awaitWritten(1)
        transport.inject(byteArrayOf(0x15))
        assertTrue(latch.await(2, TimeUnit.SECONDS))
        assertEquals(0, opened.stats().nakCount)
    }

    private class XorAdapter(private val mask: Byte) : FrameAdapter {
        override fun encode(request: SerialRequest, payload: ByteArray): ByteArray {
            return payload.map { (it.toInt() xor mask.toInt()).toByte() }.toByteArray()
        }

        override fun adapt(
            frame: Frame,
            acks: List<ByteArray>,
            naks: List<ByteArray>
        ): List<Frame> {
            val bytes = frame.bytes.map { (it.toInt() xor mask.toInt()).toByte() }.toByteArray()
            return listOf(Frame(bytes, frame.receivedAtNanos, frame.kind))
        }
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

    private fun ackRequest(payload: ByteArray): SerialRequest {
        return SerialRequest.Builder(payload)
            .expectedResponses(1)
            .ackNak(AckNakConfig(ackTokens = listOf(byteArrayOf(0x06)), ackTimeoutMs = 1000))
            .matchRule { _, _ -> false }
            .build()
    }

    private fun listener(
        response: AtomicReference<SerialResponse>?,
        latch: CountDownLatch,
        error: AtomicReference<SerialException>?
    ): ResponseListener {
        return object : ResponseListener {
            override fun onResponse(value: SerialResponse) {
                response?.set(value)
                if (error == null) latch.countDown()
            }

            override fun onFailure(requestId: String, failure: SerialException) {
                error?.set(failure)
                latch.countDown()
            }
        }
    }

    private fun awaitWritten(count: Int) {
        val started = System.currentTimeMillis()
        while (transport.written.size < count) {
            if (System.currentTimeMillis() - started > 2000) {
                fail("wrote ${transport.written.size} of $count")
            }
            Thread.sleep(5)
        }
    }
}
