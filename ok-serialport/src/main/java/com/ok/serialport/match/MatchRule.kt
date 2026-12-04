package com.ok.serialport.match

import com.ok.serialport.SerialRequest

fun interface MatchRule {
    fun matches(request: SerialRequest, frame: ByteArray): Boolean
}
