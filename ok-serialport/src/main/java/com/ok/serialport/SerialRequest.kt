package com.ok.serialport

import com.ok.serialport.ack.AckNakHandler
import com.ok.serialport.config.AckNakConfig
import com.ok.serialport.error.ConfigurationException
import com.ok.serialport.listener.ResponseListener
import com.ok.serialport.match.MatchRule
import java.util.UUID

class SerialRequest private constructor(
    val requestId: String,
    payload: ByteArray,
    val tag: String,
    val timeoutMs: Long,
    val idleTimeoutMs: Long?,
    val retryCount: Int,
    val expectedResponses: Int,
    val exclusive: Boolean,
    val matchRule: MatchRule?,
    val ackNakConfig: AckNakConfig?,
    val ackNakHandler: AckNakHandler?,
    val listener: ResponseListener?
) {
    val payload: ByteArray = payload.copyOf()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SerialRequest) return false
        return requestId == other.requestId &&
            tag == other.tag &&
            timeoutMs == other.timeoutMs &&
            idleTimeoutMs == other.idleTimeoutMs &&
            retryCount == other.retryCount &&
            expectedResponses == other.expectedResponses &&
            exclusive == other.exclusive &&
            matchRule == other.matchRule &&
            ackNakConfig == other.ackNakConfig &&
            ackNakHandler == other.ackNakHandler &&
            listener == other.listener &&
            payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var result = requestId.hashCode()
        result = 31 * result + payload.contentHashCode()
        result = 31 * result + tag.hashCode()
        result = 31 * result + timeoutMs.hashCode()
        result = 31 * result + (idleTimeoutMs?.hashCode() ?: 0)
        result = 31 * result + retryCount
        result = 31 * result + expectedResponses
        result = 31 * result + exclusive.hashCode()
        return result
    }

    class Builder(payload: ByteArray) {
        private val payload = payload.copyOf()
        private var tag: String = ""
        private var timeoutMs: Long = 5000
        private var idleTimeoutMs: Long? = null
        private var retryCount: Int = 0
        private var expectedResponses: Int = 1
        private var exclusive: Boolean = false
        private var matchRule: MatchRule? = null
        private var ackNakConfig: AckNakConfig? = null
        private var ackNakHandler: AckNakHandler? = null
        private var listener: ResponseListener? = null

        fun tag(tag: String): Builder = apply { this.tag = tag }

        fun timeoutMs(ms: Long): Builder = apply { timeoutMs = ms }

        fun idleTimeoutMs(ms: Long): Builder = apply { idleTimeoutMs = ms }

        fun retry(count: Int): Builder = apply { retryCount = count }

        fun expectedResponses(count: Int): Builder = apply { expectedResponses = count }

        fun exclusive(): Builder = apply { exclusive = true }

        fun matchRule(rule: MatchRule): Builder = apply { matchRule = rule }

        fun ackNak(config: AckNakConfig): Builder = apply { ackNakConfig = config }

        fun ackNakHandler(handler: AckNakHandler): Builder = apply { ackNakHandler = handler }

        fun listener(listener: ResponseListener): Builder = apply { this.listener = listener }

        fun build(): SerialRequest {
            if (timeoutMs <= 0) throw ConfigurationException("timeoutMs must be > 0")
            if (retryCount < 0) throw ConfigurationException("retry count must be >= 0")
            if (expectedResponses < 0) throw ConfigurationException("expectedResponses must be >= 0")
            if (idleTimeoutMs != null && idleTimeoutMs!! <= 0) {
                throw ConfigurationException("idleTimeoutMs must be > 0")
            }
            return SerialRequest(
                requestId = UUID.randomUUID().toString(),
                payload = payload,
                tag = tag,
                timeoutMs = timeoutMs,
                idleTimeoutMs = idleTimeoutMs,
                retryCount = retryCount,
                expectedResponses = expectedResponses,
                exclusive = exclusive,
                matchRule = matchRule,
                ackNakConfig = ackNakConfig,
                ackNakHandler = ackNakHandler,
                listener = listener
            )
        }
    }
}
