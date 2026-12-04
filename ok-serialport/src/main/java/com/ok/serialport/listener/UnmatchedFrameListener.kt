package com.ok.serialport.listener

interface UnmatchedFrameListener {
    fun onUnmatched(frame: ByteArray, timestampNanos: Long)
}
