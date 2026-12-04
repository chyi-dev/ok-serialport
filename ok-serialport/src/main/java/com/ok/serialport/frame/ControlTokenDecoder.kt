package com.ok.serialport.frame

/**
 * Token matching is snapshotted for the whole [feed] so an ACK and the data
 * behind it in the same chunk stay in that order. Leftover control bytes are
 * handed to the inner decoder on [disarm] — a partial token must not be stuck
 * once the request is no longer waiting for ACK.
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
