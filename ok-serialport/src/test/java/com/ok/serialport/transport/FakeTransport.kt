package com.ok.serialport.transport

import com.ok.serialport.config.SerialConfig
import java.io.IOException
import java.util.Collections
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class FakeTransport : Transport {
    val written = Collections.synchronizedList(mutableListOf<ByteArray>())
    private val incoming = LinkedBlockingQueue<ByteArray>()

    @Volatile
    var failOpen: Throwable? = null

    @Volatile
    var blockWrites: Boolean = false

    @Volatile
    var failWrite: Boolean = false

    private val forcedEofRemaining = AtomicInteger(0)

    @Volatile
    private var closed: Boolean = false

    private val writeLock = Object()

    fun inject(bytes: ByteArray) {
        incoming.offer(bytes.copyOf())
    }

    /** Next [count] reads return -1 (EOF / read error). */
    fun forceEof(count: Int) {
        forcedEofRemaining.set(count.coerceAtLeast(0))
    }

    fun unblockWrites() {
        synchronized(writeLock) {
            blockWrites = false
            writeLock.notifyAll()
        }
    }

    /** Drop unread injected bytes (e.g. after a simulated port close). */
    fun clearIncoming() {
        incoming.clear()
    }

    override fun open(config: SerialConfig): DeviceInfo {
        failOpen?.let { throw it }
        closed = false
        clearIncoming()
        forcedEofRemaining.set(0)
        return DeviceInfo(config.devicePath, config.baudRate)
    }

    override fun close() {
        closed = true
        clearIncoming()
        incoming.offer(ByteArray(0))
        unblockWrites()
    }

    override fun read(buffer: ByteArray, timeoutMs: Int): Int {
        if (closed) return -1
        if (forcedEofRemaining.get() > 0) {
            forcedEofRemaining.decrementAndGet()
            return -1
        }
        val chunk = incoming.poll(timeoutMs.toLong().coerceAtLeast(1), TimeUnit.MILLISECONDS) ?: return 0
        if (closed) return -1
        if (chunk.isEmpty()) return 0
        val count = minOf(buffer.size, chunk.size)
        chunk.copyInto(buffer, 0, 0, count)
        if (count < chunk.size) incoming.offer(chunk.copyOfRange(count, chunk.size))
        return count
    }

    override fun write(data: ByteArray, timeoutMs: Int) {
        val started = System.currentTimeMillis()
        synchronized(writeLock) {
            while (blockWrites && !closed) {
                val left = timeoutMs - (System.currentTimeMillis() - started)
                if (left <= 0) throw IOException("write timeout")
                writeLock.wait(left.coerceAtMost(20))
            }
        }
        if (closed) throw IOException("closed")
        if (failWrite) throw IOException("write failed")
        written.add(data.copyOf())
    }
}
