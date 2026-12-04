package com.ok.serialport.engine

import com.ok.serialport.transport.Transport
import java.io.EOFException
import java.util.concurrent.BlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal class Reader(
    private val transport: Transport,
    private val commands: BlockingQueue<EngineCommand>,
    private val stop: AtomicBoolean,
    private val activeGeneration: AtomicLong,
    private val idleTimeoutMs: Long
) {
    fun loop() {
        val buffer = ByteArray(4096)
        val pollMs = when {
            idleTimeoutMs <= 0 -> 100
            idleTimeoutMs > Int.MAX_VALUE -> Int.MAX_VALUE
            else -> idleTimeoutMs.toInt()
        }
        while (!stop.get()) {
            val generation = activeGeneration.get()
            if (generation == 0L) {
                try {
                    Thread.sleep(15)
                } catch (_: InterruptedException) {
                    return
                }
                continue
            }
            try {
                val count = transport.read(buffer, pollMs)
                if (activeGeneration.get() != generation) continue
                when {
                    count > 0 -> commands.put(EngineCommand.BytesReceived(generation, buffer.copyOf(count)))
                    count == 0 -> if (idleTimeoutMs > 0) commands.put(EngineCommand.ReadIdle(generation))
                    else -> commands.put(EngineCommand.ReadFailed(generation, EOFException("eof")))
                }
            } catch (error: Throwable) {
                if (stop.get() || activeGeneration.get() != generation) continue
                commands.put(EngineCommand.ReadFailed(generation, error))
            }
        }
    }
}
