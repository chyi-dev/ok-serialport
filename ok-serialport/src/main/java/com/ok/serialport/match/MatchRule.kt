package com.ok.serialport.match

import com.ok.serialport.SerialRequest

/**
 * 请求-响应匹配规则，在引擎线程执行。
 * 必须快速返回，不得阻塞或回调用户；请求级规则优先于全局规则。
 */
fun interface MatchRule {
    fun matches(request: SerialRequest, frame: ByteArray): Boolean
}
