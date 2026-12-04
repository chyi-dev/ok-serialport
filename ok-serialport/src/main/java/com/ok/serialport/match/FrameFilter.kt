package com.ok.serialport.match

fun interface FrameFilter {
    fun matches(frame: ByteArray): Boolean
}
