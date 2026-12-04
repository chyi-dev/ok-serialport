package com.ok.serialport.transport

import com.ok.serialport.config.SerialConfig

interface Transport {
    fun open(config: SerialConfig): DeviceInfo
    fun close()

    /** @return byte count, 0 on timeout, -1 on EOF */
    fun read(buffer: ByteArray, timeoutMs: Int): Int

    fun write(data: ByteArray, timeoutMs: Int)
}
