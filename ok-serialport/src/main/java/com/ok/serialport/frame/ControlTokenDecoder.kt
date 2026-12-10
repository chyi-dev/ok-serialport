package com.ok.serialport.frame

/**
 * 在内层数据解码器前插入 ACK/NAK 控制 token 识别。
 * 主要用于ack和nak无法独立拆包成单独帧的场景
 * 同一次 [feed] 内 token 集快照固定，保证同块中 ACK 与其后数据的顺序。
 * [disarm] 时把残留控制字节交给内层，避免请求已离开 ACK 等待后半 token 卡住。
 */
class ControlTokenDecoder(
    private val inner: FrameDecoder
) : FrameDecoder, ControlTokenAware {
    private var armed = false
    private var ackTokens: List<ByteArray> = emptyList()
    private var nakTokens: List<ByteArray> = emptyList()
    private var control = ByteArray(0)
    private val residue = ArrayList<Frame>()
    private var mismatches = 0

    override fun arm(ackTokens: List<ByteArray>, nakTokens: List<ByteArray>) {
        this.ackTokens = ackTokens.map { it.copyOf() }
        this.nakTokens = nakTokens.map { it.copyOf() }
        armed = true
    }

    override fun disarm() {
        armed = false
        if (control.isEmpty()) return
        val rest = control
        control = ByteArray(0)
        residue += inner.feed(rest, 0, rest.size)
    }

    fun takeResidue(): List<Frame> {
        if (residue.isEmpty()) return emptyList()
        val out = residue.toList()
        residue.clear()
        return out
    }

    fun drainMismatches(): Int {
        val value = mismatches
        mismatches = 0
        return value
    }

    override fun reset() {
        armed = false
        ackTokens = emptyList()
        nakTokens = emptyList()
        control = ByteArray(0)
        residue.clear()
        inner.reset()
    }

    override fun feed(chunk: ByteArray, offset: Int, length: Int): List<Frame> {
        val armedNow = armed
        val acks = ackTokens
        val naks = nakTokens
        if (length <= 0) return emptyList()
        val slice = chunk.copyOfRange(offset, offset + length)
        if (!armedNow) return inner.feed(slice, 0, slice.size)
        control += slice
        val out = ArrayList<Frame>()
        while (control.isNotEmpty()) {
            when (val decision = decide(control, naks, acks)) {
                is Decision.Emit -> {
                    out.add(Frame(decision.token, System.nanoTime(), decision.kind))
                    control = control.copyOfRange(decision.token.size, control.size)
                }
                Decision.NeedMore -> break
                is Decision.Mismatch -> {
                    mismatches++
                    control = control.copyOfRange(decision.drop, control.size)
                }
                is Decision.DataRun -> {
                    val data = control.copyOfRange(0, decision.count)
                    control = control.copyOfRange(decision.count, control.size)
                    out.addAll(inner.feed(data, 0, data.size))
                }
            }
        }
        return out
    }

    private fun decide(buf: ByteArray, naks: List<ByteArray>, acks: List<ByteArray>): Decision {
        val tokens = ArrayList<Pair<ByteArray, FrameKind>>(naks.size + acks.size)
        for (token in naks) if (token.isNotEmpty()) tokens.add(token to FrameKind.NAK)
        for (token in acks) if (token.isNotEmpty()) tokens.add(token to FrameKind.ACK)
        var best: Pair<ByteArray, FrameKind>? = null
        for ((token, kind) in tokens) {
            if (buf.size >= token.size && buf.startsWithBytes(token)) {
                val current = best
                val better = current == null ||
                    token.size > current.first.size ||
                    (token.size == current.first.size && kind == FrameKind.NAK && current.second != FrameKind.NAK)
                if (better) best = token to kind
            }
        }
        if (best != null) return Decision.Emit(best.first, best.second)
        if (tokens.any { (token, _) -> token.size > buf.size && token.startsWithBytes(buf) }) {
            return Decision.NeedMore
        }
        var fail = 0
        for ((token, _) in tokens) {
            val n = commonPrefixLength(buf, token)
            if (n in 1 until token.size && n < buf.size && n > fail) fail = n
        }
        if (fail > 0) return Decision.Mismatch(fail)
        var index = 0
        while (index < buf.size && tokens.none { (token, _) -> token.isNotEmpty() && buf[index] == token[0] }) {
            index++
        }
        return Decision.DataRun(if (index == 0) 1 else index)
    }

    private sealed interface Decision {
        class Emit(val token: ByteArray, val kind: FrameKind) : Decision
        data object NeedMore : Decision
        class Mismatch(val drop: Int) : Decision
        class DataRun(val count: Int) : Decision
    }
}
