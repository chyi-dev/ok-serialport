package com.ok.serialport.engine

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

internal class OneShot<T> {
    private var value: T? = null
    private var error: Throwable? = null
    private var done = false
    private var listener: ((T?, Throwable?) -> Unit)? = null

    fun succeed(value: T) = finish(value, null)

    fun fail(error: Throwable) = finish(null, error)

    val isDone: Boolean
        get() = synchronized(this) { done }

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
