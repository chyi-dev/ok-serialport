package com.ok.serialport.listener

/**
 * 全局收发监听，在回调线程投递。
 * 队列拥挤时可丢弃；终态类回调不会走这里。
 */
interface TrafficListener {
    fun onSend(requestId: String?, data: ByteArray, timestampNanos: Long) {}
    fun onReceive(data: ByteArray, timestampNanos: Long) {}
}
