package com.ok.serialport.frame

import com.ok.serialport.error.ConfigurationException
import com.ok.serialport.error.FrameOverflowException
import java.nio.ByteOrder

/**
 * 长度字段拆包。
 * [lengthIncludesHeader] 为 true 时字段值含头部；否则为后续负载长度。
 */
class LengthFieldDecoder(
    val lengthFieldOffset: Int,
    val lengthFieldSize: Int,
    val lengthIncludesHeader: Boolean,
    val lengthAdjust: Int = 0,
    val byteOrder: ByteOrder = ByteOrder.BIG_ENDIAN,
    val maxFrameSize: Int = 64 * 1024,
    val overflowPolicy: OverflowPolicy = OverflowPolicy.RESET
) : FrameDecoder {
    private var pending = ByteArray(0)
    private var dropped = 0

    init {
        if (lengthFieldOffset < 0) throw ConfigurationException("lengthFieldOffset must be >= 0")
        if (lengthFieldSize != 1 && lengthFieldSize != 2 && lengthFieldSize != 4) {
            throw ConfigurationException("lengthFieldSize must be 1, 2, or 4")
        }
        if (maxFrameSize <= 0) throw ConfigurationException("maxFrameSize must be > 0")
    }

    fun takeDropped(): Int {
        val value = dropped
        dropped = 0
        return value
    }

    override fun feed(chunk: ByteArray, offset: Int, length: Int): List<Frame> {
        if (length > 0) pending += chunk.copyOfRange(offset, offset + length)
        val out = ArrayList<Frame>()
        while (pending.isNotEmpty()) {
            val header = lengthFieldOffset + lengthFieldSize
            if (pending.size < header) break
            val total = frameLength(pending)
            if (total <= 0 || total > maxFrameSize || total < header) {
                when (overflowPolicy) {
                    OverflowPolicy.RESET -> {
                        dropped++
                        pending = ByteArray(0)
                    }
                    OverflowPolicy.SKIP_ONE -> {
                        dropped++
                        pending = pending.copyOfRange(1, pending.size)
                    }
                    OverflowPolicy.FAIL -> throw FrameOverflowException("frame length $total exceeds $maxFrameSize")
                }
                if (overflowPolicy == OverflowPolicy.RESET) break
                continue
            }
            if (pending.size < total) {
                if (pending.size > maxFrameSize) {
                    dropped++
                    pending = ByteArray(0)
                }
                break
            }
            out.add(Frame(pending.copyOfRange(0, total), System.nanoTime()))
            pending = pending.copyOfRange(total, pending.size)
        }
        return out
    }

    override fun reset() {
        pending = ByteArray(0)
    }

    private fun frameLength(buf: ByteArray): Int {
        val value = readUnsigned(buf, lengthFieldOffset, lengthFieldSize, byteOrder)
        return if (lengthIncludesHeader) value + lengthAdjust
        else lengthFieldOffset + lengthFieldSize + value + lengthAdjust
    }

    private fun readUnsigned(buf: ByteArray, offset: Int, size: Int, order: ByteOrder): Int {
        var value = 0
        if (order == ByteOrder.LITTLE_ENDIAN) {
            for (i in size - 1 downTo 0) {
                value = (value shl 8) or (buf[offset + i].toInt() and 0xFF)
            }
        } else {
            for (i in 0 until size) {
                value = (value shl 8) or (buf[offset + i].toInt() and 0xFF)
            }
        }
        return value
    }
}
