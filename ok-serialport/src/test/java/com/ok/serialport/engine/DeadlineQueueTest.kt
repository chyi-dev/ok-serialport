package com.ok.serialport.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DeadlineQueueTest {
    @Test
    fun expiresInScheduleOrderAndCancelDropsTheHandle() {
        val queue = DeadlineQueue()
        val first = queue.schedule(10, "a", DeadlineKind.ACK)
        val second = queue.schedule(20, "b", DeadlineKind.RESPONSE)
        queue.schedule(15, "c", DeadlineKind.DATA)
        queue.cancel(first)
        val expired = queue.pollExpired(20)
        assertEquals(listOf("c", "b"), expired.map { it.requestId })
        assertTrue(expired.none { it.handle == first })
        assertEquals(second, expired[1].handle)
    }

    @Test
    fun refreshReplacesThePreviousHandle() {
        val queue = DeadlineQueue()
        val stale = queue.schedule(5, "a", DeadlineKind.DATA)
        queue.cancel(stale)
        val fresh = queue.schedule(30, "a", DeadlineKind.DATA)
        assertTrue(queue.pollExpired(10).isEmpty())
        val expired = queue.pollExpired(30)
        assertEquals(1, expired.size)
        assertEquals(fresh, expired[0].handle)
    }

    @Test
    fun nearestRemainingIsZeroWhenAlreadyDue() {
        val queue = DeadlineQueue()
        queue.schedule(5, "a", DeadlineKind.ACK)
        assertEquals(0, queue.nearestRemainingNanos(9))
        assertEquals(4, queue.nearestRemainingNanos(1))
        assertEquals(Long.MAX_VALUE, DeadlineQueue().nearestRemainingNanos(0))
    }
}
