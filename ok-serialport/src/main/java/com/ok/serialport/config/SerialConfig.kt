package com.ok.serialport.config

import com.ok.serialport.frame.FrameAdapter
import com.ok.serialport.frame.FrameDecoder
import com.ok.serialport.log.SerialLogger
import com.ok.serialport.match.MatchRule
import java.util.concurrent.Executor

class SerialConfig(
    val devicePath: String,
    val baudRate: Int,
    val dataBits: Int,
    val stopBits: Int,
    val parity: Parity,
    val flags: Int,
    val frameDecoder: FrameDecoder,
    val frameAdapters: List<FrameAdapter>,
    val reconnectPolicy: ReconnectPolicy,
    val defaultMatchRule: MatchRule?,
    val defaultAckNak: AckNakConfig?,
    val ackConcurrency: Int,
    val sendIntervalMs: Long,
    val maxPendingRequests: Int,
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
