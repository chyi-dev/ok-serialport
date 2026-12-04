package com.ok.serialport.match

import com.ok.serialport.engine.RequestContext

class MatchEngine {
    fun match(
        frame: ByteArray,
        candidates: List<RequestContext>,
        defaultRule: MatchRule?
    ): RequestContext? {
        for (ctx in candidates) {
            val rule = ctx.request.matchRule ?: defaultRule ?: continue
            val hit = try {
                rule.matches(ctx.request, frame)
            } catch (_: Throwable) {
                false
            }
            if (hit) return ctx
        }
        return null
    }
}
