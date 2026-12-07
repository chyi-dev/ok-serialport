package com.ok.serialport.ack

import com.ok.serialport.SerialRequest
import com.ok.serialport.frame.Frame
import com.ok.serialport.frame.FrameKind

/**
 * 自定义 ACK/NAK 处理，在引擎线程执行。
 * 必须快速返回；[classify] 只接完整帧。
 */
interface AckNakHandler {
    fun classify(frame: Frame): FrameKind
    fun onAck(request: SerialRequest, consumed: Frame): AckAction
    fun onNak(request: SerialRequest, consumed: Frame): NakAction
}

/** ACK 后动作：直接完成，或继续等数据。 */
sealed interface AckAction {
    data object Complete : AckAction
    data object AwaitData : AckAction
}

/** NAK 后动作：整包重试，或失败。 */
sealed interface NakAction {
    data object Retry : NakAction
    data object Fail : NakAction
}
