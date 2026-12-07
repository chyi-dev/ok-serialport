package com.ok.serialport.connection

/** 连接状态变化回调，在回调线程投递。 */
interface ConnectionListener {
    fun onConnected(devicePath: String) {}
    fun onDisconnected(reason: String, error: Throwable?) {}
    fun onReconnecting(attempt: Int, delayMs: Long) {}
    fun onReconnectSucceeded(attempt: Int) {}
    fun onReconnectFailed(error: Throwable) {}
}
