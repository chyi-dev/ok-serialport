package com.ok.serialport.log

/** 一条结构化调试日志；[bytes] 已拷贝。 */
class LogEvent(
    val timestampNanos: Long,
    val category: LogCategory,
    val level: LogLevel,
    val message: String,
    bytes: ByteArray? = null,
    val requestId: String? = null
) {
    val bytes: ByteArray? = bytes?.copyOf()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is LogEvent) return false
        return timestampNanos == other.timestampNanos &&
            category == other.category &&
            level == other.level &&
            message == other.message &&
            requestId == other.requestId &&
            sameBytes(bytes, other.bytes)
    }

    override fun hashCode(): Int {
        var result = timestampNanos.hashCode()
        result = 31 * result + category.hashCode()
        result = 31 * result + level.hashCode()
        result = 31 * result + message.hashCode()
        result = 31 * result + (bytes?.contentHashCode() ?: 0)
        result = 31 * result + (requestId?.hashCode() ?: 0)
        return result
    }
}

private fun sameBytes(left: ByteArray?, right: ByteArray?): Boolean {
    if (left == null || right == null) return left == null && right == null
    return left.contentEquals(right)
}
