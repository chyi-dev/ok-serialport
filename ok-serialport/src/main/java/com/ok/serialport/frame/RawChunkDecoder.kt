package com.ok.serialport.frame

class RawChunkDecoder : FrameDecoder {
    override fun feed(chunk: ByteArray, offset: Int, length: Int): List<Frame> {
        if (length <= 0) return emptyList()
        val slice = chunk.copyOfRange(offset, offset + length)
        return listOf(Frame(slice, System.nanoTime()))
    }

    override fun reset() = Unit
}
