package com.ok.serialport.frame

/** 每次读到的字节块直接作为一帧，不做粘包拆分。 */
class RawChunkDecoder : FrameDecoder {
    override fun feed(chunk: ByteArray, offset: Int, length: Int): List<Frame> {
        if (length <= 0) return emptyList()
        val slice = chunk.copyOfRange(offset, offset + length)
        return listOf(Frame(slice, System.nanoTime()))
    }

    override fun reset() = Unit
}
