package com.ok.serialport.engine

/** 已交出写出或等待响应的在途请求表，按 requestId 索引。 */
class InflightTable {
    private val map = LinkedHashMap<String, RequestContext>()

    val size: Int get() = map.size

    fun add(ctx: RequestContext) {
        map[ctx.request.requestId] = ctx
    }

    fun get(requestId: String): RequestContext? = map[requestId]

    fun remove(requestId: String): RequestContext? = map.remove(requestId)

    fun values(): List<RequestContext> = map.values.toList()

    fun clear(): List<RequestContext> {
        val all = values()
        map.clear()
        return all
    }
}
