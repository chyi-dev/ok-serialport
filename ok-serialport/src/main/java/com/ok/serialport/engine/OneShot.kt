package com.ok.serialport.engine

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * 跨线程一次性完成槽：成功或失败只生效一次。
 * 监听者晚到也能拿到已完成的结果；[await] 超时表示调用方放弃等待，不会把操作本身判失败。
 */
internal class OneShot<T> {
    private var value: T? = null
    private var error: Throwable? = null
    private var done = false
    private var listener: ((T?, Throwable?) -> Unit)? = null

    fun succeed(value: T) = finish(value, null)

    fun fail(error: Throwable) = finish(null, error)

    val isDone: Boolean
        get() = synchronized(this) { done }

    /** 已完成则立刻回调，否则记下唯一监听者。 */
    fun listen(listener: (T?, Throwable?) -> Unit) {
        val snapshot = synchronized(this) {
            if (!done) {
                this.listener = listener
                null
            } else {
                value to error
            }
        }
        if (snapshot != null) listener(snapshot.first, snapshot.second)
    }

    /** 阻塞等待结果；超时抛 [TimeoutException]，失败抛原始异常。 */
    fun await(timeout: Long, unit: TimeUnit): T {
        val latch = CountDownLatch(1)
        var result: T? = null
        var failure: Throwable? = null
        listen { value, error ->
            result = value
            failure = error
            latch.countDown()
        }
        if (!latch.await(timeout, unit)) throw TimeoutException()
        failure?.let { throw it }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    private fun finish(value: T?, error: Throwable?) {
        val pending = synchronized(this) {
            if (done) return
            done = true
            this.value = value
            this.error = error
            val current = listener
            listener = null
            current
        }
        pending?.invoke(value, error)
    }
}
