package com.ok.serialport.frame

import com.ok.serialport.error.ConfigurationException

/** 按分隔符切帧；分隔符本身不计入帧内容。 */
class DelimiterDecoder(
    delimiter: ByteArray,
    private val maxFrameSize: Int = 64 * 1024
) : FrameDecoder {
    private val delimiter = delimiter.copyOf()
    private var pending = ByteArray(0)

    init {
        if (this.delimiter.isEmpty()) throw ConfigurationException("delimiter must not be empty")
        if (maxFrameSize <= 0) throw ConfigurationException("maxFrameSize must be > 0")
    }

    override fun feed(chunk: ByteArray, offset: Int, length: Int): List<Frame> {
        if (length > 0) pending += chunk.copyOfRange(offset, offset + length)
        val out = ArrayList<Frame>()
        while (true) {
            val index = indexOf(pending, delimiter)
            if (index < 0) break
            if (index > 0) out.add(Frame(pending.copyOfRange(0, index), System.nanoTime()))
            pending = pending.copyOfRange(index + delimiter.size, pending.size)
        }
        if (pending.size > maxFrameSize) pending = ByteArray(0)
        return out
    }

    override fun reset() {
        pending = ByteArray(0)
    }
}

internal fun indexOf(data: ByteArray, pattern: ByteArray): Int {
    if (pattern.isEmpty() || data.size < pattern.size) return -1
    val last = data.size - pattern.size
    for (i in 0..last) {
        var matched = true
        for (j in pattern.indices) {
            if (data[i + j] != pattern[j]) {
                matched = false
                break
            }
        }
        if (matched) return i
    }
    return -1
}

internal fun ByteArray.startsWithBytes(prefix: ByteArray): Boolean {
    if (prefix.size > size) return false
    for (i in prefix.indices) if (this[i] != prefix[i]) return false
    return true
}

internal fun commonPrefixLength(left: ByteArray, right: ByteArray): Int {
    val n = minOf(left.size, right.size)
    var i = 0
    while (i < n && left[i] == right[i]) i++
    return i
}
