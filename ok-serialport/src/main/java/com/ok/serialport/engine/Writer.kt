package com.ok.serialport.engine

import com.ok.serialport.transport.Transport
import java.io.IOException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.BlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** 交给写线程的一次写出任务。 */
internal class WriteJob(
    val generation: Long,
    val requestId: String,
    val bytes: ByteArray,
    val timeoutMs: Int
)

/**
 * 阻塞写循环。单槽背压：引擎一次只交出一笔，写完成或失败后再出下一笔。
 * 不解析协议、不启动超时。
 */
internal class Writer(
    private val transport: Transport,
    private val commands: BlockingQueue<EngineCommand>,
    private val clock: NanoClock,
    private val stop: AtomicBoolean
) {
    private val slot = ArrayBlockingQueue<WriteJob>(1)

    fun offer(job: WriteJob): Boolean = slot.offer(job)

    fun clearSlot() {
        slot.clear()
    }

    fun loop() {
        while (!stop.get()) {
            val job = try {
                slot.poll(20, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                return
            } ?: continue
            if (stop.get()) {
                commands.offer(
                    EngineCommand.WriteFailed(job.generation, job.requestId, IOException("writer stopped"))
                )
                return
            }
            try {
                transport.write(job.bytes, job.timeoutMs)
                commands.put(
                    EngineCommand.WriteCompleted(job.generation, job.requestId, clock.nanoTime())
                )
            } catch (error: Throwable) {
                commands.put(EngineCommand.WriteFailed(job.generation, job.requestId, error))
            }
        }
    }
}
