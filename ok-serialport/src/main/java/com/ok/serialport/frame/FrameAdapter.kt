package com.ok.serialport.frame

import com.ok.serialport.SerialRequest

interface FrameAdapter {
    fun encode(request: SerialRequest, payload: ByteArray): ByteArray = payload

    fun adapt(
        frame: Frame,
        acks: List<ByteArray>,
        naks: List<ByteArray>
    ): List<Frame> = listOf(frame)
}
