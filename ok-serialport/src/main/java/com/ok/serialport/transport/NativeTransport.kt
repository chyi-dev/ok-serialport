package com.ok.serialport.transport

import com.ok.serialport.config.Parity
import com.ok.serialport.config.SerialConfig
import com.ok.serialport.jni.SerialPort
import java.io.IOException

/** 基于现有 JNI [com.ok.serialport.jni.SerialPort] 的默认传输实现。 */
class NativeTransport : Transport {
    private var port: SerialPort? = null

    override fun open(config: SerialConfig): DeviceInfo {
        val parity = when (config.parity) {
            Parity.NONE -> 0
            Parity.ODD -> 1
            Parity.EVEN -> 2
        }
        val opened = SerialPort(
            devicePath = config.devicePath,
            baudRate = config.baudRate,
            flags = config.flags,
            dataBit = config.dataBits,
            stopBit = config.stopBits,
            parity = parity
        )
        opened.connect()
        port = opened
        return DeviceInfo(config.devicePath, config.baudRate)
    }

    override fun close() {
        port?.disconnect()
        port = null
    }

    override fun read(buffer: ByteArray, timeoutMs: Int): Int {
        val current = port ?: return -1
        return current.readPoll(buffer, timeoutMs)
    }

    override fun write(data: ByteArray, timeoutMs: Int) {
        val current = port ?: throw IOException("serial port is closed")
        if (current.writePoll(data, timeoutMs) < 0) {
            throw IOException("serial write failed")
        }
    }
}
