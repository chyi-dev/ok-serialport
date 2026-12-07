package com.ok.serialport.frame

/** 帧长度溢出时的处理：清空缓冲、跳过一字节重试、或抛异常。 */
enum class OverflowPolicy { RESET, SKIP_ONE, FAIL }
