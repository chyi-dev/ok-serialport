package com.ok.serialport.listener

import com.ok.serialport.SerialResponse
import com.ok.serialport.error.SerialException

interface ResponseListener {
    fun onSent(requestId: String) {}
    fun onResponse(response: SerialResponse) {}
    fun onComplete(requestId: String) {}
    fun onFailure(requestId: String, error: SerialException) {}
}
