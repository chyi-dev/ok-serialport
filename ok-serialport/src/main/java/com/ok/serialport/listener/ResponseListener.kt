package com.ok.serialport.listener

import com.ok.serialport.SerialResponse
import com.ok.serialport.error.SerialException

/**
 * 单次请求的生命周期回调，在回调线程投递，不得阻塞等待引擎。
 * [onSent] 每次实际写出（含重试）都会调用；终态为 [onComplete] 或 [onFailure] 之一。
 */
interface ResponseListener {
    fun onSent(requestId: String) {}
    fun onResponse(response: SerialResponse) {}
    fun onComplete(requestId: String) {}
    fun onFailure(requestId: String, error: SerialException) {}
}
