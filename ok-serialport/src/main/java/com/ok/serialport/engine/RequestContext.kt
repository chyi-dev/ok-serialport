package com.ok.serialport.engine

import com.ok.serialport.SerialRequest
import com.ok.serialport.SerialResponse
import com.ok.serialport.frame.Frame

/** 请求在引擎内的生命周期状态；终态互斥。 */
enum class RequestState {
    QUEUED, SENDING, WAITING_ACK, WAITING_DATA, RETRY_WAIT,
    COMPLETED, FAILED, CANCELLED;

    val terminal: Boolean
        get() = this == COMPLETED || this == FAILED || this == CANCELLED
}

/**
 * 引擎内请求上下文：状态、截止时间、已收响应与完成槽。
 * 仅在引擎线程读写。
 */
class RequestContext(
    val request: SerialRequest
) {
    internal val done: OneShot<List<SerialResponse>> = OneShot()
    var state: RequestState = RequestState.QUEUED
    var writtenAtNanos: Long = 0
    var lastResponseNanos: Long = 0
    var receivedCount: Int = 0
    var ackRetriesUsed: Int = 0
    var dataRetriesUsed: Int = 0
    var holdsAckGate: Boolean = false
    var encodedPayload: ByteArray? = null
    val responses: MutableList<SerialResponse> = ArrayList()
    /** 写完成前到达的匹配帧，写完成后补发。 */
    val earlyFrames: MutableList<Frame> = ArrayList()
    val deadlines: MutableMap<DeadlineKind, Long> = HashMap()
}
