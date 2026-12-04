package com.ok.serialport.engine

enum class DeadlineKind {
    RESPONSE, ACK, DATA, RETRY, RECONNECT, SEND_INTERVAL
}

class ExpiredDeadline(
    val handle: Long,
    val requestId: String,
    val kind: DeadlineKind
)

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
