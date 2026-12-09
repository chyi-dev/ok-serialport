package com.ok.serialport.log

import android.util.Log

/**
 * 调试日志钩子，在引擎线程调用。
 * 不得阻塞；建议只做入队或异步落盘。
 */
fun interface SerialLogger {
    fun log(event: LogEvent)
}

/** 默认输出到 Logcat 的实现。 */
class LogcatSerialLogger : SerialLogger {
    override fun log(event: LogEvent) {
        val priority = when (event.level) {
            LogLevel.DEBUG -> Log.DEBUG
            LogLevel.INFO -> Log.INFO
            LogLevel.WARN -> Log.WARN
            LogLevel.ERROR -> Log.ERROR
        }
        val hex = event.bytes?.let { " " + byteArrToHexStr(it) }.orEmpty()
        val id = event.requestId?.let { " id=$it" }.orEmpty()
        Log.println(priority, TAG, "${event.category} ${event.message}$id$hex")
    }

    private fun byteArrToHexStr(byteArray: ByteArray, isUpperCase: Boolean = true): String {
        val format = if (isUpperCase) "%02X" else "%02x"
        return byteArray.joinToString(" ") { format.format(it) }
    }

    private companion object {
        const val TAG = "ok-serialport"
    }
}
