package com.ok.serialport

/**
 * 一次请求的响应快照。
 *
 * [sequence] 从 1 起；ACK 且 `waitDataAfterAck = false` 时 ACK 本身记为 `sequence = 1`。
 * [elapsedMs] 从写完成到本帧到达的耗时。
 */
class SerialResponse(
    val requestId: String,
    val tag: String,
    data: ByteArray,
    val sequence: Int,
    val receivedAtNanos: Long,
    val elapsedMs: Long
) {
    val data: ByteArray = data.copyOf()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SerialResponse) return false
        return requestId == other.requestId &&
            tag == other.tag &&
            sequence == other.sequence &&
            receivedAtNanos == other.receivedAtNanos &&
            elapsedMs == other.elapsedMs &&
            data.contentEquals(other.data)
    }

    override fun hashCode(): Int {
        var result = requestId.hashCode()
        result = 31 * result + tag.hashCode()
        result = 31 * result + data.contentHashCode()
        result = 31 * result + sequence
        result = 31 * result + receivedAtNanos.hashCode()
        result = 31 * result + elapsedMs.hashCode()
        return result
    }
}
