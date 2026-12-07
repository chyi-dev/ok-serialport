package com.ok.serialport.engine

/** 引擎时钟；测试可注入并 [advanceTo] 推进时间。 */
internal interface NanoClock {
    fun nanoTime(): Long
    fun advanceTo(nanos: Long) = Unit
}

internal object SystemNanoClock : NanoClock {
    override fun nanoTime(): Long = System.nanoTime()
}
