package com.ok.serialport.connection

import com.ok.serialport.config.SerialConfig
import com.ok.serialport.engine.EngineCommand
import com.ok.serialport.transport.Transport
import java.util.concurrent.BlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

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
                        job.done.complete(Unit)
                    }
                }
            }
        }, "SerialConnect").apply { isDaemon = true }.start()
    }

    fun requestOpen(generation: Long, config: SerialConfig) {
        jobs.offer(Job.Open(generation, config))
    }

    fun requestClose(done: CompletableFuture<Unit>) {
        jobs.offer(Job.Close(done))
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
        class Close(val done: CompletableFuture<Unit>) : Job
    }
}
