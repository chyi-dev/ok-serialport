package com.ok.serialport.config

/** 读空闲超时时的处理：忽略、调用探测回调、或直接判定断线。 */
enum class ReadIdleAction { IGNORE, PROBE, LOST }
