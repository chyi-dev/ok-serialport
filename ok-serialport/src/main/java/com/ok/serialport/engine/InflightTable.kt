package com.ok.serialport.engine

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
