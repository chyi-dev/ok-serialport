package com.ok.serialport.error

/** 超时发生阶段：ACK 等待、数据等待、或调用方阻塞放弃等待。 */
enum class TimeoutPhase { ACK, DATA, RESPONSE }
