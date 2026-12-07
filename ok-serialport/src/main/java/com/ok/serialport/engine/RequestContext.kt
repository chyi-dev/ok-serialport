package com.ok.serialport.engine

import com.ok.serialport.SerialRequest
import com.ok.serialport.SerialResponse
import com.ok.serialport.frame.Frame
import java.util.concurrent.CompletableFuture

enum class RequestState {
    QUEUED, SENDING, WAITING_ACK, WAITING_DATA, RETRY_WAIT,
    COMPLETED, FAILED, CANCELLED;

    val terminal: Boolean
        get() = this == COMPLETED || this == FAILED || this == CANCELLED
}

class RequestContext(
    val request: SerialRequest,
    val future: CompletableFuture<List<SerialResponse>> = CompletableFuture()
) {
    var state: RequestState = RequestState.QUEUED
    var writtenAtNanos: Long = 0
    var lastResponseNanos: Long = 0
    var receivedCount: Int = 0
    var ackRetriesUsed: Int = 0
    var dataRetriesUsed: Int = 0
    var holdsAckGate: Boolean = false
    var encodedPayload: ByteArray? = null
    val responses: MutableList<SerialResponse> = ArrayList()
    val earlyFrames: MutableList<Frame> = ArrayList()
    val deadlines: MutableMap<DeadlineKind, Long> = HashMap()
}
