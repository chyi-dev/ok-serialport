package com.ok.serialport.listener

fun interface DataListener {
    fun onData(frame: ByteArray)
}
