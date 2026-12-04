package com.ok.serialport.connection

enum class ConnectionState {
    IDLE, CONNECTING, CONNECTED, LOST, RECONNECT_WAIT, FAILED, CLOSED
}
