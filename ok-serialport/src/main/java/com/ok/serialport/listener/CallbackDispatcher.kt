package com.ok.serialport.listener

import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

internal class CallbackDispatcher(
    private val executor: Executor,
    private val onNote: (slow: Boolean, error: Boolean, depth: Int) -> Unit
) {
    private val depth = AtomicInteger()
    private val onCallback = ThreadLocal<Boolean>()
    private var highWaterMark = 0

    fun isCallbackThread(): Boolean = onCallback.get() == true

    fun postReliable(block: () -> Unit) {
        val queued = depth.incrementAndGet()
        if (queued > highWaterMark) {
            highWaterMark = queued
            onNote(false, false, queued)
        }
        if (queued == QUEUE_HIGH + 1) onNote(true, false, queued)
        executor.execute {
            onCallback.set(true)
            val started = System.nanoTime()
            try {
                block()
            } catch (_: Throwable) {
                onNote(false, true, depth.get())
            } finally {
                val elapsedMs = (System.nanoTime() - started) / 1_000_000
                if (elapsedMs >= SLOW_MS) onNote(true, false, depth.get())
                depth.decrementAndGet()
                onCallback.remove()
            }
        }
    }

    fun postDroppable(block: () -> Unit) {
        if (depth.get() >= DROP_AT) return
        postReliable(block)
    }

    fun drain(timeoutMs: Long) {
        val done = CompletableFuture<Unit>()
        postReliable { done.complete(Unit) }
        try {
            done.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
        }
    }

    private companion object {
        const val SLOW_MS = 100L
        const val QUEUE_HIGH = 256
        const val DROP_AT = 1024
    }
}
