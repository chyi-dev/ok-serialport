package com.ok.serialport.log

/** 日志分类。 */
enum class LogCategory { CONN, IO, FRAME, MATCH, ACK, TIMEOUT, QUEUE, CALLBACK }

/** 日志级别。 */
enum class LogLevel { DEBUG, INFO, WARN, ERROR }
