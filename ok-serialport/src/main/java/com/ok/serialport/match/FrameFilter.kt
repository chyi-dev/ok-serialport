package com.ok.serialport.match

/** 被动监听的帧过滤条件，在引擎线程执行，必须快速返回。 */
fun interface FrameFilter {
    fun matches(frame: ByteArray): Boolean
}
