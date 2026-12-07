package com.ok.serialport.listener

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 把用户监听器投到回调线程。
 * 可靠队列不设硬上限，不阻塞引擎；可丢弃队列在深度过高时直接丢弃。
 * 回调异常被捕获，不影响后续投递。
 */
internal class CallbackDispatcher(
    private val executor: Executor,
    private val onNote: (slow: Boolean, error: Boolean, depth: Int) -> Unit
) {
    private val depth = AtomicInteger()
    private val onCallback = ThreadLocal<Boolean>()
    private var highWaterMark = 0

    fun isCallbackThread(): Boolean = onCallback.get() == true

    /** 终态类回调：排队投递，不丢弃。 */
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

    /** 流量/调试类回调：队列过深时直接丢弃。 */
    fun postDroppable(block: () -> Unit) {
        if (depth.get() >= DROP_AT) return
        postReliable(block)
    }

    /** 关闭时等待已入队回调排空，超时则返回。 */
    fun drain(timeoutMs: Long) {
        val done = CountDownLatch(1)
        postReliable { done.countDown() }
        try {
            done.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
        }
    }

    private companion object {
        const val SLOW_MS = 100L
        const val QUEUE_HIGH = 256
        const val DROP_AT = 1024
    }
}
