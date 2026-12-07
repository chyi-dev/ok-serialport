package com.ok.serialport.frame

import com.ok.serialport.error.ConfigurationException

/** 定长帧拆包。 */
class FixedLengthDecoder(val length: Int) : FrameDecoder {
    private var pending = ByteArray(0)

    init {
        if (length <= 0) throw ConfigurationException("fixed frame length must be > 0")
    }

    override fun feed(chunk: ByteArray, offset: Int, length: Int): List<Frame> {
        if (length > 0) {
            pending += chunk.copyOfRange(offset, offset + length)
        }
        val out = ArrayList<Frame>()
        while (pending.size >= this.length) {
            val frame = pending.copyOfRange(0, this.length)
            pending = pending.copyOfRange(this.length, pending.size)
            out.add(Frame(frame, System.nanoTime()))
        }
        return out
    }

    override fun reset() {
        pending = ByteArray(0)
    }
}
