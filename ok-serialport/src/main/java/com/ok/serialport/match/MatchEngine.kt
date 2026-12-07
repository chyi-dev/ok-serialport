package com.ok.serialport.match

import com.ok.serialport.engine.RequestContext

/**
 * 在候选在途请求中按规则匹配一帧。
 * 请求级规则优先；规则抛异常视为未命中。
 */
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
