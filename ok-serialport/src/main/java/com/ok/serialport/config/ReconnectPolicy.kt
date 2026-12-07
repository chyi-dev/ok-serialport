package com.ok.serialport.config

import com.ok.serialport.error.ConfigurationException
import kotlin.math.min

/**
 * 自动重连策略。次数用尽后进入 [com.ok.serialport.connection.ConnectionState.FAILED]。
 * [maxAttempts] 为 `0` 表示不限制次数。
 */
data class ReconnectPolicy(
    val maxAttempts: Int = 3,
    val initialDelayMs: Long = 1000,
    val maxDelayMs: Long = 30_000,
    val backoffFactor: Double = 2.0
) {
    init {
        if (initialDelayMs < 500) {
            throw ConfigurationException("initialDelayMs must be >= 500")
        }
        if (maxDelayMs < initialDelayMs) {
            throw ConfigurationException("maxDelayMs must be >= initialDelayMs")
        }
        if (backoffFactor < 1.0 || backoffFactor > 10.0) {
            throw ConfigurationException("backoffFactor must be in 1.0..10.0")
        }
    }

    fun delayFor(attempt: Int): Long {
        if (attempt < 1) throw ConfigurationException("attempt starts at 1")
        var delay = initialDelayMs.toDouble()
        var i = 1
        while (i < attempt) {
            delay *= backoffFactor
            if (delay >= maxDelayMs) return maxDelayMs
            i++
        }
        return min(delay.toLong(), maxDelayMs)
    }
}
