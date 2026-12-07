package com.ok.serialport.transport

import com.ok.serialport.config.SerialConfig

/**
 * 底层传输抽象。只负责打开、关闭、阻塞读写，不解析协议、不改引擎状态。
 */
interface Transport {
    fun open(config: SerialConfig): DeviceInfo
    fun close()

    /**
     * 带超时读取。
     * @return 读到的字节数；超时返回 0；EOF 返回 -1
     */
    fun read(buffer: ByteArray, timeoutMs: Int): Int

    fun write(data: ByteArray, timeoutMs: Int)
}
