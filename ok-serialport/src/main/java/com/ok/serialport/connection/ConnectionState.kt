package com.ok.serialport.connection

/**
 * 连接状态。
 * [CLOSED]：`disconnect` 产生的可再次 `connect`；`close` 产生的为永久关闭。
 * [FAILED]：重连次数用尽。
 */
enum class ConnectionState {
    IDLE, CONNECTING, CONNECTED, LOST, RECONNECT_WAIT, FAILED, CLOSED
}
