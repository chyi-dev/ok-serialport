package com.ok.serialport.error

/** 与 [SerialException] 对应的错误码。 */
enum class ErrorCode {
    /** 尚未建立连接时发送。 */
    NOT_CONNECTED,
    /** 正在打开连接时发送。 */
    CONNECTING,
    /** 等待重连时发送。 */
    RECONNECT_WAIT,
    /** 连接或重连失败，次数用尽后进入该状态。 */
    CONNECT_FAILED,
    /** 已连接会话中途断线。 */
    CONNECTION_LOST,
    /** 写出失败。 */
    WRITE_FAILED,
    /** ACK 等待超时。 */
    ACK_TIMEOUT,
    /** 数据等待超时。 */
    DATA_TIMEOUT,
    /** 调用方放弃等待响应。 */
    RESPONSE_TIMEOUT,
    /** 收到 NAK 且不再重试。 */
    NAK_REJECTED,
    /** 发送或命令队列已满。 */
    QUEUE_FULL,
    /** 配置非法，通常在调用线程同步抛出。 */
    CONFIGURATION,
    /** 请求被取消。 */
    CANCELLED,
    /** 客户端已永久关闭。 */
    CLOSED,
    /** 帧长度超过上限。 */
    FRAME_OVERFLOW
}
