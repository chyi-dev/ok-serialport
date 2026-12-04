package com.ok.serialport.engine

class ManualClock : NanoClock {
    @Volatile
    var nanos: Long = 0

    override fun nanoTime(): Long = nanos

    override fun advanceTo(nanos: Long) {
        this.nanos = nanos
    }
}
