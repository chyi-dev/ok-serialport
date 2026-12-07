package com.ok.serialport.error

sealed class SerialException(
    val code: ErrorCode,
    message: String,
    cause: Throwable? = null,
    val requestId: String? = null
) : Exception(message, cause)

class NotConnectedException(
    requestId: String? = null,
    message: String = "not connected"
) : SerialException(ErrorCode.NOT_CONNECTED, message, requestId = requestId)

class ConnectException(
    code: ErrorCode,
    requestId: String? = null,
    message: String = code.name,
    cause: Throwable? = null
) : SerialException(code, message, cause, requestId)

class ConnectionLostException(
    requestId: String? = null,
    message: String = "connection lost",
    cause: Throwable? = null
) : SerialException(ErrorCode.CONNECTION_LOST, message, cause, requestId)

class WriteException(
    requestId: String? = null,
    message: String = "write failed",
    cause: Throwable? = null
) : SerialException(ErrorCode.WRITE_FAILED, message, cause, requestId)

class RequestTimeoutException(
    val phase: TimeoutPhase,
    requestId: String? = null,
    message: String = "timeout $phase"
) : SerialException(
    when (phase) {
        TimeoutPhase.ACK -> ErrorCode.ACK_TIMEOUT
        TimeoutPhase.DATA -> ErrorCode.DATA_TIMEOUT
        TimeoutPhase.RESPONSE -> ErrorCode.RESPONSE_TIMEOUT
    },
    message,
    requestId = requestId
)

class NakException(
    requestId: String? = null,
    message: String = "nak"
) : SerialException(ErrorCode.NAK_REJECTED, message, requestId = requestId)

class QueueFullException(
    requestId: String? = null,
    message: String = "queue full"
) : SerialException(ErrorCode.QUEUE_FULL, message, requestId = requestId)

class ConfigurationException(
    message: String,
    requestId: String? = null,
    cause: Throwable? = null
) : SerialException(ErrorCode.CONFIGURATION, message, cause, requestId)

class CancelledException(
    requestId: String? = null,
    message: String = "cancelled"
) : SerialException(ErrorCode.CANCELLED, message, requestId = requestId)

class ClosedException(
    requestId: String? = null,
    message: String = "closed"
) : SerialException(ErrorCode.CLOSED, message, requestId = requestId)

class FrameOverflowException(
    message: String = "frame overflow",
    requestId: String? = null
) : SerialException(ErrorCode.FRAME_OVERFLOW, message, requestId = requestId)
