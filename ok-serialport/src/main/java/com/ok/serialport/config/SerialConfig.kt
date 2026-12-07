package com.ok.serialport.config

import com.ok.serialport.frame.FrameAdapter
import com.ok.serialport.frame.FrameDecoder
import com.ok.serialport.log.SerialLogger
import com.ok.serialport.match.MatchRule
import java.util.concurrent.Executor

/**
 * 由 [com.ok.serialport.SerialClient.Builder] 构建的不可变会话配置。
 *
 * [ackConcurrency] 控制同时处于 ACK 等待的请求数；[sendIntervalMs] 为相邻写出的最小间隔，默认 0。
 */
class SerialConfig(
    val devicePath: String,
    val baudRate: Int,
    val dataBits: Int,
    val stopBits: Int,
    val parity: Parity,
    /** open(2) 额外 flags，默认 0。 */
    val flags: Int,
    val frameDecoder: FrameDecoder,
    val frameAdapters: List<FrameAdapter>,
    val reconnectPolicy: ReconnectPolicy,
    val defaultMatchRule: MatchRule?,
    val defaultAckNak: AckNakConfig?,
    val ackConcurrency: Int,
    val sendIntervalMs: Long,
    val maxPendingRequests: Int,
    /** 连续 IO 错误达到阈值后判定断线。 */
    val ioErrorThreshold: Int,
    val readIdleTimeoutMs: Long,
    val readIdleAction: ReadIdleAction,
    val readIdleProbe: (() -> Boolean)?,
    val maxFrameSize: Int,
    val callbacksOnMainThread: Boolean,
    val callbackExecutor: Executor?,
    val debug: Boolean,
    val statsEnabled: Boolean,
    val logger: SerialLogger?
)
