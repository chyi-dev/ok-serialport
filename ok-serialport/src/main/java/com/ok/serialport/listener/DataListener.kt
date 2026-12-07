package com.ok.serialport.listener

/** 被动数据监听，经 [FrameFilter] 过滤后在回调线程投递。 */
fun interface DataListener {
    fun onData(frame: ByteArray)
}
