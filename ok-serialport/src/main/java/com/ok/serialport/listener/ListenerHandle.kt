package com.ok.serialport.listener

/** 注册监听后返回的句柄，调用 [remove] 取消注册。 */
fun interface ListenerHandle {
    fun remove()
}
