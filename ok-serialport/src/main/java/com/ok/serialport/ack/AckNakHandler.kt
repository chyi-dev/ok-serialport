package com.ok.serialport.ack

import com.ok.serialport.SerialRequest
import com.ok.serialport.frame.Frame
import com.ok.serialport.frame.FrameKind

interface AckNakHandler {
    fun classify(frame: Frame): FrameKind
    fun onAck(request: SerialRequest, consumed: Frame): AckAction
    fun onNak(request: SerialRequest, consumed: Frame): NakAction
}

sealed interface AckAction {
    data object Complete : AckAction
    data object AwaitData : AckAction
}

sealed interface NakAction {
    data object Retry : NakAction
    data object Fail : NakAction
}
