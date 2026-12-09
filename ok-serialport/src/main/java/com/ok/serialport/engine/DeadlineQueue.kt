package com.ok.serialport.engine

/**
 * 引擎用的截止时间队列。
 * 通过 handle 取消旧截止，避免重试或刷新后重复触发。
 */
class DeadlineQueue {
    private var nextHandle = 1L
    private val items = ArrayList<Item>()

    fun schedule(atNanos: Long, requestId: String, kind: DeadlineKind): Long {
        val handle = nextHandle++
        items.add(Item(handle, atNanos, requestId, kind))
        return handle
    }

    fun cancel(handle: Long) {
        val iterator = items.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().handle == handle) {
                iterator.remove()
                return
            }
        }
    }

    fun cancelAll() {
        items.clear()
    }

    fun nearestRemainingNanos(nowNanos: Long): Long {
        var nearest = Long.MAX_VALUE
        for (item in items) {
            val remaining = item.atNanos - nowNanos
            if (remaining < nearest) nearest = remaining
        }
        return if (nearest < 0) 0 else nearest
    }

    fun pollExpired(nowNanos: Long): List<ExpiredDeadline> {
        if (items.isEmpty()) return emptyList()
        val due = items.filter { it.atNanos <= nowNanos }.sortedBy { it.atNanos }
        if (due.isEmpty()) return emptyList()
        items.removeAll(due)
        return due.map { ExpiredDeadline(it.handle, it.requestId, it.kind) }
    }

    private class Item(
        val handle: Long,
        val atNanos: Long,
        val requestId: String,
        val kind: DeadlineKind
    )
}

/** 截止时间种类。 */
enum class DeadlineKind {
    RESPONSE, ACK, DATA, RETRY, RECONNECT, SEND_INTERVAL
}

/** 已到期的一条截止记录。 */
class ExpiredDeadline(
    val handle: Long,
    val requestId: String,
    val kind: DeadlineKind
)
