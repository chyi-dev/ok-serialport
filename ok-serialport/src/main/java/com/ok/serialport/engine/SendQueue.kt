package com.ok.serialport.engine

/**
 * 待发送队列。准入计数与队列分离：重试重新入队不重复占 [maxPending]。
 * [pollNext] 可跳过当前不可发送的请求（例如 ACK 门已满）。
 */
class SendQueue(private val maxPending: Int) {
    private val queue = ArrayDeque<RequestContext>()
    private var admittedCount = 0

    val size: Int get() = queue.size
    val admitted: Int get() = admittedCount

    fun offer(ctx: RequestContext): Boolean {
        if (admittedCount >= maxPending) return false
        queue.addLast(ctx)
        admittedCount++
        return true
    }

    fun requeueHead(ctx: RequestContext) {
        queue.addFirst(ctx)
    }

    fun pollNext(sendable: (RequestContext) -> Boolean): RequestContext? {
        val iterator = queue.iterator()
        while (iterator.hasNext()) {
            val ctx = iterator.next()
            if (sendable(ctx)) {
                iterator.remove()
                return ctx
            }
        }
        return null
    }

    fun find(requestId: String): RequestContext? {
        return queue.firstOrNull { it.request.requestId == requestId }
    }

    fun remove(requestId: String): Boolean {
        val iterator = queue.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().request.requestId == requestId) {
                iterator.remove()
                return true
            }
        }
        return false
    }

    fun clear(): List<RequestContext> {
        val all = queue.toList()
        queue.clear()
        return all
    }

    fun releaseAdmission() {
        if (admittedCount > 0) admittedCount--
    }

    fun resetAdmission() {
        admittedCount = 0
    }
}
