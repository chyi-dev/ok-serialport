package com.ok.serialport.engine

import com.ok.serialport.connection.ConnectionListener
import com.ok.serialport.listener.DataListener
import com.ok.serialport.listener.TrafficListener
import com.ok.serialport.listener.UnmatchedFrameListener
import com.ok.serialport.match.FrameFilter
import java.util.concurrent.CompletableFuture

internal sealed interface EngineCommand {
    class Send(val ctx: RequestContext) : EngineCommand
    class Cancel(val requestId: String, val future: CompletableFuture<Boolean>) : EngineCommand
    class Connect(val waiter: CompletableFuture<Boolean>?) : EngineCommand
    data object Disconnect : EngineCommand
    class Close(val done: CompletableFuture<Unit>) : EngineCommand
    class CloseFinalize(val done: CompletableFuture<Unit>) : EngineCommand
    data object ResetStats : EngineCommand
    class AdvanceClock(val toNanos: Long, val done: CompletableFuture<Unit>) : EngineCommand
    class BytesReceived(val generation: Long, val chunk: ByteArray) : EngineCommand
    class ReadIdle(val generation: Long) : EngineCommand
    class ReadFailed(val generation: Long, val error: Throwable) : EngineCommand
    class WriteCompleted(val generation: Long, val requestId: String, val writtenAtNanos: Long) : EngineCommand
    class WriteFailed(val generation: Long, val requestId: String, val error: Throwable) : EngineCommand
    class OpenResult(val generation: Long, val success: Boolean, val error: Throwable?) : EngineCommand
    class AddConnectionListener(val listener: ConnectionListener) : EngineCommand
    class RemoveConnectionListener(val listener: ConnectionListener) : EngineCommand
    class AddTrafficListener(val listener: TrafficListener) : EngineCommand
    class RemoveTrafficListener(val listener: TrafficListener) : EngineCommand
    class AddDataListener(val filter: FrameFilter, val listener: DataListener) : EngineCommand
    class RemoveDataListener(val listener: DataListener) : EngineCommand
    class AddUnmatchedListener(val listener: UnmatchedFrameListener) : EngineCommand
    class RemoveUnmatchedListener(val listener: UnmatchedFrameListener) : EngineCommand
    class CallbackNote(val slow: Boolean, val error: Boolean, val depth: Int) : EngineCommand
}
