package com.ok.serialport.demo

import com.ok.serialport.SerialRequest
import com.ok.serialport.frame.Frame
import com.ok.serialport.frame.FrameAdapter
import com.ok.serialport.frame.FrameKind
import com.ok.serialport.match.MatchRule

/**
 * Demo-only MDB-over-ASCII adapter. Wire it with [com.ok.serialport.SerialClient.Builder.addFrameAdapter]
 * and set [matchRule] on the request or as the client's default. Not registered by MainActivity.
 */
class MdbAsciiAdapter(
    private val addresses: Set<Byte> = setOf(0x10, 0x08, 0x30),
    private val flow: Flow = Flow.DirectReply
) : FrameAdapter {
    enum class Flow { DirectReply, AckThenReport }

    override fun encode(request: SerialRequest, payload: ByteArray): ByteArray {
        val out = CharArray(payload.size * 2)
        var i = 0
        for (b in payload) {
            val v = b.toInt() and 0xFF
            out[i++] = HEX[v ushr 4]
            out[i++] = HEX[v and 0x0F]
        }
        return String(out).toByteArray(Charsets.US_ASCII)
    }

    override fun adapt(
        frame: Frame,
        acks: List<ByteArray>,
        naks: List<ByteArray>
    ): List<Frame> {
        val binary = asciiToBinary(frame.bytes) ?: return emptyList()
        val kind = when {
            acks.any { it.contentEquals(binary) } -> FrameKind.ACK
            naks.any { it.contentEquals(binary) } -> FrameKind.NAK
            else -> FrameKind.DATA
        }
        if (kind != FrameKind.DATA) {
            return listOf(Frame(binary, frame.receivedAtNanos, kind))
        }
        if (binary.isEmpty()) return emptyList()
        if (binary[0] in addresses) {
            return listOf(Frame(binary, frame.receivedAtNanos, FrameKind.DATA))
        }
        if (hasSumChecksum(binary)) {
            return listOf(Frame(binary, frame.receivedAtNanos, FrameKind.DATA))
        }
        return emptyList()
    }

    fun matchRule(): MatchRule = MatchRule { _, frame ->
        when (flow) {
            Flow.DirectReply -> hasSumChecksum(frame)
            Flow.AckThenReport -> hasSumChecksum(frame) || (frame.isNotEmpty() && frame[0] in addresses)
        }
    }

    private fun asciiToBinary(bytes: ByteArray): ByteArray? {
        val filtered = bytes.filterNot { it.toInt().toChar().isWhitespace() }
        if (filtered.size % 2 != 0) return null
        val out = ByteArray(filtered.size / 2)
        var i = 0
        while (i < filtered.size) {
            val hi = hexValue(filtered[i]) ?: return null
            val lo = hexValue(filtered[i + 1]) ?: return null
            out[i / 2] = ((hi shl 4) or lo).toByte()
            i += 2
        }
        return out
    }

    private fun hexValue(b: Byte): Int? {
        return when (val c = b.toInt().toChar()) {
            in '0'..'9' -> c - '0'
            in 'a'..'f' -> c - 'a' + 10
            in 'A'..'F' -> c - 'A' + 10
            else -> null
        }
    }

    private fun hasSumChecksum(frame: ByteArray): Boolean {
        if (frame.size < 2) return false
        var sum = 0
        for (i in 0 until frame.lastIndex) sum += frame[i].toInt() and 0xFF
        return (sum and 0xFF).toByte() == frame.last()
    }

    companion object {
        private val HEX = "0123456789ABCDEF".toCharArray()
    }
}
