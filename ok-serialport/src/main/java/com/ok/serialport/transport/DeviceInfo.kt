package com.ok.serialport.transport

/** [Transport.open] 成功后的设备信息。 */
data class DeviceInfo(
    val path: String,
    val baudRate: Int
)
