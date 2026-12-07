package com.ok.serialport.config

import com.ok.serialport.error.ConfigurationException

/**
 * ACK/NAK 识别与等待参数。
 *
 * [waitDataAfterAck] 为 `false` 时收到 ACK 即完成，且要求 `expectedResponses == 1`；
 * 为 `true` 时 ACK 只作传输确认，不计入数据响应数。
 */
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
