package com.ok.serialport.frame

/**
 * 拆包器：阻塞读得到的字节流在此切成完整帧。
 * 在引擎线程调用，不得持有 I/O。
 */
interface FrameDecoder {
    fun feed(chunk: ByteArray, offset: Int = 0, length: Int = chunk.size): List<Frame>
    fun reset()
}

/**
 * 支持 ACK/NAK 控制 token 的解码器。
 * 主要用于ack和nak无法独立拆包成单独帧的场景
 * 仅在 [arm] 之后消费控制字节；[disarm] 后残留交给内层数据解码。
 */
interface ControlTokenAware {
    fun arm(ackTokens: List<ByteArray>, nakTokens: List<ByteArray>)
    fun disarm()
}

/** 一帧的不可变快照；[bytes] 已拷贝，调用方可安全持有。 */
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
