package com.ok.serialport.frame

interface FrameDecoder {
    fun feed(chunk: ByteArray, offset: Int = 0, length: Int = chunk.size): List<Frame>
    fun reset()
}

interface ControlTokenAware {
    fun arm(ackTokens: List<ByteArray>, nakTokens: List<ByteArray>)
    fun disarm()
}

class Frame(
    bytes: ByteArray,
    val receivedAtNanos: Long,
    val kind: FrameKind = FrameKind.DATA
) {
    val bytes: ByteArray = bytes.copyOf()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Frame) return false
        return receivedAtNanos == other.receivedAtNanos &&
            kind == other.kind &&
            bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int {
        var result = bytes.contentHashCode()
        result = 31 * result + receivedAtNanos.hashCode()
        result = 31 * result + kind.hashCode()
        return result
    }
}
