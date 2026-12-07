package com.ok.serialport.connection

import com.ok.serialport.config.SerialConfig
import com.ok.serialport.engine.EngineCommand
import com.ok.serialport.transport.Transport
import java.util.concurrent.BlockingQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 连接工作线程：执行阻塞的 open/close，结果以 [EngineCommand.OpenResult] 或关闭回调回引擎。
 * 不持有第二套连接状态机。
 */
internal class ConnectionManager(
    private val transport: Transport,
    private val commands: BlockingQueue<EngineCommand>
) {
    private val jobs = LinkedBlockingQueue<Job>()
    private val stop = AtomicBoolean(false)

    fun start() {
        Thread({
            while (!stop.get()) {
                val job = jobs.poll(50, TimeUnit.MILLISECONDS) ?: continue
                when (job) {
                    is Job.Open -> open(job)
                    is Job.Close -> {
                        try {
                            transport.close()
                        } catch (_: Throwable) {
                        }
                        job.onClosed?.invoke()
                    }
                }
            }
        }, "SerialConnect").apply { isDaemon = true }.start()
    }

    fun requestOpen(generation: Long, config: SerialConfig) {
        jobs.offer(Job.Open(generation, config))
    }

    fun requestClose(onClosed: (() -> Unit)?) {
        jobs.offer(Job.Close(onClosed))
    }

    fun stop() {
        stop.set(true)
    }

    private fun open(job: Job.Open) {
        try {
            transport.open(job.config)
            commands.put(EngineCommand.OpenResult(job.generation, true, null))
        } catch (error: Throwable) {
            commands.put(EngineCommand.OpenResult(job.generation, false, error))
        }
    }

    private sealed interface Job {
        class Open(val generation: Long, val config: SerialConfig) : Job
        class Close(val onClosed: (() -> Unit)?) : Job
    }
}
