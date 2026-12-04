package com.ok.serialport.match

import com.ok.serialport.SerialRequest
import com.ok.serialport.engine.RequestContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MatchEngineTest {
    @Test
    fun requestRuleBeatsGlobalAndFirstHitConsumes() {
        val engine = MatchEngine()
        val first = context(byteArrayOf(0x01)) { _, frame -> frame.isNotEmpty() && frame[0] == 0x0A.toByte() }
        val second = context(byteArrayOf(0x02)) { _, frame -> frame.isNotEmpty() && frame[0] == 0x0A.toByte() }
        val global = MatchRule { _, frame -> frame.isNotEmpty() && frame[0] == 0x0B.toByte() }
        val hit = engine.match(byteArrayOf(0x0A), listOf(first, second), global)
        assertEquals(first.request.requestId, hit!!.request.requestId)
        val fallback = context(byteArrayOf(0x03), null)
        val globalHit = engine.match(byteArrayOf(0x0B), listOf(fallback), global)
        assertEquals(fallback.request.requestId, globalHit!!.request.requestId)
        assertNull(engine.match(byteArrayOf(0x0C), listOf(fallback), global))
    }

    private fun context(payload: ByteArray, rule: MatchRule?): RequestContext {
        val builder = SerialRequest.Builder(payload)
        if (rule != null) builder.matchRule(rule)
        return RequestContext(builder.build())
    }
}
