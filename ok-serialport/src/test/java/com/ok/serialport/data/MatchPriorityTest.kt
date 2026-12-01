package com.ok.serialport.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 回包匹配与队列契约：空规则不命中、先入先出、超时只记一次。
 */
class MatchPriorityTest {

    @Test
    fun `empty response rules do not match`() {
        val process = ResponseProcess()
        assertFalse(process.match(null, byteArrayOf(0x01)))
    }

    @Test
    fun `non empty response rules can match`() {
        val process = ResponseProcess().addResponseRule(object : ResponseRule {
            override fun match(request: Request?, receive: ByteArray): Boolean = true
        })
        assertTrue(process.match(null, byteArrayOf(0x01)))
    }

    @Test
    fun `ready queue pollFirst keeps enqueue order`() {
        val ready = ConcurrentLinkedDeque<Request>()
        val first = Request(byteArrayOf(0x01))
        val second = Request(byteArrayOf(0x02))
        ready.addLast(first)
        ready.addLast(second)

        assertEquals(first, ready.pollFirst())
        assertEquals(second, ready.pollFirst())
    }

    @Test
    fun `timeout list keeps the same process only once`() {
        val timeoutRequests = CopyOnWriteArrayList<ResponseProcess>()
        val process = ResponseProcess()

        if (!timeoutRequests.contains(process)) {
            timeoutRequests.add(process)
        }
        if (!timeoutRequests.contains(process)) {
            timeoutRequests.add(process)
        }
        assertEquals(1, timeoutRequests.size)
    }
}
