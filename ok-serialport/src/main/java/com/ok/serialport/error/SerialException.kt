package com.ok.serialport.error

/** 串口框架异常基类；[code] 区分错误种类，[requestId] 在请求相关失败时带上。 */
sealed class SerialException(
    val code: ErrorCode,
    message: String,
    cause: Throwable? = null,
    val requestId: String? = null
) : Exception(message, cause)

/** 尚未建立连接时发送。 */
class NotConnectedException(
    requestId: String? = null,
    message: String = "not connected"
) : SerialException(ErrorCode.NOT_CONNECTED, message, requestId = requestId)

/** 打开或重连过程中的连接类失败（含 CONNECTING / RECONNECT_WAIT / CONNECT_FAILED）。 */
class ConnectException(
    code: ErrorCode,
    requestId: String? = null,
    message: String = code.name,
    cause: Throwable? = null
) : SerialException(code, message, cause, requestId)

/** 已连接会话中途断线。 */
class ConnectionLostException(
    requestId: String? = null,
    message: String = "connection lost",
    cause: Throwable? = null
) : SerialException(ErrorCode.CONNECTION_LOST, message, cause, requestId)

/** 写出失败。 */
class WriteException(
    requestId: String? = null,
    message: String = "write failed",
    cause: Throwable? = null
) : SerialException(ErrorCode.WRITE_FAILED, message, cause, requestId)

/** 请求超时；[phase] 标明 ACK、数据或调用方等待阶段。 */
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

/** 收到 NAK 且不再重试。 */
class NakException(
    requestId: String? = null,
    message: String = "nak"
) : SerialException(ErrorCode.NAK_REJECTED, message, requestId = requestId)

/** 发送或命令队列已满。 */
class QueueFullException(
    requestId: String? = null,
    message: String = "queue full"
) : SerialException(ErrorCode.QUEUE_FULL, message, requestId = requestId)

/** 配置非法，通常在调用线程同步抛出。 */
class ConfigurationException(
    message: String,
    requestId: String? = null,
    cause: Throwable? = null
) : SerialException(ErrorCode.CONFIGURATION, message, cause, requestId)

/** 请求被取消。 */
class CancelledException(
    requestId: String? = null,
    message: String = "cancelled"
) : SerialException(ErrorCode.CANCELLED, message, requestId = requestId)

/** 客户端已永久关闭。 */
class ClosedException(
    requestId: String? = null,
    message: String = "closed"
) : SerialException(ErrorCode.CLOSED, message, requestId = requestId)

/** 帧长度超过上限。 */
class FrameOverflowException(
    message: String = "frame overflow",
    requestId: String? = null
) : SerialException(ErrorCode.FRAME_OVERFLOW, message, requestId = requestId)
