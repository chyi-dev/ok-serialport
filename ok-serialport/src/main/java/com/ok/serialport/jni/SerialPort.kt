package com.ok.serialport.jni

import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream

/**
 * 串口交互
 * @author Leyi
 * @date 2024/10/25 9:49
 */
open class SerialPort(
    // 串口地址
    private val devicePath: String,
    // 波特率
    private val baudRate: Int,
    // 标志位
    private val flags: Int,
    // 数据位
    private val dataBit: Int,
    // 停止位
    private val stopBit: Int,
    // 校验位：0 表示无校验位，1 表示奇校验，2 表示偶校验
    private val parity: Int,
    private val log: (String) -> Unit = {}
) {

    companion object {
        private const val CHMOD_TIMEOUT_MS = 5000L

        init {
            System.loadLibrary("SerialPort")
        }
    }

    private var fileInputStream: FileInputStream? = null
    private var fileOutputStream: FileOutputStream? = null
    private var fileDescriptor: FileDescriptor? = null

    /**
     * 连接串口设备
     * @return Boolean
     */
    fun connect() {
        if (!checkPermission()) {
            throw SecurityException("当前设备串口读写权限不足")
        }
        fileDescriptor = open(devicePath, baudRate, flags, dataBit, stopBit, parity)
        fileInputStream = FileInputStream(fileDescriptor)
        fileOutputStream = FileOutputStream(fileDescriptor)
    }

    /**
     * 检查串口权限
     * @return Boolean 是否有权限
     */
    private fun checkPermission(): Boolean {
        val deviceFile = File(devicePath)
        if (deviceFile.canRead() && deviceFile.canWrite()) {
            return true
        }
        return chmod777(deviceFile)
    }

    /**
     * 文件设置最高权限 777 可读 可写 可执行
     * @param file File
     * @return Boolean 权限修改是否成功
     */
    private fun chmod777(file: File?): Boolean {
        if (file == null || !file.exists()) {
            return false
        }
        val path = file.absolutePath
        if (path.any { it == '\n' || it == '\r' || it == '\u0000' }) {
            return false
        }

        try {
            val process = ProcessBuilder("/system/bin/su", "0", "chmod", "777", path)
                .redirectErrorStream(true)
                .start()
            if (!waitForProcess(process, CHMOD_TIMEOUT_MS)) {
                return false
            }
            return process.exitValue() == 0 && file.canRead() && file.canWrite()
        } catch (ex: Exception) {
            // 没有ROOT权限
            ex.printStackTrace()
        }
        return false
    }

    private fun waitForProcess(process: Process, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            try {
                process.exitValue()
                return true
            } catch (_: IllegalThreadStateException) {
                Thread.sleep(50)
            }
        }
        process.destroy()
        return false
    }

    /**
     * 读取数据流
     * @return InputStream?
     */
    fun readStream(): InputStream? {
        return fileInputStream
    }

    /**
     * 写入数据
     * @param data ByteArray
     */
    @Throws(IOException::class)
    fun write(data: ByteArray) {
        val output = fileOutputStream
            ?: throw IOException("serial port output stream is closed")
        output.write(data)
        output.flush()
    }

    /**
     * 关闭
     */
    open fun disconnect() {
        try {
            if (fileDescriptor != null) {
                close()
                fileDescriptor = null
            }
            fileInputStream?.close()
            fileOutputStream?.close()
            fileInputStream = null
            fileOutputStream = null
            log("${devicePath}-${baudRate}串口关闭成功")
        } catch (e: Exception) {
            log("${devicePath}-${baudRate}串口关闭异常：${e.message}")
            e.printStackTrace()
        }
    }

    // 打开串口
    private external fun open(
        path: String,
        baudRate: Int,
        flags: Int,
        dataBit: Int,
        stopBit: Int,
        parity: Int
    ): FileDescriptor

    // 关闭串口
    private external fun close()

    // JNI 按字节码方法名查找。internal 会被编成 readPoll$ok_serialport_debug，和 so 里的符号对不上。
    /** 带超时读，native 侧用 poll，避免无数据时一直阻塞。 */
    external fun readPoll(buffer: ByteArray, timeoutMs: Int): Int

    /** 带超时写，native 侧用 poll。 */
    external fun writePoll(buffer: ByteArray, timeoutMs: Int): Int
}
