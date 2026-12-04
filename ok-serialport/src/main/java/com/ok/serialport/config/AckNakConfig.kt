package com.ok.serialport.config

import com.ok.serialport.error.ConfigurationException

data class AckNakConfig(
    val ackTokens: List<ByteArray> = emptyList(),
    val nakTokens: List<ByteArray> = emptyList(),
    val ackTimeoutMs: Long = 1000,
    val ackRetryCount: Int = 0,
    val waitDataAfterAck: Boolean = false
) {
    init {
        if (ackTimeoutMs <= 0) throw ConfigurationException("ackTimeoutMs must be > 0")
        if (ackRetryCount < 0) throw ConfigurationException("ackRetryCount must be >= 0")
    }
}
