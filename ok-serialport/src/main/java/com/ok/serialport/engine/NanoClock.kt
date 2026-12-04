package com.ok.serialport.engine

internal interface NanoClock {
    fun nanoTime(): Long
    fun advanceTo(nanos: Long) = Unit
}

internal object SystemNanoClock : NanoClock {
    override fun nanoTime(): Long = System.nanoTime()
}
