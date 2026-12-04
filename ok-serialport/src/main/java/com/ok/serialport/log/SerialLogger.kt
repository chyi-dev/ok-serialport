package com.ok.serialport.log

import android.util.Log
import com.ok.serialport.utils.ByteUtils

fun interface SerialLogger {
    fun log(event: LogEvent)
}

class LogcatSerialLogger : SerialLogger {
    override fun log(event: LogEvent) {
        val priority = when (event.level) {
            LogLevel.DEBUG -> Log.DEBUG
            LogLevel.INFO -> Log.INFO
            LogLevel.WARN -> Log.WARN
            LogLevel.ERROR -> Log.ERROR
        }
        val hex = event.bytes?.let { " " + ByteUtils.byteArrToHexStr(it) }.orEmpty()
        val id = event.requestId?.let { " id=$it" }.orEmpty()
        Log.println(priority, TAG, "${event.category} ${event.message}$id$hex")
    }

    private companion object {
        const val TAG = "ok-serialport"
    }
}
