package com.ok.serialport.listener

interface TrafficListener {
    fun onSend(requestId: String?, data: ByteArray, timestampNanos: Long) {}
    fun onReceive(data: ByteArray, timestampNanos: Long) {}
}
