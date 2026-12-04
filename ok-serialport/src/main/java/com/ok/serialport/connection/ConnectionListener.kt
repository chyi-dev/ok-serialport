package com.ok.serialport.connection

interface ConnectionListener {
    fun onConnected(devicePath: String) {}
    fun onDisconnected(reason: String, error: Throwable?) {}
    fun onReconnecting(attempt: Int, delayMs: Long) {}
    fun onReconnectSucceeded(attempt: Int) {}
    fun onReconnectFailed(error: Throwable) {}
}
