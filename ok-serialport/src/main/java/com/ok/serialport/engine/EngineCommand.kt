package com.ok.serialport.engine

import com.ok.serialport.connection.ConnectionListener
import com.ok.serialport.listener.DataListener
import com.ok.serialport.listener.TrafficListener
import com.ok.serialport.listener.UnmatchedFrameListener
import com.ok.serialport.match.FrameFilter

/** 投递给引擎单线程的命令与 I/O 事件。可变状态只在引擎线程处理这些命令时修改。 */
internal sealed interface EngineCommand {
    /** 调用方提交一笔发送。已连接时进入发送队列，否则立即失败。 */
    class Send(val ctx: RequestContext) : EngineCommand

    /**
     * 调用方取消一笔请求。
     * 排队或在途且未终态时进入取消；[done] 回传是否找到并取消。
     */
    class Cancel(val requestId: String, val done: OneShot<Boolean>?) : EngineCommand

    /**
     * 发起或加入当前连接。
     * [waiter] 非空时是阻塞连接的等待者：连上为 true，重连失败为 false，永久关闭时失败。
     */
    class Connect(val waiter: OneShot<Boolean>?) : EngineCommand

    /** 结束当前会话并关闭串口。状态置为 CLOSED，之后仍可再次连接。 */
    data object Disconnect : EngineCommand

    /** 永久关闭。停读写线程，join 放到引擎外执行；fd 关闭并排空回调后才完成 [done]。 */
    class Close(val done: OneShot<Unit>) : EngineCommand

    /** 关闭线程在读写线程退出、fd 关闭后投递。排空回调并让引擎循环退出，然后完成 [done]。 */
    class CloseFinalize(val done: OneShot<Unit>) : EngineCommand

    /** 调用方清零统计计数。 */
    data object ResetStats : EngineCommand

    /** 测试用。把假时钟拨到 [toNanos]，本轮截止时间处理完后完成 [done]。 */
    class AdvanceClock(val toNanos: Long, val done: OneShot<Unit>) : EngineCommand

    /** Reader 读到的字节块。连接代次不符或当前未连接时丢弃。 */
    class BytesReceived(val generation: Long, val chunk: ByteArray) : EngineCommand

    /** Reader 在启用读空闲超时且本次 poll 无数据时投递。引擎按策略忽略、探测或判定丢失。 */
    class ReadIdle(val generation: Long) : EngineCommand

    /** Reader 读失败或读到 EOF。连续错误达到阈值后判定连接丢失。 */
    class ReadFailed(val generation: Long, val error: Throwable) : EngineCommand

    /** Writer 写完。代次匹配时记下写出时刻，并进入等 ACK、等数据或完成。 */
    class WriteCompleted(val generation: Long, val requestId: String, val writtenAtNanos: Long) : EngineCommand

    /** Writer 写失败，或关闭时放弃尚未写出的任务。代次匹配时判定连接丢失。 */
    class WriteFailed(val generation: Long, val requestId: String, val error: Throwable) : EngineCommand

    /** 连接线程打开结束。代次或状态不符时丢弃，避免迟到结果改写当前会话。 */
    class OpenResult(val generation: Long, val success: Boolean, val error: Throwable?) : EngineCommand

    /** 注册连接监听。通知仍投到回调线程。 */
    class AddConnectionListener(val listener: ConnectionListener) : EngineCommand

    /** 移除连接监听。 */
    class RemoveConnectionListener(val listener: ConnectionListener) : EngineCommand

    /** 注册流量监听。写出完成和原始接收字节都会通知。 */
    class AddTrafficListener(val listener: TrafficListener) : EngineCommand

    /** 移除流量监听。 */
    class RemoveTrafficListener(val listener: TrafficListener) : EngineCommand

    /** 注册数据监听。[filter] 在引擎线程上判断，命中后到回调线程。 */
    class AddDataListener(val filter: FrameFilter, val listener: DataListener) : EngineCommand

    /** 按监听器实例移除数据监听。 */
    class RemoveDataListener(val listener: DataListener) : EngineCommand

    /** 注册未匹配帧监听。 */
    class AddUnmatchedListener(val listener: UnmatchedFrameListener) : EngineCommand

    /** 移除未匹配帧监听。 */
    class RemoveUnmatchedListener(val listener: UnmatchedFrameListener) : EngineCommand

    /** 回调线程上报慢回调、回调异常或队列深度，引擎只更新统计。 */
    class CallbackNote(val slow: Boolean, val error: Boolean, val depth: Int) : EngineCommand
}
