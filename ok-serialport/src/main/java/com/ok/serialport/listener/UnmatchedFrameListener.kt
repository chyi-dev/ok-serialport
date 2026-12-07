package com.ok.serialport.listener

/** 未被任何在途请求匹配的数据帧回调，在回调线程投递。 */
interface UnmatchedFrameListener {
    fun onUnmatched(frame: ByteArray, timestampNanos: Long)
}
