package com.ok.serialport.frame

import com.ok.serialport.SerialRequest

/**
 * 协议适配：发送时按注册顺序正序 [encode]，回包时逆序 [adapt]。
 * 在引擎线程执行；不得修改输入数组；[adapt] 返回空列表表示丢帧。
 */
interface FrameAdapter {
    fun encode(request: SerialRequest, payload: ByteArray): ByteArray = payload

    fun adapt(
        frame: Frame,
        acks: List<ByteArray>,
        naks: List<ByteArray>
    ): List<Frame> = listOf(frame)
}
