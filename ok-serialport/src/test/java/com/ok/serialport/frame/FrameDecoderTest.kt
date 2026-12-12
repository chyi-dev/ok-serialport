package com.ok.serialport.frame

import com.ok.serialport.error.FrameOverflowException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteOrder

class FrameDecoderTest {
    @Test
    fun fixedLengthSplitsPartialStickyAndMultipleFrames() {
        val decoder = FixedLengthDecoder(2)
        assertTrue(decoder.feed(byteArrayOf(0x01)).isEmpty())
        val one = decoder.feed(byteArrayOf(0x02, 0x03))
        assertEquals(1, one.size)
        assertArrayEquals(byteArrayOf(0x01, 0x02), one[0].bytes)
        val two = decoder.feed(byteArrayOf(0x04))
        assertEquals(1, two.size)
        assertArrayEquals(byteArrayOf(0x03, 0x04), two[0].bytes)
    }

    @Test
    fun delimiterSpansChunks() {
        val decoder = DelimiterDecoder(byteArrayOf('\n'.code.toByte()))
        assertTrue(decoder.feed("ab".toByteArray()).isEmpty())
        val frames = decoder.feed("c\nde".toByteArray())
        assertEquals(1, frames.size)
        assertArrayEquals("abc".toByteArray(), frames[0].bytes)
    }

    @Test
    fun lengthFieldHonorsEndianAndOverflowReset() {
        val big = LengthFieldDecoder(
            lengthFieldOffset = 0,
            lengthFieldSize = 2,
            lengthIncludesHeader = true,
            byteOrder = ByteOrder.BIG_ENDIAN
        )
        val bigFrames = big.feed(byteArrayOf(0x00, 0x04, 0x0A, 0x0B))
        assertEquals(1, bigFrames.size)
        assertArrayEquals(byteArrayOf(0x00, 0x04, 0x0A, 0x0B), bigFrames[0].bytes)

        val little = LengthFieldDecoder(
            lengthFieldOffset = 0,
            lengthFieldSize = 2,
            lengthIncludesHeader = false,
            byteOrder = ByteOrder.LITTLE_ENDIAN
        )
        val littleFrames = little.feed(byteArrayOf(0x02, 0x00, 0x0A, 0x0B))
        assertEquals(1, littleFrames.size)
        assertEquals(4, littleFrames[0].bytes.size)

        val overflow = LengthFieldDecoder(
            lengthFieldOffset = 0,
            lengthFieldSize = 1,
            lengthIncludesHeader = false,
            maxFrameSize = 4,
            overflowPolicy = OverflowPolicy.RESET
        )
        assertTrue(overflow.feed(byteArrayOf(100, 0x01)).isEmpty())
        assertTrue(overflow.takeDropped() > 0)
    }

    @Test
    fun lengthFieldFailThrows() {
        val decoder = LengthFieldDecoder(
            lengthFieldOffset = 0,
            lengthFieldSize = 1,
            lengthIncludesHeader = false,
            maxFrameSize = 4,
            overflowPolicy = OverflowPolicy.FAIL
        )
        try {
            decoder.feed(byteArrayOf(50))
            throw AssertionError("expected overflow")
        } catch (_: FrameOverflowException) {
        }
    }
}
